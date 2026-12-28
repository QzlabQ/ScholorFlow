package org.scholarflow.web.infrastructure;

import java.time.OffsetDateTime;
import java.util.List;
import java.util.Optional;
import java.util.OptionalLong;
import java.util.UUID;
import org.scholarflow.web.application.CorrectionStore;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

@Repository
class JdbcCorrectionStore implements CorrectionStore {
    private final JdbcClient jdbc;

    JdbcCorrectionStore(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    @Override
    public OptionalLong lockPublicTargetVersion(String targetType, UUID targetId) {
        String sql =
                switch (targetType) {
                    case "achievement" ->
                            "SELECT record_version FROM achievement WHERE id=? AND review_status='reviewed' AND visibility='public' FOR UPDATE";
                    case "scholar" ->
                            "SELECT version FROM scholar WHERE id=? AND is_public FOR UPDATE";
                    case "institution" ->
                            "SELECT version FROM institution WHERE id=? AND is_public FOR UPDATE";
                    case "portal" ->
                            """
                            SELECT p.version FROM scholar_portal p
                            JOIN scholar s ON s.id=p.scholar_id
                            WHERE p.id=? AND s.is_public
                            FOR UPDATE OF p,s
                            """;
                    case "contribution" ->
                            """
                            SELECT a.record_version FROM contribution c
                            JOIN achievement a ON a.id=c.achievement_id
                            WHERE c.id=? AND a.review_status='reviewed' AND a.visibility='public'
                            FOR UPDATE OF a
                            """;
                    default -> throw new IllegalArgumentException("Unsupported correction target");
                };
        return jdbc.sql(sql).param(targetId).query(Long.class).optional().stream()
                .mapToLong(Long::longValue)
                .findFirst();
    }

    @Override
    public void submit(
            UUID correctionId,
            UUID receiptNo,
            String requestKey,
            UUID reporterId,
            String targetType,
            UUID targetId,
            long expectedVersion,
            String issueType,
            String reason,
            String evidenceUrl,
            String receiptDigest) {
        jdbc.sql(
                        """
                INSERT INTO correction_request(
                    id,receipt_no,request_key,reporter_id,target_type,target_id,expected_version,
                    issue_type,reason,evidence_ref,receipt_digest)
                VALUES (:id,:receipt_no,:request_key,:reporter_id,:target_type,:target_id,
                        :expected_version,:issue_type,:reason,:evidence_url,:receipt_digest)
                """)
                .param("id", correctionId)
                .param("receipt_no", receiptNo)
                .param("request_key", requestKey)
                .param("reporter_id", reporterId)
                .param("target_type", targetType)
                .param("target_id", targetId)
                .param("expected_version", expectedVersion)
                .param("issue_type", issueType)
                .param("reason", reason)
                .param("evidence_url", evidenceUrl)
                .param("receipt_digest", receiptDigest)
                .update();
    }

    @Override
    public Optional<Receipt> receiptByCorrectionId(UUID correctionId) {
        return jdbc.sql("SELECT id,receipt_no,state FROM correction_request WHERE id=?")
                .param(correctionId)
                .query(
                        (rs, row) ->
                                new Receipt(
                                        rs.getObject("id", UUID.class),
                                        rs.getObject("receipt_no", UUID.class),
                                        rs.getString("state")))
                .optional();
    }

    @Override
    public Optional<Receipt> receipt(UUID receiptNo, String receiptDigest) {
        return jdbc.sql(
                        """
                SELECT id,receipt_no,state FROM correction_request
                WHERE receipt_no=? AND receipt_digest=?
                """)
                .params(receiptNo, receiptDigest)
                .query(
                        (rs, row) ->
                                new Receipt(
                                        rs.getObject("id", UUID.class),
                                        rs.getObject("receipt_no", UUID.class),
                                        rs.getString("state")))
                .optional();
    }

    @Override
    public Page list(UUID reporterId, boolean reporterOnly, String state, int page, int pageSize) {
        String filter =
                "WHERE (?::boolean=false OR reporter_id=?::uuid) AND (?::text IS NULL OR state=?::text)";
        long total =
                jdbc.sql("SELECT count(*) FROM correction_request " + filter)
                        .params(reporterOnly, reporterId, state, state)
                        .query(Long.class)
                        .single();
        List<Summary> items =
                jdbc.sql(
                                """
                SELECT id,state,target_id,target_type,expected_version,created_at,issue_type,receipt_no
                FROM correction_request
                """
                                        + filter
                                        + " ORDER BY created_at DESC,id ASC LIMIT ? OFFSET ?")
                        .params(
                                reporterOnly,
                                reporterId,
                                state,
                                state,
                                pageSize,
                                (long) (page - 1) * pageSize)
                        .query(
                                (rs, row) ->
                                        new Summary(
                                                rs.getObject("id", UUID.class),
                                                rs.getString("state"),
                                                rs.getObject("target_id", UUID.class),
                                                rs.getString("target_type"),
                                                rs.getLong("expected_version"),
                                                instant(
                                                        rs.getObject(
                                                                "created_at",
                                                                OffsetDateTime.class)),
                                                rs.getString("issue_type"),
                                                rs.getObject("receipt_no", UUID.class)))
                        .list();
        return new Page(items, total, page, pageSize);
    }

    @Override
    public Optional<Detail> detail(UUID correctionId, UUID reporterId, boolean administrator) {
        return jdbc.sql(
                        """
                SELECT id,state,target_id,target_type,expected_version,created_at,issue_type,
                    reason,evidence_ref,decision_reason
                FROM correction_request
                WHERE id=? AND (reporter_id=? OR ?::boolean)
                """)
                .params(correctionId, reporterId, administrator)
                .query(
                        (rs, row) ->
                                new Detail(
                                        rs.getObject("id", UUID.class),
                                        rs.getString("state"),
                                        rs.getObject("target_id", UUID.class),
                                        rs.getString("target_type"),
                                        rs.getLong("expected_version"),
                                        instant(rs.getObject("created_at", OffsetDateTime.class)),
                                        rs.getString("issue_type"),
                                        rs.getString("reason"),
                                        rs.getString("evidence_ref"),
                                        rs.getString("decision_reason")))
                .optional();
    }

    private static java.time.Instant instant(OffsetDateTime value) {
        return value.toInstant();
    }
}
