package org.scholarflow.search.infrastructure;

import static org.scholarflow.search.infrastructure.PublicFields.*;

import java.time.Instant;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import org.scholarflow.search.api.IndexKind;
import org.scholarflow.search.api.PublicDetails;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

// 详情中的公开资格、出处、关联资料和版本必须来自同一个正式库快照。
@Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
class JdbcPublicDetails implements PublicDetails {
    private final JdbcClient jdbc;
    private final PublicSuggestions suggestions;

    JdbcPublicDetails(JdbcClient jdbc, PublicSuggestions suggestions) {
        this.jdbc = jdbc;
        this.suggestions = suggestions;
    }

    @Override
    @Transactional(propagation = Propagation.NOT_SUPPORTED)
    public List<Suggestion> suggest(String q, IndexKind kind, int limit) {
        return suggestions.suggest(q, kind, limit);
    }

    @Override
    public DomainTree getDomains() {
        long version =
                jdbc.sql("SELECT version FROM cache_epoch WHERE namespace='tree'")
                        .query(Long.class)
                        .single();
        var items =
                jdbc.sql(
                                """
                                SELECT d.id, d.name, d.code, p.id AS parent_id
                                FROM domain d LEFT JOIN domain p ON p.id=d.parent_id AND p.enabled
                                WHERE d.enabled ORDER BY d.code, d.id
                                """)
                        .query(
                                (row, n) ->
                                        new Domain(
                                                row.getObject("id", UUID.class),
                                                display(row.getString("name"), "已隐藏"),
                                                row.getString("code"),
                                                row.getObject("parent_id", UUID.class)))
                        .list();
        return new DomainTree(items, version);
    }

    @Override
    public Optional<WorkDetail> getWorkDetail(UUID id) {
        return new WorkDetails(jdbc).find(id);
    }

    @Override
    public Optional<Scholar> getScholarDetail(UUID id) {
        var sources = sources(jdbc, IndexKind.SCHOLAR, id);
        if (sources.isEmpty()) return Optional.empty();
        return jdbc.sql(
                        """
                        SELECT s.name,s.orcid,s.version,s.research_area,p.id AS portal_id
                        FROM scholar s LEFT JOIN scholar_portal p ON p.scholar_id=s.id
                        WHERE s.id=:id AND s.is_public
                        """)
                .param("id", id)
                .query(
                        (row, n) ->
                                new Scholar(
                                        profile("scholar", id, row.getLong("version"), sources),
                                        id,
                                        display(row.getString("name"), "已隐藏"),
                                        row.getString("orcid"),
                                        row.getObject("portal_id", UUID.class),
                                        namedItems(
                                                jdbc,
                                                """
                                                SELECT DISTINCT i.id,i.name FROM affiliation a
                                                JOIN institution i ON i.id=a.institution_id
                                                WHERE a.scholar_id=:id AND i.is_public ORDER BY i.name,i.id
                                                """,
                                                id),
                                        displayOptional(row.getString("research_area"))))
                .optional();
    }

    @Override
    public Optional<Institution> getInstitutionDetail(UUID id) {
        var sources = sources(jdbc, IndexKind.INSTITUTION, id);
        if (sources.isEmpty()) return Optional.empty();
        return jdbc.sql(
                        """
                        SELECT i.name,i.version,i.authority_key,p.id AS parent_id
                        FROM institution i LEFT JOIN institution p ON p.id=i.parent_id AND p.is_public
                        WHERE i.id=:id AND i.is_public
                        """)
                .param("id", id)
                .query(
                        (row, n) ->
                                new Institution(
                                        profile("institution", id, row.getLong("version"), sources),
                                        id,
                                        display(row.getString("name"), "已隐藏"),
                                        PublicDocuments.identifier(
                                                "institution_authority_key",
                                                row.getString("authority_key")),
                                        jdbc
                                                .sql(
                                                        """
                                                        SELECT alias FROM institution_alias
                                                        WHERE institution_id=:id AND approved_by IS NOT NULL ORDER BY alias
                                                        """)
                                                .param("id", id)
                                                .query(String.class)
                                                .list()
                                                .stream()
                                                .map(PublicFields::displayOptional)
                                                .filter(Objects::nonNull)
                                                .distinct()
                                                .toList(),
                                        row.getObject("parent_id", UUID.class)))
                .optional();
    }

    private Publication profile(String kind, UUID id, long version, List<PublicSource> sources) {
        // 与索引构建采用相同的时间规则，只能回退到获准展示的出处。
        Instant updated =
                jdbc.sql(
                                """
                                SELECT changed_at FROM update_record
                                WHERE entity_type=:kind AND entity_id=:id AND to_version=:version
                                ORDER BY changed_at DESC LIMIT 1
                                """)
                        .param("kind", kind)
                        .param("id", id)
                        .param("version", version)
                        .query((row, n) -> row.getTimestamp(1).toInstant())
                        .optional()
                        .orElse(sources.getFirst().collectedAt());
        return new Publication(kind, sources, version, updated, List.of());
    }
}
