package org.scholarflow.statistics.application;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatIllegalArgumentException;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;
import org.junit.jupiter.api.Test;
import org.scholarflow.statistics.api.StatisticsQuery;
import org.scholarflow.statistics.api.StatisticsQuery.AchievementType;
import org.scholarflow.statistics.api.StatisticsQuery.Dimension;
import org.scholarflow.statistics.api.StatisticsQuery.DomainMode;
import org.scholarflow.statistics.api.StatisticsQuery.Metric;
import org.scholarflow.statistics.api.StatisticsResult;
import org.scholarflow.statistics.api.StatisticsResult.Coverage;
import org.scholarflow.statistics.api.StatisticsResult.Group;
import org.scholarflow.statistics.domain.PublicWork;
import org.scholarflow.statistics.domain.StatisticsSnapshot;
import org.scholarflow.statistics.domain.StatisticsSnapshot.AnnualCoverage;

class PublicStatisticsServiceTest {
    private static final UUID D1 = id("1001");
    private static final UUID D2 = id("1002");
    private static final UUID I1 = id("2001");
    private static final UUID I2 = id("2002");
    private static final UUID S1 = id("3001");
    private static final UUID S2 = id("3002");
    private static final UUID S3 = id("3003");
    private static final Instant UPDATED_AT = Instant.parse("2026-11-15T00:00:00Z");
    private static final Instant CALCULATED_AT = Instant.parse("2026-11-15T00:00:30Z");

    @Test
    void doesNotServeCachedStatisticsWhenPublicVersionCannotBeVerified() {
        AtomicBoolean unavailable = new AtomicBoolean();
        StatisticsSnapshot snapshot = snapshot(false);
        StatisticsRepository repository =
                new StatisticsRepository() {
                    @Override
                    public long currentPublicVersion() {
                        if (unavailable.get())
                            throw new IllegalStateException("database unavailable");
                        return snapshot.dataVersion();
                    }

                    @Override
                    public StatisticsSnapshot load(StatisticsQuery query) {
                        return snapshot;
                    }
                };
        PublicStatisticsService service =
                new PublicStatisticsService(repository, Clock.fixed(CALCULATED_AT, ZoneOffset.UTC));
        StatisticsQuery query =
                StatisticsQuery.of(Metric.ACHIEVEMENT_COUNT, List.of(Dimension.TYPE));

        assertThat(service.statistics(query).sampleCount()).isEqualTo(4);
        unavailable.set(true);

        assertThatThrownBy(() -> service.statistics(query))
                .isInstanceOf(IllegalStateException.class)
                .hasMessage("database unavailable");
    }

    @Test
    void deduplicatesWorksAndDistinguishesKnownZeroFromUnknownCoverage() {
        PublicStatisticsService service = service(snapshot(false));
        StatisticsQuery query =
                StatisticsQuery.of(Metric.ACHIEVEMENT_COUNT, List.of(Dimension.YEAR));

        StatisticsResult result = service.statistics(query);

        assertThat(result.sampleCount()).isEqualTo(4);
        assertThat(result.total()).isEqualTo(4);
        assertThat(result.unassignedCount()).isEqualTo(1);
        assertThat(result.calculatedAt()).isEqualTo(CALCULATED_AT);
        assertThat(result.method()).contains("成果编号");
        assertThat(result.groups())
                .extracting(group -> group.values().getFirst().key())
                .containsExactly("2021", "2022", "2023", "2024", "2025");

        Group coveredEmpty = result.groups().get(1);
        assertThat(coveredEmpty.count()).isZero();
        assertThat(coveredEmpty.coverage()).isEqualTo(Coverage.KNOWN);
        assertThat(coveredEmpty.lowSample()).isTrue();

        Group unknownCoverage = result.groups().get(2);
        assertThat(unknownCoverage.count()).isNull();
        assertThat(unknownCoverage.coverage()).isEqualTo(Coverage.UNKNOWN);
        assertThat(unknownCoverage.lowSample()).isFalse();
        assertThat(result.groups().get(3).count()).isEqualTo(2);
    }

    @Test
    void scholarCountUsesDistinctConfirmedScholarsAcrossCoauthoredWorks() {
        PublicStatisticsService service = service(snapshot(false));
        StatisticsQuery query =
                new StatisticsQuery(
                        Metric.SCHOLAR_COUNT,
                        List.of(Dimension.TYPE),
                        DomainMode.PRIMARY,
                        null,
                        null,
                        Set.of(AchievementType.PAPER),
                        Set.of(),
                        Set.of(),
                        Set.of());

        StatisticsResult result = service.statistics(query);

        assertThat(result.sampleCount()).isEqualTo(4);
        assertThat(result.total()).isEqualTo(3);
        assertThat(result.method()).contains("学者编号");
        assertThat(result.groups())
                .singleElement()
                .satisfies(
                        group -> {
                            assertThat(group.values().getFirst().key()).isEqualTo("paper");
                            assertThat(group.count()).isEqualTo(3);
                        });
    }

    @Test
    void combinesFiltersAndDimensionsDeterministically() {
        PublicStatisticsService service = service(snapshot(false));
        StatisticsQuery query =
                new StatisticsQuery(
                        Metric.ACHIEVEMENT_COUNT,
                        List.of(Dimension.TYPE, Dimension.DOMAIN),
                        DomainMode.TAGS,
                        2021,
                        2024,
                        Set.of(AchievementType.PAPER),
                        Set.of(),
                        Set.of(),
                        Set.of(S1));

        StatisticsResult result = service.statistics(query);

        assertThat(result.sampleCount()).isEqualTo(2);
        assertThat(result.total()).isEqualTo(2);
        assertThat(result.groups())
                .singleElement()
                .satisfies(
                        group -> {
                            assertThat(group.values())
                                    .extracting(value -> value.key())
                                    .containsExactly("paper", D1.toString());
                            assertThat(group.count()).isEqualTo(2);
                            assertThat(group.lowSample()).isTrue();
                        });
    }

    @Test
    void primaryAndTagsDomainModesFilterDifferentAssignments() {
        PublicStatisticsService service = service(snapshot(false));
        StatisticsQuery primary =
                new StatisticsQuery(
                        Metric.ACHIEVEMENT_COUNT,
                        List.of(Dimension.DOMAIN),
                        DomainMode.PRIMARY,
                        null,
                        null,
                        Set.of(),
                        Set.of(D2),
                        Set.of(),
                        Set.of());
        StatisticsQuery tags =
                new StatisticsQuery(
                        Metric.ACHIEVEMENT_COUNT,
                        List.of(Dimension.DOMAIN),
                        DomainMode.TAGS,
                        null,
                        null,
                        Set.of(),
                        Set.of(D2),
                        Set.of(),
                        Set.of());

        assertThat(service.statistics(primary).sampleCount()).isEqualTo(1);
        assertThat(service.statistics(tags).sampleCount()).isEqualTo(2);
    }

    @Test
    void institutionGroupsUsePublicNamesAndCountUnassignedWorksOnce() {
        PublicStatisticsService service = service(snapshot(false));
        StatisticsQuery query =
                StatisticsQuery.of(Metric.ACHIEVEMENT_COUNT, List.of(Dimension.INSTITUTION));

        StatisticsResult result = service.statistics(query);

        assertThat(result.sampleCount()).isEqualTo(4);
        assertThat(result.unassignedCount()).isEqualTo(1);
        assertThat(result.groups())
                .extracting(group -> group.values().getFirst().label())
                .containsExactly("机构未分配", "示例大学", "示例研究院");
        assertThat(result.groups()).extracting(group -> group.count()).containsExactly(1L, 2L, 1L);
    }

    @Test
    void clipsLongDomainAndInstitutionLabelsToApiLimit() {
        PublicStatisticsService service =
                service(
                        new StatisticsSnapshot(
                                41,
                                UPDATED_AT,
                                List.of(
                                        work(
                                                id("4101"),
                                                2025,
                                                Set.of(D1),
                                                D1,
                                                Set.of(I1),
                                                Set.of(S1))),
                                Map.of(D1, "域".repeat(201)),
                                Map.of(I1, "校".repeat(201)),
                                Map.of()));
        StatisticsQuery query =
                new StatisticsQuery(
                        Metric.ACHIEVEMENT_COUNT,
                        List.of(Dimension.DOMAIN, Dimension.INSTITUTION),
                        DomainMode.PRIMARY,
                        null,
                        null,
                        Set.of(),
                        Set.of(),
                        Set.of(),
                        Set.of());

        StatisticsResult result = service.statistics(query);

        assertThat(result.groups())
                .singleElement()
                .satisfies(
                        group -> {
                            assertThat(group.values().get(0).key()).isEqualTo(D1.toString());
                            assertThat(group.values().get(0).label())
                                    .isEqualTo("域".repeat(199) + "…");
                            assertThat(group.values().get(1).key()).isEqualTo(I1.toString());
                            assertThat(group.values().get(1).label())
                                    .isEqualTo("校".repeat(199) + "…");
                            assertThat(
                                            group.values().stream()
                                                    .mapToInt(
                                                            value ->
                                                                    value.label()
                                                                            .codePointCount(
                                                                                    0,
                                                                                    value.label()
                                                                                            .length()))
                                                    .max()
                                                    .orElseThrow())
                                    .isEqualTo(200);
                        });
    }

    @Test
    void unknownYearIsReportedSeparatelyFromMissingCoverage() {
        PublicStatisticsService service = service(snapshot(true));
        StatisticsQuery query =
                StatisticsQuery.of(Metric.ACHIEVEMENT_COUNT, List.of(Dimension.YEAR));

        StatisticsResult result = service.statistics(query);

        Group unknownYear = result.groups().getLast();
        assertThat(unknownYear.values().getFirst().key()).isEqualTo("unknown");
        assertThat(unknownYear.values().getFirst().label()).isEqualTo("年份未知");
        assertThat(unknownYear.count()).isEqualTo(1);
        assertThat(unknownYear.coverage()).isEqualTo(Coverage.KNOWN);
    }

    @Test
    void emptySampleReturnsNoAnnualGroupsEvenWithCoverage() {
        PublicStatisticsService service = service(snapshot(false));
        StatisticsQuery query =
                new StatisticsQuery(
                        Metric.ACHIEVEMENT_COUNT,
                        List.of(Dimension.YEAR),
                        DomainMode.PRIMARY,
                        2021,
                        2025,
                        Set.of(AchievementType.PROJECT),
                        Set.of(),
                        Set.of(),
                        Set.of());

        StatisticsResult result = service.statistics(query);

        assertThat(result.sampleCount()).isZero();
        assertThat(result.total()).isZero();
        assertThat(result.groups()).isEmpty();
    }

    @Test
    void validatesQueryOrderingAndDimensions() {
        assertThatIllegalArgumentException()
                .isThrownBy(
                        () ->
                                new StatisticsQuery(
                                        Metric.ACHIEVEMENT_COUNT,
                                        List.of(Dimension.YEAR),
                                        DomainMode.PRIMARY,
                                        2025,
                                        2024,
                                        Set.of(),
                                        Set.of(),
                                        Set.of(),
                                        Set.of()));
        assertThatIllegalArgumentException()
                .isThrownBy(
                        () ->
                                new StatisticsQuery(
                                        Metric.ACHIEVEMENT_COUNT,
                                        List.of(Dimension.TYPE, Dimension.TYPE),
                                        DomainMode.PRIMARY,
                                        null,
                                        null,
                                        Set.of(),
                                        Set.of(),
                                        Set.of(),
                                        Set.of()));
    }

    private static PublicStatisticsService service(StatisticsSnapshot snapshot) {
        StatisticsRepository repository =
                new StatisticsRepository() {
                    @Override
                    public long currentPublicVersion() {
                        return snapshot.dataVersion();
                    }

                    @Override
                    public StatisticsSnapshot load(StatisticsQuery query) {
                        return snapshot;
                    }
                };
        return new PublicStatisticsService(repository, Clock.fixed(CALCULATED_AT, ZoneOffset.UTC));
    }

    private static StatisticsSnapshot snapshot(boolean includeUnknownYear) {
        List<PublicWork> works =
                new java.util.ArrayList<>(
                        List.of(
                                work(
                                        id("4001"),
                                        2021,
                                        Set.of(D1),
                                        D1,
                                        Set.of(I1),
                                        Set.of(S1, S2, S3)),
                                work(
                                        id("4001"),
                                        2021,
                                        Set.of(D1),
                                        D1,
                                        Set.of(I1),
                                        Set.of(S1, S2, S3)),
                                work(id("4002"), 2024, Set.of(D1), D1, Set.of(I1), Set.of(S1, S2)),
                                work(id("4003"), 2024, Set.of(D2), D2, Set.of(I2), Set.of(S3)),
                                work(id("4004"), 2025, Set.of(D2), null, Set.of(), Set.of())));
        if (includeUnknownYear) {
            works.add(work(id("4005"), null, Set.of(D1), D1, Set.of(I1), Set.of(S2)));
        }
        Map<Integer, AnnualCoverage> coverage = new LinkedHashMap<>();
        coverage.put(2021, AnnualCoverage.KNOWN);
        coverage.put(2022, AnnualCoverage.KNOWN);
        coverage.put(2024, AnnualCoverage.KNOWN);
        coverage.put(2025, AnnualCoverage.KNOWN);
        return new StatisticsSnapshot(
                41,
                UPDATED_AT,
                works,
                Map.of(D1, "数据管理", D2, "人工智能"),
                Map.of(I1, "示例大学", I2, "示例研究院"),
                coverage);
    }

    private static PublicWork work(
            UUID id,
            Integer year,
            Set<UUID> domains,
            UUID primaryDomain,
            Set<UUID> institutions,
            Set<UUID> scholars) {
        return new PublicWork(
                id,
                AchievementType.PAPER,
                year,
                UPDATED_AT,
                domains,
                Optional.ofNullable(primaryDomain),
                institutions,
                scholars);
    }

    private static UUID id(String value) {
        return UUID.fromString("00000000-0000-4000-8000-%012x".formatted(Integer.parseInt(value)));
    }
}
