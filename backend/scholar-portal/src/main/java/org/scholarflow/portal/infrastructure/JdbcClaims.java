package org.scholarflow.portal.infrastructure;

import static org.scholarflow.common.api.ApplicationError.Code.*;

import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import org.scholarflow.common.api.ObjectReference;
import org.scholarflow.portal.api.Claims;
import org.springframework.dao.DataAccessException;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.databind.ObjectMapper;

@Transactional(propagation = Propagation.MANDATORY)
class JdbcClaims implements Claims {
    private record ReviewLock(long version, State state) {}

    private static final Set<String> PROOF_MEDIA_TYPES =
            Set.of("application/pdf", "image/jpeg", "image/png");
    private final JdbcClient jdbc;
    private final ObjectMapper mapper;
    private final ClaimQueries queries;

    JdbcClaims(JdbcClient jdbc, ObjectMapper mapper) {
        this.jdbc = jdbc;
        this.mapper = mapper;
        queries = new ClaimQueries(jdbc, mapper);
    }

    /** 每次调用均复核会话，同时返回当前账号是否有审核权限。 */
    private boolean verifySession(Actor actor) {
        return jdbc.sql(
                        """
                SELECT roles && ARRAY['reviewer','admin'] FROM valid_session
                WHERE id=? AND account_id=?
                """)
                .params(actor.sessionId(), actor.accountId())
                .query(Boolean.class)
                .optional()
                .orElseThrow(() -> new Failure(UNAUTHENTICATED, "请重新登录"));
    }

    @Override
    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    public Page listClaims(
            Actor actor, boolean applicantOnly, State state, int page, int pageSize) {
        if (!verifySession(actor) && !applicantOnly) throw new Failure(FORBIDDEN, "无权查看审核队列");
        return queries.list(actor.accountId(), applicantOnly, state, page, pageSize);
    }

    @Override
    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    public Detail getClaim(Actor actor, UUID applicationId) {
        return queries.detail(actor.accountId(), verifySession(actor), applicationId);
    }

    @Override
    public void authorizeWrite(Actor actor, UUID applicationId) {
        verifySession(actor);
        if (applicationId != null) {
            UUID owner =
                    jdbc.sql("SELECT applicant_id FROM claim_application WHERE id=?")
                            .param(applicationId)
                            .query(UUID.class)
                            .optional()
                            .orElseThrow(ClaimQueries::missing);
            if (!owner.equals(actor.accountId())) throw new Failure(FORBIDDEN, "只能修改本人的草稿");
        }
    }

    @Override
    public long lockVersion(Actor actor, UUID applicationId) {
        return jdbc.sql(
                        "SELECT version FROM claim_application WHERE id=? AND applicant_id=? FOR UPDATE")
                .params(applicationId, actor.accountId())
                .query(Long.class)
                .optional()
                .orElseThrow(ClaimQueries::missing);
    }

    // 同一门户上的并发创建和正式提交都先取得门户行锁。其他人的私人草稿不占用办理名额。
    private void checkPortal(Actor actor, UUID portalId, boolean creating) {
        boolean claimed =
                jdbc.sql(
                                """
                SELECT p.owner_id IS NOT NULL FROM scholar_portal p JOIN scholar s ON s.id=p.scholar_id
                WHERE p.id=? AND s.is_public AND char_length(s.name) BETWEEN 1 AND 200 FOR UPDATE OF p
                """)
                        .param(portalId)
                        .query(Boolean.class)
                        .optional()
                        .orElseThrow(() -> new Failure(NOT_FOUND, "门户不存在或不可见"));
        if (claimed) throw new Failure(CONFLICT, "该门户已有管理者，如有归属争议请提交申诉");
        if (jdbc.sql("SELECT EXISTS(SELECT FROM scholar_portal WHERE owner_id=?)")
                .param(actor.accountId())
                .query(Boolean.class)
                .single()) throw new Failure(CONFLICT, "当前账号已管理一个门户");
        if (jdbc.sql(
                        """
                SELECT EXISTS(SELECT FROM claim_application WHERE portal_id=? AND
                    (state IN ('submitted','verifying','reviewing')
                    OR (? AND applicant_id=? AND state IN ('draft','rejected'))))
                """)
                .params(portalId, creating, actor.accountId())
                .query(Boolean.class)
                .single()) throw new Failure(CONFLICT, "该门户已有申请，请先查看本人的申请进度");
    }

    @Override
    public Receipt newClaim(Actor actor, UUID portalId, Draft initial) {
        checkPortal(actor, portalId, true);
        verifySession(actor);
        UUID id =
                jdbc.sql(
                                "INSERT INTO claim_application(portal_id,applicant_id) VALUES (?,?) RETURNING id")
                        .params(portalId, actor.accountId())
                        .query(UUID.class)
                        .single();
        if (initial != null) store(actor, id, initial);
        return receipt(id);
    }

    @Override
    public Receipt saveDraft(
            Actor actor, UUID applicationId, long expectedDraftVersion, Draft draft) {
        // 等待申请行锁结束后再查询草稿，才能读到前一个编辑者刚提交的版本。
        var current = receipt(applicationId);
        if (current.state() != State.draft && current.state() != State.rejected)
            throw new Failure(CONFLICT, "当前申请状态不允许编辑草稿");
        if (current.draftVersion() != expectedDraftVersion)
            throw new Failure(CONFLICT, "草稿已被修改，请重新读取后保存");
        checkPortal(actor, current.portalId(), false);
        verifySession(actor);
        store(actor, applicationId, draft);
        return receipt(applicationId);
    }

    @Override
    public Receipt submitClaim(
            Actor actor,
            UUID applicationId,
            long expectedDraftVersion,
            UUID requestKey,
            Submission submission) {
        var current = receipt(applicationId);
        if (current.state() != State.draft && current.state() != State.rejected)
            throw new Failure(CONFLICT, "当前申请状态不允许提交");
        if (current.draftVersion() != expectedDraftVersion)
            throw new Failure(CONFLICT, "草稿已被修改，请重新读取后提交");
        if (submission == null
                || !submission.consent()
                || submission.statement() == null
                || submission.statement().isBlank()
                || submission.evidence() == null
                || (submission.evidence().orcid() == null
                        && submission.evidence().institutionUrl() == null)) {
            throw new Failure(INVALID_INPUT, "请补充说明、真实性确认及有效身份证明");
        }
        checkPortal(actor, current.portalId(), false);
        verifySession(actor);
        var evidence = submission.evidence();
        var attachments = verifiedAttachments(actor, applicationId, evidence.attachmentIds());
        int nextMaterial =
                current.state() == State.draft
                        ? current.materialVersion()
                        : current.materialVersion() + 1;
        List<String> refs = evidenceRefs(evidence, attachments);
        jdbc.sql(
                        """
                        INSERT INTO claim_submission(
                            application_id,applicant_id,material_version,request_key,
                            statement,evidence_refs,orcid,institution_url,doi,consent)
                        VALUES (:id,:applicant,:material,:key,:statement,
                            ARRAY(SELECT jsonb_array_elements_text(CAST(:refs AS jsonb))),
                            :orcid,:institution,:doi,:consent)
                        """)
                .param("id", applicationId)
                .param("applicant", actor.accountId())
                .param("material", nextMaterial)
                .param("key", requestKey.toString())
                .param("statement", submission.statement())
                .param("refs", mapper.writeValueAsString(refs))
                .param("orcid", evidence.orcid())
                .param("institution", evidence.institutionUrl())
                .param("doi", evidence.doi())
                .param("consent", true)
                .update();
        for (int index = 0; index < attachments.size(); index++) {
            jdbc.sql(
                            """
                            INSERT INTO submission_attachment(
                                application_id,material_version,position_no,attachment_id)
                            VALUES (:id,:material,:position,:attachment)
                            """)
                    .param("id", applicationId)
                    .param("material", nextMaterial)
                    .param("position", index + 1)
                    .param("attachment", attachments.get(index))
                    .update();
        }
        jdbc.sql(
                        """
                        UPDATE claim_application
                        SET state='submitted',version=version+1,material_version=:material,
                            statement=:statement,decision_reason=NULL,reviewer_id=NULL
                        WHERE id=:id
                        """)
                .param("material", nextMaterial)
                .param("statement", submission.statement())
                .param("id", applicationId)
                .update();
        return receipt(applicationId);
    }

    @Override
    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    public Material getSubmission(Actor actor, UUID applicationId, int materialVersion) {
        return queries.submission(
                actor.accountId(), verifySession(actor), applicationId, materialVersion);
    }

    @Override
    public Receipt withdraw(Actor actor, UUID applicationId, long expectedVersion, UUID requestId) {
        verifySession(actor);
        State state =
                jdbc.sql(
                                "SELECT state FROM claim_application WHERE id=? AND applicant_id=? FOR UPDATE")
                        .params(applicationId, actor.accountId())
                        .query(State.class)
                        .optional()
                        .orElseThrow(ClaimQueries::missing);
        if (state != State.draft
                && state != State.submitted
                && state != State.verifying
                && state != State.reviewing) {
            throw new Failure(CONFLICT, "当前申请状态不允许撤回");
        }
        try {
            jdbc.sql("SELECT decide_claim(?,?,?,'withdrawn',NULL,?)")
                    .params(applicationId, expectedVersion, actor.accountId(), requestId)
                    .query(Long.class)
                    .single();
        } catch (DataAccessException failure) {
            if (failure.getMostSpecificCause() instanceof SQLException sql
                    && "P0001".equals(sql.getSQLState())) {
                throw new Failure(CONFLICT, "申请版本已变化，请重新读取后再试");
            }
            throw failure;
        }
        return receipt(applicationId);
    }

    @Override
    public void authorizeReview(Actor actor, UUID applicationId) {
        if (!verifySession(actor)) throw new Failure(FORBIDDEN, "无审核权限");
        UUID applicant =
                jdbc.sql("SELECT applicant_id FROM claim_application WHERE id=?")
                        .param(applicationId)
                        .query(UUID.class)
                        .optional()
                        .orElseThrow(ClaimQueries::missing);
        if (applicant.equals(actor.accountId())) throw new Failure(FORBIDDEN, "不能审核本人申请");
    }

    @Override
    public long lockReviewVersion(Actor actor, UUID applicationId) {
        var current =
                jdbc.sql("SELECT version,state FROM claim_application WHERE id=? FOR UPDATE")
                        .param(applicationId)
                        .query(
                                (rs, row) ->
                                        new ReviewLock(
                                                rs.getLong("version"),
                                                State.valueOf(rs.getString("state"))))
                        .optional()
                        .orElseThrow(ClaimQueries::missing);
        if (current.state() != State.reviewing) throw new Failure(CONFLICT, "申请已离开审核状态，请重新读取后再试");
        return current.version();
    }

    @Override
    public Receipt decideClaim(
            Actor actor,
            UUID applicationId,
            long expectedVersion,
            State decision,
            String reason,
            UUID requestId) {
        authorizeReview(actor, applicationId);
        if (decision != State.approved && decision != State.rejected)
            throw new Failure(INVALID_INPUT, "审核决定无效");
        try {
            jdbc.sql("SELECT decide_claim(?,?,?,?,?,?)")
                    .params(
                            applicationId,
                            expectedVersion,
                            actor.accountId(),
                            decision.name(),
                            reason,
                            requestId)
                    .query(Long.class)
                    .single();
        } catch (DataAccessException failure) {
            if (failure.getMostSpecificCause() instanceof SQLException sql) {
                if ("P0001".equals(sql.getSQLState())
                        || "23505".equals(sql.getSQLState())
                        || "23514".equals(sql.getSQLState()))
                    throw new Failure(CONFLICT, "申请或门户状态已变化，请重新读取后再试");
                if ("42501".equals(sql.getSQLState()))
                    throw new Failure(FORBIDDEN, "无审核权限或申请未进入审核");
            }
            throw failure;
        }
        return receipt(applicationId);
    }

    @Override
    public Attachment addAttachment(
            Actor actor,
            UUID applicationId,
            UUID attachmentId,
            String mediaType,
            int sizeBytes,
            ObjectReference reference) {
        verifySession(actor);
        if (!PROOF_MEDIA_TYPES.contains(mediaType)
                || sizeBytes < 1
                || sizeBytes > 10 * 1024 * 1024
                || reference.area() != ObjectReference.Area.PROOF) {
            throw new Failure(INVALID_INPUT, "证明格式或大小无效");
        }
        jdbc.sql(
                        """
                        INSERT INTO claim_attachment
                            (id,application_id,applicant_id,raw_ref,media_type,size_bytes)
                        VALUES (:id,:application,:applicant,:ref,:media,:size)
                        """)
                .param("id", attachmentId)
                .param("application", applicationId)
                .param("applicant", actor.accountId())
                .param("ref", reference.key())
                .param("media", mediaType)
                .param("size", sizeBytes)
                .update();
        return new Attachment(attachmentId, applicationId, mediaType, sizeBytes, reference);
    }

    @Override
    public long lockAttachmentUpload(Actor actor, UUID applicationId) {
        verifySession(actor);
        var locked =
                jdbc.sql(
                                "SELECT state,version FROM claim_application "
                                        + "WHERE id=? AND applicant_id=? FOR UPDATE")
                        .params(applicationId, actor.accountId())
                        .query(
                                (rs, row) ->
                                        new Object[] {rs.getString("state"), rs.getLong("version")})
                        .optional()
                        .orElseThrow(ClaimQueries::missing);
        String state = (String) locked[0];
        if (!state.equals("draft") && !state.equals("rejected"))
            throw new Failure(CONFLICT, "当前申请状态不允许上传证明");
        return (long) locked[1];
    }

    @Override
    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    public Attachment readableAttachment(Actor actor, UUID applicationId, UUID attachmentId) {
        boolean reviewer = verifySession(actor);
        return jdbc.sql(
                        """
                        SELECT a.id,a.application_id,a.media_type,a.size_bytes,a.raw_ref
                        FROM claim_attachment a
                        JOIN claim_application c ON c.id=a.application_id
                        WHERE a.application_id=:application AND a.id=:attachment
                          AND (c.applicant_id=:actor OR (:reviewer
                            AND c.state IN ('submitted','verifying','reviewing','approved','rejected')
                            AND EXISTS (
                            SELECT FROM submission_attachment sa
                            WHERE sa.application_id=a.application_id
                              AND sa.attachment_id=a.id)))
                        """)
                .param("application", applicationId)
                .param("attachment", attachmentId)
                .param("actor", actor.accountId())
                .param("reviewer", reviewer)
                .query(
                        (rs, row) ->
                                new Attachment(
                                        rs.getObject("id", UUID.class),
                                        rs.getObject("application_id", UUID.class),
                                        rs.getString("media_type"),
                                        rs.getInt("size_bytes"),
                                        new ObjectReference(
                                                ObjectReference.Area.PROOF,
                                                rs.getString("raw_ref"))))
                .optional()
                .orElseThrow(ClaimQueries::missing);
    }

    private List<UUID> verifiedAttachments(Actor actor, UUID id, List<UUID> attachments) {
        if (attachments == null || attachments.isEmpty()) return List.of();
        if (attachments.size() > 5 || Set.copyOf(attachments).size() != attachments.size())
            throw new Failure(INVALID_INPUT, "附件数量或格式无效");
        var found =
                jdbc.sql(
                                """
                SELECT id FROM claim_attachment WHERE application_id=:id AND applicant_id=:owner
                AND id IN (:ids)
                """)
                        .param("id", id)
                        .param("owner", actor.accountId())
                        .param("ids", attachments)
                        .query(UUID.class)
                        .list();
        if (found.size() != attachments.size()) throw new Failure(INVALID_INPUT, "请使用本申请已上传的附件");
        return attachments;
    }

    private static List<String> evidenceRefs(Evidence evidence, List<UUID> attachments) {
        List<String> refs = new ArrayList<>();
        if (evidence.orcid() != null) refs.add("orcid:" + evidence.orcid());
        if (evidence.institutionUrl() != null) refs.add(evidence.institutionUrl());
        if (evidence.doi() != null) refs.add("doi:" + evidence.doi());
        for (UUID attachment : attachments) refs.add("attachment:" + attachment);
        return refs;
    }

    private void store(Actor actor, UUID id, Draft draft) {
        verifiedAttachments(actor, id, draft.evidence().attachmentIds());
        // draft_guard 负责递增草稿版本。申请版本和正式材料版本只在办理状态改变时推进。
        jdbc.sql(
                        """
                INSERT INTO claim_draft(application_id,applicant_id,statement,evidence)
                VALUES (?,?,?,CAST(? AS jsonb))
                ON CONFLICT(application_id) DO UPDATE
                SET statement=EXCLUDED.statement,evidence=EXCLUDED.evidence
                """)
                .params(
                        id,
                        actor.accountId(),
                        draft.statement(),
                        mapper.writeValueAsString(draft.evidence()))
                .update();
    }

    private Receipt receipt(UUID id) {
        return jdbc.sql(
                        """
                SELECT c.portal_id,c.state,c.version,c.material_version,c.decision_reason,
                    greatest(c.updated_at,d.updated_at) AS updated_at,coalesce(d.version,0) AS draft_version
                FROM claim_application c LEFT JOIN claim_draft d ON d.application_id=c.id WHERE c.id=?
                """)
                .param(id)
                .query(
                        (rs, n) ->
                                new Receipt(
                                        id,
                                        rs.getObject("portal_id", UUID.class),
                                        State.valueOf(rs.getString("state")),
                                        rs.getLong("version"),
                                        rs.getInt("material_version"),
                                        rs.getTimestamp("updated_at").toInstant(),
                                        rs.getLong("draft_version"),
                                        rs.getString("decision_reason")))
                .single();
    }
}
