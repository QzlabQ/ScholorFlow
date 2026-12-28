package org.scholarflow.processing.api;

import java.util.List;
import java.util.UUID;
import org.scholarflow.common.api.RequestContext;

/** 网站核实审核权限，处理模块负责锁定成果、检查版本和登记决定。 */
public interface WorkReviews {
    enum Status {
        pending,
        reviewed,
        rejected
    }

    record Item(
            UUID achievementId,
            String title,
            String type,
            long recordVersion,
            String visibility,
            Status reviewStatus,
            List<String> qualityFlags,
            List<UUID> sourceIds) {}

    record Page(List<Item> items, long total, int page, int pageSize, boolean hasNext) {}

    record Target(UUID achievementId, long expectedVersion) {}

    record Decision(Status status, boolean makePublic) {
        public Decision {
            if (status == null
                    || status == Status.pending
                    || makePublic && status != Status.reviewed)
                throw new IllegalArgumentException("Invalid review decision");
        }
    }

    class Missing extends RuntimeException {}

    class Conflict extends RuntimeException {}

    Page queue(Status status, String keyword, int page, int pageSize);

    /** 返回已写入的更新历史编号，请求重放时按原版本读取。 */
    UUID decide(RequestContext context, Target target, Decision decision, UUID evidenceId);

    List<UUID> approve(RequestContext context, List<Target> targets, UUID evidenceId);

    List<Item> results(List<UUID> changes);
}
