package org.scholarflow.search.infrastructure;

import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.UUID;
import org.scholarflow.search.api.IndexKind;
import org.scholarflow.search.api.PublicDetails.NamedItem;
import org.scholarflow.search.api.PublicDetails.PublicSource;
import org.springframework.jdbc.core.simple.JdbcClient;

/** 详情共用的公开字段。原始文本和年份的数据库约束比对外接口宽。 */
final class PublicFields {
    private PublicFields() {}

    static String display(String value, String fallback) {
        String text = displayOptional(value);
        return text == null ? fallback : text;
    }

    static String displayOptional(String value) {
        return displayOptional(value, 200);
    }

    static String displayOptional(String value, int limit) {
        if (value == null || value.isBlank()) return null;
        String text = PublicDocuments.display(value, null);
        return text != null && text.codePointCount(0, text.length()) <= limit ? text : null;
    }

    static Integer year(Integer value) {
        return value != null && value >= 1800 && value <= 9999 ? value : null;
    }

    static List<NamedItem> namedItems(JdbcClient jdbc, String sql, UUID id) {
        return jdbc.sql(sql)
                .param("id", id)
                .query(
                        (row, n) ->
                                new NamedItem(
                                        row.getObject("id", UUID.class),
                                        display(row.getString("name"), "已隐藏")))
                .list();
    }

    static List<PublicSource> sources(JdbcClient jdbc, IndexKind kind, UUID id) {
        String records =
                switch (kind) {
                    case ACHIEVEMENT ->
                            """
                            WITH RECURSIVE merged(id) AS (
                              SELECT :id::uuid
                              UNION
                              SELECT m.absorbed_id FROM merge_event m
                              JOIN match_candidate c ON c.id=m.candidate_id
                              JOIN merged parent ON parent.id=m.master_id
                              WHERE c.entity_type='achievement' AND m.rollback_log_id IS NULL
                            )
                            SELECT record_id FROM achievement_source
                            WHERE achievement_id IN (SELECT id FROM merged)
                            """;
                    case SCHOLAR ->
                            "SELECT record_id FROM profile_source WHERE scholar_id=:id AND"
                                    + " display_allowed";
                    case INSTITUTION ->
                            "SELECT record_id FROM profile_source WHERE institution_id=:id AND"
                                    + " display_allowed";
                };
        return jdbc
                .sql(
                        """
                        SELECT d.source_name,r.source_url,r.collected_at,r.license_note,r.published_on,r.verified_at
                        FROM source_record r JOIN data_source d ON d.id=r.source_id
                        WHERE r.id IN (%s) ORDER BY r.collected_at DESC,r.id
                        """
                                .formatted(records))
                .param("id", id)
                .query(
                        (row, n) -> {
                            OffsetDateTime verified =
                                    row.getObject("verified_at", OffsetDateTime.class);
                            return new PublicSource(
                                    display(row.getString("source_name"), "已隐藏"),
                                    row.getString("source_url"),
                                    row.getTimestamp("collected_at").toInstant(),
                                    displayOptional(row.getString("license_note"), 2000),
                                    row.getObject("published_on", LocalDate.class),
                                    verified == null ? null : verified.toInstant());
                        })
                .list()
                .stream()
                .filter(source -> PublicDocuments.isPublicSource(source.sourceUrl()))
                .toList();
    }
}
