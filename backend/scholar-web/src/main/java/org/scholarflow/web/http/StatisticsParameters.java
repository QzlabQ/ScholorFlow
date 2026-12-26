package org.scholarflow.web.http;

import static org.scholarflow.common.api.ApplicationError.Code.INVALID_INPUT;

import jakarta.servlet.http.HttpServletRequest;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import org.scholarflow.statistics.api.StatisticsQuery.AchievementType;
import org.scholarflow.statistics.api.WorkFilters;

final class StatisticsParameters {
    private StatisticsParameters() {}

    static String single(HttpServletRequest request, String name) {
        String[] values = request.getParameterValues(name);
        if (values == null) {
            return null;
        }
        if (values.length != 1 || values[0].isBlank()) {
            throw invalid();
        }
        return values[0].trim();
    }

    private static Integer integer(String value) {
        return value == null ? null : Integer.valueOf(value);
    }

    private static AchievementType type(String value) {
        return switch (value) {
            case "paper" -> AchievementType.PAPER;
            case "patent" -> AchievementType.PATENT;
            case "project" -> AchievementType.PROJECT;
            case "award" -> AchievementType.AWARD;
            default -> throw invalid();
        };
    }

    private static UUID uuid(String value) {
        UUID id = UUID.fromString(value);
        if (!id.toString().equalsIgnoreCase(value)) {
            throw invalid();
        }
        return id;
    }

    static <T> List<T> values(
            HttpServletRequest request,
            String name,
            java.util.function.Function<String, T> parser) {
        String[] raw = request.getParameterValues(name);
        if (raw == null || raw.length == 0) {
            if (name.equals("dimensions")) {
                throw invalid();
            }
            return List.of();
        }
        List<T> parsed = new ArrayList<>();
        for (String value : raw) {
            if (value == null || value.isBlank()) {
                throw invalid();
            }
            parsed.add(parser.apply(value.trim()));
        }
        if (new LinkedHashSet<>(parsed).size() != parsed.size()) {
            throw invalid();
        }
        return List.copyOf(parsed);
    }

    static WorkFilters filters(HttpServletRequest request) {
        return new WorkFilters(
                integer(single(request, "year_from")),
                integer(single(request, "year_to")),
                Set.copyOf(values(request, "type", StatisticsParameters::type)),
                Set.copyOf(values(request, "domain_id", StatisticsParameters::uuid)),
                Set.copyOf(values(request, "institution_id", StatisticsParameters::uuid)),
                Set.copyOf(values(request, "author_id", StatisticsParameters::uuid)));
    }

    static Map<String, Object> filterResponse(WorkFilters query) {
        Map<String, Object> result = new LinkedHashMap<>();
        if (query.yearFrom() != null) {
            result.put("year_from", query.yearFrom());
        }
        if (query.yearTo() != null) {
            result.put("year_to", query.yearTo());
        }
        if (!query.types().isEmpty()) {
            result.put(
                    "type",
                    query.types().stream()
                            .map(type -> type.name().toLowerCase(Locale.ROOT))
                            .sorted()
                            .toList());
        }
        if (!query.domainIds().isEmpty()) {
            result.put(
                    "domain_id", query.domainIds().stream().map(UUID::toString).sorted().toList());
        }
        if (!query.institutionIds().isEmpty()) {
            result.put(
                    "institution_id",
                    query.institutionIds().stream().map(UUID::toString).sorted().toList());
        }
        if (!query.authorIds().isEmpty()) {
            result.put(
                    "author_id", query.authorIds().stream().map(UUID::toString).sorted().toList());
        }
        return result;
    }

    static ApiFailure invalid() {
        return new ApiFailure(INVALID_INPUT, "请求参数或正文无效");
    }
}
