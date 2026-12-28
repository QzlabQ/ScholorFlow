package org.scholarflow.common.testing;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.util.UUID;
import javax.sql.DataSource;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.test.util.TestPropertyValues;
import org.springframework.context.ConfigurableApplicationContext;
import org.testcontainers.containers.Container;
import org.testcontainers.postgresql.PostgreSQLContainer;
import org.testcontainers.utility.MountableFile;

public final class RoleDatabase implements AutoCloseable {
    public enum Role {
        WEB,
        WORKER
    }

    private final PostgreSQLContainer database =
            new PostgreSQLContainer("postgres:16.16")
                    .withDatabaseName("scholarflow_test")
                    .withPassword(UUID.randomUUID().toString());
    private final String webPassword = UUID.randomUUID().toString();
    private final String workerPassword = UUID.randomUUID().toString();

    public ConfigurableApplicationContext start(Class<?> application, Path storage, Role role)
            throws Exception {
        Path root = Path.of("").toAbsolutePath().normalize();
        while (root != null
                && !Files.isRegularFile(root.resolve("docs/构件设计/数据库设计/sql/01_schema.sql"))) {
            root = root.getParent();
        }
        if (root == null) {
            throw new IllegalStateException("Cannot locate the ScholarFlow database design SQL");
        }
        database.withEnv("SF_DB_WEB_USER", "sf_web_test")
                .withEnv("SF_DB_WORKER_USER", "sf_worker_test")
                .withEnv("WEB_PASSWORD", webPassword)
                .withEnv("WORKER_PASSWORD", workerPassword)
                .withCopyFileToContainer(
                        MountableFile.forHostPath(root.resolve("docs/构件设计/数据库设计/sql")),
                        "/tmp/design")
                .withCopyFileToContainer(
                        MountableFile.forHostPath(root.resolve("backend/db/permissions.sql")),
                        "/tmp/permissions.sql");
        database.start();
        Container.ExecResult setup =
                database.execInContainer(
                        "sh",
                        "-ec",
                        """
            psql -Xq -v ON_ERROR_STOP=1 -U "$POSTGRES_USER" -d "$POSTGRES_DB" <<'SQL'
            \\getenv web_password WEB_PASSWORD
            \\getenv worker_password WORKER_PASSWORD
            CREATE ROLE sf_web_test LOGIN PASSWORD :'web_password';
            CREATE ROLE sf_worker_test LOGIN PASSWORD :'worker_password';
            CREATE ROLE sf_migration_test;
            GRANT CREATE ON DATABASE scholarflow_test TO sf_migration_test;
            SET ROLE sf_migration_test;
            \\i /tmp/design/01_schema.sql
            \\i /tmp/design/02_rules.sql
            \\i /tmp/design/03_query.sql
            \\i /tmp/design/04_contract.sql
            \\i /tmp/design/05_accounts.sql
            \\i /tmp/design/06_cache_epoch.sql
            \\i /tmp/design/08_match_evidence.sql
            \\i /tmp/design/09_task_notice.sql
            \\i /tmp/permissions.sql
            SQL
            """);
        assertThat(setup.getExitCode()).as(setup.getStderr()).isZero();

        SpringApplication app = new SpringApplication(application);
        var properties =
                TestPropertyValues.of(
                        "SF_TEST_DB_URL=" + database.getJdbcUrl(),
                        "SF_TEST_STORAGE_ROOT=" + storage);
        var settings =
                switch (role) {
                    case WEB ->
                            properties.and(
                                    "SF_TEST_DB_WEB_PASSWORD=" + webPassword,
                                    "SF_TEST_REQUEST_HMAC_KEY=" + UUID.randomUUID());
                    case WORKER -> properties.and("SF_TEST_DB_WORKER_PASSWORD=" + workerPassword);
                };
        app.addInitializers(settings::applyTo);
        return app.run("--spring.profiles.active=test", "--server.port=0");
    }

    public Connection openConnection(Role role) throws SQLException {
        Connection connection =
                switch (role) {
                    case WEB ->
                            DriverManager.getConnection(
                                    database.getJdbcUrl(), "sf_web_test", webPassword);
                    case WORKER ->
                            DriverManager.getConnection(
                                    database.getJdbcUrl(), "sf_worker_test", workerPassword);
                };
        connection.setSchema("scholar");
        return connection;
    }

    /** 仅供隔离容器内的故障注入测试安装临时数据库触发器。 */
    public Connection openMigrationConnection() throws SQLException {
        Connection connection =
                DriverManager.getConnection(
                        database.getJdbcUrl(), database.getUsername(), database.getPassword());
        connection.setSchema("scholar");
        return connection;
    }

    public static void verifyRole(
            ConfigurableApplicationContext context,
            String role,
            String allowed,
            String... forbidden)
            throws SQLException {
        assertThat(context.getBeansOfType(DataSource.class)).hasSize(1);
        try (Connection connection = context.getBean(DataSource.class).getConnection();
                var statement = connection.createStatement()) {
            try (var result =
                    statement.executeQuery(
                            "SELECT current_user, current_schema, current_database()")) {
                assertThat(result.next()).isTrue();
                assertThat(result.getString(1)).isEqualTo(role);
                assertThat(result.getString(2)).isEqualTo("scholar");
                assertThat(result.getString(3)).isEqualTo("scholarflow_test");
            }
            statement.execute(allowed);
            for (String sql : forbidden) {
                assertThatThrownBy(() -> statement.execute(sql))
                        .as(sql)
                        .isInstanceOfSatisfying(
                                SQLException.class,
                                error -> assertThat(error.getSQLState()).isEqualTo("42501"));
            }
        }
    }

    @Override
    public void close() {
        database.close();
    }
}
