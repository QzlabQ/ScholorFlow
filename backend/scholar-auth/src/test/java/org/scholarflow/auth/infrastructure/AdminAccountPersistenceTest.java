package org.scholarflow.auth.infrastructure;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.scholarflow.auth.api.Account;
import org.scholarflow.auth.api.Accounts;
import org.scholarflow.auth.api.AdminAccountDraft;
import org.scholarflow.auth.api.AdminAccountException;
import org.scholarflow.auth.api.AdminAccounts;
import org.scholarflow.auth.config.AccountConfiguration;
import org.scholarflow.auth.config.AdminAccountConfiguration;
import org.scholarflow.common.api.AuditTrail;
import org.scholarflow.common.api.Operator;
import org.scholarflow.common.api.RequestContext;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.jdbc.support.JdbcTransactionManager;
import org.testcontainers.postgresql.PostgreSQLContainer;

/** AUTH-06：在独立 PostgreSQL 实例验证后台账号存储与管理配置。 */
class AdminAccountPersistenceTest {
    private static final PostgreSQLContainer DATABASE =
            new PostgreSQLContainer("postgres:16.16")
                    .withDatabaseName("scholarflow_test")
                    .withPassword(UUID.randomUUID().toString());
    private static JdbcClient jdbc;
    private static Accounts accounts;
    private static AdminAccounts adminAccounts;
    private static AnnotationConfigApplicationContext context;

    @BeforeAll
    static void setup() throws Exception {
        String localUrl = System.getenv("SF_AUTH_TEST_JDBC_URL");
        DriverManagerDataSource dataSource;
        if (localUrl == null) {
            DATABASE.start();
            dataSource =
                    new DriverManagerDataSource(
                            DATABASE.getJdbcUrl(), DATABASE.getUsername(), DATABASE.getPassword());
        } else {
            if (!localUrl.matches(
                    "jdbc:postgresql://127\\.0\\.0\\.1:[0-9]+/scholarflow_auth_test")) {
                throw new IllegalArgumentException("SF_AUTH_TEST_JDBC_URL");
            }
            dataSource =
                    new DriverManagerDataSource(
                            localUrl,
                            System.getenv("SF_AUTH_TEST_DB_USER"),
                            System.getenv("SF_AUTH_TEST_DB_PASSWORD"));
        }
        try (var connection = dataSource.getConnection();
                var statement = connection.createStatement()) {
            connection.setAutoCommit(false);
            Path migrations =
                    Path.of(
                                    AdminAccountPersistenceTest.class
                                            .getProtectionDomain()
                                            .getCodeSource()
                                            .getLocation()
                                            .toURI())
                            .getParent()
                            .getParent()
                            .getParent()
                            .resolve("db/migration");
            for (String file :
                    new String[] {
                        "V001__initial_schema.sql",
                        "V002__business_rules.sql",
                        "V003__queries.sql",
                        "V004__api_contract.sql",
                        "V005__accounts.sql",
                        "V006__cache_epoch.sql",
                        "V007__session_revocation_clock.sql"
                    }) {
                statement.execute(Files.readString(migrations.resolve(file)));
                connection.commit();
            }
        }
        jdbc = JdbcClient.create(dataSource);
        var manager = new JdbcTransactionManager(dataSource);
        AuditTrail audit =
                new AuditTrail() {
                    @Override
                    public void prepareAchievement(Context context) {}

                    @Override
                    public UUID record(Context context, Action action) {
                        return UUID.randomUUID();
                    }

                    @Override
                    public UUID recordChange(Context context, Action action, Change change) {
                        return UUID.randomUUID();
                    }
                };
        context = new AnnotationConfigApplicationContext();
        context.registerBean(javax.sql.DataSource.class, () -> dataSource);
        context.registerBean(
                org.springframework.transaction.PlatformTransactionManager.class, () -> manager);
        context.registerBean(AuditTrail.class, () -> audit);
        context.register(AccountConfiguration.class, AdminAccountConfiguration.class);
        context.refresh();
        accounts = context.getBean(Accounts.class);
        adminAccounts = context.getBean(AdminAccounts.class);
    }

    @AfterAll
    static void stop() {
        if (context != null) {
            context.close();
        }
        DATABASE.close();
    }

    @Test
    void persistsFiltersUpdatesAndResetsAccountsWithLegacyFallback() {
        Account admin = accounts.createResearcher("admin_persist", "CorrectHorse1!");
        jdbc.sql("UPDATE scholar.user_account SET roles = ARRAY['admin']::text[] WHERE id = ?")
                .param(admin.id())
                .update();
        RequestContext ctx =
                new RequestContext(
                        UUID.randomUUID(), "1.0", Optional.of(new Operator.Human(admin.id())));

        var created =
                adminAccounts.create(
                        ctx,
                        new AdminAccountDraft(
                                " Staff_Persist ",
                                "StaffSecret#2026",
                                "持久化审核员",
                                "persist@example.edu",
                                "测试研究所",
                                Set.of(Account.Role.reviewer, Account.Role.collector)));
        assertThat(created.loginName()).isEqualTo("staff_persist");
        assertThat(created.version()).isEqualTo(1L);

        assertThatThrownBy(
                        () ->
                                adminAccounts.create(
                                        ctx,
                                        new AdminAccountDraft(
                                                "STAFF_PERSIST",
                                                "StaffSecret#2026",
                                                null,
                                                null,
                                                null,
                                                Set.of(Account.Role.researcher))))
                .isInstanceOf(AdminAccountException.class)
                .extracting(e -> ((AdminAccountException) e).kind())
                .isEqualTo(AdminAccountException.Kind.CONFLICT);

        var page = adminAccounts.list(ctx, "持久化", true, 1, 20);
        assertThat(page.total()).isEqualTo(1L);
        assertThat(page.items()).extracting("id").containsExactly(created.id());
        assertThat(adminAccounts.list(ctx, "%_\\", true, 1, 20).total()).isZero();
        assertThat(adminAccounts.list(ctx, null, null, 10, 20).items()).isEmpty();
        assertThat(adminAccounts.get(ctx, created.id()).displayName()).isEqualTo("持久化审核员");

        var disabled = adminAccounts.updateAccess(ctx, created.id(), 1L, null, false);
        assertThat(disabled.enabled()).isFalse();
        assertThat(disabled.version()).isEqualTo(2L);

        var reEnabled =
                adminAccounts.updateAccess(
                        ctx, created.id(), 2L, Set.of(Account.Role.researcher), true);
        assertThat(reEnabled.enabled()).isTrue();
        assertThat(reEnabled.roles()).containsExactly(Account.Role.researcher);

        var reset =
                adminAccounts.resetPassword(
                        ctx, created.id(), reEnabled.version(), "ResetPersist#2026");
        assertThat(reset.version()).isEqualTo(reEnabled.version() + 1L);
        assertThat(accounts.verify("staff_persist", "ResetPersist#2026")).isPresent();

        UUID legacyId =
                jdbc.sql(
                                "INSERT INTO scholar.user_account(login_name, credential_ref, roles) "
                                        + "VALUES ('legacy_persist', 'legacy-persist-ref', ARRAY['researcher']) RETURNING id")
                        .query(UUID.class)
                        .single();
        var legacyReset = adminAccounts.resetPassword(ctx, legacyId, 1L, "LegacyPersist#2026");
        assertThat(legacyReset.version()).isEqualTo(2L);
        assertThat(accounts.verify("legacy_persist", "LegacyPersist#2026")).isPresent();
    }
}
