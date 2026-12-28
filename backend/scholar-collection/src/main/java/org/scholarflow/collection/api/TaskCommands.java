package org.scholarflow.collection.api;

import java.time.Instant;
import java.time.OffsetDateTime;
import java.util.UUID;
import org.scholarflow.common.api.RequestContext;

/** 与去重回执在同一事务中执行。 */
public interface TaskCommands {
    enum Action {
        start,
        stop,
        retry
    }

    record Draft(
            String name,
            UUID source,
            String config,
            String mode,
            String scopeJson,
            UUID importId,
            UUID previous,
            OffsetDateTime scheduled) {}

    record Receipt(
            UUID task_id,
            String state,
            long version,
            boolean stop_requested,
            int retry_count,
            Instant updated_at) {}

    Receipt create(RequestContext context, UUID actor, Draft draft, String key);

    long lockVersion(UUID id);

    Receipt control(UUID request, UUID actor, UUID id, long version, Action action);
}
