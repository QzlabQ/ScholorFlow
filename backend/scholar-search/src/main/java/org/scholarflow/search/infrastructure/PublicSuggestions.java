package org.scholarflow.search.infrastructure;

import java.text.Normalizer;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.UUID;
import java.util.regex.Pattern;
import org.scholarflow.search.api.IndexKind;
import org.scholarflow.search.api.PublicDetails.Suggestion;
import org.scholarflow.search.api.SearchReader;
import org.springframework.jdbc.core.simple.JdbcClient;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

/** 索引只提供候选顺序。提示文字及其公开资格均从正式库读取。 */
final class PublicSuggestions {
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final Pattern SPACE = Pattern.compile("(?U)\\s+");
    private static final int BATCH = 100;
    private final SearchReader reader;
    private final JdbcClient jdbc;

    PublicSuggestions(SearchReader reader, JdbcClient jdbc) {
        this.reader = reader;
        this.jdbc = jdbc;
    }

    List<Suggestion> suggest(String q, IndexKind kind, int limit) {
        String prefix = normalize(q);
        if (prefix.isEmpty()) return List.of();
        var results = new LinkedHashSet<Suggestion>();
        JsonNode after = null;
        while (results.size() < limit) {
            var body = query(kind, prefix);
            if (after != null) body.set("search_after", after);
            var hits = reader.search(kind, body).at("/hits/hits");
            if (!hits.isArray() || hits.size() > BATCH) throw SearchConnection.unavailable();
            var ids = new LinkedHashSet<UUID>();
            // 等待下一批索引时可能发生撤回。把前一批保留的编号一起交给同一条 SQL 复核。
            for (var item : results) ids.add(item.id());
            for (var hit : hits) ids.add(id(hit));
            if (ids.isEmpty()) break;
            results.clear();
            appendVisible(kind, prefix, ids, results);
            if (hits.size() < BATCH || results.size() >= limit) break;

            // 一整批都可能已经撤回，按名称和唯一编号继续读取，直到补足可见提示。
            var cursor = hits.get(BATCH - 1).path("sort");
            if (!cursor.isArray() || cursor.size() != 2 || cursor.equals(after)) {
                throw SearchConnection.unavailable();
            }
            after = cursor;
        }
        return results.stream().limit(limit).toList();
    }

    private static String normalize(String text) {
        return Normalizer.normalize(
                SPACE.matcher(text).replaceAll(" ").strip().toLowerCase(Locale.ROOT),
                Normalizer.Form.NFC);
    }

    private static ObjectNode query(IndexKind kind, String prefix) {
        String name = kind == IndexKind.ACHIEVEMENT ? "title" : "name";
        String field = name + ".exact";
        var body = JSON.createObjectNode().put("size", BATCH).put("_source", false);
        var filter = body.putObject("query").putObject("bool").putArray("filter");
        filter.addObject().putObject("term").put("visibility", "public");
        filter.addObject().putObject("term").put("review_status", "reviewed");
        // 原文的空白宽度可能不同。先按第一段取候选，再核对完整前缀，保留 C++ 等符号。
        String first = prefix.split(" ", 2)[0];
        var candidates = filter.addObject().putObject("bool").putArray("should");
        candidates
                .addObject()
                .putObject("prefix")
                .putObject(field)
                .put("value", first)
                .put("case_insensitive", true);
        // 7.10 的前缀忽略大小写只覆盖 ASCII。带重音的字母再用标准分词字段取候选。
        if (first.codePoints().anyMatch(c -> c > 127 && Character.isLowerCase(c))) {
            candidates
                    .addObject()
                    .putObject("match_bool_prefix")
                    .putObject(name + ".chars")
                    .put("query", first);
        }
        // 长题名可能超过 exact 的 ignore_above。缺少该字段时仍由正式库核对原文。
        candidates
                .addObject()
                .putObject("bool")
                .putObject("must_not")
                .putObject("exists")
                .put("field", field);
        var order = body.putArray("sort");
        order.addObject().put(field, "asc");
        order.addObject().put(kind.name().toLowerCase(Locale.ROOT) + "_id", "asc");
        return body;
    }

    private static UUID id(JsonNode hit) {
        String value = hit.path("_id").asString("");
        try {
            UUID id = UUID.fromString(value);
            if (id.toString().equalsIgnoreCase(value)) return id;
        } catch (IllegalArgumentException invalid) {
            // 不把检索服务返回的原文带入异常。
        }
        throw SearchConnection.unavailable();
    }

    private void appendVisible(
            IndexKind kind, String prefix, Set<UUID> ids, Set<Suggestion> results) {
        String sql =
                switch (kind) {
                    case ACHIEVEMENT ->
                            """
                            SELECT w.id, w.title AS label, r.source_url
                            FROM public_work w JOIN achievement_source a ON a.achievement_id=w.id
                            JOIN source_record r ON r.id=a.record_id
                            WHERE w.id IN (:ids)
                            """;
                    case SCHOLAR ->
                            """
                            SELECT s.id, s.name AS label, r.source_url
                            FROM scholar s JOIN profile_source p ON p.scholar_id=s.id
                            JOIN source_record r ON r.id=p.record_id
                            WHERE s.is_public AND p.display_allowed AND s.id IN (:ids)
                            """;
                    case INSTITUTION ->
                            """
                            SELECT i.id, i.name AS label, r.source_url
                            FROM institution i JOIN profile_source p ON p.institution_id=i.id
                            JOIN source_record r ON r.id=p.record_id
                            WHERE i.is_public AND p.display_allowed AND i.id IN (:ids)
                            """;
                };
        var visible = new HashMap<UUID, String>();
        jdbc.sql(sql)
                .param("ids", ids)
                .query(
                        row -> {
                            if (PublicDocuments.isPublicSource(row.getString("source_url"))) {
                                visible.put(
                                        row.getObject("id", UUID.class), row.getString("label"));
                            }
                        });
        for (UUID id : ids) {
            if (!visible.containsKey(id)) continue;
            String label = PublicDocuments.display(visible.get(id), "");
            if (!normalize(label).startsWith(prefix)) continue;
            if (label.codePointCount(0, label.length()) > 200) {
                label = label.substring(0, label.offsetByCodePoints(0, 200));
            }
            results.add(new Suggestion(kind.name().toLowerCase(Locale.ROOT), id, label));
        }
    }
}
