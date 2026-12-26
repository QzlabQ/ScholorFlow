package org.scholarflow.web.application;

import java.util.Optional;
import java.util.UUID;
import org.scholarflow.notification.api.NotificationRecords;
import org.scholarflow.notification.api.NotificationRecords.Notice;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
public class ReadNotice {
    private final NotificationRecords records;
    private final WriteReceipts receipts;

    public ReadNotice(NotificationRecords records, WriteReceipts receipts) {
        this.records = records;
        this.receipts = receipts;
    }

    @Transactional
    public Optional<Notice> execute(
            UUID recipient,
            UUID event,
            UUID requestId,
            UUID key,
            RequestFingerprint.Content content) {
        // 重放也要核实当前收件人。回执只保存事件编号，返回的时间取自原事件。
        var current = records.notice(recipient, event);
        if (current.isEmpty()) return Optional.empty();
        var request =
                new WriteReceipts.Request(
                        requestId,
                        key,
                        "readNotice",
                        "PUT",
                        "/api/v1/notifications/" + event + "/read-status",
                        null);
        var outcome =
                receipts.execute(
                        request,
                        content,
                        () -> new WriteReceipts.Account(recipient),
                        null,
                        ignored -> {
                            records.markRead(recipient, event);
                            return new WriteReceipts.Result(200, event);
                        });
        return records.notice(recipient, UUID.fromString(outcome.result().reference()));
    }
}
