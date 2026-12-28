package org.scholarflow.processing.api;

import java.time.Instant;
import java.util.HashMap;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import org.scholarflow.processing.cleaning.Normalization;
import tools.jackson.databind.JsonNode;

/** 正式修订沿用采集时的标题和 DOI 规范。保留原始草案，写入正式资料时才使用规范值。 */
public final class RevisionValues {
    public static class Invalid extends RuntimeException {}

    private RevisionValues() {}

    public static Map<String, String> validate(String type, JsonNode changes) {
        Set<String> allowed =
                switch (type) {
                    case "achievement" -> Set.of("title", "year", "doi", "visibility");
                    case "scholar", "institution" -> Set.of("name");
                    case "contribution" -> Set.of("raw_name", "scholar_id", "institution_id");
                    case "portal" -> Set.of("owner_id");
                    default -> throw new Invalid();
                };
        Map<String, String> values = new HashMap<>();
        for (var change : changes) {
            String key = change.path("property").asString();
            if (!allowed.contains(key) || values.containsKey(key)) throw new Invalid();
            if (change.path("new_value").isNull()) {
                if (!Set.of("year", "doi", "scholar_id").contains(key)) throw new Invalid();
                values.put(key, null);
                continue;
            }
            String value = change.path("new_value").asString().strip();
            if (value.isBlank()) throw new Invalid();
            switch (key) {
                case "year" -> {
                    if (!value.matches("[0-9]{4}")
                            || !Normalization.validYear(Integer.valueOf(value), Instant.now()))
                        throw new Invalid();
                }
                case "doi" -> value = Normalization.doi(value).orElseThrow(Invalid::new);
                case "visibility" -> {
                    if (!Set.of("public", "private").contains(value)) throw new Invalid();
                }
                case "scholar_id", "institution_id", "owner_id" -> {
                    try {
                        if (!UUID.fromString(value).toString().equalsIgnoreCase(value))
                            throw new Invalid();
                    } catch (IllegalArgumentException invalid) {
                        throw new Invalid();
                    }
                }
                case "title" -> {
                    String comparison = Normalization.comparison(value);
                    if (comparison.isBlank()) throw new Invalid();
                    values.put("title_normalized", comparison);
                }
                default -> {}
            }
            values.put(key, value);
        }
        return values;
    }
}
