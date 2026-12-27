package org.scholarflow.web.http;

import static org.scholarflow.common.api.ApplicationError.Code.INVALID_INPUT;

import java.util.Arrays;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.function.Function;
import java.util.stream.Collectors;
import org.scholarflow.search.api.IndexKind;
import org.scholarflow.search.api.SearchRequest;

final class SearchParameters {
    private SearchParameters() {}

    static SearchRequest parse(Map<String, String[]> params) {
        validate(params, false);
        try {
            return new SearchRequest(
                    IndexKind.valueOf(
                            one(params, "entity_type", "achievement").toUpperCase(Locale.ROOT)),
                    one(params, "q", ""),
                    many(params, "type", SearchRequest.WorkType::valueOf),
                    optional(params, "year_from", Integer::valueOf),
                    optional(params, "year_to", Integer::valueOf),
                    many(params, "domain_id", UUID::fromString),
                    many(params, "institution_id", UUID::fromString),
                    many(params, "author_id", UUID::fromString),
                    SearchRequest.Sort.valueOf(one(params, "sort", "relevance")),
                    Integer.parseInt(one(params, "page", "1")),
                    Integer.parseInt(one(params, "page_size", "20")),
                    optional(params, "snapshot_token", UUID::fromString));
        } catch (IllegalArgumentException malformed) {
            throw invalid();
        }
    }

    private static String one(Map<String, String[]> params, String key, String fallback) {
        return params.containsKey(key) ? params.get(key)[0] : fallback;
    }

    private static <T> T optional(
            Map<String, String[]> params, String key, Function<String, T> parse) {
        return params.containsKey(key) ? parse.apply(params.get(key)[0]) : null;
    }

    private static <T> Set<T> many(
            Map<String, String[]> params, String key, Function<String, T> parse) {
        var values = params.get(key);
        if (values == null) return Set.of();
        var result = Arrays.stream(values).map(parse).collect(Collectors.toUnmodifiableSet());
        if (result.size() != values.length) throw invalid();
        return result;
    }

    static void validate(Map<String, String[]> params, boolean suggest) {
        Set<String> allowed =
                suggest
                        ? Set.of("q", "entity_type", "limit")
                        : Set.of(
                                "q",
                                "entity_type",
                                "year_from",
                                "year_to",
                                "sort",
                                "type",
                                "domain_id",
                                "institution_id",
                                "author_id",
                                "page",
                                "page_size",
                                "snapshot_token");
        if (!allowed.containsAll(params.keySet()) || (suggest && !params.containsKey("q")))
            throw invalid();
        for (var entry : params.entrySet()) {
            var name = entry.getKey();
            var values = entry.getValue();
            boolean list =
                    Set.of("type", "domain_id", "institution_id", "author_id").contains(name);
            if (values.length == 0
                    || (!list && values.length != 1)
                    || Arrays.stream(values).distinct().count() != values.length) throw invalid();
            for (String value : values) {
                boolean valid =
                        switch (name) {
                            case "q" ->
                                    (!suggest || !value.isEmpty())
                                            && value.codePointCount(0, value.length()) <= 200;
                            case "type" ->
                                    Set.of("paper", "patent", "project", "award").contains(value);
                            case "entity_type" ->
                                    Set.of("achievement", "scholar", "institution").contains(value);
                            case "sort" -> Set.of("relevance", "year_desc").contains(value);
                            case "page" ->
                                    number(value, 1, Integer.MAX_VALUE) == 1
                                            || params.containsKey("snapshot_token");
                            case "page_size", "limit" -> number(value, 1, 100) > 0;
                            case "year_from", "year_to" -> number(value, 1800, 9999) > 0;
                            default -> ApiFilter.uuid(value);
                        };
                if (!valid) throw invalid();
            }
        }
        if (params.containsKey("year_from")
                && params.containsKey("year_to")
                && Integer.parseInt(params.get("year_from")[0])
                        > Integer.parseInt(params.get("year_to")[0])) throw invalid();
    }

    private static int number(String text, int min, int max) {
        try {
            int value = Integer.parseInt(text);
            if (value >= min && value <= max) return value;
        } catch (NumberFormatException ignored) {
            // 只返回固定提示，避免回显查询。
        }
        throw invalid();
    }

    private static ApiFailure invalid() {
        return new ApiFailure(INVALID_INPUT, "检索参数缺失或无效");
    }
}
