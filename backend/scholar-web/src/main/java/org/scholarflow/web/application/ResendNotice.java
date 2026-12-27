package org.scholarflow.web.application;

import java.util.UUID;
import org.scholarflow.common.api.AuditTrail;
import org.scholarflow.common.api.Operator;
import org.scholarflow.common.api.RequestContext;
import org.scholarflow.notification.api.NotificationRecords;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
public class ResendNotice {
    public static class Missing extends RuntimeException {}

    public static class Forbidden extends RuntimeException {}

    private final NotificationRecords records;
    private final WriteReceipts receipts;
    private final AuditTrail audit;

    public ResendNotice(NotificationRecords records, WriteReceipts receipts, AuditTrail audit) {
        this.records = records;
        this.receipts = receipts;
        this.audit = audit;
    }

    @Transactional
    public int execute(
            RequestContext context,
            UUID event,
            UUID key,
            RequestFingerprint.Content content,
            String channel,
            int expected,
            String reason) {
        if (!(context.operator().orElse(null) instanceof Operator.Human actor))
            throw new Forbidden();
        var request =
                new WriteReceipts.Request(
                        context.requestId(),
                        key,
                        "resendNotice",
                        "POST",
                        "/api/v1/notifications/" + event + "/redeliveries",
                        null);
        var outcome =
                receipts.execute(
                        request,
                        content,
                        () ->
                                switch (records.lockForResend(actor.id(), event)) {
                                    case FORBIDDEN -> throw new Forbidden();
                                    case MISSING -> throw new Missing();
                                    case GRANTED -> new WriteReceipts.Account(actor.id());
                                },
                        null,
                        ignored -> {
                            if (!records.enqueueResend(
                                    actor.id(), event, channel, expected, reason))
                                throw new WriteReceipts.Conflict("该渠道尚未用尽自动重试次数或投递状态已变化，请刷新记录");
                            audit.record(
                                    new AuditTrail.Context(
                                            context, "manual_resend", null, null, null),
                                    new AuditTrail.Action(
                                            "notification_event", event, "resendNotice"));
                            return new WriteReceipts.Result(202, Integer.toString(expected + 1));
                        });
        // 重放返回原受理序号，即使后台已完成投递也不再排队。
        return Integer.parseInt(outcome.result().reference());
    }
}
