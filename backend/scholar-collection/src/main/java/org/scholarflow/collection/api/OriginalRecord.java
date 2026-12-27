package org.scholarflow.collection.api;

import java.time.Instant;
import java.util.List;
import java.util.Objects;
import java.util.UUID;

/** 可向获准人员展示的原件版本摘要，不包含私有对象名或正文。 */
public record OriginalRecord(
        UUID recordId,
        UUID sourceId,
        boolean sourceEnabled,
        String sourceUrl,
        Instant collectedAt,
        Instant lastSeenAt,
        String licenseNote,
        String sourceRecordId,
        List<UUID> batchIds,
        String digest) {
    public OriginalRecord {
        Objects.requireNonNull(recordId);
        Objects.requireNonNull(sourceId);
        Objects.requireNonNull(sourceUrl);
        Objects.requireNonNull(collectedAt);
        Objects.requireNonNull(lastSeenAt);
        Objects.requireNonNull(licenseNote);
        batchIds = List.copyOf(batchIds);
        if (digest == null || !digest.matches("[0-9a-f]{64}")) {
            throw new IllegalArgumentException("invalid digest");
        }
    }
}
