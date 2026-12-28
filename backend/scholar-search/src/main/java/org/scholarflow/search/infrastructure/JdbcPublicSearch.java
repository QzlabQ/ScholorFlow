package org.scholarflow.search.infrastructure;

import static org.scholarflow.search.api.IndexKind.*;

import java.util.*;
import org.scholarflow.search.api.*;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.transaction.*;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

public final class JdbcPublicSearch implements PublicSearch {
    private static final ObjectMapper JSON = new ObjectMapper();
    private final SearchReader reader;
    private final JdbcClient jdbc;
    private final TransactionTemplate transaction;
    private final PublicDocuments documents;

    public JdbcPublicSearch(
            SearchReader reader, JdbcClient jdbc, PlatformTransactionManager manager) {
        this.reader = reader;
        this.jdbc = jdbc;
        documents = new PublicDocuments(jdbc);
        transaction = new TransactionTemplate(manager);
        transaction.setIsolationLevel(TransactionDefinition.ISOLATION_REPEATABLE_READ);
    }

    private record Snapshot(UUID token, List<UUID> ids, List<UUID> initial, String version) {}

    @Override
    public Optional<ObjectNode> page(SearchRequest request) {
        // 读取检索集群期间无需占用数据库连接。
        SearchCandidates first =
                request.snapshotToken() == null ? reader.candidates(request) : null;
        return transaction.execute(status -> verify(request, first));
    }

    private Optional<ObjectNode> verify(SearchRequest r, SearchCandidates first) {
        String entity = r.entityType().name().toLowerCase(Locale.ROOT);
        String hash =
                jdbc.sql("SELECT encode(sha256(convert_to(?, 'UTF8')), 'hex')")
                        .param(
                                JSON.writeValueAsString(
                                        Arrays.asList(
                                                "public",
                                                entity,
                                                r.q(),
                                                new TreeSet<>(r.types()),
                                                r.yearFrom(),
                                                r.yearTo(),
                                                new TreeSet<>(r.domainIds()),
                                                new TreeSet<>(r.institutionIds()),
                                                new TreeSet<>(r.authorIds()),
                                                r.sort(),
                                                r.pageSize())))
                        .query(String.class)
                        .single();
        Snapshot snap;
        if (first == null) {
            snap =
                    jdbc.sql(
                                    """
 SELECT candidate_ids,visible_ids,index_version FROM search_snapshot
 WHERE id=? AND query_hash=? AND entity_type=? AND page_size=? AND expires_at>statement_timestamp()
 """)
                            .params(r.snapshotToken(), hash, entity, r.pageSize())
                            .query(
                                    (rs, n) ->
                                            new Snapshot(
                                                    r.snapshotToken(),
                                                    Arrays.asList(
                                                            (UUID[]) rs.getArray(1).getArray()),
                                                    Arrays.asList(
                                                            (UUID[]) rs.getArray(2).getArray()),
                                                    rs.getString(3)))
                            .optional()
                            .orElse(null);
            if (snap == null) return Optional.empty();
        } else {
            var ids = first.hits().stream().map(SearchCandidates.Hit::id).distinct().toList();
            var version =
                    String.join(",", new TreeSet<>(first.indices()))
                            + "/"
                            + first.rankingVersion()
                            + "/"
                            + first.utcYear();
            snap = new Snapshot(UUID.randomUUID(), ids, List.of(), version);
        }
        var targets = documents.current(r.entityType(), snap.ids());
        var works =
                r.entityType() == ACHIEVEMENT
                        ? targets
                        : documents.current(ACHIEVEMENT, SearchMatches.linked(targets.values()));
        var matches = new SearchMatches(r, targets, works);
        if (first != null) {
            var order = verifiedOrder(r, first, snap.ids(), targets, matches);
            snap = new Snapshot(snap.token(), order, List.of(), snap.version());
        }
        var visible = snap.ids().stream().filter(matches::visible).toList();
        if (first != null) {
            jdbc.sql(
                            """
 INSERT INTO search_snapshot(id,entity_type,query_hash,page_size,index_version,candidate_ids,visible_ids)
 VALUES (?,?,?,?,?,?::uuid[],?::uuid[])
 """)
                    .params(
                            snap.token(),
                            entity,
                            hash,
                            r.pageSize(),
                            snap.version(),
                            snap.ids().toArray(UUID[]::new),
                            visible.toArray(UUID[]::new))
                    .update();
            snap = new Snapshot(snap.token(), snap.ids(), visible, snap.version());
        }
        ObjectNode page;
        if (r.entityType() == ACHIEVEMENT) {
            String result =
                    jdbc.sql("SELECT verify_work_page(?,?,?,?::uuid[])::text")
                            .params(snap.token(), hash, r.page(), visible.toArray(UUID[]::new))
                            .query(String.class)
                            .single();
            page = (ObjectNode) JSON.readTree(result);

        } else {
            page =
                    JSON.createObjectNode()
                            .put("entity_type", entity)
                            .put("page", r.page())
                            .put("page_size", r.pageSize())
                            .put("snapshot_token", snap.token().toString())
                            .put("index_version", snap.version())
                            .put("total", visible.size())
                            .put("visibility_changed", !visible.equals(snap.initial()))
                            .put(
                                    "updated_at",
                                    jdbc.sql("SELECT to_json(statement_timestamp()) #>> '{}'")
                                            .query(String.class)
                                            .single());
            page.set("facets", matches.facets(visible));
        }
        // 按原序号截取，不能在过滤隐藏项后重新编号。
        long end = (long) r.page() * r.pageSize();
        var allowed = new HashSet<>(visible);
        var window = new ArrayList<UUID>();
        boolean more = false;
        for (int i = 0; i < snap.ids().size(); i++) {
            var id = snap.ids().get(i);
            if (!allowed.contains(id)) continue;
            if (i >= end) {
                more = true;
                break;
            }
            if (i >= end - r.pageSize()) window.add(id);
        }
        page.put("has_next", more);
        var summaries = new SearchItems(jdbc);
        summaries.cleanLabels(page.path("facets"));
        page.set("items", summaries.items(r.entityType(), window, targets));
        return Optional.of(page);
    }

    // 索引版本落后时以正式年份、标识和质量提醒更新首查排序。后续请求始终沿用已保存的顺序。
    private static List<UUID> verifiedOrder(
            SearchRequest request,
            SearchCandidates first,
            List<UUID> ids,
            Map<UUID, ObjectNode> docs,
            SearchMatches matches) {
        var hits = new HashMap<UUID, SearchCandidates.Hit>();
        for (var hit : first.hits()) hits.putIfAbsent(hit.id(), hit);
        if (ids.stream()
                .noneMatch(
                        id ->
                                docs.containsKey(id)
                                        && docs.get(id).path("record_version").asLong()
                                                != hits.get(id).recordVersion())) return ids;
        var ranking = new ArrayList<CandidateRanking.Ranked>();
        for (var id : ids) {
            var doc = docs.get(id);
            if (doc == null) continue;
            var hit = hits.get(id);
            var score =
                    CandidateRanking.score(
                            id,
                            doc.path("record_version").asLong(),
                            doc.has("year") ? doc.path("year").asInt() : null,
                            hit.bm25(),
                            matches.exact(doc),
                            !request.authorIds().isEmpty() || !request.institutionIds().isEmpty(),
                            !doc.path("quality_flags").isEmpty(),
                            first.utcYear());
            var name =
                    doc.path(request.entityType() == ACHIEVEMENT ? "title_normalized" : "name")
                            .asString();
            ranking.add(new CandidateRanking.Ranked(score, SearchRequest.normalize(name)));
        }
        ranking.sort(CandidateRanking.order(request.sort()));
        var sorted = ranking.iterator();
        return ids.stream()
                .map(id -> docs.containsKey(id) ? sorted.next().hit().id() : id)
                .toList();
    }
}
