package org.scholarflow.collection.api;

import java.util.Objects;
import java.util.UUID;

/** 已保存的来源导入文件，不包含对象存储引用。 */
public record ImportFile(
        UUID importId, UUID sourceId, UUID uploaderId, long sizeBytes, String kind) {
    public ImportFile {
        Objects.requireNonNull(importId);
        Objects.requireNonNull(sourceId);
        Objects.requireNonNull(uploaderId);
        if (sizeBytes < 1
                || sizeBytes > 52_428_800
                || !("csv".equals(kind) || "jsonl".equals(kind))) {
            throw new IllegalArgumentException("invalid import metadata");
        }
    }
}
