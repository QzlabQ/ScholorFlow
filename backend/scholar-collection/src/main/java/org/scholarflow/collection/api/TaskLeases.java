package org.scholarflow.collection.api;

import java.util.Optional;
import java.util.UUID;

/** 采集执行权。每次重新领取都会分配新的执行编号。 */
public interface TaskLeases {
    record Lease(UUID taskId, UUID sourceId, UUID leaseId, String checkpoint) {}

    enum FailureKind {
        NETWORK,
        RATE_LIMITED,
        TEMPORARY_SERVER,
        AUTHENTICATION,
        SCHEMA_INVALID,
        SOURCE_NOT_APPROVED
    }

    /** Retry-After 保留原始响应值，由数据库事务按数据库时间解释。 */
    record Failure(FailureKind kind, String retryAfter) {
        public Failure {
            java.util.Objects.requireNonNull(kind);
        }
    }

    Optional<Lease> claim();

    /** 回收一次过期、被叫停或许可失效的执行。 */
    boolean recoverOne();

    boolean renew(Lease lease);

    /** 网络访问前复查。批次提交仍须在事务内调用 confirm_batch。 */
    boolean active(Lease lease);

    /** 在批次事务开始时锁定任务及来源，核对本批起点。提交前仍须调用 confirm_batch。 */
    boolean lockForBatch(Lease lease, String startPosition);

    boolean complete(Lease lease);

    boolean fail(Lease lease);

    boolean fail(Lease lease, Failure failure);
}
