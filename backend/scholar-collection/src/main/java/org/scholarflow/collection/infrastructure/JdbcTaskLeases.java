package org.scholarflow.collection.infrastructure;

import java.sql.Timestamp;
import java.time.Instant;
import java.util.Optional;
import java.util.UUID;
import org.scholarflow.collection.api.SourceRequests;
import org.scholarflow.collection.api.TaskLeases;
import org.scholarflow.common.api.AuditTrail;
import org.scholarflow.common.api.Operator;
import org.scholarflow.common.api.RequestContext;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;

/** 仅在短事务内调度。task_version_guard 同时维护版本和 task_attempt。 */
public final class JdbcTaskLeases implements TaskLeases, SourceRequests {
    private static final String TASK =
            """
            SELECT t.id, t.source_id, t.lease_id, t.checkpoint, t.retry_count,
                   t.stop_requested, t.lease_until <= clock_timestamp() AS expired,
                   s.enabled AND s.config_version=t.config_version AS approved
              FROM collection_task t JOIN data_source s ON s.id=t.source_id
            """;

    private record Task(Lease lease, int retries, boolean stop, boolean expired, boolean approved) {
        boolean usable() {
            return approved && !stop && !expired;
        }
    }

    private final JdbcClient jdbc;
    private final AuditTrail audit;
    private final TransactionTemplate transaction;
    private final int limit;

    public JdbcTaskLeases(
            JdbcClient jdbc, PlatformTransactionManager manager, AuditTrail audit, int limit) {
        if (limit < 1 || limit > 2) {
            throw new IllegalArgumentException(
                    "scholarflow.collection.max-concurrency must be 1 or 2");
        }
        this.jdbc = jdbc;
        this.audit = audit;
        this.limit = limit;
        transaction = new TransactionTemplate(manager);
        transaction.setIsolationLevel(TransactionDefinition.ISOLATION_READ_COMMITTED);
        transaction.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
    }

    @Override
    public Optional<Lease> claim() {
        return transaction.execute(
                status -> {
                    // 同一数据库的所有领取者共用事务锁。取得锁后用下一条语句的新快照统计名额。
                    if (!jdbc.sql(
                                            "SELECT pg_try_advisory_xact_lock(hashtext('scholar.collection.claim'))")
                                    .query(Boolean.class)
                                    .single()
                            || jdbc.sql(
                                                    "SELECT count(*) FROM collection_task WHERE state='running'")
                                            .query(Integer.class)
                                            .single()
                                    >= limit) {
                        return Optional.empty();
                    }
                    return find(TASK
                                    + """
                    WHERE t.state IN ('queued','retry') AND t.next_run_at <= clock_timestamp()
                      AND NOT EXISTS (SELECT FROM collection_task a
                                      WHERE a.source_id=t.source_id AND a.state='running')
                    ORDER BY t.next_run_at,t.id LIMIT 1 FOR UPDATE OF t,s SKIP LOCKED
                    """)
                            .flatMap(this::start);
                });
    }

    private Optional<Lease> start(Task task) {
        if (!task.approved() || task.stop()) {
            stop(task);
            return Optional.empty();
        }
        Lease lease =
                jdbc.sql(
                                """
                UPDATE collection_task SET state='running', lease_id=gen_random_uuid(),
                       lease_until=clock_timestamp()+interval '90 seconds',
                       started_at=coalesce(started_at,clock_timestamp()),
                       failure_stage=NULL,error_code=NULL,failed_at=NULL,last_error=NULL,
                       retryable=false,failed_batch_id=NULL
                 WHERE id=?
                 RETURNING id AS task_id,source_id,lease_id,checkpoint
                """)
                        .param(task.lease().taskId())
                        .query(Lease.class)
                        .single();
        audit(task, "claim", "task_due");
        return Optional.of(lease);
    }

    @Override
    public boolean recoverOne() {
        return transaction.execute(
                status ->
                        find(TASK
                                        + """
                WHERE t.state='running' AND (t.lease_until <= clock_timestamp()
                      OR t.stop_requested OR NOT s.enabled OR s.config_version<>t.config_version)
                ORDER BY t.lease_until,t.id LIMIT 1 FOR UPDATE OF t,s SKIP LOCKED
                """)
                                .map(
                                        task -> {
                                            if (task.stop() || !task.approved()) {
                                                stop(task);
                                            } else if (task.expired()) {
                                                retry(task, "lease_expired");
                                            } else {
                                                return false;
                                            }
                                            return true;
                                        })
                                .orElse(false));
    }

    @Override
    public boolean active(Lease lease) {
        return find(
                        TASK
                                + """
                WHERE t.state='running' AND t.id=? AND t.lease_id=? AND t.source_id=?
                """,
                        lease.taskId(),
                        lease.leaseId(),
                        lease.sourceId())
                .filter(Task::usable)
                .isPresent();
    }

    @Override
    public Decision beforeRequest(Lease lease) {
        return transaction.execute(
                status -> {
                    Optional<Task> owned = locked(lease);
                    if (owned.isEmpty() || !owned.get().usable()) return new Stop();
                    Instant now = databaseNow();
                    Integer interval =
                            jdbc.sql("SELECT min_interval_ms FROM data_source WHERE id=?")
                                    .param(lease.sourceId())
                                    .query(Integer.class)
                                    .single();
                    Instant next =
                            jdbc.sql(
                                            """
                    SELECT greatest(
                        (SELECT max(created_at + (? * interval '1 millisecond'))
                           FROM audit_log WHERE object_type='data_source' AND object_id=?
                            AND action IN ('request_reserved','request_completed')),
                        (SELECT max((after_ref->>'resume_at')::timestamptz)
                           FROM audit_log WHERE object_type='data_source' AND object_id=?
                            AND action='source_wait'))
                    """)
                                    .params(interval, lease.sourceId(), lease.sourceId())
                                    .query(
                                            (row, index) -> {
                                                Timestamp value = row.getTimestamp(1);
                                                return value == null ? null : value.toInstant();
                                            })
                                    .optional()
                                    .orElse(null);
                    if (next != null && next.isAfter(now)) return new WaitUntil(next);
                    jdbc.sql(
                                    """
                    INSERT INTO audit_log(request_id,object_type,object_id,system_actor,
                                          action,reason,after_ref,created_at)
                    VALUES (?,'data_source',?,'collection-worker','request_reserved',
                            'source_request',jsonb_build_object('sent_at',?::text),clock_timestamp())
                    """)
                            .params(UUID.randomUUID(), lease.sourceId(), now.toString())
                            .update();
                    return new Ready();
                });
    }

    @Override
    public void afterRequest(Lease lease) {
        transaction.executeWithoutResult(
                status -> {
                    jdbc.sql("SELECT id FROM data_source WHERE id=? FOR UPDATE")
                            .param(lease.sourceId())
                            .query(UUID.class)
                            .single();
                    jdbc.sql(
                                    """
                    INSERT INTO audit_log(request_id,object_type,object_id,system_actor,
                                          action,reason,created_at)
                    VALUES (?,'data_source',?,'collection-worker','request_completed',
                            'source_request',clock_timestamp())
                    """)
                            .params(UUID.randomUUID(), lease.sourceId())
                            .update();
                });
    }

    @Override
    public boolean lockForBatch(Lease lease, String startPosition) {
        if (!TransactionSynchronizationManager.isActualTransactionActive()) {
            throw new IllegalStateException("Batch transaction required");
        }
        return locked(lease)
                .filter(Task::usable)
                .filter(task -> java.util.Objects.equals(task.lease().checkpoint(), startPosition))
                .isPresent();
    }

    private Optional<Task> locked(Lease lease) {
        return find(
                TASK
                        + """
                WHERE t.state='running' AND t.id=? AND t.lease_id=? AND t.source_id=?
                FOR UPDATE OF t,s
                """,
                lease.taskId(),
                lease.leaseId(),
                lease.sourceId());
    }

    @Override
    public boolean renew(Lease lease) {
        return change(lease, Action.RENEW);
    }

    @Override
    public boolean complete(Lease lease) {
        return change(lease, Action.COMPLETE);
    }

    @Override
    public boolean fail(Lease lease) {
        return fail(lease, new Failure(FailureKind.NETWORK, null));
    }

    @Override
    public boolean fail(Lease lease, Failure failure) {
        java.util.Objects.requireNonNull(failure);
        return transaction.execute(
                status -> {
                    Optional<Task> owned = locked(lease);
                    if (owned.isEmpty() || owned.get().expired()) return false;
                    Task task = owned.get();
                    if (!task.usable()) {
                        stop(task);
                        return false;
                    }
                    Instant now = databaseNow();
                    Instant retryAt = RetryAfter.parse(failure.retryAfter(), now).orElse(null);
                    if (failure.kind() == FailureKind.AUTHENTICATION
                            || failure.kind() == FailureKind.SCHEMA_INVALID
                            || failure.kind() == FailureKind.SOURCE_NOT_APPROVED) {
                        terminalFailure(task, failure.kind());
                    } else {
                        if (failure.kind() == FailureKind.RATE_LIMITED) {
                            Instant minimum = now.plusSeconds(30L << Math.min(task.retries(), 2));
                            sourceWait(
                                    lease.sourceId(),
                                    retryAt != null && retryAt.isAfter(minimum)
                                            ? retryAt
                                            : minimum);
                        } else if (retryAt != null
                                && failure.kind() == FailureKind.TEMPORARY_SERVER) {
                            sourceWait(lease.sourceId(), retryAt);
                        }
                        retry(
                                task,
                                failure.kind().name().toLowerCase(java.util.Locale.ROOT),
                                errorCode(failure.kind()),
                                retryAt);
                    }
                    return true;
                });
    }

    private enum Action {
        RENEW,
        COMPLETE
    }

    private boolean change(Lease lease, Action action) {
        return transaction.execute(
                status -> {
                    Optional<Task> owned = locked(lease);
                    if (owned.isEmpty() || owned.get().expired()) {
                        return false;
                    }
                    Task task = owned.get();
                    if (!task.usable()) {
                        stop(task);
                        return false;
                    }
                    switch (action) {
                        case RENEW -> {
                            return jdbc.sql(
                                                    """
                            UPDATE collection_task SET lease_until=clock_timestamp()+interval '90 seconds'
                             WHERE id=? AND lease_id=? AND lease_until>clock_timestamp()
                            """)
                                            .params(lease.taskId(), lease.leaseId())
                                            .update()
                                    == 1;
                        }
                        case COMPLETE -> {
                            int completed =
                                    jdbc.sql(
                                                    """
                            UPDATE collection_task SET state='success',finished_at=clock_timestamp(),
                                   lease_id=NULL,lease_until=NULL WHERE id=?
                                AND NOT EXISTS (
                                  SELECT FROM processing_batch b JOIN update_record u ON u.batch_id=b.id
                                  JOIN index_task i ON i.update_id=u.id
                                  WHERE b.task_id=collection_task.id AND i.state NOT IN ('done','obsolete'))
                            """)
                                            .param(lease.taskId())
                                            .update();
                            if (completed == 0) return false;
                            audit(task, "complete", "collection_synced");
                        }
                    }
                    return true;
                });
    }

    private void stop(Task task) {
        String reason = task.stop() ? "已收到停止请求" : "来源许可或配置版本已失效";
        jdbc.sql(
                        """
                UPDATE collection_task SET state='stopped',finished_at=clock_timestamp(),
                       lease_id=NULL,lease_until=NULL,retryable=false,last_error=?,
                       failure_stage=CASE WHEN stop_requested THEN NULL ELSE 'fetch' END,
                       error_code=CASE WHEN stop_requested THEN NULL ELSE 'SOURCE_NOT_APPROVED' END,
                       failed_at=CASE WHEN stop_requested THEN NULL ELSE clock_timestamp() END
                 WHERE id=?
                """)
                .params(reason, task.lease().taskId())
                .update();
        audit(task, "stop", task.stop() ? "stop_requested" : "source_not_approved");
    }

    private void retry(Task task, String reason) {
        retry(task, reason, "SERVICE_UNAVAILABLE", null);
    }

    private static String errorCode(FailureKind kind) {
        return switch (kind) {
            case RATE_LIMITED -> "SOURCE_RATE_LIMITED";
            case NETWORK, TEMPORARY_SERVER -> "SOURCE_UNAVAILABLE";
            default -> throw new IllegalArgumentException("not retryable");
        };
    }

    private void sourceWait(UUID sourceId, Instant until) {
        jdbc.sql(
                        """
                INSERT INTO audit_log(request_id,object_type,object_id,system_actor,
                                      action,reason,after_ref,created_at)
                VALUES (?,'data_source',?,'collection-worker','source_wait',
                        'retry_after',jsonb_build_object('resume_at',?::text),clock_timestamp())
                """)
                .params(UUID.randomUUID(), sourceId, until.toString())
                .update();
    }

    private Instant databaseNow() {
        return jdbc.sql("SELECT clock_timestamp()")
                .query((row, index) -> row.getTimestamp(1).toInstant())
                .single();
    }

    private void terminalFailure(Task task, FailureKind kind) {
        String code = kind == FailureKind.SCHEMA_INVALID ? "SCHEMA_INVALID" : "SOURCE_NOT_APPROVED";
        jdbc.sql(
                        """
                UPDATE collection_task SET state='failed',lease_id=NULL,lease_until=NULL,
                       failed_at=clock_timestamp(),failure_stage='fetch',error_code=?,
                       retryable=false,last_error=? WHERE id=?
                """)
                .params(code, kind.name(), task.lease().taskId())
                .update();
        jdbc.sql(
                        "UPDATE collection_task SET state='stopped',finished_at=clock_timestamp() WHERE id=?")
                .param(task.lease().taskId())
                .update();
        audit(task, "stop", "source_failure");
    }

    private void retry(Task task, String reason, String code, Instant retryAt) {
        UUID id = task.lease().taskId();
        jdbc.sql(
                        """
                UPDATE collection_task SET state='failed',lease_id=NULL,lease_until=NULL,
                       failed_at=clock_timestamp(),failure_stage='fetch',error_code=?,
                       retryable=retry_count<3,last_error=? WHERE id=?
                """)
                .params(code, reason, id)
                .update();
        if (task.retries() < 3) {
            jdbc.sql(
                            """
                    UPDATE collection_task SET state='retry',retry_count=retry_count+1,
                           next_run_at=greatest(next_run_at,
                               failed_at+make_interval(secs=>30*(1<<retry_count)),
                               coalesce(?::timestamptz,failed_at))
                     WHERE id=?
                    """)
                    .params(retryAt == null ? null : retryAt.toString(), id)
                    .update();
            audit(task, "retry", reason);
        } else {
            jdbc.sql(
                            """
                    UPDATE collection_task SET state='stopped',finished_at=clock_timestamp()
                     WHERE id=?
                    """)
                    .param(id)
                    .update();
            audit(task, "retry_exhausted", reason);
            System.getLogger(JdbcTaskLeases.class.getName())
                    .log(
                            System.Logger.Level.WARNING,
                            "Collection task {0} exhausted all retries",
                            id);
        }
    }

    private Optional<Task> find(String sql, Object... args) {
        return jdbc.sql(sql)
                .params(args)
                .query(
                        (row, n) ->
                                new Task(
                                        new Lease(
                                                row.getObject("id", UUID.class),
                                                row.getObject("source_id", UUID.class),
                                                row.getObject("lease_id", UUID.class),
                                                row.getString("checkpoint")),
                                        row.getInt("retry_count"),
                                        row.getBoolean("stop_requested"),
                                        row.getBoolean("expired"),
                                        row.getBoolean("approved")))
                .optional();
    }

    private void audit(Task task, String action, String reason) {
        var request =
                new RequestContext(
                        UUID.randomUUID(),
                        "1.0",
                        Optional.of(new Operator.SystemActor("collection-worker")));
        audit.record(
                new AuditTrail.Context(request, reason, null, null, null),
                new AuditTrail.Action("collection_task", task.lease().taskId(), action));
    }
}
