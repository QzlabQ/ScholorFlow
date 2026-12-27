package org.scholarflow.notification.infrastructure;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.regex.Pattern;
import org.scholarflow.notification.api.NotificationRecords;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

@Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
class JdbcNotificationRecords implements NotificationRecords {
    private static final String NOTICE = "id,target_id,status,created_at,read_at";
    private static final Pattern CODE = Pattern.compile("[a-zA-Z0-9_][a-zA-Z0-9_.-]{0,199}");
    private static final Pattern PHONE = Pattern.compile("[0-9](?:[_.-]*[0-9]){6}");
    private final JdbcClient jdbc;

    JdbcNotificationRecords(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    // 历史列是自由文本。仅展示业务代码，避免把渠道地址或异常正文带入响应。
    private static String code(String value) {
        return value != null && CODE.matcher(value).matches() && !PHONE.matcher(value).find()
                ? value
                : null;
    }

    private static String requiredCode(String value) {
        String safe = code(value);
        return safe == null ? "redacted" : safe;
    }

    private static Instant optionalTime(ResultSet row, String name) throws SQLException {
        Timestamp time = row.getTimestamp(name);
        return time == null ? null : time.toInstant();
    }

    private static Notice noticeRow(ResultSet row, int index) throws SQLException {
        return new Notice(
                row.getObject("id", UUID.class),
                row.getObject("target_id", UUID.class),
                requiredCode(row.getString("status")),
                row.getTimestamp("created_at").toInstant(),
                optionalTime(row, "read_at"));
    }

    // 计数与当前页共享同一数据库快照。排序始终包含唯一键，越过末页仍返回总数。
    private <T> Page<T> page(
            Pagination page,
            String columns,
            String from,
            List<?> args,
            String order,
            RowMapper<T> mapper) {
        long total = jdbc.sql("SELECT count(*) " + from).params(args).query(Long.class).single();
        List<T> items =
                page.offset() >= total
                        ? List.of()
                        : jdbc.sql(
                                        "SELECT %s %s ORDER BY %s LIMIT ? OFFSET ?"
                                                .formatted(columns, from, order))
                                .params(args)
                                .param(page.pageSize())
                                .param(page.offset())
                                .query(mapper)
                                .list();
        return new Page<>(
                items, total, page.page(), page.pageSize(), page.offset() + items.size() < total);
    }

    @Override
    public Page<Notice> notices(UUID recipient, boolean unreadOnly, Pagination page) {
        return page(
                page,
                NOTICE,
                "FROM notification_event WHERE recipient_id=?"
                        + (unreadOnly ? " AND read_at IS NULL" : ""),
                List.of(recipient),
                "created_at DESC,id DESC",
                JdbcNotificationRecords::noticeRow);
    }

    @Override
    public Optional<Notice> notice(UUID recipient, UUID event) {
        return jdbc.sql(
                        "SELECT "
                                + NOTICE
                                + " FROM notification_event WHERE recipient_id=? AND id=?")
                .params(recipient, event)
                .query(JdbcNotificationRecords::noticeRow)
                .optional();
    }

    @Override
    @Transactional(propagation = Propagation.MANDATORY)
    public void markRead(UUID recipient, UUID event) {
        // 不同请求键可以同时到达。等待行锁后 PostgreSQL 会重新检查 read_at。
        jdbc.sql(
                        """
                UPDATE notification_event SET read_at=clock_timestamp()
                WHERE recipient_id=? AND id=? AND read_at IS NULL
                """)
                .params(recipient, event)
                .update();
    }

    @Override
    public Page<LogEntry> logs(UUID objectId, UUID requestId, Pagination page) {
        String from = "FROM audit_log WHERE true";
        var args = new ArrayList<UUID>();
        if (objectId != null) {
            from += " AND object_id=?";
            args.add(objectId);
        }
        if (requestId != null) {
            from += " AND request_id=?";
            args.add(requestId);
        }
        return page(
                page,
                "id,object_type,object_id,action,operator_id,system_actor,created_at,request_id",
                from,
                args,
                "created_at DESC,id DESC",
                (row, n) ->
                        new LogEntry(
                                row.getObject("id", UUID.class),
                                requiredCode(row.getString("object_type")),
                                row.getObject("object_id", UUID.class),
                                requiredCode(row.getString("action")),
                                row.getObject("operator_id", UUID.class),
                                code(row.getString("system_actor")),
                                row.getTimestamp("created_at").toInstant(),
                                row.getObject("request_id", UUID.class)));
    }

    @Override
    @Transactional(propagation = Propagation.MANDATORY)
    public Access lockForResend(UUID admin, UUID event) {
        if (jdbc.sql(
                        "SELECT id FROM user_account WHERE id=? AND enabled AND 'admin'=ANY(roles) FOR SHARE")
                .param(admin)
                .query(UUID.class)
                .optional()
                .isEmpty()) return Access.FORBIDDEN;
        return jdbc.sql("SELECT id FROM notification_event WHERE id=? FOR UPDATE")
                        .param(event)
                        .query(UUID.class)
                        .optional()
                        .isPresent()
                ? Access.GRANTED
                : Access.MISSING;
    }

    @Override
    @Transactional(propagation = Propagation.MANDATORY)
    public boolean enqueueResend(
            UUID admin, UUID event, String channel, int expected, String reason) {
        // 等待事件锁后再读最新一次投递，不能沿用等待前看到的失败记录。
        if (expected < 4 || expected >= Short.MAX_VALUE || code(channel) == null) return false;
        return jdbc.sql(
                                """
                INSERT INTO delivery_attempt(event_id,channel,attempt_no,state,requested_by,resend_reason)
                SELECT event_id,channel,attempt_no+1,'pending',?,?
                FROM (
                    SELECT event_id,channel,attempt_no,state FROM delivery_attempt
                    WHERE event_id=? AND channel=? ORDER BY attempt_no DESC LIMIT 1
                ) latest
                WHERE attempt_no=? AND state='failed'
                """)
                        .params(admin, reason, event, channel, expected)
                        .update()
                == 1;
    }

    @Override
    public Optional<Page<Attempt>> deliveries(UUID event, Pagination page) {
        if (!jdbc.sql("SELECT EXISTS(SELECT FROM notification_event WHERE id=?)")
                .param(event)
                .query(Boolean.class)
                .single()) return Optional.empty();
        return Optional.of(
                page(
                        page,
                        "event_id,channel,attempt_no,requested_by,state,scheduled_at,attempted_at,error_code",
                        "FROM delivery_attempt WHERE event_id=?",
                        List.of(event),
                        "channel,attempt_no",
                        (row, n) ->
                                new Attempt(
                                        row.getObject("event_id", UUID.class),
                                        requiredCode(row.getString("channel")),
                                        row.getInt("attempt_no"),
                                        row.getObject("requested_by", UUID.class),
                                        row.getString("state"),
                                        row.getTimestamp("scheduled_at").toInstant(),
                                        optionalTime(row, "attempted_at"),
                                        code(row.getString("error_code")))));
    }
}
