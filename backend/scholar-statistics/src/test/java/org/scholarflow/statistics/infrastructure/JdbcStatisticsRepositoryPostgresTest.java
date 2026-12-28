package org.scholarflow.statistics.infrastructure;

import static org.assertj.core.api.Assertions.assertThat;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Stream;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.postgresql.ds.PGSimpleDataSource;
import org.scholarflow.statistics.api.StatisticsQuery;
import org.scholarflow.statistics.api.StatisticsQuery.AchievementType;
import org.scholarflow.statistics.api.StatisticsQuery.Dimension;
import org.scholarflow.statistics.api.StatisticsQuery.DomainMode;
import org.scholarflow.statistics.api.StatisticsQuery.Metric;
import org.scholarflow.statistics.api.StatisticsResult;
import org.scholarflow.statistics.api.StatisticsResult.Coverage;
import org.scholarflow.statistics.api.StatisticsResult.Group;
import org.scholarflow.statistics.application.PublicStatisticsService;
import org.springframework.jdbc.support.JdbcTransactionManager;
import org.testcontainers.postgresql.PostgreSQLContainer;

/** STAT-01：真实 PostgreSQL 下的年度覆盖和长机构名称统计。 */
class JdbcStatisticsRepositoryPostgresTest {
    private static final PostgreSQLContainer DATABASE =
            new PostgreSQLContainer("postgres:16.16")
                    .withDatabaseName("scholarflow_test")
                    .withPassword(UUID.randomUUID().toString());
    private static final Instant NOW = Instant.parse("2026-12-25T00:00:00Z");

    private static PGSimpleDataSource dataSource;
    private static PublicStatisticsService service;
    private static UUID sourceId;

    @BeforeAll
    static void setup() throws Exception {
        DATABASE.start();
        dataSource = new PGSimpleDataSource();
        dataSource.setUrl(DATABASE.getJdbcUrl());
        dataSource.setUser(DATABASE.getUsername());
        dataSource.setPassword(DATABASE.getPassword());
        dataSource.setCurrentSchema("scholar");
        try (Connection connection = dataSource.getConnection();
                Statement statement = connection.createStatement()) {
            connection.setAutoCommit(false);
            Path migrations =
                    Path.of(
                                    JdbcStatisticsRepositoryPostgresTest.class
                                            .getProtectionDomain()
                                            .getCodeSource()
                                            .getLocation()
                                            .toURI())
                            .getParent()
                            .getParent()
                            .getParent()
                            .resolve("db/migration");
            for (String file :
                    List.of(
                            "V001__initial_schema.sql",
                            "V002__business_rules.sql",
                            "V003__queries.sql",
                            "V004__api_contract.sql",
                            "V005__accounts.sql",
                            "V006__cache_epoch.sql")) {
                statement.execute(Files.readString(migrations.resolve(file)));
                connection.commit();
            }
        }
        var transactionManager = new JdbcTransactionManager(dataSource);
        service =
                new PublicStatisticsService(
                        new JdbcStatisticsRepository(dataSource, transactionManager),
                        Clock.fixed(NOW, ZoneOffset.UTC));
        sourceId = insertDataSource();
        seedProjectWorks();
    }

    @AfterAll
    static void stop() {
        DATABASE.close();
    }

    @Test
    void consecutiveCoverageRegistrationsKeepEarlierYearsKnown() throws Exception {
        List<UUID> works = new ArrayList<>();
        try (Connection connection = dataSource.getConnection()) {
            connection.setAutoCommit(false);
            configureAudit(connection);
            for (int year : List.of(2021, 2024, 2024, 2025)) {
                works.add(insertPublicWork(connection, "paper", year, "年度成果 " + works.size()));
            }
            connection.commit();
        }

        StatisticsQuery query =
                new StatisticsQuery(
                        Metric.ACHIEVEMENT_COUNT,
                        List.of(Dimension.YEAR),
                        DomainMode.PRIMARY,
                        2021,
                        2025,
                        Set.of(AchievementType.PAPER),
                        Set.of(),
                        Set.of(),
                        Set.of());
        String scopeDigest = JdbcStatisticsRepository.scopeDigest(query);
        for (int year : List.of(2021, 2022, 2024, 2025)) {
            insertCoverage(scopeDigest, year);
        }

        List<Long> coverageVersions = coverageVersions(scopeDigest);
        long currentVersion = currentPublicVersion();
        assertThat(coverageVersions).hasSize(4).isSorted();
        assertThat(coverageVersions.getFirst()).isLessThan(currentVersion);
        assertThat(coverageVersions.getLast()).isEqualTo(currentVersion);

        StatisticsResult result = service.statistics(query);

        assertThat(result.sampleCount()).isEqualTo(4);
        assertThat(result.groups())
                .extracting(group -> group.values().getFirst().key())
                .containsExactly("2021", "2022", "2023", "2024", "2025");
        assertThat(result.groups()).extracting(Group::count).containsExactly(1L, 0L, null, 2L, 1L);
        assertThat(result.groups())
                .extracting(Group::coverage)
                .containsExactly(
                        Coverage.KNOWN,
                        Coverage.KNOWN,
                        Coverage.UNKNOWN,
                        Coverage.KNOWN,
                        Coverage.KNOWN);
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("partialYearRanges")
    void continuousAnnualSequenceForOpenYearRanges(String description, Integer from, Integer to)
            throws Exception {
        StatisticsQuery query =
                new StatisticsQuery(
                        Metric.ACHIEVEMENT_COUNT,
                        List.of(Dimension.YEAR),
                        DomainMode.PRIMARY,
                        from,
                        to,
                        Set.of(AchievementType.PROJECT),
                        Set.of(),
                        Set.of(),
                        Set.of());
        String scopeDigest = JdbcStatisticsRepository.scopeDigest(query);
        for (int year : List.of(2021, 2022, 2024, 2025)) {
            insertCoverage(scopeDigest, year);
        }

        StatisticsResult result = service.statistics(query);

        assertThat(result.sampleCount()).as(description).isEqualTo(4);
        assertThat(result.groups())
                .as(description)
                .extracting(group -> group.values().getFirst().key())
                .containsExactly("2021", "2022", "2023", "2024", "2025");
        assertThat(result.groups())
                .as(description)
                .extracting(Group::count)
                .containsExactly(1L, 0L, null, 2L, 1L);
        assertThat(result.groups())
                .as(description)
                .extracting(Group::coverage)
                .containsExactly(
                        Coverage.KNOWN,
                        Coverage.KNOWN,
                        Coverage.UNKNOWN,
                        Coverage.KNOWN,
                        Coverage.KNOWN);
    }

    private static Stream<Arguments> partialYearRanges() {
        return Stream.of(
                Arguments.of("no year bounds", null, null),
                Arguments.of("only year_from", 2021, null),
                Arguments.of("only year_to", null, 2025));
    }

    @Test
    void longInstitutionNameIsClippedInsteadOfFailingTheGrouping() throws Exception {
        UUID institutionId = UUID.randomUUID();
        String longName = "校".repeat(201);
        try (Connection connection = dataSource.getConnection()) {
            connection.setAutoCommit(false);
            configureAudit(connection);
            try (PreparedStatement statement =
                    connection.prepareStatement(
                            "INSERT INTO institution(id,name,is_public) VALUES (?,?,true)")) {
                statement.setObject(1, institutionId);
                statement.setString(2, longName);
                statement.executeUpdate();
            }
            UUID work = insertPublicWork(connection, "patent", 2025, "长机构名称成果");
            try (PreparedStatement statement =
                    connection.prepareStatement(
                            "INSERT INTO achievement_institution(achievement_id,institution_id)"
                                    + " VALUES (?,?)")) {
                statement.setObject(1, work);
                statement.setObject(2, institutionId);
                statement.executeUpdate();
            }
            connection.commit();
        }
        StatisticsQuery query =
                new StatisticsQuery(
                        Metric.ACHIEVEMENT_COUNT,
                        List.of(Dimension.INSTITUTION),
                        DomainMode.PRIMARY,
                        null,
                        null,
                        Set.of(AchievementType.PATENT),
                        Set.of(),
                        Set.of(),
                        Set.of());

        StatisticsResult result = service.statistics(query);

        assertThat(result.sampleCount()).isEqualTo(1);
        assertThat(result.unassignedCount()).isZero();
        assertThat(result.groups())
                .singleElement()
                .satisfies(
                        group -> {
                            assertThat(group.values().getFirst().key())
                                    .isEqualTo(institutionId.toString());
                            assertThat(group.values().getFirst().label())
                                    .isEqualTo("校".repeat(199) + "…");
                            assertThat(group.count()).isEqualTo(1L);
                        });
    }

    @Test
    void publicEpochChangeRecalculatesPreviouslyCachedStatistics() throws Exception {
        StatisticsQuery query =
                new StatisticsQuery(
                        Metric.ACHIEVEMENT_COUNT,
                        List.of(Dimension.TYPE),
                        DomainMode.PRIMARY,
                        null,
                        null,
                        Set.of(AchievementType.PROJECT),
                        Set.of(),
                        Set.of(),
                        Set.of());

        StatisticsResult first = service.statistics(query);
        assertThat(service.statistics(query)).isSameAs(first);

        long previousVersion = first.dataVersion();
        try (Connection connection = dataSource.getConnection()) {
            connection.setAutoCommit(false);
            configureAudit(connection);
            insertPublicWork(connection, "project", 2025, "版本变化后加入的项目");
            connection.commit();
        }

        StatisticsResult refreshed = service.statistics(query);

        assertThat(refreshed.dataVersion()).isGreaterThan(previousVersion);
        assertThat(refreshed.sampleCount()).isEqualTo(first.sampleCount() + 1);
    }

    private static UUID insertDataSource() throws SQLException {
        UUID id = UUID.randomUUID();
        try (Connection connection = dataSource.getConnection();
                PreparedStatement statement =
                        connection.prepareStatement(
                                """
                                INSERT INTO data_source
                                    (id,source_name,endpoint,license_note,verified_at,enabled)
                                VALUES (?, 'integration-test', 'https://example.org',
                                        '测试资料', now(), true)
                                """)) {
            statement.setObject(1, id);
            statement.executeUpdate();
        }
        return id;
    }

    private static void configureAudit(Connection connection) throws SQLException {
        try (PreparedStatement statement =
                connection.prepareStatement(
                        """
                        SELECT set_config('sf.request_id', ?, false),
                               set_config('sf.system_actor', 'integration-test', false),
                               set_config('sf.reason', '统计集成测试', false)
                        """)) {
            statement.setString(1, UUID.randomUUID().toString());
            statement.execute();
        }
    }

    private static UUID insertPublicWork(Connection connection, String type, int year, String title)
            throws SQLException {
        UUID recordId = UUID.randomUUID();
        UUID workId = UUID.randomUUID();
        String digest = UUID.randomUUID().toString().replace("-", "").repeat(2);
        try (PreparedStatement statement =
                connection.prepareStatement(
                        """
                        INSERT INTO source_record
                            (id,source_id,source_record_id,source_url,collected_at,last_seen_at,
                             license_note,raw_ref,digest)
                        VALUES (?,?,?,?,TIMESTAMPTZ '2026-12-25T00:00:00Z',
                                TIMESTAMPTZ '2026-12-25T00:00:00Z','测试资料',?,?)
                        """)) {
            statement.setObject(1, recordId);
            statement.setObject(2, sourceId);
            statement.setString(3, "record-" + recordId);
            statement.setString(4, "https://example.org/source/" + recordId);
            statement.setString(5, "test/source/" + recordId);
            statement.setString(6, digest);
            statement.executeUpdate();
        }
        try (PreparedStatement statement =
                connection.prepareStatement(
                        """
                        INSERT INTO achievement
                            (id,type,title,title_normalized,year,primary_source_id,
                             review_status,visibility)
                        VALUES (?,?,?,?,?,?,'reviewed','public')
                        """)) {
            statement.setObject(1, workId);
            statement.setString(2, type);
            statement.setString(3, title);
            statement.setString(4, title.toLowerCase(java.util.Locale.ROOT));
            statement.setInt(5, year);
            statement.setObject(6, recordId);
            statement.executeUpdate();
        }
        if (type.equals("paper")) {
            try (PreparedStatement statement =
                    connection.prepareStatement("INSERT INTO paper(achievement_id) VALUES (?)")) {
                statement.setObject(1, workId);
                statement.executeUpdate();
            }
        } else if (type.equals("patent")) {
            try (PreparedStatement statement =
                    connection.prepareStatement(
                            "INSERT INTO patent(achievement_id,country_code) VALUES (?, 'CN')")) {
                statement.setObject(1, workId);
                statement.executeUpdate();
            }
        } else if (type.equals("project")) {
            try (PreparedStatement statement =
                    connection.prepareStatement(
                            "INSERT INTO research_project(achievement_id,funder) VALUES (?, ?)")) {
                statement.setObject(1, workId);
                statement.setString(2, "测试资助方");
                statement.executeUpdate();
            }
        }
        try (PreparedStatement statement =
                connection.prepareStatement(
                        "INSERT INTO achievement_source(record_id,achievement_id) VALUES (?,?)")) {
            statement.setObject(1, recordId);
            statement.setObject(2, workId);
            statement.executeUpdate();
        }
        return workId;
    }

    private static void seedProjectWorks() throws Exception {
        try (Connection connection = dataSource.getConnection()) {
            connection.setAutoCommit(false);
            configureAudit(connection);
            for (int year : List.of(2021, 2024, 2024, 2025)) {
                insertPublicWork(connection, "project", year, "年度项目 " + year);
            }
            connection.commit();
        }
    }

    private static void insertCoverage(String scopeDigest, int year) throws SQLException {
        try (Connection connection = dataSource.getConnection();
                PreparedStatement statement =
                        connection.prepareStatement(
                                """
                                INSERT INTO annual_coverage
                                    (scope_digest,year,evidence_ref,verified_at)
                                VALUES (?,?,?,now())
                                """)) {
            statement.setString(1, scopeDigest);
            statement.setInt(2, year);
            statement.setString(3, "test/coverage/" + year);
            statement.executeUpdate();
        }
    }

    private static List<Long> coverageVersions(String scopeDigest) throws SQLException {
        try (Connection connection = dataSource.getConnection();
                PreparedStatement statement =
                        connection.prepareStatement(
                                """
                                SELECT data_version FROM annual_coverage
                                WHERE scope_digest=? ORDER BY data_version
                                """)) {
            statement.setString(1, scopeDigest);
            try (var resultSet = statement.executeQuery()) {
                List<Long> versions = new ArrayList<>();
                while (resultSet.next()) {
                    versions.add(resultSet.getLong(1));
                }
                return versions;
            }
        }
    }

    private static long currentPublicVersion() throws SQLException {
        try (Connection connection = dataSource.getConnection();
                PreparedStatement statement =
                        connection.prepareStatement(
                                "SELECT version FROM cache_epoch WHERE namespace='public'");
                var resultSet = statement.executeQuery()) {
            resultSet.next();
            return resultSet.getLong(1);
        }
    }
}
