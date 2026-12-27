package org.scholarflow.notification.infrastructure;

import java.util.Locale;
import java.util.UUID;
import org.scholarflow.notification.api.DeliveryQueue;
import org.scholarflow.notification.api.NotificationRegistry.Message;
import org.scholarflow.notification.api.NotificationRegistry.Status;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.transaction.annotation.Transactional;

class JdbcDeliveryQueue implements DeliveryQueue {
    private final JdbcClient jdbc;

    JdbcDeliveryQueue(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    private record Pending(UUID event, String channel, int attempt, UUID target, String status) {}

    @Override
    @Transactional
    public boolean deliverNext(Channel channel) {
        // 只锁定领取的投递，其他进程可以同时处理同一事件的其他渠道。
        var next =
                jdbc.sql(
                                """
                SELECT a.event_id,a.channel,a.attempt_no,n.target_id,n.status
                FROM delivery_attempt a JOIN notification_event n ON n.id=a.event_id
                WHERE a.state='pending' AND a.scheduled_at<=now()
                ORDER BY a.scheduled_at,a.event_id,a.channel,a.attempt_no
                LIMIT 1 FOR UPDATE OF a SKIP LOCKED
                """)
                        .query(
                                (r, i) ->
                                        new Pending(
                                                r.getObject(1, UUID.class),
                                                r.getString(2),
                                                r.getInt(3),
                                                r.getObject(4, UUID.class),
                                                r.getString(5)))
                        .optional();
        if (next.isEmpty()) return false;
        Pending item = next.get();
        Result result = send(channel, item);
        boolean sent = result == Result.SENT;
        int updated =
                jdbc.sql(
                                """
                UPDATE delivery_attempt SET state=?,attempted_at=clock_timestamp(),error_code=?
                WHERE event_id=? AND channel=? AND attempt_no=? AND state='pending'
                """)
                        .param(sent ? "sent" : "failed")
                        .param(sent ? null : result.name())
                        .params(item.event(), item.channel(), item.attempt())
                        .update();
        if (updated != 1) throw new IllegalStateException("Missing pending delivery");
        if (!sent && item.attempt() < 4) {
            // 失败记录和下一次待办一起提交。第 4 次和以后的失败由管理员决定是否重发。
            int delay = 30 << (item.attempt() - 1);
            jdbc.sql(
                            """
                    INSERT INTO delivery_attempt(event_id,channel,attempt_no,state,scheduled_at)
                    VALUES (?,?,?,'pending',clock_timestamp()+make_interval(secs=>?))
                    """)
                    .params(item.event(), item.channel(), item.attempt() + 1, delay)
                    .update();
        }
        return true;
    }

    private static Result send(Channel channel, Pending item) {
        try {
            var status = Status.valueOf(item.status().toUpperCase(Locale.ROOT));
            return channel.send(item.channel(), new Message(item.target(), status));
        } catch (RuntimeException failure) {
            // 历史状态可能含有自由文本，渠道异常也可能包含隐私。两者都不原样转发或保存。
            return Result.FAILED;
        }
    }
}
