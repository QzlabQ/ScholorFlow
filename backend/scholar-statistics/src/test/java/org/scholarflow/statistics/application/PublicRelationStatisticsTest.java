package org.scholarflow.statistics.application;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatIllegalArgumentException;
import static org.scholarflow.statistics.api.StatisticsQuery.AchievementType.PAPER;
import static org.scholarflow.statistics.api.StatisticsQuery.AchievementType.PROJECT;

import java.math.BigInteger;
import java.time.Clock;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;
import org.scholarflow.statistics.api.RelationStatistics.Edge;
import org.scholarflow.statistics.api.RelationStatistics.Institution;
import org.scholarflow.statistics.api.RelationStatistics.NetworkQuery;
import org.scholarflow.statistics.api.RelationStatistics.RankingQuery;
import org.scholarflow.statistics.api.StatisticsQuery.AchievementType;
import org.scholarflow.statistics.api.WorkFilters;
import org.scholarflow.statistics.domain.PublicWork;
import org.scholarflow.statistics.domain.StatisticsSnapshot;

class PublicRelationStatisticsTest {
    private static final UUID A = new UUID(0, 1);
    private static final UUID B = new UUID(0, 2);
    private static final UUID C = new UUID(0, 3);
    private static final UUID D = new UUID(Long.MIN_VALUE, 0);
    private static final UUID X = new UUID(1, 1);
    private static final UUID Y = new UUID(1, 2);
    private static final UUID Z = new UUID(1, 3);
    private static final UUID DOMAIN = new UUID(2, 1);
    private static final WorkFilters ALL = new WorkFilters(null, null, null, null, null, null);

    private static PublicWork work(
            int id, AchievementType type, Set<UUID> institutions, UUID... authors) {
        return new PublicWork(
                new UUID(3, id),
                type,
                2020 + id,
                Instant.EPOCH,
                Set.of(DOMAIN),
                Optional.of(DOMAIN),
                institutions,
                Set.of(authors));
    }

    private static PublicRelationStatistics service(PublicWork... works) {
        var snapshot =
                new StatisticsSnapshot(
                        41,
                        Instant.EPOCH,
                        List.of(works),
                        Map.of(),
                        Map.of(X, "School", Y, "School", Z, "校".repeat(201)),
                        Map.of(),
                        Map.of(A, "同名", B, "同名", C, "丙", D, "丁"));
        return new PublicRelationStatistics(
                () -> snapshot, snapshot::dataVersion, Clock.systemUTC());
    }

    // T-27：A 与 B 共同署名，第一篇论文在两个来源中各出现一次。
    private static PublicRelationStatistics sample() {
        return service(
                work(1, PAPER, Set.of(X), A, B),
                work(1, PAPER, Set.of(Y), A, B, C),
                work(2, PAPER, Set.of(X, Y), A, B),
                work(3, PAPER, Set.of(Z), C),
                work(4, PAPER, Set.of()));
    }

    @Test
    void ranksTiesAndCountsUnassignedBeforeApplyingLimit() {
        var result = sample().ranking(new RankingQuery(ALL, 10));
        assertThat(result.sample().sampleCount()).isEqualTo(4);
        assertThat(result.unassignedCount()).isOne();
        assertThat(result.items())
                .containsExactly(
                        new Institution(X, "School", 2, 1),
                        new Institution(Y, "School", 2, 1),
                        new Institution(Z, "校".repeat(199) + "…", 1, 3));
        assertThat(result.truncated()).isFalse();
        var limited = sample().ranking(new RankingQuery(ALL, 1));
        assertThat(limited.truncated()).isTrue();
        assertThat(limited.items()).containsExactly(result.items().getFirst());
        assertThat(limited.unassignedCount()).isOne();
    }

    @Test
    void countsEachPairOncePerPaperAndDropsIsolatedNodesAfterFiltering() {
        var service = sample();
        var result = service.network(new NetworkQuery(ALL, 100, BigInteger.ONE));
        assertThat(result.sample().sampleCount()).isEqualTo(4);
        assertThat(result.lowSample()).isTrue();
        assertThat(result.edges())
                .containsExactly(new Edge(A, B, 2), new Edge(A, C, 1), new Edge(B, C, 1));
        assertThat(result.truncated()).isFalse();
        var filtered = service.network(new NetworkQuery(ALL, 100, BigInteger.TWO));
        assertThat(filtered.edges()).containsExactly(new Edge(A, B, 2));
        assertThat(filtered.truncated()).isTrue();
        assertThat(filtered.nodes()).hasSize(2);
        var empty = service.network(new NetworkQuery(ALL, 100, BigInteger.TEN));
        assertThat(empty.truncated()).isTrue();
        assertThat(empty.nodes()).isEmpty();
        assertThat(empty.edges()).isEmpty();
    }

    @Test
    void skipsOverflowButKeepsLaterEdgesBetweenSelectedNodesInDatabaseUuidOrder() {
        var service =
                service(
                        work(1, PAPER, Set.of(), A, D),
                        work(2, PAPER, Set.of(), D, A),
                        work(3, PAPER, Set.of(), A, B),
                        work(4, PAPER, Set.of(), A, C),
                        work(5, PAPER, Set.of(), B, D));
        var result = service.network(new NetworkQuery(ALL, 3, BigInteger.ONE));
        assertThat(result.edges())
                .containsExactly(new Edge(A, D, 2), new Edge(A, B, 1), new Edge(B, D, 1));
        assertThat(result.nodes()).hasSize(3);
        assertThat(result.lowSample()).isFalse();
        assertThat(result.truncated()).isTrue();
    }

    @Test
    void filtersWorksBeforeCountingAndNeverIncludesNonPaperCoauthors() {
        var service = service(work(1, PROJECT, Set.of(X), A, B), work(2, PAPER, Set.of(Y), B, C));
        var filters =
                new WorkFilters(
                        2021, 2022, Set.of(PROJECT), Set.of(DOMAIN), Set.of(X), Set.of(A, D));
        assertThat(service.ranking(new RankingQuery(filters, 100)).items())
                .containsExactly(new Institution(X, "School", 1, 1));
        var result = service.network(new NetworkQuery(ALL, 2, BigInteger.ONE));
        assertThat(result.sample().sampleCount()).isOne();
        assertThat(result.edges()).containsExactly(new Edge(B, C, 1));
        assertThat(result.truncated()).isFalse();
        var none = new WorkFilters(null, null, null, null, null, Set.of(D));
        assertThat(service.ranking(new RankingQuery(none, 10)).items()).isEmpty();
        var noNetwork = service.network(new NetworkQuery(none, 100, BigInteger.ONE));
        assertThat(noNetwork.sample().sampleCount()).isZero();
        assertThat(noNetwork.truncated()).isFalse();
        assertThat(noNetwork.nodes()).isEmpty();
        assertThatIllegalArgumentException()
                .isThrownBy(() -> new NetworkQuery(filters, 10, BigInteger.ONE));
    }

    @Test
    void publicVersionChangesRefreshCachedRankingsAndNetworks() {
        PublicWork firstWork = work(1, PAPER, Set.of(X), A, B);
        AtomicReference<StatisticsSnapshot> current =
                new AtomicReference<>(relationSnapshot(41, firstWork));
        PublicRelationStatistics service =
                new PublicRelationStatistics(
                        current::get, () -> current.get().dataVersion(), Clock.systemUTC());
        RankingQuery rankingQuery = new RankingQuery(ALL, 10);
        NetworkQuery networkQuery = new NetworkQuery(ALL, 100, BigInteger.ONE);

        assertThat(service.ranking(rankingQuery).items()).hasSize(1);
        assertThat(service.network(networkQuery).edges()).containsExactly(new Edge(A, B, 1));

        current.set(relationSnapshot(42, firstWork, work(2, PAPER, Set.of(Y), A, B)));

        var newRanking = service.ranking(rankingQuery);
        var newNetwork = service.network(networkQuery);
        assertThat(newRanking.sample().dataVersion()).isEqualTo(42);
        assertThat(newRanking.items()).hasSize(2);
        assertThat(newNetwork.sample().dataVersion()).isEqualTo(42);
        assertThat(newNetwork.edges()).containsExactly(new Edge(A, B, 2));
    }

    private static StatisticsSnapshot relationSnapshot(long version, PublicWork... works) {
        return new StatisticsSnapshot(
                version,
                Instant.EPOCH,
                List.of(works),
                Map.of(),
                Map.of(X, "School X", Y, "School Y"),
                Map.of(),
                Map.of(A, "Alice", B, "Bob"));
    }
}
