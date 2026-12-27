package org.scholarflow.notification.api;

import com.fasterxml.jackson.annotation.JsonInclude;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

/** 收件人和管理员身份由网站会话确定。仅返回查询所需的业务编号和状态。 */
public interface NotificationRecords {
    record Pagination(int page, int pageSize) {
        public Pagination {
            if (page < 1 || pageSize < 1 || pageSize > 100)
                throw new IllegalArgumentException("pagination");
        }

        public long offset() {
            return (page - 1L) * pageSize;
        }
    }

    record Page<T>(List<T> items, long total, int page, int pageSize, boolean hasNext) {}

    record Notice(UUID eventId, UUID targetId, String status, Instant createdAt, Instant readAt) {}

    @JsonInclude(JsonInclude.Include.NON_NULL)
    record LogEntry(
            UUID logId,
            String objectType,
            UUID objectId,
            String action,
            UUID operatorId,
            String systemActor,
            Instant createdAt,
            UUID relatedRequestId) {}

    @JsonInclude(JsonInclude.Include.NON_NULL)
    record Attempt(
            UUID eventId,
            String channel,
            int attemptNo,
            UUID requestedBy,
            String state,
            Instant scheduledAt,
            Instant attemptedAt,
            String errorCode) {}

    Page<Notice> notices(UUID recipient, boolean unreadOnly, Pagination page);

    Optional<Notice> notice(UUID recipient, UUID event);

    void markRead(UUID recipient, UUID event);

    Page<LogEntry> logs(UUID objectId, UUID requestId, Pagination page);

    Optional<Page<Attempt>> deliveries(UUID event, Pagination page);

    enum Access {
        FORBIDDEN,
        MISSING,
        GRANTED
    }

    /** 在同一事务中核实管理员并锁定事件，避免两人同时按旧序号重发。 */
    Access lockForResend(UUID admin, UUID event);

    boolean enqueueResend(UUID admin, UUID event, String channel, int expected, String reason);
}
