package org.scholarflow.web.application;

import java.time.Instant;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import tools.jackson.databind.JsonNode;

/** 修订草案一经登记就保留原文，后续决定按申请编号和修订编号共同查找。 */
public interface RevisionStore {
    record Case(
            UUID id,
            String state,
            String type,
            UUID target,
            long version,
            UUID reporter,
            String issue) {}

    record Revision(
            UUID ref,
            UUID correction,
            long version,
            Instant created,
            JsonNode changes,
            String reason) {}

    Case lock(UUID id);

    UUID save(Case item, UUID actor, JsonNode changes, String reason);

    Optional<Revision> find(UUID correction, UUID ref);

    void decide(UUID id, UUID actor, CorrectionDecisions.Decision decision);

    void revise(Case item, Map<String, String> values);
}
