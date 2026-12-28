package org.scholarflow.collection.api;

import java.net.URI;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/** 受采集任务范围约束的书目请求。游标只由后台保存，不直接返回浏览器。 */
public record BibliographicQuery(
        URI endpoint,
        Integer yearFrom,
        Integer yearTo,
        List<String> institutionIds,
        Instant updatedSince,
        Instant updatedBefore,
        String cursor) {
    public BibliographicQuery {
        Objects.requireNonNull(endpoint, "endpoint");
        if (!"https".equalsIgnoreCase(endpoint.getScheme()) || endpoint.getHost() == null)
            throw new IllegalArgumentException("endpoint must be HTTPS");
        institutionIds = institutionIds == null ? List.of() : List.copyOf(institutionIds);
        if (yearFrom != null && (yearFrom < 1800 || yearFrom > 9999)
                || yearTo != null && (yearTo < 1800 || yearTo > 9999)
                || yearFrom != null && yearTo != null && yearFrom > yearTo)
            throw new IllegalArgumentException("invalid year range");
        if ((updatedSince == null) != (updatedBefore == null))
            throw new IllegalArgumentException("incremental ranges require both bounds");
        if (updatedSince != null) {
            var start = updatedSince.atOffset(java.time.ZoneOffset.UTC);
            var cutoff = updatedBefore.atOffset(java.time.ZoneOffset.UTC);
            if (!updatedSince.isBefore(updatedBefore)
                    || start.toLocalTime().toSecondOfDay() != 0
                    || start.getNano() != 0
                    || cutoff.toLocalTime().toSecondOfDay() != 0
                    || cutoff.getNano() != 0)
                throw new IllegalArgumentException(
                        "incremental bounds must be UTC date boundaries with updatedBefore later than updatedSince");
        }
        if (cursor != null && cursor.isBlank()) throw new IllegalArgumentException("blank cursor");
    }

    public Map<String, String> headers() {
        return Map.of("Accept", "application/json");
    }
}
