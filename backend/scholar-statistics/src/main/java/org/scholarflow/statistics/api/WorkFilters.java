package org.scholarflow.statistics.api;

import java.util.Set;
import java.util.UUID;
import org.scholarflow.statistics.api.StatisticsQuery.AchievementType;

/** 同一条件内取并集，不同条件之间取交集。 */
public record WorkFilters(
        Integer yearFrom,
        Integer yearTo,
        Set<AchievementType> types,
        Set<UUID> domainIds,
        Set<UUID> institutionIds,
        Set<UUID> authorIds) {
    public WorkFilters {
        if (yearFrom != null && (yearFrom < 1800 || yearFrom > 9999)) {
            throw new IllegalArgumentException("yearFrom is outside the supported range");
        }
        if (yearTo != null && (yearTo < 1800 || yearTo > 9999)) {
            throw new IllegalArgumentException("yearTo is outside the supported range");
        }
        if (yearFrom != null && yearTo != null && yearFrom > yearTo) {
            throw new IllegalArgumentException("yearFrom cannot be later than yearTo");
        }
        types = types == null ? Set.of() : Set.copyOf(types);
        domainIds = domainIds == null ? Set.of() : Set.copyOf(domainIds);
        institutionIds = institutionIds == null ? Set.of() : Set.copyOf(institutionIds);
        authorIds = authorIds == null ? Set.of() : Set.copyOf(authorIds);
    }
}
