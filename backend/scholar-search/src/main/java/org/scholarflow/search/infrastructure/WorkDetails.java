package org.scholarflow.search.infrastructure;

import static org.scholarflow.search.infrastructure.PublicDocuments.identifier;
import static org.scholarflow.search.infrastructure.PublicFields.*;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.StringJoiner;
import java.util.UUID;
import java.util.stream.Collectors;
import java.util.stream.Stream;
import org.scholarflow.search.api.IndexKind;
import org.scholarflow.search.api.PublicDetails.*;
import org.springframework.jdbc.core.simple.JdbcClient;

/** 全站详情以 public_work 为准。个人门户的展示设置不改变原始署名和成果归属。 */
final class WorkDetails {
    private final JdbcClient jdbc;

    WorkDetails(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    Optional<WorkDetail> find(UUID id) {
        var sources = sources(jdbc, IndexKind.ACHIEVEMENT, id);
        if (sources.isEmpty()) return Optional.empty();
        return jdbc.sql(
                        """
                        SELECT w.type,w.title,w.year,w.record_version,w.updated_at,a.abstract,
                            ARRAY(SELECT unnest(a.keywords)) AS keywords,
                            ARRAY(SELECT flag FROM unnest(a.quality_flags) flag
                                WHERE flag ~ '^[A-Z][A-Z0-9_]{0,63}$') AS flags,
                            p.doi,p.venue,t.country_code,t.application_no,
                            r.funder,r.approval_no,r.start_on,r.end_on,r.start_year,r.end_year,
                            b.issuer,b.award_year,b.award_no,b.grade
                        FROM public_work w JOIN achievement a ON a.id=w.id
                        LEFT JOIN paper p ON p.achievement_id=w.id
                        LEFT JOIN patent t ON t.achievement_id=w.id
                        LEFT JOIN research_project r ON r.achievement_id=w.id
                        LEFT JOIN award b ON b.achievement_id=w.id
                        WHERE w.id=:id
                        """)
                .param("id", id)
                .query(
                        (row, n) -> {
                            WorkInfo detail = detail(row, id);
                            var publication =
                                    new Publication(
                                            "achievement",
                                            sources,
                                            row.getLong("record_version"),
                                            row.getTimestamp("updated_at").toInstant(),
                                            strings(row, "flags"));
                            var work =
                                    new Work(
                                            publication,
                                            id,
                                            detail.type(),
                                            PublicDocuments.display(row.getString("title"), "已隐藏"),
                                            year(row.getObject("year", Integer.class)),
                                            authors(id),
                                            namedItems(
                                                    jdbc,
                                                    """
                                                    SELECT i.id,i.name FROM achievement_institution a
                                                    JOIN institution i ON i.id=a.institution_id AND i.is_public
                                                    WHERE a.achievement_id=:id ORDER BY i.name,i.id
                                                    """,
                                                    id),
                                            namedItems(
                                                    jdbc,
                                                    """
                                                    SELECT d.id,d.name FROM domain_assignment a
                                                    JOIN domain d ON d.id=a.domain_id AND d.enabled
                                                    WHERE a.achievement_id=:id ORDER BY a.is_primary DESC,d.code,d.id
                                                    """,
                                                    id),
                                            identifiers(detail),
                                            displayOptional(row.getString("abstract"), 10000),
                                            strings(row, "keywords"));
                            return new WorkDetail(work, detail, citation(work));
                        })
                .optional();
    }

    private List<Byline> authors(UUID id) {
        var institutions = new HashMap<UUID, List<NamedItem>>();
        jdbc.sql(
                        """
                        SELECT c.id,i.id AS institution_id,i.name FROM contribution c
                        JOIN contribution_institution a ON a.contribution_id=c.id
                        JOIN institution i ON i.id=a.institution_id AND i.is_public
                        WHERE c.achievement_id=:id ORDER BY c.id,i.name,i.id
                        """)
                .param("id", id)
                .query(
                        row -> {
                            var item =
                                    new NamedItem(
                                            row.getObject("institution_id", UUID.class),
                                            display(row.getString("name"), "已隐藏"));
                            institutions
                                    .computeIfAbsent(
                                            row.getObject("id", UUID.class),
                                            key -> new ArrayList<>())
                                    .add(item);
                        });
        return jdbc.sql(
                        """
                        SELECT c.id,c.raw_name,c.position_no,ARRAY(SELECT unnest(c.roles)) AS roles,
                            s.id AS scholar_id,p.id AS portal_id
                        FROM contribution c
                        LEFT JOIN scholar s ON c.scholar_id=s.id AND c.confirmed AND s.is_public
                        LEFT JOIN scholar_portal p ON p.scholar_id=s.id
                        WHERE c.achievement_id=:id ORDER BY c.position_no NULLS LAST,c.id
                        """)
                .param("id", id)
                .query(
                        (row, n) ->
                                new Byline(
                                        display(row.getString("raw_name"), "署名已隐藏"),
                                        row.getObject("position_no", Integer.class),
                                        strings(row, "roles"),
                                        row.getObject("scholar_id", UUID.class),
                                        row.getObject("portal_id", UUID.class),
                                        institutions.getOrDefault(
                                                row.getObject("id", UUID.class), List.of())))
                .list();
    }

    private WorkInfo detail(ResultSet row, UUID id) throws SQLException {
        String type = row.getString("type");
        return switch (type) {
            case "paper" ->
                    new PaperInfo(
                            type,
                            identifier("doi", row.getString("doi")),
                            displayOptional(row.getString("venue")));
            case "patent" ->
                    new PatentInfo(
                            type,
                            display(row.getString("country_code"), "已隐藏"),
                            identifier("patent_application", row.getString("application_no")),
                            documents(id));
            case "project" ->
                    new ProjectInfo(
                            type,
                            display(row.getString("funder"), "已隐藏"),
                            identifier("project_approval", row.getString("approval_no")),
                            row.getObject("start_on", LocalDate.class),
                            row.getObject("end_on", LocalDate.class),
                            year(row.getObject("start_year", Integer.class)),
                            year(row.getObject("end_year", Integer.class)));
            case "award" ->
                    new AwardInfo(
                            type,
                            display(row.getString("issuer"), "已隐藏"),
                            year(row.getObject("award_year", Integer.class)),
                            identifier("award", row.getString("award_no")),
                            displayOptional(row.getString("grade")));
            default -> throw new IllegalStateException("未知成果类型");
        };
    }

    private List<PatentDocument> documents(UUID id) {
        return jdbc
                .sql(
                        """
                        SELECT p.kind_code,p.publication_no,p.published_on,r.source_url
                        FROM patent_document p JOIN source_record r ON r.id=p.record_id
                        WHERE p.patent_id=:id ORDER BY p.published_on NULLS LAST,p.kind_code,p.publication_no
                        """)
                .param("id", id)
                .query(
                        (row, n) -> {
                            String code =
                                    identifier(
                                            "patent_publication", row.getString("publication_no"));
                            if (code == null
                                    || !PublicDocuments.isPublicSource(row.getString("source_url")))
                                return null;
                            return new PatentDocument(
                                    display(row.getString("kind_code"), "已隐藏"),
                                    code,
                                    row.getObject("published_on", LocalDate.class));
                        })
                .list()
                .stream()
                .filter(Objects::nonNull)
                .toList();
    }

    private static List<String> strings(ResultSet row, String name) throws SQLException {
        // PostgreSQL 的 text[] 可以有多维。上面的 unnest 按存储顺序展开后再逐项过滤。
        if (!(row.getArray(name).getArray() instanceof String[] values)) return List.of();
        return Arrays.stream(values)
                .map(PublicFields::displayOptional)
                .filter(Objects::nonNull)
                .toList();
    }

    private static List<String> identifiers(WorkInfo detail) {
        Stream<String> codes =
                switch (detail) {
                    case PaperInfo p -> Stream.ofNullable(p.doi());
                    case PatentInfo p ->
                            Stream.concat(
                                    Stream.ofNullable(p.applicationNo()),
                                    p.documents().stream().map(PatentDocument::publicationNo));
                    case ProjectInfo p -> Stream.ofNullable(p.approvalNo());
                    case AwardInfo a -> Stream.ofNullable(a.awardNo());
                };
        return codes.distinct().toList();
    }

    private static String citation(Work work) {
        var parts = new StringJoiner(". ");
        if (!work.authors().isEmpty()) {
            String names =
                    work.authors().stream()
                            .limit(3)
                            .map(Byline::rawName)
                            .collect(Collectors.joining(", "));
            parts.add(work.authors().size() > 3 ? names + " 等" : names);
        }
        parts.add(work.title());
        if (work.year() != null) parts.add(work.year().toString());
        if (!work.identifiers().isEmpty()) parts.add(work.identifiers().getFirst());
        return parts.toString();
    }
}
