package org.scholarflow.worker.jobs;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.awaitility.Awaitility.await;
import static org.mockito.Mockito.*;

import java.io.DataOutputStream;
import java.io.File;
import java.net.URLClassLoader;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;
import org.scholarflow.collection.api.SourceRequests;
import org.scholarflow.collection.api.TaskLeases;
import org.scholarflow.collection.api.TaskLeases.Lease;
import org.scholarflow.collection.infrastructure.JdbcTaskLeases;
import org.scholarflow.common.api.AuditTrail;
import org.scholarflow.common.api.AuditWriteException;
import org.scholarflow.common.testing.RoleDatabase;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.dao.DataAccessException;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.datasource.SingleConnectionDataSource;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

@Timeout(90)
class TaskLeasesIT {
    private final RoleDatabase database = new RoleDatabase();
    private ConfigurableApplicationContext app;
    private SingleConnectionDataSource webConnection;
    private JdbcClient web;
    private JdbcClient worker;
    private TaskLeases leases;

    @BeforeEach
    void start(@TempDir Path storage) throws Exception {
        app =
                database.start(
                        org.scholarflow.worker.WorkerApplication.class,
                        storage,
                        RoleDatabase.Role.WORKER);
        webConnection =
                new SingleConnectionDataSource(
                        database.openConnection(RoleDatabase.Role.WEB), true);
        web = JdbcClient.create(webConnection);
        worker = app.getBean(JdbcClient.class);
        leases = app.getBean(TaskLeases.class);
    }

    @AfterEach
    void close() {
        if (webConnection != null) webConnection.destroy();
        if (app != null) app.close();
        database.close();
    }

    @Test
    void twoProcessesCompeteForOneSource() throws Exception {
        UUID source = source();
        UUID first = enqueue(source, -20);
        enqueue(source, -10);
        var process =
                new ProcessBuilder(
                                Path.of(System.getProperty("java.home"), "bin", "java").toString(),
                                "-cp",
                                contenderClasspath(),
                                LeaseContender.class.getName())
                        .redirectError(ProcessBuilder.Redirect.INHERIT)
                        .start();
        try (var input = new DataOutputStream(process.getOutputStream());
                var output = process.inputReader()) {
            var env = app.getEnvironment();
            input.writeUTF(env.getRequiredProperty("SF_TEST_DB_URL"));
            input.writeUTF("sf_worker_test");
            input.writeUTF(env.getRequiredProperty("SF_TEST_DB_WORKER_PASSWORD"));
            input.flush();
            assertThat(output.readLine()).isEqualTo("READY");
            input.writeBoolean(true);
            input.flush();
            boolean parentClaimed = leases.claim().isPresent();
            assertThat(process.waitFor(20, TimeUnit.SECONDS)).isTrue();
            assertThat(process.exitValue()).isZero();
            assertThat(output.readLine()).isEqualTo(parentClaimed ? "EMPTY" : "CLAIMED");
            assertThat(worker.sql("SELECT task_id FROM task_attempt").query(UUID.class).list())
                    .containsExactly(first);
            assertThat(leases.claim()).isEmpty();
        } finally {
            process.destroyForcibly();
        }
    }

    private static String contenderClasspath() throws Exception {
        var entries = new ArrayList<String>();
        for (ClassLoader loader = LeaseContender.class.getClassLoader();
                loader != null;
                loader = loader.getParent()) {
            if (loader instanceof URLClassLoader urls) {
                for (var url : urls.getURLs()) {
                    if ("file".equals(url.getProtocol())) {
                        entries.add(Path.of(url.toURI()).toString());
                    }
                }
            }
        }
        return entries.isEmpty()
                ? System.getProperty("java.class.path")
                : String.join(File.pathSeparator, entries);
    }

    @Test
    void respectsScheduleAndGlobalCapacity() {
        assertThat(app.getBeansOfType(CollectionJob.class)).isEmpty();
        enqueue(source(), 600);
        assertThat(leases.claim()).isEmpty();
        assertThat(worker.sql("SELECT count(*) FROM task_attempt").query(Integer.class).single())
                .isZero();
        UUID first = enqueue(source(), -30);
        UUID second = enqueue(source(), -20);
        UUID third = enqueue(source(), -10);
        var manager = app.getBean(PlatformTransactionManager.class);
        var audit = app.getBean(AuditTrail.class);
        var single = new JdbcTaskLeases(worker, manager, audit, 1);
        var one = single.claim().orElseThrow();
        assertThat(one.taskId()).isEqualTo(first);
        assertThat(single.claim()).isEmpty();
        assertThat(leases.claim().orElseThrow().taskId()).isEqualTo(second);
        assertThat(leases.claim()).isEmpty();
        worker.sql(
                        "UPDATE collection_task SET lease_until=clock_timestamp()+interval '10 seconds' WHERE id=?")
                .param(first)
                .update();
        assertThat(leases.renew(one)).isTrue();
        assertThat(
                        worker.sql(
                                        "SELECT lease_until>clock_timestamp()+interval '80 seconds' FROM collection_task WHERE id=?")
                                .param(first)
                                .query(Boolean.class)
                                .single())
                .isTrue();
        assertThat(leases.complete(one)).isTrue();
        assertThat(leases.claim().orElseThrow().taskId()).isEqualTo(third);
        assertThat(state(first)).isEqualTo("success");
        assertThatThrownBy(() -> new JdbcTaskLeases(worker, manager, audit, 3))
                .isInstanceOf(IllegalArgumentException.class);
    }

    // T-20：操作记录失败时，领取及触发器生成的尝试一起回滚。
    @Test
    void failedAuditRollsBackClaim() {
        UUID id = enqueue(source(), -1);
        var audit = mock(AuditTrail.class);
        when(audit.record(any(), any())).thenThrow(new AuditWriteException());
        var broken =
                new JdbcTaskLeases(worker, app.getBean(PlatformTransactionManager.class), audit, 2);
        assertThatThrownBy(broken::claim).isInstanceOf(AuditWriteException.class);
        assertThat(state(id)).isEqualTo("queued");
        assertThat(worker.sql("SELECT count(*) FROM task_attempt").query(Integer.class).single())
                .isZero();
        assertThat(leases.claim().orElseThrow().taskId()).isEqualTo(id);
        assertThat(
                        worker.sql("SELECT action FROM audit_log WHERE object_id=?")
                                .param(id)
                                .query(String.class)
                                .list())
                .containsExactly("claim");
    }

    // T-25：过期接手后，旧进程的续期、确认批次和完成任务都必须失败。
    @Test
    void expiredLeaseCannotSubmitAfterTakeover() {
        UUID id = enqueue(source(), -1);
        Lease old = leases.claim().orElseThrow();
        UUID batch = batch(old, 1, null, "page-2");
        confirm(old, batch);
        expire(old);
        assertThat(leases.renew(old)).isFalse();
        assertThat(leases.recoverOne()).isTrue();
        assertThat(leases.recoverOne()).isFalse();
        assertThat(state(id)).isEqualTo("retry");
        assertThat(leases.claim()).isEmpty();
        assertThat(
                        worker.sql(
                                        """
                SELECT retry_count=1 AND next_run_at >= failed_at+interval '30 seconds'
                 FROM collection_task WHERE id=?
                """)
                                .param(id)
                                .query(Boolean.class)
                                .single())
                .isTrue();
        makeDue(id);
        Lease next = leases.claim().orElseThrow();
        assertThat(next.leaseId()).isNotEqualTo(old.leaseId());
        assertThat(next.checkpoint()).isEqualTo("page-2");
        assertThat(leases.renew(old)).isFalse();
        assertThat(leases.complete(old)).isFalse();
        assertThat(leases.fail(old)).isFalse();
        var stale = new Lease(id, old.sourceId(), old.leaseId(), "page-2");
        var transaction = new TransactionTemplate(app.getBean(PlatformTransactionManager.class));
        assertThatThrownBy(
                        () ->
                                transaction.executeWithoutResult(
                                        status ->
                                                confirm(stale, batch(stale, 2, "page-2", "stale"))))
                .isInstanceOf(DataAccessException.class)
                .rootCause()
                .hasMessageContaining("CONFLICT");
        assertThat(
                        worker.sql("SELECT count(*) FROM processing_batch")
                                .query(Integer.class)
                                .single())
                .isOne();
        confirm(next, batch(next, 2, "page-2", "page-3"));
        assertThat(leases.complete(next)).isTrue();
        assertThat(
                        worker.sql(
                                        """
                SELECT start_position FROM task_attempt WHERE ended_at IS NOT NULL ORDER BY retry_count
                """)
                                .query(String.class)
                                .list())
                .containsExactly(null, "page-2");
    }

    // T-20：停止请求允许已经开始写入的批次结束，保留最后确认的位置。
    @Test
    void stopKeepsCommittedBatchAndPreventsNewWork() {
        UUID id = enqueue(source(), -1);
        Lease lease = leases.claim().orElseThrow();
        assertThatThrownBy(() -> leases.lockForBatch(lease, null))
                .isInstanceOf(IllegalStateException.class);
        var transaction = new TransactionTemplate(app.getBean(PlatformTransactionManager.class));
        web.sql("SET lock_timeout='150ms'").update();
        transaction.executeWithoutResult(
                status -> {
                    assertThat(leases.lockForBatch(lease, "wrong")).isFalse();
                    assertThat(leases.lockForBatch(lease, null)).isTrue();
                    UUID batch = batch(lease, 1, null, "saved");
                    // 独立的在线连接在写入期间等待任务锁。超时后按最新版本再次提交停止请求。
                    assertThatThrownBy(() -> stop(id))
                            .isInstanceOf(DataAccessException.class)
                            .rootCause()
                            .isInstanceOfSatisfying(
                                    java.sql.SQLException.class,
                                    error -> assertThat(error.getSQLState()).isEqualTo("55P03"));
                    confirm(lease, batch);
                });
        stop(id);
        assertThat(leases.active(lease)).isFalse();
        transaction.executeWithoutResult(
                status -> assertThat(leases.lockForBatch(lease, "saved")).isFalse());
        assertThat(leases.complete(lease)).isFalse();
        assertThat(state(id)).isEqualTo("stopped");
        assertThat(
                        worker.sql("SELECT checkpoint FROM collection_task")
                                .query(String.class)
                                .single())
                .isEqualTo("saved");
        assertThat(leases.claim()).isEmpty();
        UUID abandoned = enqueue(source(), -1);
        Lease abandonedLease = leases.claim().orElseThrow();
        stop(abandoned);
        expire(abandonedLease);
        assertThat(leases.recoverOne()).isTrue();
        assertThat(state(abandoned)).isEqualTo("stopped");
    }

    // T-25：领取前和执行中均检查许可与来源版本。
    @Test
    void revokedOrReplacedSourceCannotRun() {
        UUID source = source();
        UUID id = enqueue(source, -1);
        web.sql("UPDATE data_source SET config_version='2' WHERE id=?").param(source).update();
        assertThat(leases.claim()).isEmpty();
        assertThat(state(id)).isEqualTo("stopped");
        UUID running = enqueue(source, -1);
        Lease lease = leases.claim().orElseThrow();
        assertThat(leases.active(lease)).isTrue();
        web.sql("UPDATE data_source SET enabled=false,config_version='3' WHERE id=?")
                .param(source)
                .update();
        assertThat(leases.active(lease)).isFalse();
        assertThat(leases.renew(lease)).isFalse();
        assertThat(state(running)).isEqualTo("stopped");
        assertThat(worker.sql("SELECT error_code FROM task_attempt").query(String.class).single())
                .isEqualTo("SOURCE_NOT_APPROVED");
    }

    @Test
    void fourthInterruptionStopsAndKeepsAttempts() {
        UUID admin =
                web.sql(
                                """
            INSERT INTO user_account(login_name,credential_ref,roles)
            VALUES ('active_admin','active_admin','{admin}') RETURNING id
            """)
                        .query(UUID.class)
                        .single();
        web.sql(
                        """
            INSERT INTO user_account(login_name,credential_ref,roles,enabled)
            VALUES ('old_admin','old_admin','{admin}',false),('reader','reader','{researcher}',true)
            """)
                .update();
        UUID id = enqueue(source(), -1);
        for (int i = 0; i < 4; i++) {
            assertThat(
                            leases.fail(
                                    leases.claim().orElseThrow(),
                                    new TaskLeases.Failure(
                                            TaskLeases.FailureKind.TEMPORARY_SERVER, null)))
                    .isTrue();
            if (i < 3) makeDue(id);
        }
        assertThat(state(id)).isEqualTo("stopped");
        assertThat(
                        worker.sql(
                                        "SELECT retry_count FROM task_attempt WHERE ended_at IS NOT NULL ORDER BY retry_count")
                                .query(Integer.class)
                                .list())
                .containsExactly(0, 1, 2, 3);
        assertThat(
                        worker.sql(
                                        "SELECT last_error FROM collection_task WHERE id=? AND retry_count=3")
                                .param(id)
                                .query(String.class)
                                .single())
                .isNotBlank();
        assertThat(
                        web.sql(
                                        """
            SELECT recipient_id FROM notification_event WHERE target_id=? AND status='stopped'
            """)
                                .param(id)
                                .query(UUID.class)
                                .list())
                .containsExactly(admin);
    }

    @Test
    void retryAfterDelaysOtherTasksForTheSameSource() {
        UUID firstSource = source();
        UUID otherSource = source();
        UUID first = enqueue(firstSource, -30);
        UUID second = enqueue(firstSource, -20);
        enqueue(otherSource, -10);
        var requests = (SourceRequests) leases;
        Lease firstLease = leases.claim().orElseThrow();
        assertThat(firstLease.taskId()).isEqualTo(first);
        assertThat(requests.beforeRequest(firstLease)).isInstanceOf(SourceRequests.Ready.class);
        assertThat(requests.beforeRequest(firstLease)).isInstanceOf(SourceRequests.WaitUntil.class);
        var beforeFailure =
                worker.sql("SELECT clock_timestamp()")
                        .query((row, number) -> row.getTimestamp(1).toInstant())
                        .single();
        assertThat(
                        leases.fail(
                                firstLease,
                                new TaskLeases.Failure(TaskLeases.FailureKind.RATE_LIMITED, "90")))
                .isTrue();
        assertThat(
                        worker.sql(
                                        "SELECT next_run_at >= ?::timestamptz + interval '90 seconds' FROM collection_task WHERE id=?")
                                .params(beforeFailure.toString(), first)
                                .query(Boolean.class)
                                .single())
                .isTrue();
        Lease secondLease = leases.claim().orElseThrow();
        assertThat(secondLease.taskId()).isEqualTo(second);
        assertThat(requests.beforeRequest(secondLease))
                .isInstanceOf(SourceRequests.WaitUntil.class);
        Lease otherLease = leases.claim().orElseThrow();
        assertThat(otherLease.sourceId()).isEqualTo(otherSource);
        assertThat(requests.beforeRequest(otherLease)).isInstanceOf(SourceRequests.Ready.class);
        assertThat(
                        worker.sql(
                                        "SELECT count(*) FROM audit_log WHERE object_type='data_source' "
                                                + "AND object_id=? AND action='source_wait'")
                                .param(firstSource)
                                .query(Integer.class)
                                .single())
                .isOne();
    }

    @Test
    void outOfRangeRetryAfterFallsBackToTheNormalRateLimitWait() {
        UUID source = source();
        UUID task = enqueue(source, -1);
        Lease lease = leases.claim().orElseThrow();
        assertThat(
                        leases.fail(
                                lease,
                                new TaskLeases.Failure(
                                        TaskLeases.FailureKind.RATE_LIMITED, "10000000000000")))
                .isTrue();
        assertThat(state(task)).isEqualTo("retry");
        assertThat(
                        worker.sql(
                                        "SELECT next_run_at < clock_timestamp() + interval '5 minutes' "
                                                + "FROM collection_task WHERE id=?")
                                .param(task)
                                .query(Boolean.class)
                                .single())
                .isTrue();
        assertThat(
                        worker.sql(
                                        "SELECT count(*) FROM audit_log WHERE object_type='data_source' "
                                                + "AND object_id=? AND action='source_wait'")
                                .param(source)
                                .query(Integer.class)
                                .single())
                .isOne();
    }

    @Test
    void appliesSourceSpecificRequestInterval() {
        UUID source = source();
        web.sql("UPDATE data_source SET min_interval_ms=1500, config_version='2' WHERE id=?")
                .param(source)
                .update();
        enqueue(source, -1);
        Lease lease = leases.claim().orElseThrow();
        var requests = (SourceRequests) leases;
        assertThat(requests.beforeRequest(lease)).isInstanceOf(SourceRequests.Ready.class);
        var wait = (SourceRequests.WaitUntil) requests.beforeRequest(lease);
        var expected =
                worker.sql(
                                "SELECT max(created_at) + interval '1500 milliseconds' "
                                        + "FROM audit_log WHERE object_type='data_source' "
                                        + "AND object_id=? AND action='request_reserved'")
                        .param(source)
                        .query((row, number) -> row.getTimestamp(1).toInstant())
                        .single();
        assertThat(wait.at()).isEqualTo(expected);
    }

    @Test
    void waitsFromRequestCompletionRatherThanReservation() {
        UUID source = source();
        web.sql("UPDATE data_source SET min_interval_ms=1500, config_version='2' WHERE id=?")
                .param(source)
                .update();
        enqueue(source, -1);
        Lease lease = leases.claim().orElseThrow();
        var requests = (SourceRequests) leases;
        assertThat(requests.beforeRequest(lease)).isInstanceOf(SourceRequests.Ready.class);
        requests.afterRequest(lease);
        var wait = (SourceRequests.WaitUntil) requests.beforeRequest(lease);
        var expected =
                worker.sql(
                                "SELECT max(created_at) + interval '1500 milliseconds' "
                                        + "FROM audit_log WHERE object_type='data_source' "
                                        + "AND object_id=? AND action='request_completed'")
                        .param(source)
                        .query((row, number) -> row.getTimestamp(1).toInstant())
                        .single();
        assertThat(wait.at()).isEqualTo(expected);
    }

    @Test
    void revokedSourceCannotReserveAnotherRequest() {
        UUID source = source();
        enqueue(source, -1);
        Lease lease = leases.claim().orElseThrow();
        var requests = (SourceRequests) leases;
        web.sql("UPDATE data_source SET enabled=false, config_version='2' WHERE id=?")
                .param(source)
                .update();
        assertThat(requests.beforeRequest(lease)).isInstanceOf(SourceRequests.Stop.class);
        assertThat(
                        worker.sql(
                                        "SELECT count(*) FROM audit_log WHERE object_type='data_source' "
                                                + "AND object_id=? AND action='request_reserved'")
                                .param(source)
                                .query(Integer.class)
                                .single())
                .isZero();
    }

    private UUID source() {
        return web.sql(
                        """
                INSERT INTO data_source(source_name,endpoint,license_note,verified_at,enabled)
                VALUES (gen_random_uuid()::text,'https://source.invalid','模拟',now(),true) RETURNING id
                """)
                .query(UUID.class)
                .single();
    }

    private UUID enqueue(UUID source, int delay) {
        return web.sql(
                        """
                INSERT INTO collection_task(source_id,name,mode,scope,config_version,request_key,scheduled_at)
                SELECT id,'test','full','{"year_from":2020}',config_version,gen_random_uuid()::text,
                       clock_timestamp()+make_interval(secs=>?) FROM data_source WHERE id=? RETURNING id
                """)
                .params(delay, source)
                .query(UUID.class)
                .single();
    }

    private String state(UUID id) {
        return web.sql("SELECT state FROM collection_task WHERE id=?")
                .param(id)
                .query(String.class)
                .single();
    }

    private void makeDue(UUID id) {
        worker.sql(
                        "UPDATE collection_task SET next_run_at=clock_timestamp() WHERE id=? AND state='retry'")
                .param(id)
                .update();
    }

    private void expire(Lease lease) {
        worker.sql(
                        "UPDATE collection_task SET lease_until=clock_timestamp()+interval '150 milliseconds' WHERE id=?")
                .param(lease.taskId())
                .update();
        await().atMost(Duration.ofSeconds(5))
                .until(
                        () ->
                                worker.sql(
                                                "SELECT lease_until<=clock_timestamp() FROM collection_task WHERE id=?")
                                        .param(lease.taskId())
                                        .query(Boolean.class)
                                        .single());
    }

    private void stop(UUID id) {
        web.sql(
                        """
                WITH actor AS (
                  INSERT INTO user_account(login_name,credential_ref,roles)
                  VALUES (gen_random_uuid()::text,'test','{collector}') RETURNING id
                )
                SELECT control_task(t.id,t.version,a.id,'stop',gen_random_uuid())
                  FROM collection_task t CROSS JOIN actor a WHERE t.id=?
                """)
                .param(id)
                .query(Long.class)
                .single();
    }

    private UUID batch(Lease lease, int number, String start, String next) {
        return worker.sql(
                        """
                INSERT INTO processing_batch(task_id,source_id,batch_no,start_position,next_position)
                VALUES (?,?,?,?,?) RETURNING id
                """)
                .params(lease.taskId(), lease.sourceId(), number, start, next)
                .query(UUID.class)
                .single();
    }

    private void confirm(Lease lease, UUID batch) {
        worker.sql("SELECT confirm_batch(?,?,?,?)")
                .params(lease.taskId(), lease.leaseId(), batch, lease.checkpoint())
                .query((row, n) -> true)
                .single();
    }
}
