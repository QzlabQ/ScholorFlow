package org.scholarflow.processing.api;

import java.util.UUID;
import org.scholarflow.common.api.RequestContext;

/** 采集方在批次事务内登记新原件后逐行调用。 */
public interface WorkWriter {
    /** 仅处理清洗已接收的行。 */
    Saved save(RequestContext request, ProcessingResult row);

    /** 清洗判重但原件内容有变化时，核对已有成果。只有登记了待核修订才返回 true，绝不新建成果。 */
    boolean holdRevision(RequestContext request, ProcessingResult row);

    enum Status {
        CREATED,
        DUPLICATE,
        REVISION_PENDING
    }

    /** 待核修订返回原成果及其当前版本。 */
    record Saved(UUID achievementId, long version, Status status) {}
}
