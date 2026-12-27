package org.scholarflow.collection.infrastructure;

import java.util.Optional;
import java.util.UUID;
import org.scholarflow.collection.api.OriginalRecord;
import org.scholarflow.collection.api.OriginalRecords;
import org.scholarflow.collection.domain.SourceRules;
import org.springframework.jdbc.core.simple.JdbcClient;

/** 从正式保存的原件版本读取展示摘要，批次编号按提交时间和编号排序。 */
public final class JdbcOriginalRecords implements OriginalRecords {
    private final JdbcClient jdbc;

    public JdbcOriginalRecords(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    @Override
    public Optional<OriginalRecord> get(UUID recordId) {
        return jdbc.sql(
                        """
                SELECT r.id, r.source_id, s.enabled, r.source_url, r.collected_at,
                       r.last_seen_at, r.license_note, r.source_record_id, r.digest
                  FROM source_record r
                  JOIN data_source s ON s.id = r.source_id
                 WHERE r.id = ?
                """)
                .param(recordId)
                .query(
                        (row, index) ->
                                new OriginalRecord(
                                        row.getObject("id", UUID.class),
                                        row.getObject("source_id", UUID.class),
                                        row.getBoolean("enabled"),
                                        SourceRules.redactEndpoint(row.getString("source_url")),
                                        row.getTimestamp("collected_at").toInstant(),
                                        row.getTimestamp("last_seen_at").toInstant(),
                                        row.getString("license_note"),
                                        row.getString("source_record_id"),
                                        jdbc.sql(
                                                        """
                                SELECT DISTINCT e.batch_id
                                  FROM processing_entry e
                                  JOIN processing_batch b ON b.id = e.batch_id
                                 WHERE e.record_id = ?
                                 ORDER BY e.batch_id
                                """)
                                                .param(recordId)
                                                .query(UUID.class)
                                                .list(),
                                        row.getString("digest")))
                .optional();
    }
}
