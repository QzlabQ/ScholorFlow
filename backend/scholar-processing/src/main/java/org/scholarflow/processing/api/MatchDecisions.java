package org.scholarflow.processing.api;

import com.fasterxml.jackson.annotation.JsonInclude;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import org.scholarflow.common.api.RequestContext;

/** 匹配候选的人工决定、同类对象合并与合并撤销。 */
public interface MatchDecisions {
    enum Decision {
        accepted,
        rejected
    }

    record Choice(String property, UUID sourceId) {
        public Choice {
            Text.require(property, "property", 200);
            Objects.requireNonNull(sourceId, "sourceId");
        }
    }

    record Request(
            Decision decision,
            long leftVersion,
            long rightVersion,
            String algorithmVersion,
            UUID masterId,
            List<Choice> choices) {
        public Request {
            Objects.requireNonNull(decision, "decision");
            if (leftVersion < 1 || rightVersion < 1) {
                throw new IllegalArgumentException("version must be positive");
            }
            Text.require(algorithmVersion, "algorithmVersion", 200);
            choices = choices == null ? List.of() : List.copyOf(choices);
        }
    }

    record Snapshot(UUID candidateId, String json) {}

    @JsonInclude(JsonInclude.Include.NON_NULL)
    record Result(CandidateQueries.Candidate candidate, UUID mergeId, Long recordVersion) {}

    record UndoResult(UUID mergeId, UUID masterId, UUID restoredId, long recordVersion) {}

    class Missing extends RuntimeException {}

    class Conflict extends RuntimeException {
        public Conflict(String message) {
            super(message);
        }
    }

    class InvalidInput extends RuntimeException {
        public InvalidInput(String message) {
            super(message);
        }
    }

    Optional<Snapshot> prepareMergeSnapshot(UUID candidateId, UUID masterId);

    Result decide(
            RequestContext context,
            UUID candidateId,
            Request request,
            UUID reasonEvidenceId,
            String mergeBeforeRef,
            String mergeBeforeJson);

    Result replayDecision(UUID candidateId, Decision decision, UUID mergeId, Long recordVersion);

    Optional<String> mergeSnapshotRef(UUID mergeId);

    UndoResult undoMerge(
            RequestContext context,
            UUID mergeId,
            long expectedVersion,
            UUID reasonEvidenceId,
            String beforeSnapshotJson);
}
