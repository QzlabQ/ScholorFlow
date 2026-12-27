package org.scholarflow.worker;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.nio.file.Path;
import java.sql.SQLException;
import javax.sql.DataSource;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.scholarflow.common.api.ObjectStorage;
import org.scholarflow.common.testing.RoleDatabase;
import org.scholarflow.search.api.SearchReader;
import org.scholarflow.search.api.SearchWriter;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.scheduling.annotation.ScheduledAnnotationBeanPostProcessor;

class WorkerApplicationTest {
    @Test
    void startsWithoutHttpServer(@TempDir Path storage) throws Exception {
        try (RoleDatabase database = new RoleDatabase();
                ConfigurableApplicationContext context =
                        database.start(
                                WorkerApplication.class, storage, RoleDatabase.Role.WORKER)) {
            assertThat(context.isActive()).isTrue();
            assertThat(context.getBeansOfType(SearchWriter.class)).hasSize(1);
            assertThat(context.getBeansOfType(SearchReader.class)).isEmpty();
            assertThat(
                            org.slf4j.LoggerFactory.getLogger(
                                            "com.obs.services.internal.RestStorageService")
                                    .isWarnEnabled())
                    .isFalse();
            assertThat(context.getBeansOfType(ObjectStorage.class))
                    .containsOnlyKeys("sourceStorage");
            assertThat(context.getEnvironment().getProperty("local.server.port")).isNull();
            RoleDatabase.verifyRole(
                    context,
                    "sf_worker_test",
                    "UPDATE index_task SET attempts = 0 WHERE false",
                    "SELECT * FROM account_credential LIMIT 0",
                    "SELECT * FROM claim_attachment LIMIT 0",
                    "SELECT * FROM access_session LIMIT 0",
                    "SELECT roles FROM user_account LIMIT 0",
                    "UPDATE notification_event SET read_at = now() WHERE false",
                    "UPDATE data_source SET enabled = false WHERE false",
                    "UPDATE data_source SET min_interval_ms = 1000 WHERE false",
                    "INSERT INTO delivery_attempt(requested_by) SELECT NULL::uuid WHERE false",
                    "SELECT decide_claim(null,null,null,null,null,null)",
                    "CREATE TABLE forbidden(id int)");
            assertThat(context.getBeansOfType(ScheduledAnnotationBeanPostProcessor.class))
                    .hasSize(1);
        }
    }

    @Test
    void locksSourceUntilTransactionEnds(@TempDir Path storage) throws Exception {
        try (RoleDatabase database = new RoleDatabase();
                var context =
                        database.start(WorkerApplication.class, storage, RoleDatabase.Role.WORKER);
                var web = database.openConnection(RoleDatabase.Role.WEB);
                var setup = web.createStatement();
                var worker = context.getBean(DataSource.class).getConnection();
                var query = worker.createStatement()) {
            setup.executeUpdate(
                    """
                    INSERT INTO data_source(source_name,endpoint,license_note,verified_at,enabled,min_interval_ms)
                    VALUES ('sample','https://example.org','test',now(),true,1500)
                    """);
            worker.setAutoCommit(false);
            String source =
                    "SELECT enabled,config_version,min_interval_ms FROM data_source WHERE source_name='sample'";
            try (var row = query.executeQuery(source + " FOR UPDATE")) {
                assertThat(row.next()).isTrue();
                assertThat(row.getBoolean("enabled")).isTrue();
                assertThat(row.getString("config_version")).isEqualTo("1");
                assertThat(row.getInt("min_interval_ms")).isEqualTo(1500);
            }
            assertThatThrownBy(() -> setup.execute(source + " FOR UPDATE NOWAIT"))
                    .isInstanceOfSatisfying(
                            SQLException.class,
                            e -> assertThat(e.getSQLState()).isEqualTo("55P03"));
            worker.rollback();
            assertThat(setup.execute(source + " FOR UPDATE NOWAIT")).isTrue();
            assertThat(query.execute(source + " FOR SHARE")).isTrue();
            worker.commit();
            assertThatThrownBy(
                            () ->
                                    query.executeUpdate(
                                            "UPDATE data_source SET id=gen_random_uuid()"))
                    .isInstanceOfSatisfying(
                            SQLException.class,
                            e -> assertThat(e.getSQLState()).isEqualTo("23514"));
            worker.rollback();
        }
    }

    @Test
    void retriesFailedDeliveryAndKeepsHistory(@TempDir Path storage) throws Exception {
        try (RoleDatabase database = new RoleDatabase();
                var context =
                        database.start(WorkerApplication.class, storage, RoleDatabase.Role.WORKER);
                var web = database.openConnection(RoleDatabase.Role.WEB);
                var setup = web.createStatement();
                var worker = context.getBean(DataSource.class).getConnection();
                var query = worker.createStatement()) {
            setup.execute(
                    """
                    WITH recipient AS (
                        INSERT INTO user_account(login_name,credential_ref) VALUES ('recipient','ref') RETURNING id
                    ), audit AS (
                        INSERT INTO audit_log(request_id,object_type,object_id,operator_id,action,reason)
                        SELECT gen_random_uuid(),'claim',gen_random_uuid(),id,'withdraw','test' FROM recipient
                        RETURNING id,operator_id,object_id
                    ), notice AS (
                        INSERT INTO notification_event(audit_id,recipient_id,target_id,status)
                        SELECT id,operator_id,object_id,'withdrawn' FROM audit RETURNING id
                    )
                    INSERT INTO delivery_attempt(event_id,channel,attempt_no,state)
                    SELECT id,'email',1,'pending' FROM notice
                    """);
            assertThat(
                            query.executeUpdate(
                                    """
                    UPDATE delivery_attempt SET state='failed',attempted_at=now(),error_code='TIMEOUT'
                    WHERE attempt_no=1
                    """))
                    .isOne();
            String retry =
                    """
                    INSERT INTO delivery_attempt(event_id,channel,attempt_no,state)
                    SELECT event_id,channel,attempt_no+1,'pending' FROM delivery_attempt WHERE attempt_no=
                    """;
            assertThat(query.executeUpdate(retry + "1")).isOne();
            assertThat(
                            query.executeUpdate(
                                    """
                    UPDATE delivery_attempt SET state='sent',attempted_at=now() WHERE attempt_no=2
                    """))
                    .isOne();
            assertThatThrownBy(() -> query.executeUpdate(retry + "2"))
                    .isInstanceOfSatisfying(
                            SQLException.class,
                            e -> assertThat(e.getSQLState()).isEqualTo("23514"));
            try (var rows =
                    setup.executeQuery(
                            "SELECT state,error_code FROM delivery_attempt ORDER BY attempt_no")) {
                assertThat(rows.next()).isTrue();
                assertThat(rows.getString("state")).isEqualTo("failed");
                assertThat(rows.getString("error_code")).isEqualTo("TIMEOUT");
                assertThat(rows.next()).isTrue();
                assertThat(rows.getString("state")).isEqualTo("sent");
                assertThat(rows.next()).isFalse();
            }
        }
    }
}
