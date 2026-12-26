package org.scholarflow.processing.api;

import java.util.UUID;
import org.scholarflow.common.api.RequestContext;

/** 采集方在批次事务内登记原件后逐行调用，只传入已接收的清洗结果。 */
public interface WorkWriter {
    Saved save(RequestContext request, ProcessingResult row);

    enum Status {
        CREATED,
        DUPLICATE,
        REVISION_PENDING
    }

    /** 待核修订返回原成果及其当前版本。 */
    record Saved(UUID achievementId, long version, Status status) {}
}
