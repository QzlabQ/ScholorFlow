package org.scholarflow.statistics.infrastructure;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import javax.sql.DataSource;
import org.scholarflow.statistics.api.StatisticsQuery;
import org.scholarflow.statistics.api.StatisticsQuery.AchievementType;
import org.scholarflow.statistics.application.StatisticsRepository;
import org.scholarflow.statistics.domain.PublicWork;
import org.scholarflow.statistics.domain.StatisticsSnapshot;
import org.scholarflow.statistics.domain.StatisticsSnapshot.AnnualCoverage;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

/** 在一次一致读取中取得公开统计所需的全部事实。 */
public final class JdbcStatisticsRepository implements StatisticsRepository {
    private final JdbcClient jdbc;
    private final TransactionTemplate transactions;

    public JdbcStatisticsRepository(
            DataSource dataSource, PlatformTransactionManager transactionManager) {
        jdbc = JdbcClient.create(Objects.requireNonNull(dataSource, "dataSource"));
        transactions =
                new TransactionTemplate(
                        Objects.requireNonNull(transactionManager, "transactionManager"));
        transactions.setReadOnly(true);
        transactions.setIsolationLevel(TransactionDefinition.ISOLATION_REPEATABLE_READ);
    }

    @Override
    public StatisticsSnapshot load(StatisticsQuery query) {
        Objects.requireNonNull(query, "query");
        return read(Optional.of(query));
    }

    @Override
    public long currentPublicVersion() {
        return jdbc.sql("SELECT version FROM cache_epoch WHERE namespace = 'public'")
                .query(Long.class)
                .single();
    }

    public StatisticsSnapshot loadRelations() {
        return read(Optional.empty());
    }

    private StatisticsSnapshot read(Optional<StatisticsQuery> annualQuery) {
        StatisticsSnapshot snapshot =
                transactions.execute(status -> loadInTransaction(annualQuery));
        return Objects.requireNonNull(snapshot, "transaction returned no snapshot");
    }

    private StatisticsSnapshot loadInTransaction(Optional<StatisticsQuery> annualQuery) {
        // 关系变更和撤回都会推进公开版本，即使没有剩余公开成果也能读取更新时间。
        PublicVersion version =
                jdbc.sql("SELECT version, updated_at FROM cache_epoch WHERE namespace = 'public'")
                        .query(
                                (rs, row) ->
                                        new PublicVersion(
                                                rs.getLong("version"),
                                                rs.getTimestamp("updated_at").toInstant()))
                        .single();

        Map<UUID, MutableWork> works = new LinkedHashMap<>();
        for (WorkRow row :
                jdbc.sql("SELECT id, type, year, updated_at FROM public_work")
                        .query((resultSet, rowNumber) -> mapWork(resultSet))
                        .list()) {
            if (works.put(
                            row.id(),
                            new MutableWork(row.id(), row.type(), row.year(), row.updatedAt()))
                    != null) {
                throw new IllegalStateException("public_work contains a duplicate id");
            }
        }

        Map<UUID, String> domainNames =
                annualQuery.isPresent()
                        ? names("SELECT id, name FROM domain WHERE enabled")
                        : Map.of();
        Map<UUID, String> institutionNames =
                names("SELECT id, name FROM institution WHERE is_public");

        jdbc.sql(
                        """
                        SELECT da.achievement_id, da.domain_id, da.is_primary
                        FROM domain_assignment da
                        JOIN public_work w ON w.id = da.achievement_id
                        JOIN domain d ON d.id = da.domain_id AND d.enabled
                        """)
                .query(
                        (resultSet, rowNumber) -> {
                            MutableWork work =
                                    works.get(resultSet.getObject("achievement_id", UUID.class));
                            if (work != null) {
                                UUID domainId = resultSet.getObject("domain_id", UUID.class);
                                work.domainIds.add(domainId);
                                if (resultSet.getBoolean("is_primary")) {
                                    if (work.primaryDomainId != null
                                            && !work.primaryDomainId.equals(domainId)) {
                                        throw new IllegalStateException(
                                                "public work has more than one primary domain");
                                    }
                                    work.primaryDomainId = domainId;
                                }
                            }
                            return rowNumber;
                        })
                .list();

        jdbc.sql(
                        """
                        SELECT ai.achievement_id, ai.institution_id
                        FROM achievement_institution ai
                        JOIN public_work w ON w.id = ai.achievement_id
                        JOIN institution i ON i.id = ai.institution_id AND i.is_public
                        """)
                .query(
                        (resultSet, rowNumber) -> {
                            MutableWork work =
                                    works.get(resultSet.getObject("achievement_id", UUID.class));
                            if (work != null) {
                                work.institutionIds.add(
                                        resultSet.getObject("institution_id", UUID.class));
                            }
                            return rowNumber;
                        })
                .list();

        Map<UUID, String> scholarNames = new LinkedHashMap<>();
        jdbc.sql(
                        """
                        SELECT c.achievement_id, c.scholar_id, s.name
                        FROM contribution c
                        JOIN public_work w ON w.id = c.achievement_id
                        JOIN scholar s ON s.id = c.scholar_id AND s.is_public
                        WHERE c.confirmed
                        """)
                .query(
                        (resultSet, rowNumber) -> {
                            MutableWork work =
                                    works.get(resultSet.getObject("achievement_id", UUID.class));
                            if (work != null) {
                                UUID id = resultSet.getObject("scholar_id", UUID.class);
                                work.confirmedScholarIds.add(id);
                                if (annualQuery.isEmpty())
                                    scholarNames.putIfAbsent(id, resultSet.getString("name"));
                            }
                            return rowNumber;
                        })
                .list();

        Map<Integer, AnnualCoverage> coverage =
                annualQuery.map(q -> annualCoverage(q, version.number())).orElseGet(Map::of);
        List<PublicWork> immutableWorks = works.values().stream().map(MutableWork::build).toList();
        return new StatisticsSnapshot(
                version.number(),
                version.updatedAt(),
                immutableWorks,
                domainNames,
                institutionNames,
                coverage,
                scholarNames);
    }

    private Map<UUID, String> names(String sql) {
        Map<UUID, String> names = new LinkedHashMap<>();
        jdbc.sql(sql)
                .query(
                        (resultSet, rowNumber) -> {
                            names.put(
                                    resultSet.getObject("id", UUID.class),
                                    resultSet.getString("name"));
                            return rowNumber;
                        })
                .list();
        return names;
    }

    private Map<Integer, AnnualCoverage> annualCoverage(StatisticsQuery query, long dataVersion) {
        String scopeDigest = scopeDigest(query);
        // 登记覆盖依据本身会推进公开版本，不能要求每一年都与当前版本完全相等。
        List<Integer> years =
                jdbc.sql(
                                """
                                SELECT DISTINCT year
                                FROM annual_coverage
                                WHERE scope_digest = :scope
                                  AND data_version <= :data_version
                                ORDER BY year
                                """)
                        .param("scope", scopeDigest)
                        .param("data_version", dataVersion)
                        .query(Integer.class)
                        .list();
        Map<Integer, AnnualCoverage> coverage = new LinkedHashMap<>();
        for (int year : years) {
            coverage.put(year, AnnualCoverage.KNOWN);
        }
        return coverage;
    }

    private static WorkRow mapWork(ResultSet resultSet) throws SQLException {
        String type = resultSet.getString("type").toUpperCase(Locale.ROOT);
        return new WorkRow(
                resultSet.getObject("id", UUID.class),
                AchievementType.valueOf(type),
                resultSet.getObject("year", Integer.class),
                resultSet.getTimestamp("updated_at").toInstant());
    }

    static String scopeDigest(StatisticsQuery query) {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            return HexFormat.of()
                    .formatHex(
                            digest.digest(canonicalScope(query).getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException error) {
            throw new IllegalStateException("SHA-256 is unavailable", error);
        }
    }

    private static String canonicalScope(StatisticsQuery query) {
        List<String> lines = new ArrayList<>();
        lines.add("statistics-v1");
        lines.add("metric=" + query.metric());
        lines.add(
                "dimensions="
                        + query.dimensions().stream()
                                .map(Enum::name)
                                .reduce((left, right) -> left + "," + right)
                                .orElse(""));
        lines.add("domain_mode=" + query.domainMode());
        lines.add("year_from=" + Optional.ofNullable(query.yearFrom()).orElse(-1));
        lines.add("year_to=" + Optional.ofNullable(query.yearTo()).orElse(-1));
        lines.add("types=" + sorted(query.types().stream().map(Enum::name).toList()));
        lines.add("domain_ids=" + sortedIds(query.domainIds()));
        lines.add("institution_ids=" + sortedIds(query.institutionIds()));
        lines.add("author_ids=" + sortedIds(query.authorIds()));
        return String.join("\n", lines);
    }

    private static String sorted(List<String> values) {
        return String.join(",", values.stream().sorted().toList());
    }

    private static String sortedIds(Set<UUID> values) {
        return String.join(",", values.stream().map(UUID::toString).sorted().toList());
    }

    private record PublicVersion(long number, Instant updatedAt) {}

    private record WorkRow(UUID id, AchievementType type, Integer year, Instant updatedAt) {}

    private static final class MutableWork {
        private final UUID id;
        private final AchievementType type;
        private final Integer year;
        private final Instant updatedAt;
        private final Set<UUID> domainIds = new LinkedHashSet<>();
        private final Set<UUID> institutionIds = new LinkedHashSet<>();
        private final Set<UUID> confirmedScholarIds = new LinkedHashSet<>();
        private UUID primaryDomainId;

        private MutableWork(UUID id, AchievementType type, Integer year, Instant updatedAt) {
            this.id = id;
            this.type = type;
            this.year = year;
            this.updatedAt = updatedAt;
        }

        private PublicWork build() {
            return new PublicWork(
                    id,
                    type,
                    year,
                    updatedAt,
                    domainIds,
                    Optional.ofNullable(primaryDomainId),
                    institutionIds,
                    confirmedScholarIds);
        }
    }
}
