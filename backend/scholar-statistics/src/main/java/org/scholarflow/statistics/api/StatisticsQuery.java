package org.scholarflow.statistics.api;

import java.util.HashSet;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;

/** 已校验的公开统计条件；集合内多个值取并集，不同条件之间取交集。 */
public record StatisticsQuery(
        Metric metric,
        List<Dimension> dimensions,
        DomainMode domainMode,
        Integer yearFrom,
        Integer yearTo,
        Set<AchievementType> types,
        Set<UUID> domainIds,
        Set<UUID> institutionIds,
        Set<UUID> authorIds) {
    public StatisticsQuery {
        metric = metric == null ? Metric.ACHIEVEMENT_COUNT : metric;
        Objects.requireNonNull(dimensions, "dimensions");
        dimensions = List.copyOf(dimensions);
        if (dimensions.isEmpty()
                || dimensions.size() > 2
                || new HashSet<>(dimensions).size() != dimensions.size()) {
            throw new IllegalArgumentException(
                    "dimensions must contain one or two distinct values");
        }
        domainMode = domainMode == null ? DomainMode.PRIMARY : domainMode;
        var filters =
                new WorkFilters(yearFrom, yearTo, types, domainIds, institutionIds, authorIds);
        types = filters.types();
        domainIds = filters.domainIds();
        institutionIds = filters.institutionIds();
        authorIds = filters.authorIds();
    }

    public WorkFilters filters() {
        return new WorkFilters(yearFrom, yearTo, types, domainIds, institutionIds, authorIds);
    }

    public static StatisticsQuery of(Metric metric, List<Dimension> dimensions) {
        return new StatisticsQuery(
                metric,
                dimensions,
                DomainMode.PRIMARY,
                null,
                null,
                Set.of(),
                Set.of(),
                Set.of(),
                Set.of());
    }

    public enum Metric {
        ACHIEVEMENT_COUNT,
        SCHOLAR_COUNT
    }

    public enum Dimension {
        YEAR,
        TYPE,
        DOMAIN,
        INSTITUTION
    }

    public enum DomainMode {
        PRIMARY,
        TAGS
    }

    public enum AchievementType {
        PAPER,
        PATENT,
        PROJECT,
        AWARD
    }
}
