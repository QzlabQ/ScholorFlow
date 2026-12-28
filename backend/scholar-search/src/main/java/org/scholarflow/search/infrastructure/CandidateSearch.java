package org.scholarflow.search.infrastructure;

import static org.scholarflow.search.api.IndexKind.ACHIEVEMENT;
import static org.scholarflow.search.infrastructure.SearchConnection.unavailable;

import java.time.Year;
import java.time.ZoneOffset;
import java.util.*;
import org.scholarflow.search.api.SearchCandidates;
import org.scholarflow.search.api.SearchRequest;
import org.scholarflow.search.infrastructure.CandidateRanking.Ranked;
import org.springframework.http.HttpMethod;
import org.springframework.http.MediaType;
import org.springframework.web.client.RestClientException;
import tools.jackson.databind.JsonNode;

/** 每次查询建立独立的读取上下文，读完全部批次再排序。 */
final class CandidateSearch {
    private static final String KEEP_ALIVE = "1m";
    private final SearchConnection connection;

    CandidateSearch(SearchConnection connection) {
        this.connection = connection;
    }

    SearchCandidates find(SearchRequest request) {
        if (request.snapshotToken() != null)
            throw new IllegalArgumentException("Resume from the stored snapshot");
        var query = new CandidateQuery(request);
        var results = new Results(request, query.joinWorks(), Year.now(ZoneOffset.UTC).getValue());
        String scroll = null;
        try {
            var response =
                    SearchConnection.readScrollPage(
                            connection
                                    .client()
                                    .post()
                                    .uri(
                                            "/{aliases}/_search?scroll="
                                                    + KEEP_ALIVE
                                                    + "&allow_partial_search_results=false",
                                            query.indices())
                                    .contentType(MediaType.APPLICATION_JSON)
                                    .body(query.body()));
            long total = -1;
            long count = 0;
            while (true) {
                String next = response.path("_scroll_id").asString("");
                if (!next.isBlank()) scroll = next;
                // 即使 HTTP 200 且命中总数吻合，失败分片仍可能导致候选缺失。
                SearchConnection.requireSuccessfulShards(response);
                var hits = response.at("/hits/hits");
                var number = response.at("/hits/total/value");
                if (response.path("timed_out").asBoolean(true)
                        || response.path("terminated_early").asBoolean(false)
                        || !hits.isArray()
                        || !number.isIntegralNumber()
                        || !number.canConvertToLong()
                        || !"eq".equals(response.at("/hits/total/relation").asString("")))
                    throw unavailable();
                if (total == -1) total = number.asLong();
                if (total != number.asLong() || count + hits.size() > total) throw unavailable();
                for (var hit : hits) results.accept(hit);
                count += hits.size();
                if (count == total) return results.sorted();
                if (next.isBlank() || hits.isEmpty()) throw unavailable();
                response =
                        SearchConnection.readScrollPage(
                                connection
                                        .client()
                                        .post()
                                        .uri("/_search/scroll")
                                        .contentType(MediaType.APPLICATION_JSON)
                                        .body(Map.of("scroll", KEEP_ALIVE, "scroll_id", next)));
            }
        } finally {
            if (scroll != null) clear(scroll);
        }
    }

    private void clear(String scroll) {
        try {
            connection
                    .client()
                    .method(HttpMethod.DELETE)
                    .uri("/_search/scroll")
                    .contentType(MediaType.APPLICATION_JSON)
                    .body(Map.of("scroll_id", List.of(scroll)))
                    .retrieve()
                    .toBodilessEntity();
        } catch (RestClientException ignored) {
            // 集群会在保留期结束后释放上下文，清理失败不覆盖原始查询结果。
        }
    }

    private static final class Results {
        private final SearchRequest request;
        private final boolean joinWorks;
        private final int year;
        private final Set<String> indices = new TreeSet<>();
        private final Map<UUID, Ranked> ranked = new HashMap<>();
        private final Set<UUID> matchingWorks = new HashSet<>();
        private final Map<UUID, List<UUID>> related = new HashMap<>();

        Results(SearchRequest request, boolean joinWorks, int year) {
            this.request = request;
            this.joinWorks = joinWorks;
            this.year = year;
        }

        void accept(JsonNode hit) {
            var source = hit.path("_source");
            String index = hit.path("_index").asString("");
            if (index.isBlank() || !source.isObject()) throw unavailable();
            indices.add(index);
            UUID id = uuid(hit.path("_id"));
            if (joinWorks && source.has("achievement_id")) {
                if (!id.equals(uuid(source.get("achievement_id")))) throw unavailable();
                if (!matchingWorks.add(id)) throw unavailable();
                return;
            }
            var kind = request.entityType();
            if (!id.equals(uuid(source.path(kind.idField())))) throw unavailable();
            var version = source.path("record_version");
            var name = source.path(kind == ACHIEVEMENT ? "title_normalized" : "name");
            var flags = source.path("quality_flags");
            var score = hit.path("_score");
            if (!version.isIntegralNumber()
                    || !version.canConvertToLong()
                    || version.asLong() < 1
                    || !flags.isArray()
                    || !name.isString()
                    || name.asString().isBlank()
                    || !score.isNumber()
                    || !Double.isFinite(score.asDouble())
                    || score.asDouble() < 0) throw unavailable();
            Integer published = null;
            if (source.has("year")) {
                var value = source.get("year");
                if (!value.isIntegralNumber()
                        || !value.canConvertToInt()
                        || value.asInt() < 1800
                        || value.asInt() > 9999) throw unavailable();
                published = value.asInt();
            }
            boolean exact = false;
            for (var match : hit.path("matched_queries"))
                if ("exact".equals(match.asString(""))) exact = true;
            var result =
                    CandidateRanking.score(
                            id,
                            version.asLong(),
                            published,
                            request.q().isEmpty() ? 0 : score.asDouble(),
                            exact,
                            !request.authorIds().isEmpty() || !request.institutionIds().isEmpty(),
                            !flags.isEmpty(),
                            year);
            if (ranked.putIfAbsent(id, new Ranked(result, SearchRequest.normalize(name.asString())))
                    != null) throw unavailable();
            if (joinWorks) {
                if (!source.path("achievement_ids").isArray()) throw unavailable();
                var works = new ArrayList<UUID>();
                for (var linked : source.get("achievement_ids")) works.add(uuid(linked));
                related.put(id, works);
            }
        }

        private static UUID uuid(JsonNode value) {
            String text = value.asString("");
            try {
                UUID id = UUID.fromString(text);
                if (!id.toString().equalsIgnoreCase(text)) throw unavailable();
                return id;
            } catch (IllegalArgumentException invalid) {
                throw unavailable();
            }
        }

        private boolean matches(Ranked row) {
            return !joinWorks || !Collections.disjoint(related.get(row.hit().id()), matchingWorks);
        }

        SearchCandidates sorted() {
            var hits =
                    ranked.values().stream()
                            .filter(this::matches)
                            .sorted(CandidateRanking.order(request.sort()))
                            .map(Ranked::hit)
                            .toList();
            return new SearchCandidates(hits, indices, year, "rank-v1");
        }
    }
}
