package org.scholarflow.statistics.application;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import org.scholarflow.statistics.api.StatisticsQuery.DomainMode;
import org.scholarflow.statistics.api.WorkFilters;
import org.scholarflow.statistics.domain.PublicWork;

/** 先合并同一正式编号的公开关系，再按条件筛选成果。 */
final class PublicWorks {
    private static final int MAX_LABEL_CODE_POINTS = 200;

    private PublicWorks() {}

    static List<PublicWork> selectWorks(
            List<PublicWork> source, WorkFilters query, DomainMode mode) {
        Map<UUID, PublicWork> unique = new LinkedHashMap<>();
        for (PublicWork work : source) {
            unique.merge(work.id(), work, PublicWorks::merge);
        }
        return unique.values().stream().filter(work -> matches(work, query, mode)).toList();
    }

    private static PublicWork merge(PublicWork left, PublicWork right) {
        if (left.type() != right.type() || !Objects.equals(left.year(), right.year())) {
            throw new IllegalArgumentException("duplicate public work has inconsistent content");
        }
        Set<UUID> domains = new LinkedHashSet<>(left.domainIds());
        domains.addAll(right.domainIds());
        Set<UUID> institutions = new LinkedHashSet<>(left.institutionIds());
        institutions.addAll(right.institutionIds());
        Set<UUID> scholars = new LinkedHashSet<>(left.confirmedScholarIds());
        scholars.addAll(right.confirmedScholarIds());
        if (left.primaryDomainId().isPresent()
                && right.primaryDomainId().isPresent()
                && !left.primaryDomainId().equals(right.primaryDomainId())) {
            throw new IllegalArgumentException(
                    "duplicate public work has different primary domains");
        }
        return new PublicWork(
                left.id(),
                left.type(),
                left.year(),
                left.updatedAt().isAfter(right.updatedAt()) ? left.updatedAt() : right.updatedAt(),
                domains,
                left.primaryDomainId().isPresent()
                        ? left.primaryDomainId()
                        : right.primaryDomainId(),
                institutions,
                scholars);
    }

    private static boolean matches(PublicWork work, WorkFilters query, DomainMode mode) {
        if (query.yearFrom() != null && (work.year() == null || work.year() < query.yearFrom())) {
            return false;
        }
        if (query.yearTo() != null && (work.year() == null || work.year() > query.yearTo())) {
            return false;
        }
        if (!query.types().isEmpty() && !query.types().contains(work.type())) {
            return false;
        }
        if (!query.domainIds().isEmpty()) {
            Set<UUID> available =
                    mode == DomainMode.PRIMARY
                            ? work.primaryDomainId().map(Set::of).orElse(Set.of())
                            : work.domainIds();
            if (Collections.disjoint(available, query.domainIds())) {
                return false;
            }
        }
        if (!query.institutionIds().isEmpty()
                && Collections.disjoint(work.institutionIds(), query.institutionIds())) {
            return false;
        }
        return query.authorIds().isEmpty()
                || !Collections.disjoint(work.confirmedScholarIds(), query.authorIds());
    }

    static String displayLabel(String name, UUID id) {
        if (name == null || name.isBlank()) {
            return id.toString();
        }
        if (name.codePointCount(0, name.length()) <= MAX_LABEL_CODE_POINTS) {
            return name;
        }
        int end = name.offsetByCodePoints(0, MAX_LABEL_CODE_POINTS - 1);
        return name.substring(0, end) + "…";
    }
}
