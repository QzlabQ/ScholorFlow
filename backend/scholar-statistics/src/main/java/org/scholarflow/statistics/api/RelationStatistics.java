package org.scholarflow.statistics.api;

import java.math.BigInteger;
import java.time.Instant;
import java.util.List;
import java.util.Objects;
import java.util.UUID;

/** 机构榜与合作网络使用相同的公开成果筛选条件。 */
public interface RelationStatistics {
    Ranking ranking(RankingQuery query);

    Network network(NetworkQuery query);

    record RankingQuery(WorkFilters filters, int limit) {
        public RankingQuery {
            Objects.requireNonNull(filters);
            if (limit < 1 || limit > 100)
                throw new IllegalArgumentException("Invalid ranking limit");
        }
    }

    record NetworkQuery(WorkFilters filters, int nodeLimit, BigInteger minWeight) {
        public NetworkQuery {
            Objects.requireNonNull(filters);
            if (!filters.types().isEmpty()
                    || nodeLimit < 2
                    || nodeLimit > 100
                    || minWeight.signum() < 1)
                throw new IllegalArgumentException("Invalid collaboration query");
        }
    }

    record Sample(
            long dataVersion,
            Instant updatedAt,
            Instant calculatedAt,
            int sampleCount,
            String method) {}

    record Institution(UUID institutionId, String name, int count, int place) {}

    record Node(UUID id, String name) {}

    record Edge(UUID firstId, UUID secondId, int weight) {}

    record Ranking(Sample sample, List<Institution> items, int unassignedCount, boolean truncated) {
        public Ranking {
            items = List.copyOf(items);
        }
    }

    record Network(Sample sample, List<Node> nodes, List<Edge> edges, boolean truncated) {
        public Network {
            nodes = List.copyOf(nodes);
            edges = List.copyOf(edges);
        }

        public boolean lowSample() {
            return sample.sampleCount() < 5;
        }
    }
}
