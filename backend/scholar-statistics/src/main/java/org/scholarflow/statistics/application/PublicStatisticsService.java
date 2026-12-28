package org.scholarflow.statistics.application;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import org.scholarflow.statistics.api.StatisticsQuery;
import org.scholarflow.statistics.api.StatisticsQuery.AchievementType;
import org.scholarflow.statistics.api.StatisticsQuery.Dimension;
import org.scholarflow.statistics.api.StatisticsQuery.Metric;
import org.scholarflow.statistics.api.StatisticsResult;
import org.scholarflow.statistics.api.StatisticsResult.Coverage;
import org.scholarflow.statistics.api.StatisticsResult.DimensionValue;
import org.scholarflow.statistics.api.StatisticsResult.Group;
import org.scholarflow.statistics.api.StatisticsService;
import org.scholarflow.statistics.domain.PublicWork;
import org.scholarflow.statistics.domain.StatisticsSnapshot;
import org.scholarflow.statistics.domain.StatisticsSnapshot.AnnualCoverage;

/** 按当前公开快照计算统计，并按公开数据版本缓存结果。 */
public final class PublicStatisticsService implements StatisticsService {
    private static final String UNKNOWN_KEY = "unknown";
    private static final String UNASSIGNED_KEY = "unassigned";
    private static final Duration CACHE_TTL = Duration.ofSeconds(30);

    private final StatisticsRepository repository;
    private final Clock clock;
    private final VersionedResultCache<StatisticsQuery, StatisticsResult> cache =
            new VersionedResultCache<>(CACHE_TTL, 512);

    public PublicStatisticsService(StatisticsRepository repository, Clock clock) {
        this.repository = Objects.requireNonNull(repository, "repository");
        this.clock = Objects.requireNonNull(clock, "clock");
    }

    @Override
    public StatisticsResult statistics(StatisticsQuery query) {
        Objects.requireNonNull(query, "query");
        long version = repository.currentPublicVersion();
        return cache.get(version, query, () -> calculate(query));
    }

    private StatisticsResult calculate(StatisticsQuery query) {
        StatisticsSnapshot snapshot = repository.load(query);
        List<PublicWork> selected =
                PublicWorks.selectWorks(snapshot.works(), query.filters(), query.domainMode());
        Instant calculatedAt = clock.instant();
        int sampleCount = selected.size();
        Set<UUID> scholars = new HashSet<>();
        selected.forEach(work -> scholars.addAll(work.confirmedScholarIds()));
        int total = query.metric() == Metric.ACHIEVEMENT_COUNT ? selected.size() : scholars.size();
        int unassigned =
                (int) selected.stream().filter(work -> work.institutionIds().isEmpty()).count();
        List<Group> groups =
                selected.isEmpty()
                        ? List.of()
                        : query.dimensions().contains(Dimension.YEAR)
                                ? annualGroups(snapshot, selected, query)
                                : dimensionGroups(snapshot, selected, query);
        return new StatisticsResult(
                snapshot.dataVersion(),
                snapshot.updatedAt(),
                calculatedAt,
                method(query.metric()),
                sampleCount,
                total,
                unassigned,
                query,
                groups);
    }

    private static List<Group> dimensionGroups(
            StatisticsSnapshot snapshot, List<PublicWork> selected, StatisticsQuery query) {
        Map<List<DimensionValue>, Bucket> buckets = actualBuckets(snapshot, selected, query);
        return sortedGroups(
                buckets,
                entries -> {
                    List<Group> groups = new ArrayList<>();
                    entries.forEach(
                            entry ->
                                    groups.add(
                                            knownGroup(
                                                    entry.getKey(),
                                                    entry.getValue(),
                                                    query.metric())));
                    return groups;
                });
    }

    private static List<Group> annualGroups(
            StatisticsSnapshot snapshot, List<PublicWork> selected, StatisticsQuery query) {
        Map<List<DimensionValue>, Bucket> actual = actualBuckets(snapshot, selected, query);
        Set<Integer> observedYears = new LinkedHashSet<>();
        Set<List<DimensionValue>> nonYearValues = new LinkedHashSet<>();
        List<Group> unknownYearGroups = new ArrayList<>();
        for (Map.Entry<List<DimensionValue>, Bucket> entry : actual.entrySet()) {
            Optional<Integer> year = yearOf(entry.getKey());
            if (year.isPresent()) {
                observedYears.add(year.orElseThrow());
            } else if (entry.getKey().stream()
                    .anyMatch(
                            value ->
                                    value.dimension() == Dimension.YEAR
                                            && UNKNOWN_KEY.equals(value.key()))) {
                unknownYearGroups.add(knownGroup(entry.getKey(), entry.getValue(), query.metric()));
            }
        }
        Set<Integer> coverageYears = coverageYears(snapshot, query, observedYears);
        if (query.dimensions().size() == 1) {
            nonYearValues.add(List.of());
        } else {
            for (PublicWork work : selected) {
                nonYearValues.addAll(combinations(snapshot, work, nonYearDimensions(query), query));
            }
        }
        List<Group> groups = new ArrayList<>(unknownYearGroups);
        for (int year : coverageYears) {
            DimensionValue yearValue =
                    new DimensionValue(Dimension.YEAR, Integer.toString(year), year + " 年");
            AnnualCoverage coverage =
                    snapshot.annualCoverage().getOrDefault(year, AnnualCoverage.UNKNOWN);
            for (List<DimensionValue> otherValues : nonYearValues) {
                List<DimensionValue> values =
                        insertYear(query.dimensions(), yearValue, otherValues);
                Bucket bucket = actual.get(values);
                if (coverage == AnnualCoverage.UNKNOWN) {
                    groups.add(new Group(values, null, Coverage.UNKNOWN, false));
                } else {
                    groups.add(
                            knownGroup(
                                    values,
                                    bucket == null ? new Bucket() : bucket,
                                    query.metric()));
                }
            }
        }
        groups.sort(groupComparator());
        return List.copyOf(groups);
    }

    private static Set<Integer> coverageYears(
            StatisticsSnapshot snapshot, StatisticsQuery query, Set<Integer> observedYears) {
        Set<Integer> years = new LinkedHashSet<>();
        if (query.yearFrom() != null && query.yearTo() != null) {
            for (int year = query.yearFrom(); year <= query.yearTo(); year++) {
                years.add(year);
            }
            return years;
        }
        Set<Integer> available = new LinkedHashSet<>(snapshot.annualCoverage().keySet());
        available.addAll(observedYears);
        available.removeIf(
                year ->
                        (query.yearFrom() != null && year < query.yearFrom())
                                || (query.yearTo() != null && year > query.yearTo()));
        if (available.isEmpty()) {
            return years;
        }
        int first = Collections.min(available);
        int last = Collections.max(available);
        for (int year = first; year <= last; year++) {
            years.add(year);
        }
        return years;
    }

    private static Map<List<DimensionValue>, Bucket> actualBuckets(
            StatisticsSnapshot snapshot, List<PublicWork> works, StatisticsQuery query) {
        Map<List<DimensionValue>, Bucket> buckets = new LinkedHashMap<>();
        for (PublicWork work : works) {
            for (List<DimensionValue> values :
                    combinations(snapshot, work, query.dimensions(), query)) {
                buckets.computeIfAbsent(List.copyOf(values), ignored -> new Bucket()).add(work);
            }
        }
        return buckets;
    }

    private static List<List<DimensionValue>> combinations(
            StatisticsSnapshot snapshot,
            PublicWork work,
            List<Dimension> dimensions,
            StatisticsQuery query) {
        List<List<DimensionValue>> choices = new ArrayList<>();
        for (Dimension dimension : dimensions) {
            choices.add(
                    switch (dimension) {
                        case YEAR ->
                                List.of(
                                        work.year() == null
                                                ? new DimensionValue(
                                                        Dimension.YEAR, UNKNOWN_KEY, "年份未知")
                                                : new DimensionValue(
                                                        Dimension.YEAR,
                                                        Integer.toString(work.year()),
                                                        work.year() + " 年"));
                        case TYPE -> List.of(typeValue(work.type()));
                        case DOMAIN -> domainValues(snapshot, work, query.domainMode());
                        case INSTITUTION -> institutionValues(snapshot, work);
                    });
        }
        List<List<DimensionValue>> result = new ArrayList<>();
        combine(choices, 0, new ArrayList<>(), result);
        return result;
    }

    private static void combine(
            List<List<DimensionValue>> choices,
            int index,
            List<DimensionValue> current,
            List<List<DimensionValue>> result) {
        if (index == choices.size()) {
            result.add(List.copyOf(current));
            return;
        }
        for (DimensionValue value : choices.get(index)) {
            current.add(value);
            combine(choices, index + 1, current, result);
            current.removeLast();
        }
    }

    private static List<DimensionValue> domainValues(
            StatisticsSnapshot snapshot, PublicWork work, StatisticsQuery.DomainMode mode) {
        CollectionBuilder values = new CollectionBuilder();
        if (mode == StatisticsQuery.DomainMode.PRIMARY) {
            work.primaryDomainId().ifPresent(id -> values.add(domainValue(snapshot, id)));
        } else {
            work.domainIds().stream().sorted().forEach(id -> values.add(domainValue(snapshot, id)));
        }
        if (values.isEmpty()) {
            values.add(new DimensionValue(Dimension.DOMAIN, UNASSIGNED_KEY, "领域未分配"));
        }
        return values.values();
    }

    private static DimensionValue domainValue(StatisticsSnapshot snapshot, UUID id) {
        String label = PublicWorks.displayLabel(snapshot.domainNames().get(id), id);
        return new DimensionValue(Dimension.DOMAIN, id.toString(), label);
    }

    private static List<DimensionValue> institutionValues(
            StatisticsSnapshot snapshot, PublicWork work) {
        if (work.institutionIds().isEmpty()) {
            return List.of(new DimensionValue(Dimension.INSTITUTION, UNASSIGNED_KEY, "机构未分配"));
        }
        return work.institutionIds().stream()
                .sorted()
                .map(
                        id ->
                                new DimensionValue(
                                        Dimension.INSTITUTION,
                                        id.toString(),
                                        PublicWorks.displayLabel(
                                                snapshot.institutionNames().get(id), id)))
                .toList();
    }

    private static DimensionValue typeValue(AchievementType type) {
        return new DimensionValue(
                Dimension.TYPE,
                type.name().toLowerCase(Locale.ROOT),
                switch (type) {
                    case PAPER -> "论文";
                    case PATENT -> "专利";
                    case PROJECT -> "项目";
                    case AWARD -> "奖励";
                });
    }

    private static List<DimensionValue> insertYear(
            List<Dimension> dimensions, DimensionValue year, List<DimensionValue> otherValues) {
        List<DimensionValue> result = new ArrayList<>();
        int other = 0;
        for (Dimension dimension : dimensions) {
            if (dimension == Dimension.YEAR) {
                result.add(year);
            } else {
                result.add(otherValues.get(other++));
            }
        }
        return List.copyOf(result);
    }

    private static List<Dimension> nonYearDimensions(StatisticsQuery query) {
        return query.dimensions().stream()
                .filter(dimension -> dimension != Dimension.YEAR)
                .toList();
    }

    private static Optional<Integer> yearOf(List<DimensionValue> values) {
        return values.stream()
                .filter(
                        value ->
                                value.dimension() == Dimension.YEAR
                                        && !UNKNOWN_KEY.equals(value.key()))
                .map(value -> Integer.parseInt(value.key()))
                .findFirst();
    }

    private static Group knownGroup(List<DimensionValue> values, Bucket bucket, Metric metric) {
        long count = bucket.count(metric);
        return new Group(List.copyOf(values), count, Coverage.KNOWN, count < 5);
    }

    private static List<Group> sortedGroups(
            Map<List<DimensionValue>, Bucket> buckets,
            java.util.function.Function<List<Map.Entry<List<DimensionValue>, Bucket>>, List<Group>>
                    mapper) {
        List<Map.Entry<List<DimensionValue>, Bucket>> entries = new ArrayList<>(buckets.entrySet());
        entries.sort(
                Comparator.comparing(Map.Entry::getKey, PublicStatisticsService::compareValues));
        return mapper.apply(entries);
    }

    private static Comparator<Group> groupComparator() {
        return (left, right) -> compareValues(left.values(), right.values());
    }

    private static int compareValues(List<DimensionValue> left, List<DimensionValue> right) {
        for (int index = 0; index < Math.min(left.size(), right.size()); index++) {
            int compared = compareValue(left.get(index), right.get(index));
            if (compared != 0) {
                return compared;
            }
        }
        return Integer.compare(left.size(), right.size());
    }

    private static int compareValue(DimensionValue left, DimensionValue right) {
        if (left.dimension() == Dimension.YEAR) {
            boolean leftUnknown = UNKNOWN_KEY.equals(left.key());
            boolean rightUnknown = UNKNOWN_KEY.equals(right.key());
            if (leftUnknown != rightUnknown) {
                return leftUnknown ? 1 : -1;
            }
            if (!leftUnknown) {
                int compared =
                        Integer.compare(
                                Integer.parseInt(left.key()), Integer.parseInt(right.key()));
                if (compared != 0) {
                    return compared;
                }
            }
        }
        if (left.dimension() == Dimension.TYPE) {
            int compared = left.key().compareTo(right.key());
            if (compared != 0) {
                return compared;
            }
        }
        int label = left.label().compareToIgnoreCase(right.label());
        return label != 0 ? label : left.key().compareTo(right.key());
    }

    private static String method(Metric metric) {
        return metric == Metric.ACHIEVEMENT_COUNT ? "按审核通过且公开的正式成果编号去重" : "按公开成果中已确认且可公开的学者编号去重";
    }

    private static final class Bucket {
        private final Set<UUID> works = new LinkedHashSet<>();
        private final Set<UUID> scholars = new LinkedHashSet<>();

        void add(PublicWork work) {
            works.add(work.id());
            scholars.addAll(work.confirmedScholarIds());
        }

        long count(Metric metric) {
            return metric == Metric.ACHIEVEMENT_COUNT ? works.size() : scholars.size();
        }
    }

    private static final class CollectionBuilder {
        private final List<DimensionValue> values = new ArrayList<>();

        void add(DimensionValue value) {
            values.add(value);
        }

        boolean isEmpty() {
            return values.isEmpty();
        }

        List<DimensionValue> values() {
            return List.copyOf(values);
        }
    }
}
