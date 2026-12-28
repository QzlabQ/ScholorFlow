package org.scholarflow.portal.api;

import com.fasterxml.jackson.annotation.JsonInclude;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import org.scholarflow.common.api.ApplicationError.Code;
import org.scholarflow.common.api.ObjectReference;

/** 身份由网站从会话中取得，审核权限在查询时核对。 */
public interface Claims {
    record Actor(UUID sessionId, UUID accountId) {}

    enum State {
        draft,
        submitted,
        verifying,
        reviewing,
        approved,
        rejected,
        withdrawn
    }

    @JsonInclude(JsonInclude.Include.NON_NULL)
    record Evidence(String orcid, String institutionUrl, String doi, List<UUID> attachmentIds) {
        public Evidence {
            if (attachmentIds != null) attachmentIds = List.copyOf(attachmentIds);
        }

        @Override
        public String toString() {
            return "Evidence[redacted]";
        }
    }

    record Draft(String statement, Evidence evidence) {
        @Override
        public String toString() {
            return "Draft[redacted]";
        }
    }

    record Submission(String statement, Evidence evidence, boolean consent) {
        @Override
        public String toString() {
            return "Submission[redacted]";
        }
    }

    record Material(
            UUID applicationId,
            int materialVersion,
            String statement,
            Evidence evidence,
            Instant submittedAt) {
        @Override
        public String toString() {
            return "Material[redacted]";
        }
    }

    @JsonInclude(JsonInclude.Include.NON_NULL)
    record Receipt(
            UUID applicationId,
            UUID portalId,
            State state,
            long version,
            int materialVersion,
            Instant updatedAt,
            long draftVersion,
            String decisionReason) {}

    @JsonInclude(JsonInclude.Include.NON_NULL)
    record Summary(
            UUID applicationId,
            UUID portalId,
            State state,
            long version,
            int materialVersion,
            Instant updatedAt,
            UUID applicantId,
            String scholarName,
            Instant submittedAt) {}

    record Page(List<Summary> items, long total, int page, int pageSize, boolean hasNext) {}

    @JsonInclude(JsonInclude.Include.NON_NULL)
    record Step(State state, Instant at, String reason) {}

    @JsonInclude(JsonInclude.Include.NON_NULL)
    record Detail(
            Summary claim,
            Long draftVersion,
            String statement,
            Evidence evidence,
            List<Step> history,
            String decisionReason,
            String draftStatement,
            Evidence draftEvidence) {
        @Override
        public String toString() {
            return "Detail[redacted]";
        }
    }

    record Attachment(
            UUID id, UUID applicationId, String mediaType, int sizeBytes, ObjectReference ref) {
        @Override
        public String toString() {
            return "Attachment[redacted]";
        }
    }

    final class Failure extends RuntimeException {
        private final Code code;

        public Failure(Code code, String message) {
            super(message);
            this.code = code;
        }

        public Code code() {
            return code;
        }
    }

    Page listClaims(Actor actor, boolean applicantOnly, State state, int page, int pageSize);

    Detail getClaim(Actor actor, UUID applicationId);

    /** 读取回执前检查当前会话，修改已有草稿时还须核实申请归属。 */
    void authorizeWrite(Actor actor, UUID applicationId);

    long lockVersion(Actor actor, UUID applicationId);

    Receipt newClaim(Actor actor, UUID portalId, Draft initial);

    Receipt saveDraft(Actor actor, UUID applicationId, long expectedDraftVersion, Draft draft);

    Receipt submitClaim(
            Actor actor,
            UUID applicationId,
            long expectedDraftVersion,
            UUID requestKey,
            Submission submission);

    Material getSubmission(Actor actor, UUID applicationId, int materialVersion);

    Receipt withdraw(Actor actor, UUID applicationId, long expectedVersion, UUID requestId);

    /** 审核权限与申请归属在每次请求时核对，版本在同一事务中锁定。 */
    void authorizeReview(Actor actor, UUID applicationId);

    long lockReviewVersion(Actor actor, UUID applicationId);

    Receipt decideClaim(
            Actor actor,
            UUID applicationId,
            long expectedVersion,
            State decision,
            String reason,
            UUID requestId);

    Attachment addAttachment(
            Actor actor,
            UUID applicationId,
            UUID attachmentId,
            String mediaType,
            int sizeBytes,
            ObjectReference reference);

    long lockAttachmentUpload(Actor actor, UUID applicationId);

    Attachment readableAttachment(Actor actor, UUID applicationId, UUID attachmentId);
}
