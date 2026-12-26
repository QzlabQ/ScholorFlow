package org.scholarflow.collection.api;

import java.util.Optional;
import java.util.UUID;
import org.scholarflow.common.api.RequestContext;

/** 资料来源与不可覆盖配置版本的管理入口。 */
public interface Sources {
    SourcePage list(Boolean enabled, int page, int pageSize);

    Optional<SourceConfig> get(UUID sourceId);

    /** 读取指定配置版本的历史快照，供幂等重试返回原结果。 */
    Optional<SourceConfig> getVersion(UUID sourceId, String configVersion);

    SourceConfig add(RequestContext context, SourceDraft draft);

    SourceConfig replace(
            RequestContext context, UUID sourceId, String expectedConfigVersion, SourceDraft draft);
}
