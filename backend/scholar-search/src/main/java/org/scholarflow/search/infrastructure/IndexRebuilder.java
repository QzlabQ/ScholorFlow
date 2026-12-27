package org.scholarflow.search.infrastructure;

import static org.scholarflow.search.infrastructure.SearchConnection.unavailable;
import static org.springframework.http.MediaType.APPLICATION_JSON;

import java.io.IOException;
import java.util.ArrayList;
import java.util.EnumMap;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import org.scholarflow.search.api.IndexKind;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.RestClientException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

/** 只在持有同步锁时执行。重建使用独立物理索引，原索引留给负责人核查。 */
final class IndexRebuilder {
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final int PAGE = 100;
    private final SearchConnection connection;
    private final JdbcClient jdbc;
    private final PublicDocuments documents;

    IndexRebuilder(SearchConnection connection, JdbcClient jdbc) {
        this.connection = connection;
        this.jdbc = jdbc;
        this.documents = new PublicDocuments(jdbc);
    }

    void rebuild() {
        var old = aliases();
        var targets = new EnumMap<IndexKind, String>(IndexKind.class);
        var written = new EnumMap<IndexKind, Map<String, JsonNode>>(IndexKind.class);
        String suffix = "-v" + System.currentTimeMillis();
        for (var kind : IndexKind.values()) {
            String name = kind.alias() + suffix;
            create(name, kind);
            targets.put(kind, name);
            written.put(kind, new HashMap<>());
        }

        long version = populateUntilStable(old, targets, written);
        switchAliases(old, targets);
        // 切换请求在途时仍可能提交变更。追补有独立的核对轮次，不重复切换或退回旧索引。
        try {
            if (version != epoch()) populateUntilStable(targets, targets, written);
        } catch (RuntimeException failed) {
            throw new IllegalStateException("别名已切换，未能确认追补结果，请核对新索引和待办");
        }
    }

    // 事务的开始顺序不等于提交顺序。公开版本变化时重读全部投影，包括关联资料和撤回。
    private long populateUntilStable(
            Map<IndexKind, String> active,
            Map<IndexKind, String> targets,
            Map<IndexKind, Map<String, JsonNode>> written) {
        for (int pass = 0; pass < 3; pass++) {
            long before = epoch();
            for (var kind : IndexKind.values()) {
                written.put(kind, populate(kind, targets.get(kind), written.get(kind)));
            }
            if (!active.equals(aliases())) throw new IllegalStateException("重建期间别名已变更");
            if (before == epoch()) return before;
        }
        throw new IllegalStateException("公开资料持续变化，未切换索引");
    }

    private long epoch() {
        return jdbc.sql("SELECT version FROM cache_epoch WHERE namespace='public'")
                .query(Long.class)
                .single();
    }

    private void create(String name, IndexKind kind) {
        String resource = "css/" + kind.name().toLowerCase(Locale.ROOT) + ".json";
        try {
            byte[] mapping = new ClassPathResource(resource).getContentAsByteArray();
            var response =
                    request(
                            connection
                                    .client()
                                    .put()
                                    .uri("/{index}", name)
                                    .contentType(APPLICATION_JSON)
                                    .body(mapping));
            if (!response.path("acknowledged").asBoolean(false)
                    || !response.path("shards_acknowledged").asBoolean(false)
                    || !name.equals(response.path("index").asString(""))) throw unavailable();
            var settings = request(connection.client().get().uri("/{index}", name)).path(name);
            if (settings.at("/settings/index/number_of_shards").asInt(-1) != 1
                    || settings.at("/settings/index/number_of_replicas").asInt(-1) != 0
                    || !"strict".equals(settings.at("/mappings/dynamic").asString(""))
                    || !settings.at("/mappings/properties")
                            .propertyNames()
                            .equals(
                                    JSON.readTree(mapping)
                                            .at("/mappings/properties")
                                            .propertyNames())) throw unavailable();
        } catch (IOException missing) {
            throw new IllegalStateException("缺少检索映射");
        }
    }

    void verify() {
        for (var kind : IndexKind.values()) {
            verify(kind, kind.alias(), current(kind));
        }
    }

    private Map<String, JsonNode> current(IndexKind kind) {
        String sql =
                switch (kind) {
                    case ACHIEVEMENT -> "SELECT id FROM public_work";
                    case SCHOLAR -> "SELECT id FROM scholar WHERE is_public";
                    case INSTITUTION -> "SELECT id FROM institution WHERE is_public";
                };
        var expected = new HashMap<String, JsonNode>();
        for (UUID id : jdbc.sql(sql).query(UUID.class).list()) {
            var raw = documents.load(kind, id);
            if (raw.isEmpty()) continue;
            var doc = JSON.readTree(raw.get());
            long version = doc.path("record_version").asLong(0);
            if (version < 1) throw new IllegalStateException("公开资料缺少版本");
            expected.put(id.toString(), doc);
        }
        return expected;
    }

    private Map<String, JsonNode> populate(
            IndexKind kind, String name, Map<String, JsonNode> previous) {
        var expected = current(kind);
        var batch = new ArrayList<String>(PAGE);
        for (var item : expected.entrySet()) {
            var id = item.getKey();
            var doc = item.getValue();
            if (doc.equals(previous.remove(id))) continue;
            batch.add(action("index", id, doc.path("record_version").asLong()) + doc + "\n");
            if (batch.size() == PAGE) flush(name, batch);
        }
        for (var removed : previous.entrySet()) {
            batch.add(
                    action(
                            "delete",
                            removed.getKey(),
                            removed.getValue().path("record_version").asLong()));
            if (batch.size() == PAGE) flush(name, batch);
        }
        if (!batch.isEmpty()) flush(name, batch);
        SearchConnection.send(connection.client().post().uri("/{index}/_refresh", name));
        verify(kind, name, expected);
        return expected;
    }

    private static String action(String op, String id, long version) {
        return JSON.writeValueAsString(
                        Map.of(
                                op,
                                Map.of(
                                        "_id",
                                        id,
                                        "version",
                                        version,
                                        "version_type",
                                        "external_gte")))
                + "\n";
    }

    private void flush(String name, List<String> batch) {
        var response =
                request(
                        connection
                                .client()
                                .post()
                                .uri("/{index}/_bulk", name)
                                .contentType(APPLICATION_JSON)
                                .body(String.join("", batch)));
        if (response.path("errors").asBoolean(true)
                || !response.path("items").isArray()
                || response.path("items").size() != batch.size()) throw unavailable();
        batch.clear();
    }

    // 核对全部文档，避免总数相同但出现同名对象互换、旧版本或已撤回文档。
    private void verify(IndexKind kind, String name, Map<String, JsonNode> expected) {
        var remaining = new HashSet<>(expected.keySet());
        var query =
                JSON.createObjectNode()
                        .put("size", PAGE)
                        .put("version", true)
                        .put("track_total_hits", true);
        query.putArray("sort").add(kind.name().toLowerCase(Locale.ROOT) + "_id");
        do {
            var response =
                    SearchConnection.send(
                            connection
                                    .client()
                                    .post()
                                    .uri(
                                            "/{index}/_search?allow_partial_search_results=false",
                                            name)
                                    .contentType(APPLICATION_JSON)
                                    .body(query));
            var hits = response.at("/hits/hits");
            if (response.path("timed_out").asBoolean(true)
                    || response.path("terminated_early").asBoolean(false)
                    || !"eq".equals(response.at("/hits/total/relation").asString(""))
                    || response.at("/hits/total/value").asInt(-1) != expected.size()
                    || !hits.isArray()
                    || (hits.isEmpty() && !remaining.isEmpty())) throw unavailable();
            for (var hit : hits) {
                String id = hit.path("_id").asString("");
                if (!remaining.remove(id)) throw unavailable();
                var doc = expected.get(id);
                if (!doc.equals(hit.path("_source"))
                        || (!name.equals(kind.alias())
                                && !name.equals(hit.path("_index").asString("")))
                        || doc.path("record_version").asLong() != hit.path("_version").asLong(-1))
                    throw unavailable();
            }
            if (!remaining.isEmpty()) {
                var cursor = hits.path(hits.size() - 1).path("sort");
                if (!cursor.isArray() || cursor.size() != 1) throw unavailable();
                query.set("search_after", cursor);
            }
        } while (!remaining.isEmpty());
    }

    private Map<IndexKind, String> aliases() {
        var result = new EnumMap<IndexKind, String>(IndexKind.class);
        var state = request(connection.client().get().uri("/_alias?expand_wildcards=all"));
        for (String name : state.propertyNames()) {
            var aliases = state.path(name).path("aliases");
            for (var kind : IndexKind.values()) {
                String alias = kind.alias();
                if (!aliases.has(alias)) continue;
                if (!name.matches(alias + "-v[1-9][0-9]*")
                        || !aliases.path(alias).isObject()
                        || !aliases.path(alias).isEmpty()
                        || result.put(kind, name) != null)
                    throw new IllegalStateException("检索别名配置异常");
            }
        }
        return result;
    }

    private void switchAliases(Map<IndexKind, String> old, Map<IndexKind, String> targets) {
        var body = JSON.createObjectNode();
        var actions = body.putArray("actions");
        for (var kind : IndexKind.values()) {
            if (old.containsKey(kind))
                actions.addObject()
                        .putObject("remove")
                        .put("index", old.get(kind))
                        .put("alias", kind.alias());
            actions.addObject()
                    .putObject("add")
                    .put("index", targets.get(kind))
                    .put("alias", kind.alias());
        }
        try {
            var response =
                    request(
                            connection
                                    .client()
                                    .post()
                                    .uri("/_aliases")
                                    .contentType(APPLICATION_JSON)
                                    .body(body));
            if (!response.path("acknowledged").asBoolean(false)) throw unavailable();
        } catch (RestClientException failed) {
            // 超时后可能已切换成功，核对实际目标，不重复发送切换请求。
            if (!targets.equals(aliases())) throw failed;
            return;
        }
        if (!targets.equals(aliases())) throw new IllegalStateException("切换后检索别名与预期不符");
    }

    // 管理与批量接口没有统一的 _shards，应分别核对回执，错误正文不进入日志。
    private static JsonNode request(RestClient.RequestHeadersSpec<?> request) {
        try {
            var response = request.retrieve().toEntity(JsonNode.class);
            var body = response.getBody();
            if (response.getStatusCode().is2xxSuccessful()
                    && body != null
                    && body.isObject()
                    && !body.has("error")) return body;
        } catch (RestClientException failed) {
            throw unavailable();
        }
        throw unavailable();
    }
}
