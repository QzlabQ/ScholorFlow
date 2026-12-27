package org.scholarflow.worker.jobs;

import static org.assertj.core.api.Assertions.assertThat;

import java.nio.file.Path;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.*;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.io.TempDir;
import org.scholarflow.common.testing.RoleDatabase;
import org.scholarflow.notification.api.DeliveryQueue;
import org.scholarflow.notification.api.DeliveryQueue.Result;
import org.scholarflow.notification.api.NotificationRegistry;
import org.scholarflow.notification.api.NotificationRegistry.Message;
import org.scholarflow.notification.api.NotificationRegistry.Status;
import org.scholarflow.worker.WorkerApplication;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.datasource.SingleConnectionDataSource;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/** MSG-03，T-19、T-30。网站登记事件，后台只能修改投递结果和登记自动重试。 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class NotificationJobIT {
    private final RoleDatabase database = new RoleDatabase();
    private ConfigurableApplicationContext context;
    private SingleConnectionDataSource webConnection;
    private JdbcClient web;
    private JdbcClient worker;
    private DeliveryQueue queue;
    private NotificationJob job;
    private UUID recipient;

    @BeforeAll
    void start(@TempDir Path storage) throws Exception {
        context = database.start(WorkerApplication.class, storage, RoleDatabase.Role.WORKER);
        webConnection =
                new SingleConnectionDataSource(
                        database.openConnection(RoleDatabase.Role.WEB), true);
        web = JdbcClient.create(webConnection);
        worker = context.getBean(JdbcClient.class);
        queue = context.getBean(DeliveryQueue.class);
        job = new NotificationJob(queue);
        recipient =
                web.sql(
                                """
                INSERT INTO user_account(login_name,credential_ref,roles)
                VALUES ('notices','ref','{admin}') RETURNING id
                """)
                        .query(UUID.class)
                        .single();
    }

    @AfterAll
    void close() {
        if (webConnection != null) webConnection.destroy();
        if (context != null) context.close();
        database.close();
    }

    private UUID audit(Message message) {
        return web.sql(
                        """
                INSERT INTO audit_log(request_id,object_type,object_id,operator_id,action,reason)
                VALUES(gen_random_uuid(),'claim',?,?,'approve','test') RETURNING id
                """)
                .params(message.targetId(), recipient)
                .query(UUID.class)
                .single();
    }

    private UUID register(UUID audit, Message message, Set<String> channels) {
        var registry = context.getBean(NotificationRegistry.class);
        var tx = new TransactionTemplate(context.getBean(PlatformTransactionManager.class));
        return tx.execute(status -> registry.register(audit, recipient, message, channels));
    }

    private int due(UUID event) {
        return worker.sql(
                        """
                UPDATE delivery_attempt SET scheduled_at=now() WHERE event_id=? AND state='pending'
                """)
                .param(event)
                .update();
    }

    @Test
    void independentRetriesStopAtFourAndManualFailureDoesNotRestartThem() {
        var message = new Message(UUID.randomUUID(), Status.APPROVED);
        UUID audit = audit(message);
        var channels = Set.of("email", "mock-failure", "mock-timeout");
        UUID event = register(audit, message, channels);
        job.dispatch();
        assertThat(register(audit, message, channels)).isEqualTo(event);
        for (int i = 1; i <= 3; i++) {
            assertThat(
                            worker.sql(
                                            """
                    SELECT count(*) FROM delivery_attempt a JOIN delivery_attempt b
                    USING(event_id,channel) WHERE event_id=? AND a.attempt_no=? AND b.attempt_no=?
                    AND b.state='pending' AND b.scheduled_at >= a.attempted_at+make_interval(secs=>?)
                    """)
                                    .params(event, i, i + 1, 30 << (i - 1))
                                    .query(Integer.class)
                                    .single())
                    .isEqualTo(2);
            assertThat(queue.deliverNext((c, m) -> Result.SENT)).isFalse();
            assertThat(due(event)).isEqualTo(2);
            job.dispatch();
        }
        assertThat(due(event)).isZero();
        web.sql(
                        """
                INSERT INTO delivery_attempt(event_id,channel,attempt_no,state,requested_by,resend_reason)
                VALUES (?,'mock-timeout',5,'pending',?,'try again')
                """)
                .params(event, recipient)
                .update();
        job.dispatch();
        assertThat(due(event)).isZero();
        assertThat(
                        web.sql(
                                        """
                SELECT channel||':'||state||':'||coalesce(error_code,'')||':'||count(attempted_at)
                FROM delivery_attempt WHERE event_id=? GROUP BY channel,state,error_code ORDER BY channel
                """)
                                .param(event)
                                .query(String.class)
                                .list())
                .containsExactly(
                        "email:sent::1",
                        "mock-failure:failed:FAILED:4",
                        "mock-timeout:failed:TIMEOUT:5");
        assertThat(
                        web.sql(
                                        "SELECT status FROM notification_event WHERE id=? AND read_at IS NULL")
                                .param(event)
                                .query(String.class)
                                .single())
                .isEqualTo("approved");
    }

    @Test
    void oneWorkerOwnsAttemptAndRecoveryEndsRetries() throws Exception {
        var message = new Message(UUID.randomUUID(), Status.APPROVED);
        UUID event = register(audit(message), message, Set.of("email"));
        assertThat(
                        queue.deliverNext(
                                (channel, body) -> {
                                    assertThat(body).isEqualTo(message);
                                    assertThat(channel).isEqualTo("email");
                                    throw new IllegalStateException("private@example.invalid");
                                }))
                .isTrue();
        assertThat(due(event)).isOne();
        var entered = new CountDownLatch(1);
        var release = new CompletableFuture<Void>();
        try (var pool = Executors.newSingleThreadExecutor()) {
            var first =
                    pool.submit(
                            () ->
                                    queue.deliverNext(
                                            (channel, body) -> {
                                                entered.countDown();
                                                release.orTimeout(10, TimeUnit.SECONDS).join();
                                                return Result.SENT;
                                            }));
            try {
                assertThat(entered.await(5, TimeUnit.SECONDS)).isTrue();
                assertThat(queue.deliverNext((channel, body) -> Result.FAILED)).isFalse();
            } finally {
                release.complete(null);
            }
            assertThat(first.get(5, TimeUnit.SECONDS)).isTrue();
        }
        job.dispatch();
        assertThat(
                        web.sql(
                                        "SELECT coalesce(error_code,state) FROM delivery_attempt WHERE event_id=? ORDER BY attempt_no")
                                .param(event)
                                .query(String.class)
                                .list())
                .containsExactly("FAILED", "sent");
    }

    @Test
    void uncommittedNoticeIsNeverDelivered() throws Exception {
        var message = new Message(UUID.randomUUID(), Status.APPROVED);
        var audit = audit(message);
        var connection = webConnection.getConnection();
        connection.setAutoCommit(false);
        try {
            UUID event =
                    web.sql(
                                    """
                    INSERT INTO notification_event(audit_id,recipient_id,target_id,status)
                    VALUES (?,?,?,'approved') RETURNING id
                    """)
                            .params(audit, recipient, message.targetId())
                            .query(UUID.class)
                            .single();
            web.sql(
                            "INSERT INTO delivery_attempt(event_id,channel,attempt_no,state) VALUES (?,'email',1,'pending')")
                    .param(event)
                    .update();
            assertThat(queue.deliverNext((channel, body) -> Result.SENT)).isFalse();
        } finally {
            connection.rollback();
            connection.setAutoCommit(true);
        }
        assertThat(queue.deliverNext((channel, body) -> Result.SENT)).isFalse();
    }
}
