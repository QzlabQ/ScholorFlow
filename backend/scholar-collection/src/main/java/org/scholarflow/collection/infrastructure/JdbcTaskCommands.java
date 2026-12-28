package org.scholarflow.collection.infrastructure;

import java.sql.SQLException;
import java.time.OffsetDateTime;
import java.util.UUID;
import org.scholarflow.collection.api.SourceException;
import org.scholarflow.collection.api.SourceException.Kind;
import org.scholarflow.collection.api.TaskCommands;
import org.scholarflow.common.api.AuditTrail;
import org.scholarflow.common.api.RequestContext;
import org.springframework.dao.DataAccessException;
import org.springframework.jdbc.core.simple.JdbcClient;

public final class JdbcTaskCommands implements TaskCommands {
    private final JdbcClient jdbc;
    private final AuditTrail audit;

    public JdbcTaskCommands(JdbcClient jdbc, AuditTrail audit) {
        this.jdbc = jdbc;
        this.audit = audit;
    }

    @Override
    public Receipt create(RequestContext context, UUID actor, Draft draft, String key) {
        String version =
                jdbc.sql("SELECT config_version FROM data_source WHERE id=? AND enabled FOR SHARE")
                        .param(draft.source())
                        .query(String.class)
                        .optional()
                        .orElseThrow(() -> new SourceException(Kind.NOT_FOUND, "来源不存在或未启用"));
        if (!version.equals(draft.config())) throw conflict();
        if (draft.importId() != null
                && !jdbc.sql("SELECT EXISTS(SELECT FROM source_import WHERE id=? AND source_id=?)")
                        .params(draft.importId(), draft.source())
                        .query(Boolean.class)
                        .single()) throw new SourceException(Kind.NOT_FOUND, "该来源未登记此文件");
        if (draft.previous() != null
                && !jdbc.sql(
                                "SELECT EXISTS(SELECT FROM collection_task WHERE id=? AND source_id=? AND state IN ('success','stopped'))")
                        .params(draft.previous(), draft.source())
                        .query(Boolean.class)
                        .single()) throw conflict();
        UUID id =
                jdbc.sql(
                                """
        INSERT INTO collection_task(source_id,created_by,name,config_version,mode,scope,import_id,previous_task_id,scheduled_at,request_key)
        VALUES (?,?,?,?,?,?::jsonb || CASE WHEN ?='incremental' THEN jsonb_build_object('cutoff',clock_timestamp()) ELSE '{}'::jsonb END,
        ?,?,coalesce(?::timestamptz,now()),?) RETURNING id
        """)
                        .params(
                                draft.source(),
                                actor,
                                draft.name(),
                                draft.config(),
                                draft.mode(),
                                draft.scopeJson(),
                                draft.mode(),
                                draft.importId(),
                                draft.previous(),
                                draft.scheduled(),
                                key)
                        .query(UUID.class)
                        .single();
        audit.record(
                new AuditTrail.Context(context, "task_created", null, null, null),
                new AuditTrail.Action("collection_task", id, "create"));
        return receipt(id);
    }

    @Override
    public long lockVersion(UUID id) {
        return jdbc.sql("SELECT version FROM collection_task WHERE id=? FOR UPDATE")
                .param(id)
                .query(Long.class)
                .optional()
                .orElseThrow(() -> new SourceException(Kind.NOT_FOUND, "采集任务不存在"));
    }

    @Override
    public Receipt control(UUID request, UUID actor, UUID id, long version, Action action) {
        try {
            jdbc.sql("SELECT control_task(?,?,?,?,?)")
                    .params(id, version, actor, action.name(), request)
                    .query(Long.class)
                    .single();
        } catch (DataAccessException ex) {
            if (ex.getMostSpecificCause() instanceof SQLException sql
                    && "P0001".equals(sql.getSQLState())
                    && sql.getMessage().contains("CONFLICT")) throw conflict();
            throw ex;
        }
        return receipt(id);
    }

    private Receipt receipt(UUID id) {
        return jdbc.sql(
                        "SELECT state,version,stop_requested,retry_count,updated_at FROM collection_task WHERE id=?")
                .param(id)
                .query(
                        (rs, n) ->
                                new Receipt(
                                        id,
                                        rs.getString("state"),
                                        rs.getLong("version"),
                                        rs.getBoolean("stop_requested"),
                                        rs.getInt("retry_count"),
                                        rs.getObject("updated_at", OffsetDateTime.class)
                                                .toInstant()))
                .single();
    }

    private static SourceException conflict() {
        return new SourceException(Kind.CONFLICT, "来源配置或任务状态已变化，请重新查询");
    }
}
