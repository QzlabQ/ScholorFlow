package org.scholarflow.web.http;

import static org.scholarflow.web.http.StatisticsParameters.filterResponse;
import static org.scholarflow.web.http.StatisticsParameters.filters;
import static org.scholarflow.web.http.StatisticsParameters.invalid;
import static org.scholarflow.web.http.StatisticsParameters.single;
import static org.scholarflow.web.http.StatisticsParameters.values;

import jakarta.servlet.http.HttpServletRequest;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import org.scholarflow.statistics.api.StatisticsQuery;
import org.scholarflow.statistics.api.StatisticsQuery.Dimension;
import org.scholarflow.statistics.api.StatisticsQuery.DomainMode;
import org.scholarflow.statistics.api.StatisticsQuery.Metric;
import org.scholarflow.statistics.api.StatisticsResult;
import org.scholarflow.statistics.api.StatisticsService;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
final class StatisticsController {
    private static final Set<String> PARAMETERS =
            Set.of(
                    "year_from",
                    "year_to",
                    "type",
                    "domain_id",
                    "institution_id",
                    "author_id",
                    "metric",
                    "dimensions",
                    "domain_mode");
    private final StatisticsService service;

    StatisticsController(StatisticsService service) {
        this.service = service;
    }

    @GetMapping("/api/v1/statistics")
    Map<String, Object> statistics(HttpServletRequest request) {
        StatisticsQuery query = query(request);
        return response(service.statistics(query));
    }

    private static StatisticsQuery query(HttpServletRequest request) {
        if (!PARAMETERS.containsAll(request.getParameterMap().keySet())) {
            throw invalid();
        }
        try {
            var filters = filters(request);
            return new StatisticsQuery(
                    metric(single(request, "metric")),
                    values(request, "dimensions", StatisticsController::dimension),
                    mode(single(request, "domain_mode")),
                    filters.yearFrom(),
                    filters.yearTo(),
                    filters.types(),
                    filters.domainIds(),
                    filters.institutionIds(),
                    filters.authorIds());
        } catch (IllegalArgumentException error) {
            throw invalid();
        }
    }

    private static Metric metric(String value) {
        if (value == null) {
            return Metric.ACHIEVEMENT_COUNT;
        }
        return switch (value) {
            case "achievement_count" -> Metric.ACHIEVEMENT_COUNT;
            case "scholar_count" -> Metric.SCHOLAR_COUNT;
            default -> throw invalid();
        };
    }

    private static DomainMode mode(String value) {
        if (value == null) {
            return DomainMode.PRIMARY;
        }
        return switch (value) {
            case "primary" -> DomainMode.PRIMARY;
            case "tags" -> DomainMode.TAGS;
            default -> throw invalid();
        };
    }

    private static Dimension dimension(String value) {
        return switch (value) {
            case "year" -> Dimension.YEAR;
            case "type" -> Dimension.TYPE;
            case "domain" -> Dimension.DOMAIN;
            case "institution" -> Dimension.INSTITUTION;
            default -> throw invalid();
        };
    }

    private static Map<String, Object> response(StatisticsResult result) {
        Map<String, Object> response = new LinkedHashMap<>();
        response.put("sample_count", result.sampleCount());
        response.put("data_version", result.dataVersion());
        response.put("updated_at", result.updatedAt());
        response.put("calculated_at", result.calculatedAt());
        response.put("method", result.method());
        response.put("query", query(result.query()));
        response.put("groups", result.groups().stream().map(StatisticsController::group).toList());
        response.put("total", result.total());
        response.put("unassigned_count", result.unassignedCount());
        return response;
    }

    private static Map<String, Object> query(StatisticsQuery query) {
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("metric", query.metric().name().toLowerCase(Locale.ROOT));
        result.put(
                "dimensions",
                query.dimensions().stream()
                        .map(dimension -> dimension.name().toLowerCase(Locale.ROOT))
                        .toList());
        result.putAll(filterResponse(query.filters()));
        result.put("domain_mode", query.domainMode().name().toLowerCase(Locale.ROOT));
        return result;
    }

    private static Map<String, Object> group(StatisticsResult.Group group) {
        Map<String, Object> result = new LinkedHashMap<>();
        result.put(
                "values",
                group.values().stream()
                        .map(
                                value ->
                                        Map.of(
                                                "dimension",
                                                value.dimension().name().toLowerCase(Locale.ROOT),
                                                "key",
                                                value.key(),
                                                "label",
                                                value.label()))
                        .toList());
        result.put("count", group.count());
        result.put("coverage", group.coverage().name().toLowerCase(Locale.ROOT));
        result.put("low_sample", group.lowSample());
        return result;
    }
}
