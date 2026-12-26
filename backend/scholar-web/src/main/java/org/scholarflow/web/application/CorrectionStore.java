package org.scholarflow.web.application;

import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.OptionalLong;
import java.util.UUID;

/** 存取可公开资料的纠错请求及受限查询结果。 */
public interface CorrectionStore {
    record Receipt(UUID correctionId, UUID receiptNo, String state) {}

    record Summary(
            UUID correctionId,
            String state,
            UUID targetId,
            String targetType,
            long expectedVersion,
            Instant createdAt,
            String issueType,
            UUID receiptNo) {}

    record Detail(
            UUID correctionId,
            String state,
            UUID targetId,
            String targetType,
            long expectedVersion,
            Instant createdAt,
            String issueType,
            String reason,
            String evidenceUrl,
            String decisionReason) {}

    record Page(List<Summary> items, long total, int page, int pageSize) {
        public Page {
            items = List.copyOf(items);
        }

        public boolean hasNext() {
            return (long) page * pageSize < total;
        }
    }

    OptionalLong lockPublicTargetVersion(String targetType, UUID targetId);

    void submit(
            UUID correctionId,
            UUID receiptNo,
            String requestKey,
            UUID reporterId,
            String targetType,
            UUID targetId,
            long expectedVersion,
            String issueType,
            String reason,
            String evidenceUrl,
            String receiptDigest);

    Optional<Receipt> receiptByCorrectionId(UUID correctionId);

    Optional<Receipt> receipt(UUID receiptNo, String receiptDigest);

    Page list(UUID reporterId, boolean reporterOnly, String state, int page, int pageSize);

    Optional<Detail> detail(UUID correctionId, UUID reporterId, boolean administrator);
}
