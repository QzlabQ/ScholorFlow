package org.scholarflow.collection.infrastructure;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.scholarflow.collection.api.SourceConfig;
import org.scholarflow.collection.api.SourceDraft;
import org.scholarflow.collection.api.SourceException;
import org.scholarflow.collection.api.SourceException.Kind;
import org.scholarflow.collection.api.SourcePage;
import org.scholarflow.collection.api.Sources;
import org.scholarflow.collection.domain.SourceRules;
import org.scholarflow.common.api.AuditTrail;
import org.scholarflow.common.api.RequestContext;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

/** 来源登记、详情和配置版本替换。每次变更与操作记录在同一事务内提交。 */
public final class JdbcSources implements Sources {
    private static final String COLUMNS =
            "id, config_version, source_name, endpoint, license_note, enabled, min_interval_ms, verified_at";

    private final JdbcClient jdbc;
    private final AuditTrail audit;
    private final TransactionTemplate transaction;

    public JdbcSources(JdbcClient jdbc, PlatformTransactionManager manager, AuditTrail audit) {
        this.jdbc = jdbc;
        this.audit = audit;
        transaction = new TransactionTemplate(manager);
        transaction.setIsolationLevel(TransactionDefinition.ISOLATION_READ_COMMITTED);
        transaction.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRED);
    }

    @Override
    public SourcePage list(Boolean enabled, int page, int pageSize) {
        if (page < 1 || pageSize < 1 || pageSize > 100) {
            throw new SourceException(Kind.INVALID_INPUT, "分页参数无效");
        }
        String filter = enabled == null ? "" : " WHERE enabled = :enabled";
        var countQuery = jdbc.sql("SELECT count(*) FROM data_source" + filter);
        if (enabled != null) countQuery = countQuery.param("enabled", enabled);
        long total = countQuery.query(Long.class).single();
        long offset = ((long) page - 1L) * pageSize;
        if (offset >= total) {
            return new SourcePage(List.of(), total, page, pageSize, false);
        }
        var rowsQuery =
                jdbc.sql(
                                "SELECT "
                                        + COLUMNS
                                        + " FROM data_source"
                                        + filter
                                        + " ORDER BY source_name ASC, id ASC LIMIT :limit OFFSET :offset")
                        .param("limit", pageSize)
                        .param("offset", offset);
        if (enabled != null) rowsQuery = rowsQuery.param("enabled", enabled);
        List<SourceConfig> items = rowsQuery.query(JdbcSources::mapRow).list();
        return new SourcePage(items, total, page, pageSize, offset + items.size() < total);
    }

    @Override
    public Optional<SourceConfig> get(UUID sourceId) {
        return jdbc.sql("SELECT " + COLUMNS + " FROM data_source WHERE id = ?")
                .param(sourceId)
                .query(JdbcSources::mapRow)
                .optional();
    }

    @Override
    public Optional<SourceConfig> getVersion(UUID sourceId, String configVersion) {
        return jdbc.sql(
                        """
                        SELECT (settings->>'id')::uuid AS id,
                               settings->>'config_version' AS config_version,
                               settings->>'source_name' AS source_name,
                               settings->>'endpoint' AS endpoint,
                               settings->>'license_note' AS license_note,
                               (settings->>'enabled')::boolean AS enabled,
                               (settings->>'min_interval_ms')::integer AS min_interval_ms,
                               (settings->>'verified_at')::timestamptz AS verified_at
                          FROM source_config
                         WHERE source_id = ? AND config_version = ?
                        """)
                .params(sourceId, configVersion)
                .query(JdbcSources::mapRow)
                .optional();
    }

    @Override
    public SourceConfig add(RequestContext context, SourceDraft draft) {
        SourceDraft valid = SourceRules.validate(draft);
        return transaction.execute(
                status -> {
                    SourceConfig created;
                    try {
                        created =
                                jdbc.sql(
                                                """
                                                INSERT INTO data_source(
                                                    source_name, endpoint, license_note,
                                                    verified_at, enabled, min_interval_ms, config_version
                                                )
                                                VALUES (?, ?, ?, ?, ?, ?, '1')
                                                RETURNING
                                                """
                                                        + COLUMNS)
                                        .params(
                                                valid.sourceName(),
                                                valid.endpoint(),
                                                valid.licenseNote(),
                                                timestamp(valid.verifiedAt()),
                                                valid.enabled(),
                                                valid.minIntervalMs())
                                        .query(JdbcSources::mapRow)
                                        .single();
                    } catch (DuplicateKeyException duplicate) {
                        throw new SourceException(Kind.CONFLICT, "来源名称已存在");
                    }
                    audit.record(
                            new AuditTrail.Context(context, "source_registered", null, null, null),
                            new AuditTrail.Action(
                                    "data_source", created.sourceId(), "source_created"));
                    return created;
                });
    }

    @Override
    public SourceConfig replace(
            RequestContext context,
            UUID sourceId,
            String expectedConfigVersion,
            SourceDraft draft) {
        String expected = SourceRules.requireVersion(expectedConfigVersion);
        SourceDraft valid = SourceRules.validate(draft);
        return transaction.execute(
                status -> {
                    SourceConfig current =
                            jdbc.sql(
                                            "SELECT "
                                                    + COLUMNS
                                                    + " FROM data_source WHERE id = ? FOR UPDATE")
                                    .param(sourceId)
                                    .query(JdbcSources::mapRow)
                                    .optional()
                                    .orElseThrow(
                                            () -> new SourceException(Kind.NOT_FOUND, "来源不存在"));
                    if (!current.configVersion().equals(expected)) {
                        throw new SourceException(Kind.CONFLICT, "来源配置版本已变化，请重新读取后提交");
                    }
                    if (valid.enabled() && isManualVerificationSource(sourceId, current)) {
                        throw new SourceException(Kind.INVALID_INPUT, "仅供人工核验的来源必须保持停用");
                    }
                    String nextVersion = SourceRules.nextVersion(current.configVersion());
                    SourceConfig updated;
                    try {
                        updated =
                                jdbc.sql(
                                                """
                                                UPDATE data_source
                                                   SET source_name = ?,
                                                       endpoint = ?,
                                                       license_note = ?,
                                                       verified_at = ?,
                                                       enabled = ?,
                                                       min_interval_ms = ?,
                                                       config_version = ?
                                                 WHERE id = ?
                                                RETURNING
                                                """
                                                        + COLUMNS)
                                        .params(
                                                valid.sourceName(),
                                                valid.endpoint(),
                                                valid.licenseNote(),
                                                timestamp(valid.verifiedAt()),
                                                valid.enabled(),
                                                valid.minIntervalMs(),
                                                nextVersion,
                                                sourceId)
                                        .query(JdbcSources::mapRow)
                                        .single();
                    } catch (DuplicateKeyException duplicate) {
                        throw new SourceException(Kind.CONFLICT, "来源名称已存在");
                    }
                    boolean disabled = current.enabled() && !updated.enabled();
                    audit.record(
                            new AuditTrail.Context(
                                    context,
                                    disabled ? "license_revoked" : "source_updated",
                                    null,
                                    null,
                                    null),
                            new AuditTrail.Action(
                                    "data_source",
                                    updated.sourceId(),
                                    disabled ? "source_disabled" : "source_replaced"));
                    return updated;
                });
    }

    private boolean isManualVerificationSource(UUID sourceId, SourceConfig current) {
        if (SourceRules.isManualVerification(
                current.sourceName(), current.endpoint(), current.licenseNote())) {
            return true;
        }
        return jdbc.sql(
                        """
                        SELECT settings->>'source_name' AS source_name,
                               settings->>'endpoint' AS endpoint,
                               settings->>'license_note' AS license_note
                          FROM source_config
                         WHERE source_id = ?
                        """)
                .param(sourceId)
                .query(
                        (row, index) ->
                                SourceRules.isManualVerification(
                                        row.getString("source_name"),
                                        row.getString("endpoint"),
                                        row.getString("license_note")))
                .list()
                .contains(Boolean.TRUE);
    }

    private static Timestamp timestamp(Instant instant) {
        return instant == null ? null : Timestamp.from(instant);
    }

    private static SourceConfig mapRow(ResultSet row, int index) throws SQLException {
        Timestamp verified = row.getTimestamp("verified_at");
        return new SourceConfig(
                row.getObject("id", UUID.class),
                row.getString("config_version"),
                row.getString("source_name"),
                SourceRules.redactEndpoint(row.getString("endpoint")),
                row.getString("license_note"),
                row.getBoolean("enabled"),
                row.getInt("min_interval_ms"),
                verified == null ? null : verified.toInstant());
    }
}
