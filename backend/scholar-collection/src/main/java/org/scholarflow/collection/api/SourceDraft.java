package org.scholarflow.collection.api;

import java.time.Instant;

/** 新增或整体替换来源配置时的输入数据。 */
public record SourceDraft(
        String sourceName,
        String endpoint,
        String licenseNote,
        boolean enabled,
        int minIntervalMs,
        Instant verifiedAt) {}
