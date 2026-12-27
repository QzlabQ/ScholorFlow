package org.scholarflow.web.http;

import static org.scholarflow.common.api.ApplicationError.Code.INVALID_INPUT;

import java.time.OffsetDateTime;
import java.time.format.DateTimeParseException;
import java.util.HashSet;
import java.util.Set;
import java.util.UUID;
import org.scholarflow.collection.api.TaskCommands.Draft;
import tools.jackson.databind.JsonNode;

final class TaskInput {
    private TaskInput() {}

    static Draft parse(JsonNode body) {
        keys(
                body,
                Set.of(
                        "name",
                        "source_id",
                        "config_version",
                        "mode",
                        "scope",
                        "scheduled_at",
                        "previous_task_id"));
        String mode = text(body.path("mode"));
        JsonNode scope = body.path("scope");
        keys(
                scope,
                Set.of(
                        "year_from",
                        "year_to",
                        "record_ids",
                        "institution_ids",
                        "import_id",
                        "updated_since"));
        if (year(scope, "year_from", 1800) > year(scope, "year_to", 9999)) throw invalid();
        for (String key : Set.of("record_ids", "institution_ids")) {
            if (!scope.has(key)) continue;
            JsonNode array = scope.get(key);
            if (!array.isArray() || array.isEmpty()) throw invalid();
            Set<String> seen = new HashSet<>();
            for (JsonNode item : array) {
                String value = text(item);
                if (key.equals("institution_ids")) value = id(value).toString();
                if (!seen.add(value)) throw invalid();
            }
        }
        OffsetDateTime since = time(scope, "updated_since");
        if (scope.has("import_id") != mode.equals("file")) throw invalid();
        switch (mode) {
            case "full" -> {
                if (!scope.has("year_from")
                        && !scope.has("year_to")
                        && !scope.has("record_ids")
                        && !scope.has("institution_ids")) throw invalid();
            }
            case "incremental" -> {
                if (since == null) throw invalid();
            }
            case "file" -> {}
            default -> throw invalid();
        }
        return new Draft(
                text(body.path("name")),
                id(text(body.path("source_id"))),
                text(body.path("config_version")),
                mode,
                scope.toString(),
                optionalId(scope, "import_id"),
                optionalId(body, "previous_task_id"),
                time(body, "scheduled_at"));
    }

    static long version(JsonNode body) {
        keys(body, Set.of("expected_version"));
        var n = body.path("expected_version");
        if (!n.isIntegralNumber() || !n.canConvertToLong() || n.asLong() < 1) throw invalid();
        return n.asLong();
    }

    private static int year(JsonNode scope, String key, int fallback) {
        if (!scope.has(key)) return fallback;
        var n = scope.get(key);
        if (!n.isIntegralNumber() || !n.canConvertToInt() || n.asInt() < 1800 || n.asInt() > 9999)
            throw invalid();
        return n.asInt();
    }

    private static void keys(JsonNode node, Set<String> allowed) {
        if (!node.isObject() || !allowed.containsAll(node.propertyNames())) throw invalid();
    }

    private static OffsetDateTime time(JsonNode node, String key) {
        if (!node.has(key)) return null;
        String raw = text(node.get(key));
        if (!raw.matches(
                "[0-9]{4}-[0-9]{2}-[0-9]{2}T[0-9]{2}:[0-9]{2}:[0-9]{2}(\\.[0-9]{1,9})?(Z|[+-][0-9]{2}:[0-9]{2})"))
            throw invalid();
        try {
            return OffsetDateTime.parse(raw);
        } catch (DateTimeParseException ex) {
            throw invalid();
        }
    }

    private static String text(JsonNode node) {
        if (!node.isString()) throw invalid();
        String s = node.asString();
        if (s.isBlank() || s.indexOf(0) >= 0 || s.codePointCount(0, s.length()) > 200)
            throw invalid();
        return s;
    }

    private static UUID optionalId(JsonNode node, String key) {
        return node.has(key) ? id(text(node.get(key))) : null;
    }

    static UUID id(String value) {
        if (!ApiFilter.uuid(value)) throw invalid();
        return UUID.fromString(value);
    }

    private static ApiFailure invalid() {
        return new ApiFailure(INVALID_INPUT, "采集任务参数无效");
    }
}
