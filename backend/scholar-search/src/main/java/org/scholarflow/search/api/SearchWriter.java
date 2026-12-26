package org.scholarflow.search.api;

import java.util.UUID;

/** 仅后台使用。按正式编号读取当前公开投影，不接收外部 JSON 或索引路径。 */
public interface SearchWriter {
    /** 无公开投影时不写入，由同步任务决定是否移除旧文档。 */
    boolean index(IndexKind kind, UUID id);

    void remove(IndexKind kind, UUID id);
}
