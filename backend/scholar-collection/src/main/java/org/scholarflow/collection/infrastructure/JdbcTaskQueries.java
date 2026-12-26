package org.scholarflow.collection.infrastructure;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.util.*;
import org.scholarflow.collection.api.TaskQueries;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

// 分页总数、可见批次和明细使用同一提交快照，不能混入轮询期间刚提交的行。
@Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
public class JdbcTaskQueries implements TaskQueries {
    private final JdbcClient jdbc;

    public JdbcTaskQueries(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    private static final String SUMMARY =
            """
        SELECT p.*,t.name,t.source_id,t.scheduled_at
        """;

    @Override
    public Page<Summary> listTasks(Filter filter, Window window) {
        String from = " FROM collection_task t JOIN data_source d ON d.id=t.source_id ";
        var params = new HashMap<String, Object>();
        String where = " WHERE true ";
        if (filter.sourceId() != null) {
            where += " AND t.source_id=:source";
            params.put("source", filter.sourceId());
        }
        if (filter.state() != null) {
            where += " AND t.state=:state";
            params.put("state", filter.state());
        }
        if (!filter.query().isEmpty()) {
            where +=
                    """
                 AND (strpos(lower(regexp_replace(t.name,'[[:space:]]+',' ','g')),lower(:q))>0
                   OR strpos(lower(regexp_replace(d.source_name,'[[:space:]]+',' ','g')),lower(:q))>0
                   OR strpos(t.id::text,lower(:q))>0)
                """;
            params.put("q", filter.query());
        }
        long total =
                jdbc.sql("SELECT count(*)" + from + where)
                        .params(params)
                        .query(Long.class)
                        .single();
        var rows =
                jdbc.sql(
                                SUMMARY
                                        + from
                                        + " JOIN task_progress p ON p.task_id=t.id "
                                        + where
                                        + " ORDER BY t.created_at DESC,t.id LIMIT :size OFFSET :offset")
                        .params(params)
                        .param("size", window.size())
                        .param("offset", window.offset())
                        .query((rs, n) -> summary(rs))
                        .list();
        return new Page<>(rows, total, window);
    }

    @Override
    public Stats taskStats(UUID sourceId) {
        return jdbc.sql(
                        """
            SELECT count(*) FILTER(WHERE (created_at AT TIME ZONE 'Asia/Shanghai')::date =
                   (now() AT TIME ZONE 'Asia/Shanghai')::date) today,
                   count(*) FILTER(WHERE state='running') running,
                   count(*) FILTER(WHERE state IN ('queued','retry')) pending,
                   count(*) FILTER(WHERE state='failed') failed, now() updated_at
            FROM collection_task WHERE (CAST(:source AS uuid) IS NULL OR source_id=:source)
            """)
                .param("source", sourceId)
                .query(
                        (rs, n) ->
                                new Stats(
                                        rs.getLong("today"),
                                        rs.getLong("running"),
                                        rs.getLong("pending"),
                                        rs.getLong("failed"),
                                        instant(rs, "updated_at")))
                .single();
    }

    @Override
    public Optional<Detail> getTask(UUID taskId) {
        // 范围只投影 Scope 约定的六个字段，排除内部截止时刻、许可快照和翻页凭据。
        return jdbc.sql(
                        SUMMARY
                                + """
            ,t.config_version,t.mode,t.created_at,t.started_at,t.finished_at,t.previous_task_id,
            t.failure_stage,t.error_code,t.failed_at,t.retryable,t.failed_batch_id,
            CASE WHEN t.state IN ('retry','queued') THEN t.next_run_at END next_run_at,
            (scope->>'year_from')::int year_from,(scope->>'year_to')::int year_to,
            (scope->>'updated_since')::timestamptz updated_since,
            coalesce(t.import_id,(scope->>'import_id')::uuid) import_id,
            ARRAY(SELECT jsonb_array_elements_text(scope->'institution_ids')) institutions,
            ARRAY(SELECT jsonb_array_elements_text(scope->'record_ids')) records,
            last.id last_batch_id,last.batch_no
            FROM collection_task t JOIN task_progress p ON p.task_id=t.id
            LEFT JOIN LATERAL (SELECT id,batch_no FROM processing_batch
                WHERE task_id=t.id ORDER BY batch_no DESC LIMIT 1) last ON true
            WHERE t.id=?
            """)
                .param(taskId)
                .query(
                        (rs, n) -> {
                            var summary = summary(rs);
                            var institutions = strings(rs, "institutions");
                            var records = strings(rs, "records");
                            var scope =
                                    new Scope(
                                            rs.getObject("year_from", Integer.class),
                                            rs.getObject("year_to", Integer.class),
                                            institutions.isEmpty()
                                                    ? null
                                                    : institutions.stream()
                                                            .map(UUID::fromString)
                                                            .toList(),
                                            records.isEmpty() ? null : records,
                                            instant(rs, "updated_since"),
                                            rs.getObject("import_id", UUID.class));
                            UUID last = rs.getObject("last_batch_id", UUID.class);
                            return new Detail(
                                    summary,
                                    rs.getString("config_version"),
                                    rs.getString("mode"),
                                    scope,
                                    instant(rs, "created_at"),
                                    instant(rs, "started_at"),
                                    instant(rs, "finished_at"),
                                    failure(rs),
                                    instant(rs, "next_run_at"),
                                    last,
                                    last == null
                                            ? null
                                            : "已提交第 "
                                                    + rs.getInt("batch_no")
                                                    + " 批，共 "
                                                    + summary.counts().processedCount()
                                                    + " 条",
                                    rs.getObject("previous_task_id", UUID.class));
                        })
                .optional();
    }

    private static Failure failure(ResultSet rs) throws SQLException {
        String code = rs.getString("error_code");
        if (code == null) return null;
        // 上游异常可能带查询串和令牌，只按已知错误码生成可展示的原因。
        String message =
                switch (code) {
                    case "SOURCE_RATE_LIMITED" -> "来源限制了请求频率";
                    case "SOURCE_UNAVAILABLE" -> "暂时无法访问来源";
                    case "SOURCE_NOT_APPROVED" -> "来源许可或认证无效";
                    case "SCHEMA_INVALID" -> "来源数据结构不符合要求";
                    case "INDEX_SYNC_FAILED" -> "索引同步失败";
                    case "AUDIT_WRITE_FAILED" -> "操作记录保存失败";
                    default -> "服务暂不可用";
                };
        return new Failure(
                rs.getString("failure_stage"),
                code,
                message,
                rs.getBoolean("retryable"),
                instant(rs, "failed_at"),
                rs.getObject("failed_batch_id", UUID.class));
    }

    @Override
    public Optional<Page<Batch>> listBatches(UUID taskId, Window window) {
        var total =
                jdbc.sql(
                                """
            SELECT count(b.id) FROM collection_task t LEFT JOIN processing_batch b ON b.task_id=t.id
            WHERE t.id=? GROUP BY t.id
            """)
                        .param(taskId)
                        .query(Long.class)
                        .optional();
        if (total.isEmpty()) return Optional.empty();
        // 分开计算候选和待同步事项，避免多条候选与行明细相乘。空批次仍返回零计数。
        var items =
                jdbc.sql(
                                """
            SELECT b.id,b.batch_no,b.committed_at,s.total processed_count,s.accepted accepted_count,
                   s.rejected rejected_count,s.duplicate duplicate_count,s.held held_count,s.warned warning_count,
                   (SELECT count(*) FROM processing_entry e WHERE e.batch_id=b.id AND cardinality(e.errors)>0) error_count,
                   (SELECT count(*) FROM match_candidate c WHERE c.batch_id=b.id AND c.decision='pending') review_pending,
                   (SELECT count(*) FROM update_record u JOIN index_task i ON i.update_id=u.id
                     WHERE u.batch_id=b.id AND i.state NOT IN ('done','obsolete')) sync_pending
            FROM processing_batch b LEFT JOIN batch_summary s ON s.batch_id=b.id
            WHERE b.task_id=? ORDER BY b.batch_no LIMIT ? OFFSET ?
            """)
                        .params(taskId, window.size(), window.offset())
                        .query(
                                (rs, n) ->
                                        new Batch(
                                                taskId,
                                                rs.getObject("id", UUID.class),
                                                rs.getInt("batch_no"),
                                                counts(rs),
                                                instant(rs, "committed_at"),
                                                "已提交第 " + rs.getInt("batch_no") + " 批"))
                        .list();
        return Optional.of(new Page<>(items, total.get(), window));
    }

    @Override
    public Optional<Entries> listEntries(UUID taskId, UUID batchId, Window window) {
        var total =
                jdbc.sql(
                                """
            SELECT count(e.row_no) FROM processing_batch b LEFT JOIN processing_entry e ON e.batch_id=b.id
            WHERE b.task_id=? AND b.id=? GROUP BY b.id
            """)
                        .params(taskId, batchId)
                        .query(Long.class)
                        .optional();
        if (total.isEmpty()) return Optional.empty();
        var items =
                jdbc.sql(
                                """
            SELECT row_no,result,rule_version,record_id,warnings,errors FROM processing_entry
            WHERE batch_id=? ORDER BY row_no LIMIT ? OFFSET ?
            """)
                        .params(batchId, window.size(), window.offset())
                        .query(
                                (rs, n) ->
                                        new Entry(
                                                rs.getInt("row_no"),
                                                rs.getString("result"),
                                                rs.getString("rule_version"),
                                                rs.getObject("record_id", UUID.class),
                                                strings(rs, "warnings"),
                                                strings(rs, "errors")))
                        .list();
        return Optional.of(new Entries(taskId, batchId, new Page<>(items, total.get(), window)));
    }

    private static Summary summary(ResultSet rs) throws SQLException {
        return new Summary(
                rs.getObject("task_id", UUID.class),
                rs.getString("state"),
                rs.getLong("version"),
                rs.getBoolean("stop_requested"),
                rs.getInt("retry_count"),
                instant(rs, "updated_at"),
                rs.getString("name"),
                rs.getObject("source_id", UUID.class),
                counts(rs),
                instant(rs, "scheduled_at"));
    }

    private static Counts counts(ResultSet rs) throws SQLException {
        return new Counts(
                rs.getLong("processed_count"),
                rs.getLong("accepted_count"),
                rs.getLong("rejected_count"),
                rs.getLong("duplicate_count"),
                rs.getLong("held_count"),
                rs.getLong("warning_count"),
                rs.getLong("error_count"),
                rs.getLong("review_pending"),
                rs.getLong("sync_pending"));
    }

    private static Instant instant(ResultSet rs, String column) throws SQLException {
        var timestamp = rs.getTimestamp(column);
        return timestamp == null ? null : timestamp.toInstant();
    }

    private static List<String> strings(ResultSet rs, String column) throws SQLException {
        return List.of((String[]) rs.getArray(column).getArray());
    }
}
