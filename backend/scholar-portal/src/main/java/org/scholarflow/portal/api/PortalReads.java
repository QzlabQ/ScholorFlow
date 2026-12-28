package org.scholarflow.portal.api;

import java.util.List;
import java.util.Optional;
import java.util.UUID;
import tools.jackson.databind.JsonNode;

/** Public portal projections use the current committed PostgreSQL state. */
public interface PortalReads {
    boolean exists(UUID id);

    boolean publicExists(UUID id);

    boolean hasProfileSourceRows(UUID id);

    Optional<JsonNode> portal(UUID id);

    Optional<JsonNode> settings(UUID id, UUID owner);

    Page works(UUID id, String type, int page, int size);

    record Page(
            UUID portalId,
            List<JsonNode> items,
            long total,
            int page,
            int pageSize,
            boolean hasNext) {}

    final class Incomplete extends RuntimeException {
        public Incomplete() {
            super("公开资料缺少可展示的出处");
        }
    }
}
