package org.scholarflow.web.http;

import static org.scholarflow.web.http.StatisticsParameters.filterResponse;
import static org.scholarflow.web.http.StatisticsParameters.filters;
import static org.scholarflow.web.http.StatisticsParameters.invalid;
import static org.scholarflow.web.http.StatisticsParameters.single;

import jakarta.servlet.http.HttpServletRequest;
import java.math.BigInteger;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;
import org.scholarflow.statistics.api.RelationStatistics;
import org.scholarflow.statistics.api.RelationStatistics.NetworkQuery;
import org.scholarflow.statistics.api.RelationStatistics.RankingQuery;
import org.scholarflow.statistics.api.RelationStatistics.Sample;
import org.scholarflow.statistics.api.WorkFilters;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
final class RelationsController {
    private static final Set<String> RANKING =
            Set.of(
                    "year_from",
                    "year_to",
                    "type",
                    "domain_id",
                    "institution_id",
                    "author_id",
                    "limit");
    private static final Set<String> NETWORK =
            Set.of(
                    "year_from",
                    "year_to",
                    "domain_id",
                    "institution_id",
                    "author_id",
                    "node_limit",
                    "min_weight");
    private final RelationStatistics service;

    RelationsController(RelationStatistics service) {
        this.service = service;
    }

    @GetMapping("/api/v1/statistics/institutions")
    Map<String, Object> ranking(HttpServletRequest request) {
        if (!RANKING.containsAll(request.getParameterMap().keySet())) throw invalid();
        RankingQuery query;
        try {
            String limit = single(request, "limit");
            query =
                    new RankingQuery(
                            filters(request), limit == null ? 10 : Integer.parseInt(limit));
        } catch (IllegalArgumentException e) {
            throw invalid();
        }
        var ranking = service.ranking(query);
        var response = response(ranking.sample(), query.filters(), ranking.truncated());
        response.put("unassigned_count", ranking.unassignedCount());
        response.put(
                "items",
                ranking.items().stream()
                        .map(
                                item ->
                                        Map.of(
                                                "institution_id",
                                                item.institutionId(),
                                                "name",
                                                item.name(),
                                                "count",
                                                item.count(),
                                                "place",
                                                item.place()))
                        .toList());
        return response;
    }

    @GetMapping("/api/v1/statistics/collaborations")
    Map<String, Object> network(HttpServletRequest request) {
        if (!NETWORK.containsAll(request.getParameterMap().keySet())) throw invalid();
        NetworkQuery query;
        try {
            String nodes = single(request, "node_limit");
            String weight = single(request, "min_weight");
            query =
                    new NetworkQuery(
                            filters(request),
                            nodes == null ? 100 : Integer.parseInt(nodes),
                            weight == null ? BigInteger.ONE : new BigInteger(weight));
        } catch (IllegalArgumentException e) {
            throw invalid();
        }
        var network = service.network(query);
        var response = response(network.sample(), query.filters(), network.truncated());
        response.put("low_sample", network.lowSample());
        response.put("node_limit", query.nodeLimit());
        response.put("min_weight", query.minWeight());
        response.put("nodes", network.nodes());
        response.put(
                "edges",
                network.edges().stream()
                        .map(
                                e ->
                                        Map.of(
                                                "first_id",
                                                e.firstId(),
                                                "second_id",
                                                e.secondId(),
                                                "weight",
                                                e.weight()))
                        .toList());
        return response;
    }

    private static Map<String, Object> response(
            Sample sample, WorkFilters filters, boolean truncated) {
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("data_version", sample.dataVersion());
        result.put("updated_at", sample.updatedAt());
        result.put("calculated_at", sample.calculatedAt());
        result.put("sample_count", sample.sampleCount());
        result.put("method", sample.method());
        result.put("filters", filterResponse(filters));
        result.put("truncated", truncated);
        return result;
    }
}
