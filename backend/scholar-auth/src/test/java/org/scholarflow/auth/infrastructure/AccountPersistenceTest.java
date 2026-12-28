package org.scholarflow.auth.infrastructure;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.scholarflow.auth.api.Account;
import org.scholarflow.auth.api.AccountProfiles;
import org.scholarflow.auth.api.Accounts;
import org.scholarflow.auth.api.AuthenticatedSession;
import org.scholarflow.auth.api.LoginNameTakenException;
import org.scholarflow.auth.api.ResearcherProfile;
import org.scholarflow.auth.api.Sessions;
import org.scholarflow.auth.api.UnauthenticatedException;
import org.scholarflow.auth.application.AccountService;
import org.scholarflow.auth.application.Passwords;
import org.scholarflow.auth.config.AccountConfiguration;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.jdbc.support.JdbcTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.testcontainers.postgresql.PostgreSQLContainer;

/** AUTH-01：UC-07、T-31 重名拒绝及 T-36 凭据隔离的持久化部分。 */
class AccountPersistenceTest {
    private static final PostgreSQLContainer DATABASE =
            new PostgreSQLContainer("postgres:16.16")
                    .withDatabaseName("scholarflow_test")
                    .withPassword(UUID.randomUUID().toString());
    private static JdbcClient jdbc;
    private static Accounts accounts;
    private static Sessions sessions;
    private static TransactionTemplate transaction;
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
            // 仅允许专用本机空库；已有结构会在迁移第一步报错，测试不删除已有数据。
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
                                    AccountPersistenceTest.class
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
        transaction = new TransactionTemplate(manager);
        context = new AnnotationConfigApplicationContext();
        context.registerBean(javax.sql.DataSource.class, () -> dataSource);
        context.registerBean(
                org.springframework.transaction.PlatformTransactionManager.class, () -> manager);
        context.register(AccountConfiguration.class);
        context.refresh();
        accounts = context.getBean(Accounts.class);
        sessions = context.getBean(Sessions.class);
    }

    @AfterAll
    static void stop() {
        if (context != null) {
            context.close();
        }
        DATABASE.close();
    }

    @Test
    void savesNormalizedAccountAndVerifiesPasswordWithoutExposingHash() {
        String name = name();
        Account account =
                accounts.createResearcher(
                        "  " + name.toUpperCase(java.util.Locale.ROOT) + "  ", "example-password");
        assertThat(account.loginName()).isEqualTo(name);
        assertThat(account.displayName()).isEqualTo(name);
        assertThat(account.roles()).isEqualTo(Set.of(Account.Role.researcher));
        assertThat(accounts.findById(account.id())).contains(account);
        assertThat(accounts.findByLoginName(" " + name + " ")).contains(account);
        assertThat(accounts.isLoginNameTaken(name)).isTrue();
        assertThat(accounts.verify(name, "example-password")).contains(account);
        assertThat(accounts.verify(name, "incorrect-password")).isEmpty();
        assertThat(accounts.verify("unknown", "example-password")).isEmpty();
        assertThat(accounts.findById(UUID.randomUUID())).isEmpty();
        assertThat(accounts.isLoginNameTaken("unknown")).isFalse();
        jdbc.sql("UPDATE scholar.user_account SET enabled=false WHERE id=?")
                .param(account.id())
                .update();
        assertThat(accounts.verify(name, "example-password")).isEmpty();
    }

    @Test
    void duplicateNameLeavesOriginalPasswordAndCredentialUnchanged() {
        String name = name();
        Account original = accounts.createResearcher(name, "original-password");
        assertThatThrownBy(
                        () ->
                                accounts.createResearcher(
                                        " " + name.toUpperCase(java.util.Locale.ROOT),
                                        "different-password"))
                .isInstanceOf(LoginNameTakenException.class);
        assertThat(accounts.findById(original.id())).contains(original);
        assertThat(accounts.verify(name, "original-password")).contains(original);
        assertThat(accounts.verify(name, "different-password")).isEmpty();
    }

    @Test
    void credentialFailureRollsBackAccountInsert() {
        String name = name();
        Passwords invalid =
                new Passwords() {
                    public String encode(String value) {
                        return "not-an-argon2-hash";
                    }

                    public boolean matches(String value, String encoded) {
                        return false;
                    }
                };
        var service = new AccountService(new JdbcAccountStore(jdbc), invalid, transaction);
        assertThatThrownBy(() -> service.createResearcher(name, "example-password"))
                .isInstanceOf(DataIntegrityViolationException.class);
        assertThat(accounts.findByLoginName(name)).isEmpty();
    }

    @Test
    void failedFirstSessionRollsBackNewCredentialsAndAccount() {
        // T-31：在独立测试库中仅禁止新的会话写入，验证认证服务自身的事务。
        String name = name();
        jdbc.sql(
                        "ALTER TABLE scholar.access_session ADD CONSTRAINT test_no_session CHECK (false) NOT VALID")
                .update();
        try {
            assertThatThrownBy(
                            () ->
                                    sessions.register(
                                            name,
                                            "example-password",
                                            new ResearcherProfile(null, null, null),
                                            false))
                    .isInstanceOf(DataIntegrityViolationException.class);
            assertThat(accounts.findByLoginName(name)).isEmpty();
        } finally {
            jdbc.sql("ALTER TABLE scholar.access_session DROP CONSTRAINT test_no_session").update();
        }
    }

    @Test
    void joinsOuterRegistrationTransaction() {
        String name = name();
        UUID id =
                transaction.execute(
                        status -> {
                            var account = accounts.createResearcher(name, "example-password");
                            status.setRollbackOnly();
                            return account.id();
                        });
        assertThat(accounts.findById(id)).isEmpty();
        assertThat(
                        jdbc.sql(
                                        "SELECT count(*) FROM scholar.account_credential WHERE account_id=?")
                                .param(id)
                                .query(Integer.class)
                                .single())
                .isZero();
    }

    @Test
    void databaseRejectsMismatchedCredentialReference() {
        UUID id = UUID.randomUUID();
        jdbc.sql(
                        "INSERT INTO scholar.user_account(id,login_name,credential_ref) VALUES (?,?,'expected')")
                .param(id)
                .param(name())
                .update();
        assertThatThrownBy(
                        () ->
                                jdbc.sql(
                                                """
                INSERT INTO scholar.account_credential(account_id,credential_ref,password_hash)
                VALUES (?, 'mismatch', '$argon2id$test')
                """)
                                        .param(id)
                                        .update())
                .isInstanceOf(DataIntegrityViolationException.class);
    }

    @Test
    void sessionCookieIsResolvedFromDigestAndCanBeRevoked() throws Exception {
        String name = name();
        Account account = accounts.createResearcher(name, "example-password");
        var grant = sessions.login(name, "example-password", false);
        assertThat(sessions.resolve(grant.token())).isPresent();
        String digest =
                java.util.HexFormat.of()
                        .formatHex(
                                java.security.MessageDigest.getInstance("SHA-256")
                                        .digest(
                                                grant.token()
                                                        .getBytes(
                                                                java.nio.charset.StandardCharsets
                                                                        .UTF_8)));
        assertThat(
                        jdbc.sql(
                                        "SELECT token_digest FROM scholar.access_session WHERE account_id=?")
                                .param(account.id())
                                .query(String.class)
                                .single())
                .isEqualTo(digest)
                .doesNotContain(grant.token());
        sessions.logout(grant.token());
        assertThat(sessions.resolve(grant.token())).isEmpty();
    }

    @Test
    void immediatelyRevokesCurrentAndAllDeviceSessions() {
        String name = name();
        Account account = accounts.createResearcher(name, "example-password");
        var current = sessions.login(name, "example-password", false);
        var otherDevice = sessions.login(name, "example-password", false);

        sessions.logout(current.token());
        assertThat(sessions.resolve(current.token())).isEmpty();
        assertThat(sessions.resolve(otherDevice.token())).isPresent();

        sessions.logoutAll(account.id());
        assertThat(sessions.resolve(otherDevice.token())).isEmpty();
        assertThat(
                        jdbc.sql(
                                        "SELECT bool_and(revoked_at >= issued_at) FROM scholar.access_session WHERE account_id=?")
                                .param(account.id())
                                .query(Boolean.class)
                                .single())
                .isTrue();
    }

    @Test
    void accountDisableRevokesSessionsWhenApplicationClockIsAhead() {
        String name = name();
        Account account = accounts.createResearcher(name, "example-password");
        var grant = sessions.login(name, "example-password", false);
        moveSessionIssueIntoFuture(account.id());

        jdbc.sql("UPDATE scholar.user_account SET enabled=false WHERE id=?")
                .param(account.id())
                .update();

        assertRevokedAfterIssue(account.id());
        assertThat(sessions.resolve(grant.token())).isEmpty();

        jdbc.sql("UPDATE scholar.user_account SET enabled=true WHERE id=?")
                .param(account.id())
                .update();

        assertThat(sessions.resolve(grant.token())).isEmpty();
        var newGrant = sessions.login(name, "example-password", false);
        assertThat(sessions.resolve(newGrant.token())).isPresent();
    }

    @Test
    void roleChangeRevokesSessionsWhenApplicationClockIsAhead() {
        String name = name();
        Account account = accounts.createResearcher(name, "example-password");
        var grant = sessions.login(name, "example-password", false);
        moveSessionIssueIntoFuture(account.id());

        jdbc.sql("UPDATE scholar.user_account SET roles=ARRAY['researcher','reviewer'] WHERE id=?")
                .param(account.id())
                .update();

        assertRevokedAfterIssue(account.id());
        assertThat(sessions.resolve(grant.token())).isEmpty();
    }

    @Test
    void passwordChangeRevokesSessionsWhenApplicationClockIsAhead() {
        String name = name();
        Account account = accounts.createResearcher(name, "example-password");
        var grant = sessions.login(name, "example-password", false);
        moveSessionIssueIntoFuture(account.id());

        jdbc.sql("UPDATE scholar.account_credential SET password_hash=? WHERE account_id=?")
                .param("$argon2id$test-password-change")
                .param(account.id())
                .update();

        assertRevokedAfterIssue(account.id());
        assertThat(sessions.resolve(grant.token())).isEmpty();
    }

    private static void moveSessionIssueIntoFuture(UUID accountId) {
        jdbc.sql(
                        "UPDATE scholar.access_session SET issued_at=clock_timestamp()+interval '1 second' "
                                + "WHERE account_id=? AND revoked_at IS NULL")
                .param(accountId)
                .update();
    }

    private static void assertRevokedAfterIssue(UUID accountId) {
        assertThat(
                        jdbc.sql(
                                        "SELECT bool_and(revoked_at IS NOT NULL AND revoked_at >= issued_at) "
                                                + "FROM scholar.access_session WHERE account_id=?")
                                .param(accountId)
                                .query(Boolean.class)
                                .single())
                .isTrue();
    }

    @Test
    void profileWritesAndRevocationsJoinTheCallerTransaction() {
        // T-33、T-36：确认触发器更新版本和会话，外层回滚后原密码与会话仍然有效。
        var profiles = context.getBean(AccountProfiles.class);
        String login = name();
        String oldPassword = UUID.randomUUID().toString();
        String replacement = UUID.randomUUID().toString();
        var account = accounts.createResearcher(login, oldPassword);
        var grant = sessions.login(login, oldPassword, false);
        var session = sessions.resolve(grant.token()).orElseThrow();
        var prepared = profiles.preparePassword(session, oldPassword, replacement);
        assertThat(prepared.toString()).doesNotContain(oldPassword, replacement, "argon2");
        transaction.executeWithoutResult(
                status -> {
                    assertThat(profiles.lockVersion(session)).isOne();
                    var updated =
                            profiles.updateProfile(
                                    session,
                                    Map.of(
                                            AccountProfiles.Field.display_name,
                                            "新昵称",
                                            AccountProfiles.Field.email,
                                            "profile@example.org",
                                            AccountProfiles.Field.institution_name,
                                            "自述单位"));
                    assertThat(updated.account().displayName()).isEqualTo("新昵称");
                    assertThat(updated.email()).isEqualTo("profile@example.org");
                    assertThat(updated.institutionName()).isEqualTo("自述单位");
                    assertThat(updated.toString()).doesNotContain("profile@example.org", "自述单位");
                    assertThat(profiles.lockVersion(session)).isEqualTo(2);
                    assertThat(profiles.changePassword(session, prepared)).isEqualTo(3);
                    assertThat(sessions.resolve(grant.token())).isEmpty();
                    assertThat(accounts.verify(login, replacement)).isPresent();
                    status.setRollbackOnly();
                });
        assertThat(profiles.getProfile(session).account()).isEqualTo(account);
        assertThat(profiles.getProfile(session).email()).isNull();
        assertThat(accounts.verify(login, oldPassword)).contains(account);
        assertThat(accounts.verify(login, replacement)).isEmpty();
    }

    @Test
    void refusesMismatchedOrRevokedSessionOnProfileReadAndLock() {
        var profiles = context.getBean(AccountProfiles.class);
        var password = UUID.randomUUID().toString();
        var first = accounts.createResearcher(name(), password);
        var other = accounts.createResearcher(name(), password);
        var grant = sessions.login(first.loginName(), password, false);
        var session = sessions.resolve(grant.token()).orElseThrow();
        var mismatch = new AuthenticatedSession(session.id(), other, session.expiresAt(), null);
        var prepared = profiles.preparePassword(session, password, UUID.randomUUID().toString());
        assertThatThrownBy(
                        () ->
                                transaction.execute(
                                        status -> profiles.changePassword(mismatch, prepared)))
                .isInstanceOf(UnauthenticatedException.class);
        assertThatThrownBy(() -> profiles.getProfile(mismatch))
                .isInstanceOf(UnauthenticatedException.class);
        sessions.logout(grant.token());
        assertThatThrownBy(() -> transaction.execute(status -> profiles.lockVersion(session)))
                .isInstanceOf(UnauthenticatedException.class);
        assertThatThrownBy(
                        () ->
                                transaction.execute(
                                        status ->
                                                profiles.updateProfile(
                                                        session,
                                                        Map.of(
                                                                AccountProfiles.Field.display_name,
                                                                "不可写入"))))
                .isInstanceOf(UnauthenticatedException.class);
        assertThatThrownBy(
                        () ->
                                transaction.execute(
                                        status -> profiles.changePassword(session, prepared)))
                .isInstanceOf(UnauthenticatedException.class);
        assertThat(accounts.verify(first.loginName(), password)).contains(first);
    }

    @Test
    void concurrentDuplicateCreatesExactlyOneAccountAndCredential() throws Exception {
        String name = name();
        CountDownLatch start = new CountDownLatch(1);
        Callable<Boolean> create =
                () -> {
                    assertThat(start.await(10, TimeUnit.SECONDS)).isTrue();
                    try {
                        accounts.createResearcher(name, "example-password");
                        return true;
                    } catch (LoginNameTakenException expected) {
                        return false;
                    }
                };
        try (var executor = Executors.newFixedThreadPool(2)) {
            var first = executor.submit(create);
            var second = executor.submit(create);
            start.countDown();
            assertThat(first.get(30, TimeUnit.SECONDS) ^ second.get(30, TimeUnit.SECONDS)).isTrue();
        }
        assertThat(
                        jdbc.sql(
                                        """
                SELECT count(*) FROM scholar.user_account a JOIN scholar.account_credential c
                ON c.account_id=a.id AND c.credential_ref=a.credential_ref WHERE a.login_name=?
                """)
                                .param(name)
                                .query(Integer.class)
                                .single())
                .isEqualTo(1);
    }

    private static String name() {
        return "u_" + UUID.randomUUID().toString().replace("-", "").substring(0, 24);
    }
}
