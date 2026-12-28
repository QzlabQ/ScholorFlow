package org.scholarflow.portal.infrastructure;

import static org.scholarflow.common.api.ApplicationError.Code.*;
import static org.scholarflow.portal.api.Claims.*;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import org.springframework.jdbc.core.simple.JdbcClient;
import tools.jackson.databind.ObjectMapper;

/** 列表、详情和时间线都在调用方的只读快照中组装。未提交的草稿只与本人的申请关联。 */
final class ClaimQueries {
    private static final String SUMMARY =
            """
            SELECT c.id,c.portal_id,c.state,c.version,c.material_version,c.applicant_id,
                   s.name, greatest(c.updated_at,d.updated_at) AS last_update, m.submitted_at
            """;
    private static final String FROM =
            """
             FROM claim_application c JOIN scholar_portal p ON p.id=c.portal_id
             JOIN scholar s ON s.id=p.scholar_id
             LEFT JOIN claim_submission m ON m.application_id=c.id AND m.material_version=c.material_version
             LEFT JOIN claim_draft d ON d.application_id=c.id AND d.applicant_id=:actor
            """;
    private static final String QUEUE =
            """
             c.applicant_id<>:actor AND c.state IN ('submitted','verifying','reviewing','approved','rejected')
             AND m.application_id IS NOT NULL
            """;

    private final JdbcClient jdbc;
    private final ObjectMapper mapper;

    ClaimQueries(JdbcClient jdbc, ObjectMapper mapper) {
        this.jdbc = jdbc;
        this.mapper = mapper;
    }

    static Failure missing() {
        return new Failure(NOT_FOUND, "申请不存在或不可见");
    }

    Page list(UUID actor, boolean mine, State state, int page, int size) {
        String where =
                FROM
                        + " WHERE "
                        + (mine ? "c.applicant_id=:actor" : QUEUE)
                        + (state == null ? "" : " AND c.state=:state");
        var count = jdbc.sql("SELECT count(*) " + where).param("actor", actor);
        var data =
                jdbc.sql(
                                SUMMARY
                                        + where
                                        + " ORDER BY last_update DESC,c.id LIMIT :size OFFSET :offset")
                        .param("actor", actor)
                        .param("size", size)
                        .param("offset", (page - 1L) * size);
        if (state != null) {
            count.param("state", state.name());
            data.param("state", state.name());
        }
        long total = count.query(Long.class).single();
        var items = data.query((rs, n) -> summary(rs)).list();
        return new Page(items, total, page, size, (long) page * size < total);
    }

    private static Summary summary(ResultSet rs) throws SQLException {
        Timestamp submitted = rs.getTimestamp("submitted_at");
        return new Summary(
                rs.getObject("id", UUID.class),
                rs.getObject("portal_id", UUID.class),
                State.valueOf(rs.getString("state")),
                rs.getLong("version"),
                rs.getInt("material_version"),
                rs.getTimestamp("last_update").toInstant(),
                rs.getObject("applicant_id", UUID.class),
                rs.getString("name"),
                submitted == null ? null : submitted.toInstant());
    }

    Detail detail(UUID actor, boolean reviewer, UUID id) {
        String query =
                SUMMARY
                        + """
                ,c.created_at,c.updated_at,c.decision_reason,c.statement AS original,
                d.version AS draft_version,d.statement AS draft_statement,d.evidence AS draft_evidence,
                m.statement AS submitted_statement,m.orcid,m.institution_url,m.doi,
                ARRAY(SELECT a.attachment_id FROM submission_attachment a
                  WHERE a.application_id=m.application_id AND a.material_version=m.material_version
                  ORDER BY a.position_no) AS attachments
                """
                        + FROM
                        + " WHERE c.id=:id AND (c.applicant_id=:actor OR (:reviewer AND "
                        + QUEUE
                        + "))";
        return jdbc.sql(query)
                .param("actor", actor)
                .param("id", id)
                .param("reviewer", reviewer)
                .query(
                        (rs, n) -> {
                            var claim = summary(rs);
                            boolean mine = claim.applicantId().equals(actor);
                            String reason = rs.getString("decision_reason");
                            String raw = rs.getString("draft_evidence");
                            var draft = raw == null ? null : mapper.readValue(raw, Evidence.class);
                            String text = rs.getString("draft_statement");
                            boolean editing = claim.state() == State.draft && draft != null;
                            boolean supplement = claim.state() == State.rejected && draft != null;
                            var evidence =
                                    new Evidence(
                                            rs.getString("orcid"),
                                            rs.getString("institution_url"),
                                            rs.getString("doi"),
                                            claim.submittedAt() == null
                                                    ? null
                                                    : List.of(
                                                            (UUID[])
                                                                    rs.getArray("attachments")
                                                                            .getArray()));
                            String statement =
                                    claim.submittedAt() == null
                                            ? rs.getString("original")
                                            : rs.getString("submitted_statement");
                            var steps =
                                    history(
                                            claim,
                                            rs.getTimestamp("created_at").toInstant(),
                                            rs.getTimestamp("updated_at").toInstant(),
                                            reason);
                            return new Detail(
                                    claim,
                                    mine ? rs.getLong("draft_version") : null,
                                    editing ? text : statement,
                                    editing ? draft : evidence,
                                    steps,
                                    reason,
                                    supplement ? text : null,
                                    supplement ? draft : null);
                        })
                .optional()
                .orElseThrow(ClaimQueries::missing);
    }

    // 只展示有实际记录的时间。提交事件取材料版本，办理事件取操作记录，不向申请人返回内部备注。
    private List<Step> history(Summary claim, Instant created, Instant updated, String reason) {
        var steps = new ArrayList<Step>();
        steps.add(new Step(State.draft, created, null));
        steps.addAll(
                jdbc.sql(
                                """
                SELECT 'submitted' AS state,submitted_at AS event_at,NULL AS feedback,0 AS sequence
                FROM claim_submission WHERE application_id=:id
                UNION ALL
                SELECT after_ref->>'state',created_at,
                       CASE WHEN after_ref->>'state'='rejected' THEN reason END,1
                FROM audit_log WHERE object_type='claim' AND object_id=:id
                  AND after_ref->>'state' IN ('draft','verifying','reviewing','approved','rejected','withdrawn')
                ORDER BY event_at,sequence
                """)
                        .param("id", claim.applicationId())
                        .query(
                                (rs, n) ->
                                        new Step(
                                                State.valueOf(rs.getString("state")),
                                                rs.getTimestamp("event_at").toInstant(),
                                                rs.getString("feedback")))
                        .list());
        if (steps.getLast().state() != claim.state())
            steps.add(new Step(claim.state(), updated, reason));
        return List.copyOf(steps);
    }

    Material submission(UUID actor, boolean reviewer, UUID id, int materialVersion) {
        return jdbc.sql(
                        """
                        SELECT m.application_id,m.material_version,m.statement,
                               m.orcid,m.institution_url,m.doi,m.submitted_at,
                               ARRAY(SELECT a.attachment_id FROM submission_attachment a
                                 WHERE a.application_id=m.application_id AND a.material_version=m.material_version
                                 ORDER BY a.position_no) AS attachments
                        FROM claim_submission m
                        JOIN claim_application c ON c.id=m.application_id
                        WHERE m.application_id=:id AND m.material_version=:materialVersion
                          AND (c.applicant_id=:actor OR (:reviewer AND c.applicant_id<>:actor
                            AND c.state IN ('submitted','verifying','reviewing','approved','rejected')))
                        """)
                .param("actor", actor)
                .param("reviewer", reviewer)
                .param("id", id)
                .param("materialVersion", materialVersion)
                .query(
                        (rs, n) -> {
                            var attachments =
                                    List.of((UUID[]) rs.getArray("attachments").getArray());
                            return new Material(
                                    rs.getObject("application_id", UUID.class),
                                    rs.getInt("material_version"),
                                    rs.getString("statement"),
                                    new Evidence(
                                            rs.getString("orcid"),
                                            rs.getString("institution_url"),
                                            rs.getString("doi"),
                                            attachments.isEmpty() ? null : attachments),
                                    rs.getTimestamp("submitted_at").toInstant());
                        })
                .optional()
                .orElseThrow(ClaimQueries::missing);
    }
}
