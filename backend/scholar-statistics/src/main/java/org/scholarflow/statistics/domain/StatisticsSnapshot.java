package org.scholarflow.statistics.domain;

import java.time.Instant;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;

/** 同一次一致读取得到的公开成果、名称和年度覆盖状态。 */
public record StatisticsSnapshot(
        long dataVersion,
        Instant updatedAt,
        List<PublicWork> works,
        Map<UUID, String> domainNames,
        Map<UUID, String> institutionNames,
        Map<Integer, AnnualCoverage> annualCoverage,
        Map<UUID, String> scholarNames) {
    public StatisticsSnapshot(
            long dataVersion,
            Instant updatedAt,
            List<PublicWork> works,
            Map<UUID, String> domainNames,
            Map<UUID, String> institutionNames,
            Map<Integer, AnnualCoverage> annualCoverage) {
        this(
                dataVersion,
                updatedAt,
                works,
                domainNames,
                institutionNames,
                annualCoverage,
                Map.of());
    }

    public StatisticsSnapshot {
        if (dataVersion <= 0) {
            throw new IllegalArgumentException("dataVersion must be positive");
        }
        Objects.requireNonNull(updatedAt, "updatedAt");
        works = List.copyOf(Objects.requireNonNull(works, "works"));
        domainNames =
                Collections.unmodifiableMap(
                        new LinkedHashMap<>(Objects.requireNonNull(domainNames, "domainNames")));
        institutionNames =
                Collections.unmodifiableMap(
                        new LinkedHashMap<>(
                                Objects.requireNonNull(institutionNames, "institutionNames")));
        scholarNames = Map.copyOf(scholarNames);
        annualCoverage =
                Collections.unmodifiableMap(
                        new LinkedHashMap<>(
                                Objects.requireNonNull(annualCoverage, "annualCoverage")));
        annualCoverage.forEach(
                (year, coverage) -> {
                    if (year == null || year < 1800 || year > 9999 || coverage == null) {
                        throw new IllegalArgumentException("invalid annual coverage");
                    }
                });
    }

    public enum AnnualCoverage {
        KNOWN,
        UNKNOWN
    }
}
