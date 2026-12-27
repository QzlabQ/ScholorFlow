package org.scholarflow.portal.infrastructure;

import static org.scholarflow.common.api.ApplicationError.Code.*;

import java.util.UUID;
import org.scholarflow.portal.api.Claims;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.databind.ObjectMapper;

@Transactional(propagation = Propagation.MANDATORY)
class JdbcClaims implements Claims {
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

    private void store(Actor actor, UUID id, Draft draft) {
        var attachments = draft.evidence().attachmentIds();
        if (attachments != null && !attachments.isEmpty()) {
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
            if (found.size() != attachments.size())
                throw new Failure(INVALID_INPUT, "请使用本申请已上传的附件");
        }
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
