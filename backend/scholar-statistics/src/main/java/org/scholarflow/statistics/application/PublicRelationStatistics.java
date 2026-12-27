package org.scholarflow.statistics.application;

import java.math.BigInteger;
import java.time.Clock;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.function.LongSupplier;
import java.util.function.Supplier;
import org.scholarflow.statistics.api.RelationStatistics;
import org.scholarflow.statistics.api.StatisticsQuery.AchievementType;
import org.scholarflow.statistics.api.StatisticsQuery.DomainMode;
import org.scholarflow.statistics.domain.PublicWork;
import org.scholarflow.statistics.domain.StatisticsSnapshot;

public final class PublicRelationStatistics implements RelationStatistics {
    private static final Duration CACHE_TTL = Duration.ofSeconds(60);
    // PostgreSQL 按无符号字节比较 UUID，Java UUID.compareTo 按两个有符号长整数比较。
    private static final Comparator<UUID> ID_ORDER =
            (a, b) -> {
                int high =
                        Long.compareUnsigned(
                                a.getMostSignificantBits(), b.getMostSignificantBits());
                return high != 0
                        ? high
                        : Long.compareUnsigned(
                                a.getLeastSignificantBits(), b.getLeastSignificantBits());
            };
    private final Supplier<StatisticsSnapshot> snapshots;
    private final Clock clock;
    private final LongSupplier publicVersion;
    private final VersionedResultCache<RankingQuery, Ranking> rankings =
            new VersionedResultCache<>(CACHE_TTL, 256);
    private final VersionedResultCache<NetworkQuery, Network> networks =
            new VersionedResultCache<>(CACHE_TTL, 256);

    public PublicRelationStatistics(
            Supplier<StatisticsSnapshot> snapshots, LongSupplier publicVersion, Clock clock) {
        this.snapshots = Objects.requireNonNull(snapshots);
        this.publicVersion = Objects.requireNonNull(publicVersion);
        this.clock = Objects.requireNonNull(clock);
    }

    @Override
    public Ranking ranking(RankingQuery query) {
        long version = publicVersion.getAsLong();
        return rankings.get(version, query, () -> calculateRanking(query));
    }

    private Ranking calculateRanking(RankingQuery query) {
        var snapshot = snapshots.get();
        var works = PublicWorks.selectWorks(snapshot.works(), query.filters(), DomainMode.PRIMARY);
        Map<UUID, Integer> counts = new HashMap<>();
        int unassigned = 0;
        for (PublicWork work : works) {
            // 成果登记的单位对应发表时的归属，学者此后换工作不会改变这项统计。
            if (work.institutionIds().isEmpty()) unassigned++;
            for (UUID id : work.institutionIds()) counts.merge(id, 1, Integer::sum);
        }

        var names = snapshot.institutionNames();
        var ordered =
                counts.keySet().stream()
                        .sorted(
                                Comparator.<UUID>comparingInt(counts::get)
                                        .reversed()
                                        .thenComparing(id -> names.getOrDefault(id, id.toString()))
                                        .thenComparing(ID_ORDER))
                        .limit(query.limit())
                        .toList();
        List<Institution> items = new ArrayList<>();
        int previous = 0, place = 0;
        for (UUID id : ordered) {
            int count = counts.get(id);
            if (count != previous) place = items.size() + 1;
            items.add(
                    new Institution(id, PublicWorks.displayLabel(names.get(id), id), count, place));
            previous = count;
        }
        return new Ranking(
                sample(snapshot, works.size(), "按发表时核实的公开机构和成果编号去重，成果数相同的机构并列。"),
                items,
                unassigned,
                counts.size() > items.size());
    }

    private record Pair(UUID first, UUID second) {}

    @Override
    public Network network(NetworkQuery query) {
        long version = publicVersion.getAsLong();
        return networks.get(version, query, () -> calculateNetwork(query));
    }

    private Network calculateNetwork(NetworkQuery query) {
        var snapshot = snapshots.get();
        var works = PublicWorks.selectWorks(snapshot.works(), query.filters(), DomainMode.PRIMARY);
        Map<Pair, Integer> weights = new HashMap<>();
        int papers = 0;
        for (PublicWork work : works) {
            if (work.type() != AchievementType.PAPER) continue;
            papers++;
            var authors = work.confirmedScholarIds().stream().sorted(ID_ORDER).toList();
            for (int i = 0; i < authors.size(); i++) {
                for (int j = i + 1; j < authors.size(); j++) {
                    weights.merge(new Pair(authors.get(i), authors.get(j)), 1, Integer::sum);
                }
            }
        }
        var candidates =
                weights.entrySet().stream()
                        .filter(
                                e ->
                                        query.minWeight()
                                                        .compareTo(BigInteger.valueOf(e.getValue()))
                                                <= 0)
                        .map(e -> new Edge(e.getKey().first(), e.getKey().second(), e.getValue()))
                        .sorted(
                                Comparator.comparingInt(Edge::weight)
                                        .reversed()
                                        .thenComparing(Edge::firstId, ID_ORDER)
                                        .thenComparing(Edge::secondId, ID_ORDER))
                        .toList();
        Set<UUID> participants = new LinkedHashSet<>();
        List<Edge> edges = new ArrayList<>();
        for (Edge edge : candidates) {
            // 即使人数已满，后面仍可能出现两个已有节点之间的合作。
            int extra =
                    (participants.contains(edge.firstId()) ? 0 : 1)
                            + (participants.contains(edge.secondId()) ? 0 : 1);
            if (participants.size() + extra > query.nodeLimit()) continue;
            participants.add(edge.firstId());
            participants.add(edge.secondId());
            edges.add(edge);
        }
        List<Node> nodes =
                participants.stream()
                        .map(
                                id ->
                                        new Node(
                                                id,
                                                PublicWorks.displayLabel(
                                                        snapshot.scholarNames().get(id), id)))
                        .toList();
        return new Network(
                sample(snapshot, papers, "按公开论文编号去重，每篇论文中每对已确认的公开学者只计一次合作。"),
                nodes,
                edges,
                edges.size() < weights.size());
    }

    private Sample sample(StatisticsSnapshot snapshot, int count, String method) {
        return new Sample(
                snapshot.dataVersion(), snapshot.updatedAt(), clock.instant(), count, method);
    }
}
