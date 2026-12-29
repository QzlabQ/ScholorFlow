package org.scholarflow.processing.infrastructure;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.stream.Collectors;
import org.scholarflow.common.api.AuditTrail;
import org.scholarflow.common.api.Operator;
import org.scholarflow.common.api.RequestContext;
import org.scholarflow.processing.api.WorkReviews;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

public class JdbcWorkReviews implements WorkReviews {
    private final JdbcClient jdbc;
    private final AuditTrail audit;

    public JdbcWorkReviews(JdbcClient jdbc, AuditTrail audit) {
        this.jdbc = jdbc;
        this.audit = audit;
    }

    private static final String FILTER =
            """
            FROM achievement a
            WHERE (:status::text IS NULL OR a.review_status=:status)
              AND (:q='' OR a.id::text=lower(:q)
                  OR strpos(lower(regexp_replace(a.title,'[[:space:]]+',' ','g')),lower(:q))>0)
            """;

    @Override
    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    public Page queue(Status status, String keyword, int page, int pageSize) {
        String filter = status == null ? null : status.name();
        long total =
                jdbc.sql("SELECT count(*) " + FILTER)
                        .param("status", filter)
                        .param("q", keyword)
                        .query(Long.class)
                        .single();
        long offset = (long) (page - 1) * pageSize;
        var items =
                jdbc.sql(
                                """
                SELECT a.id,a.title,a.type,a.record_version,a.visibility,a.review_status,a.quality_flags,
                       ARRAY(WITH RECURSIVE merged(id) AS (
                           SELECT a.id
                           UNION
                           SELECT m.absorbed_id FROM merge_event m
                           JOIN match_candidate c ON c.id=m.candidate_id
                           JOIN merged parent ON parent.id=m.master_id
                           WHERE c.entity_type='achievement' AND m.rollback_log_id IS NULL
                       ) SELECT DISTINCT r.source_id FROM achievement_source x
                         JOIN source_record r ON r.id=x.record_id
                         WHERE x.achievement_id IN (SELECT id FROM merged)
                         ORDER BY r.source_id) AS sources
                """
                                        + FILTER
                                        + " ORDER BY a.updated_at DESC,a.id LIMIT :limit OFFSET :offset")
                        .param("status", filter)
                        .param("q", keyword)
                        .param("limit", pageSize)
                        .param("offset", offset)
                        .query(JdbcWorkReviews::item)
                        .list();
        return new Page(items, total, page, pageSize, offset + items.size() < total);
    }

    @Override
    @Transactional(propagation = Propagation.MANDATORY)
    public UUID decide(RequestContext context, Target target, Decision decision, UUID evidenceId) {
        return apply(context, List.of(target), decision, evidenceId, false).getFirst();
    }

    @Override
    @Transactional(propagation = Propagation.MANDATORY)
    public List<UUID> approve(RequestContext context, List<Target> targets, UUID evidenceId) {
        return apply(context, targets, new Decision(Status.reviewed, false), evidenceId, true);
    }

    private record Current(UUID id, long version, String status) {}

    private List<UUID> apply(
            RequestContext context,
            List<Target> targets,
            Decision decision,
            UUID evidenceId,
            boolean bulk) {
        if (!(context.operator().orElseThrow() instanceof Operator.Human) || evidenceId == null)
            throw new IllegalArgumentException("Missing reviewer or evidence");
        var ids = targets.stream().map(Target::achievementId).toList();
        if (ids.isEmpty() || ids.size() > 100 || ids.stream().distinct().count() != ids.size())
            throw new IllegalArgumentException("Invalid review targets");

        // 交叉批次按同一顺序取锁，返回结果仍按提交顺序排列。
        var locked =
                jdbc.sql(
                                """
                SELECT id,record_version,review_status FROM achievement
                WHERE id IN (:ids) ORDER BY id FOR UPDATE
                """)
                        .param("ids", ids)
                        .query(
                                (rs, n) ->
                                        new Current(
                                                rs.getObject(1, UUID.class),
                                                rs.getLong(2),
                                                rs.getString(3)))
                        .list();
        if (locked.size() != ids.size()) {
            if (bulk) throw new Conflict();
            throw new Missing();
        }
        Map<UUID, Long> versions =
                targets.stream()
                        .collect(Collectors.toMap(Target::achievementId, Target::expectedVersion));
        for (var work : locked) {
            if (work.version() != versions.get(work.id())
                    || bulk && !"pending".equals(work.status())) throw new Conflict();
        }
        if (jdbc.sql(
                        """
                SELECT EXISTS(SELECT FROM merge_event m JOIN match_candidate c ON c.id=m.candidate_id
                    WHERE c.entity_type='achievement' AND m.absorbed_id IN (:ids) AND m.rollback_log_id IS NULL)
                """)
                .param("ids", ids)
                .query(Boolean.class)
                .single()) throw new Conflict();
        if (bulk) checkOrdinary(ids);

        audit.prepareAchievement(
                new AuditTrail.Context(
                        context, bulk ? "bulk_approve" : "work_review", evidenceId, null, null));
        // publish_change 在同一事务写入操作记录、版本、主要原件和索引待办。
        int updated =
                jdbc.sql(
                                """
                UPDATE achievement SET review_status=:status,visibility=:visibility,record_version=record_version+1
                WHERE id IN (:ids)
                """)
                        .param("status", decision.status().name())
                        .param("visibility", decision.makePublic() ? "public" : "private")
                        .param("ids", ids)
                        .update();
        if (updated != ids.size()) throw new Conflict();
        // 其余原件也要随本版保留，以免重放时读到后来新增的出处。
        jdbc.sql(
                        """
                INSERT INTO update_source(update_id,record_id)
                SELECT u.id,x.record_id FROM achievement a
                JOIN update_record u ON u.entity_type='achievement' AND u.entity_id=a.id AND u.to_version=a.record_version
                JOIN achievement_source x ON x.achievement_id=a.id
                WHERE a.id IN (:ids) AND x.record_id<>a.primary_source_id
                UNION
                SELECT u.id,x.record_id FROM achievement a
                JOIN update_record u ON u.entity_type='achievement' AND u.entity_id=a.id AND u.to_version=a.record_version
                JOIN achievement_source x ON x.achievement_id IN (
                    WITH RECURSIVE merged(id) AS (
                        SELECT a.id
                        UNION
                        SELECT m.absorbed_id FROM merge_event m
                        JOIN match_candidate c ON c.id=m.candidate_id
                        JOIN merged parent ON parent.id=m.master_id
                        WHERE c.entity_type='achievement' AND m.rollback_log_id IS NULL
                    ) SELECT id FROM merged WHERE id<>a.id
                )
                WHERE a.id IN (:ids)
                """)
                .param("ids", ids)
                .update();
        var changes =
                jdbc.sql(
                                """
                SELECT u.id FROM unnest(?::uuid[]) WITH ORDINALITY AS requested(id,seq)
                JOIN achievement a ON a.id=requested.id
                JOIN update_record u ON u.entity_type='achievement' AND u.entity_id=a.id AND u.to_version=a.record_version
                ORDER BY requested.seq
                """)
                        .param(ids.toArray(UUID[]::new))
                        .query(UUID.class)
                        .list();
        if (changes.size() != ids.size()) throw new Conflict();
        return changes;
    }

    private void checkOrdinary(List<UUID> ids) {
        var sources =
                jdbc.sql(
                                """
                WITH RECURSIVE merged(id) AS (
                    SELECT id FROM achievement WHERE id IN (:ids)
                    UNION
                    SELECT m.absorbed_id FROM merge_event m
                    JOIN match_candidate c ON c.id=m.candidate_id
                    JOIN merged parent ON parent.id=m.master_id
                    WHERE c.entity_type='achievement' AND m.rollback_log_id IS NULL
                )
                SELECT enabled AND verified_at IS NOT NULL FROM data_source
                WHERE id IN (SELECT r.source_id FROM source_record r JOIN achievement_source x ON x.record_id=r.id
                             WHERE x.achievement_id IN (SELECT id FROM merged))
                ORDER BY id FOR SHARE
                """)
                        .param("ids", ids)
                        .query(Boolean.class)
                        .list();
        if (sources.isEmpty() || sources.contains(false)) throw new Conflict();
        boolean disputed =
                jdbc.sql(
                                """
                WITH signatures AS (SELECT id FROM contribution WHERE achievement_id IN (:ids))
                SELECT EXISTS(
                    SELECT FROM match_candidate WHERE decision='pending' AND
                      ((entity_type='achievement' AND (left_id IN (:ids) OR right_id IN (:ids)))
                       OR (entity_type='contribution_scholar' AND left_id IN (SELECT id FROM signatures)))
                ) OR EXISTS(
                    SELECT FROM correction_request WHERE state IN ('submitted','processing')
                      AND issue_type IN ('privacy','ownership','authorship')
                      AND ((target_type='achievement' AND target_id IN (:ids))
                        OR (target_type='contribution' AND target_id IN (SELECT id FROM signatures)))
                )
                """)
                        .param("ids", ids)
                        .query(Boolean.class)
                        .single();
        if (disputed) throw new Conflict();
    }

    @Override
    public List<Item> results(List<UUID> changes) {
        // 回执只保存不可变的更新编号。即使成果已被撤回，重试也能返回当时的决定。
        var items =
                jdbc.sql(
                                """
                SELECT a.id,a.title,a.type,a.record_version,a.visibility,a.review_status,a.quality_flags,
                       ARRAY(SELECT DISTINCT r.source_id FROM update_source x JOIN source_record r ON r.id=x.record_id
                             WHERE x.update_id=u.id ORDER BY r.source_id) AS sources
                FROM unnest(?::uuid[]) WITH ORDINALITY AS requested(id,seq)
                JOIN update_record u ON u.id=requested.id AND u.entity_type='achievement'
                JOIN audit_log l ON l.id=u.audit_id
                CROSS JOIN LATERAL jsonb_populate_record(NULL::achievement,l.after_ref) a
                ORDER BY requested.seq
                """)
                        .param(changes.toArray(UUID[]::new))
                        .query(JdbcWorkReviews::item)
                        .list();
        if (items.size() != changes.size()) throw new Conflict();
        return items;
    }

    private static Item item(ResultSet rs, int row) throws SQLException {
        return new Item(
                rs.getObject("id", UUID.class),
                rs.getString("title"),
                rs.getString("type"),
                rs.getLong("record_version"),
                rs.getString("visibility"),
                Status.valueOf(rs.getString("review_status")),
                Arrays.asList((String[]) rs.getArray("quality_flags").getArray()),
                Arrays.asList((UUID[]) rs.getArray("sources").getArray()));
    }
}
