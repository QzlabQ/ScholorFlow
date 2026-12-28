package org.scholarflow.search.api;

import java.text.Normalizer;
import java.util.Locale;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.regex.Pattern;

/** 规范化后的检索条件。页码和凭据交给翻页服务，不能用它们截断候选。 */
public record SearchRequest(
        IndexKind entityType,
        String q,
        Set<WorkType> types,
        Integer yearFrom,
        Integer yearTo,
        Set<UUID> domainIds,
        Set<UUID> institutionIds,
        Set<UUID> authorIds,
        Sort sort,
        int page,
        int pageSize,
        UUID snapshotToken) {
    public enum WorkType {
        paper,
        patent,
        project,
        award
    }

    public enum Sort {
        relevance,
        year_desc
    }

    private static final Pattern SPACE = Pattern.compile("(?U)\\s+");

    public SearchRequest {
        Objects.requireNonNull(entityType);
        Objects.requireNonNull(sort);
        types = Set.copyOf(types);
        domainIds = Set.copyOf(domainIds);
        institutionIds = Set.copyOf(institutionIds);
        authorIds = Set.copyOf(authorIds);
        if (q.codePointCount(0, q.length()) > 200
                || q.indexOf(0) >= 0
                || !validYear(yearFrom)
                || !validYear(yearTo)
                || yearFrom != null && yearTo != null && yearFrom > yearTo
                || page < 1
                || pageSize < 1
                || pageSize > 100
                || page > 1 && snapshotToken == null)
            throw new IllegalArgumentException("Invalid search request");
        q = normalize(q);
    }

    private static boolean validYear(Integer year) {
        return year == null || year >= 1800 && year <= 9999;
    }

    public static String normalize(String text) {
        return Normalizer.normalize(
                SPACE.matcher(text).replaceAll(" ").strip().toLowerCase(Locale.ROOT),
                Normalizer.Form.NFC);
    }

    public boolean hasWorkFilters() {
        return !types.isEmpty()
                || yearFrom != null
                || yearTo != null
                || !domainIds.isEmpty()
                || !authorIds.isEmpty()
                || !institutionIds.isEmpty();
    }

    @Override
    public String toString() {
        return "SearchRequest[entityType=" + entityType + ", sort=" + sort + ", page=" + page + "]";
    }
}
