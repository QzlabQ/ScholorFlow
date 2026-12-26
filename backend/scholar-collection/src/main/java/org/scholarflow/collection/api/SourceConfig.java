package org.scholarflow.collection.api;

import java.time.Instant;
import java.util.UUID;

/** 已登记的数据来源配置快照，对应 OpenAPI 的 SourceConfig。 */
public record SourceConfig(
        UUID sourceId,
        String configVersion,
        String sourceName,
        String endpoint,
        String licenseNote,
        boolean enabled,
        int minIntervalMs,
        Instant verifiedAt) {}
