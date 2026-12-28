package org.scholarflow.portal.infrastructure;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.text.Normalizer;
import java.time.Instant;
import java.util.*;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import org.scholarflow.portal.api.PublicPortals;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

@Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
class JdbcPublicPortals implements PublicPortals {
    private static final String CONTACT = "@|[0-9]([-_()[:space:]./]*[0-9]){6}";
    // 只对完整的书目端点豁免数字检查，不从任意来源路径中删除疑似 DOI 的片段。
    private static final String DOI = "10[.][0-9]{4,9}/[-._;():+~,A-Za-z0-9]+";
    private static final String BOOK_FIELD = "(id|doi|title|publication_year|publication_date)";
    private static final String SELECT_FIELDS =
            "[?]select=" + BOOK_FIELD + "(," + BOOK_FIELD + ")*";

    // 只在 OpenAlex 作品端点接受公开书目列选择，其他查询参数仍限于编号。
    private static final String PUBLIC_SOURCE =
            """
        char_length(d.source_name) BETWEEN 1 AND 200 AND char_length(r.source_url) BETWEEN 1 AND 2048
        AND normalize(d.source_name, NFKC) !~ '%1$s'
        AND (
          r.source_url ~ '^https://openalex[.]org/W[0-9]{1,10}$'
          OR r.source_url ~ '^https://api[.]openalex[.]org/works/(W[0-9]{1,10}|https://doi[.]org/%3$s)(%2$s)?$'
          OR r.source_url ~ '^https://api[.]crossref[.]org/works/%3$s$'
          OR r.source_url ~* '^https?://(dx[.])?doi[.]org/%3$s$'
          OR (split_part(r.source_url,'?',1) !~ '%1$s'
            AND r.source_url ~ '^https?://[a-zA-Z0-9]([a-zA-Z0-9.-]*[a-zA-Z0-9])?(/[a-zA-Z0-9_./~():+,-]*)?([?]id=[a-zA-Z]?[0-9]{1,10})?$')
        )
        """
                    .formatted(CONTACT, SELECT_FIELDS, DOI);

    // 门户详情和合著者链接共用学者姓名、展示许可和公开出处条件。
    private static final String PROFILE_SOURCES =
            """
        FROM profile_source ps JOIN scholar s ON s.id=ps.scholar_id
        JOIN source_record r ON r.id=ps.record_id JOIN data_source d ON d.id=r.source_id
        WHERE ps.display_allowed AND s.is_public AND char_length(s.name) BETWEEN 1 AND 200
          AND %s
        """
                    .formatted(PUBLIC_SOURCE);

    // 门户展示项不能替代署名核实。计数和分页使用同一条件和数据库快照。
    private static final String VISIBLE =
            """
            FROM public_portal_item w
            JOIN scholar_portal p ON p.id=w.portal_id
            WHERE w.portal_id=:portal AND EXISTS (
              SELECT 1 FROM contribution c WHERE c.achievement_id=w.id
              AND c.confirmed AND c.scholar_id=p.scholar_id)
            AND char_length(w.title) BETWEEN 1 AND 500
            AND NOT EXISTS (SELECT FROM contribution c WHERE c.achievement_id=w.id
                AND char_length(c.raw_name) NOT BETWEEN 1 AND 200)
            AND EXISTS (SELECT FROM achievement_source a JOIN source_record r ON r.id=a.record_id
                JOIN data_source d ON d.id=r.source_id WHERE a.achievement_id=w.id AND
            """
                    + PUBLIC_SOURCE
                    + ") ";
    private final JdbcClient jdbc;

    JdbcPublicPortals(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    // 查询条件控制资格和计数。输出时再检查展示文字，不把 DOI、ORCID 等结构化标识当作电话。
    private static final Pattern CONTACT_TEXT = Pattern.compile("@|[0-9](?:[\\s.()/_-]*[0-9]){6}");
    private static final Pattern DOI_VALUE =
            Pattern.compile(
                    "(?i)^(?:https?://(?:dx\\.)?doi\\.org/)?10\\.\\d{4,9}/[-._;():+~,A-Za-z0-9]+$");
    private static final Pattern BIBLIOGRAPHIC_URL =
            Pattern.compile(
                    "(?i:https://(?:openalex[.]org/W[0-9]{1,10}"
                            + "|api[.]openalex[.]org/works/(?:W[0-9]{1,10}|https://doi[.]org/"
                            + DOI
                            + ")(?:[?]select=id,doi,title,publication_year,publication_date)?"
                            + "|api[.]crossref[.]org/works/"
                            + DOI
                            + ")|https?://(?:dx[.])?doi[.]org/"
                            + DOI
                            + ")");
    private static final Pattern YEAR_RANGE =
            Pattern.compile("(?:18|19|20)\\d{2}\\s*[-–—]\\s*(?:18|19|20)\\d{2}");

    private static boolean containsContact(String value) {
        if (value == null) return false;
        String normalized = Normalizer.normalize(value, Normalizer.Form.NFKC);
        if (DOI_VALUE.matcher(normalized).matches()) return false;
        if (normalized.contains("@")) return true;
        String withoutYearRanges = YEAR_RANGE.matcher(normalized).replaceAll("");
        return CONTACT_TEXT.matcher(withoutYearRanges).find();
    }

    private static String display(String text, String fallback) {
        return containsContact(text) ? fallback : text;
    }

    // 可选标签逐项校验，保留原有顺序。按 Unicode 码点计算 OpenAPI 的长度上限。
    private static List<String> labels(ResultSet rs, String column) throws SQLException {
        return Arrays.stream((String[]) rs.getArray(column).getArray())
                .filter(Objects::nonNull)
                .filter(value -> !containsContact(value))
                .filter(value -> !value.isEmpty() && value.codePointCount(0, value.length()) <= 200)
                .toList();
    }

    private static Source source(ResultSet rs) throws SQLException {
        String sourceUrl = rs.getString("source_url");
        return new Source(
                display(rs.getString("source_name"), "已隐藏"),
                BIBLIOGRAPHIC_URL.matcher(sourceUrl).matches()
                        ? sourceUrl
                        : display(sourceUrl, "已隐藏"),
                rs.getTimestamp("collected_at").toInstant());
    }

    private static NamedItem named(ResultSet rs) throws SQLException {
        return new NamedItem(rs.getObject("id", UUID.class), display(rs.getString("name"), "已隐藏"));
    }

    private List<Source> profileSources(UUID id) {
        return jdbc.sql(
                        """
                SELECT d.source_name,r.source_url,r.collected_at
                %s AND ps.scholar_id=(SELECT scholar_id FROM scholar_portal WHERE id=?)
                ORDER BY r.collected_at DESC,r.id
                """
                                .formatted(PROFILE_SOURCES))
                .param(id)
                .query((rs, n) -> source(rs))
                .list();
    }

    @Override
    public Optional<Portal> getPortal(UUID id) {
        var sources = profileSources(id);
        if (sources.isEmpty()) return Optional.empty();
        var affiliations =
                jdbc.sql(
                                """
                SELECT DISTINCT i.id,i.name FROM scholar_portal p JOIN affiliation a ON a.scholar_id=p.scholar_id
                JOIN institution i ON i.id=a.institution_id WHERE p.id=? AND i.is_public
                  AND char_length(i.name) BETWEEN 1 AND 200 ORDER BY i.name,i.id
                """)
                        .param(id)
                        .query((rs, n) -> named(rs))
                        .list();
        long count = count(id, Set.of());
        return jdbc.sql(
                        """
                SELECT p.owner_id IS NOT NULL AS claimed, p.version,p.display_text,p.updated_at,
                       s.id,s.name,s.version AS scholar_version,
                       CASE WHEN nullif(btrim(s.orcid),'') IS NULL THEN 'missing'
                         WHEN p.field_policy @> '{"show_orcid":true}' THEN 'public' ELSE 'protected' END AS orcid_display_status,
                       CASE WHEN nullif(btrim(s.research_area),'') IS NULL THEN 'missing'
                         WHEN p.field_policy @> '{"show_research_area":true}' THEN 'public' ELSE 'protected' END AS research_area_display_status,
                       (SELECT max(u.changed_at) FROM update_record u
                        WHERE u.entity_type='scholar' AND u.entity_id=s.id AND u.to_version=s.version) AS changed_at,
                       CASE WHEN p.field_policy @> '{"show_orcid":true}' THEN s.orcid END AS orcid,
                       CASE WHEN p.field_policy @> '{"show_research_area":true}' AND char_length(s.research_area) BETWEEN 1 AND 200 THEN s.research_area END AS area
                FROM scholar_portal p JOIN scholar s ON p.scholar_id=s.id
                WHERE p.id=? AND s.is_public
                """)
                .param(id)
                .query(
                        (rs, n) -> {
                            Instant updated = rs.getTimestamp("updated_at").toInstant();
                            var scholar =
                                    new Scholar(
                                            "scholar",
                                            rs.getObject("id", UUID.class),
                                            id,
                                            display(rs.getString("name"), "已隐藏"),
                                            rs.getString("orcid"),
                                            display(rs.getString("area"), null),
                                            affiliations,
                                            sources,
                                            rs.getLong("scholar_version"),
                                            rs.getTimestamp("changed_at") == null
                                                    ? sources.getFirst().collectedAt()
                                                    : rs.getTimestamp("changed_at").toInstant(),
                                            "reviewed",
                                            "public",
                                            List.of());
                            String text = rs.getString("display_text");
                            return new Portal(
                                    id,
                                    scholar,
                                    rs.getBoolean("claimed"),
                                    rs.getLong("version"),
                                    text.isBlank() ? null : display(text, null),
                                    count,
                                    updated,
                                    rs.getString("orcid_display_status"),
                                    rs.getString("research_area_display_status"));
                        })
                .optional();
    }

    private JdbcClient.StatementSpec visible(
            String projection, UUID id, Set<String> types, String suffix) {
        String filter = types.isEmpty() ? "" : " AND w.type IN (:types)";
        var query = jdbc.sql(projection + VISIBLE + filter + suffix).param("portal", id);
        return types.isEmpty() ? query : query.param("types", types);
    }

    private long count(UUID id, Set<String> types) {
        return visible("SELECT count(*) ", id, types, "").query(Long.class).single();
    }

    @Override
    public Optional<Works> getPortalWorks(UUID id, Set<String> types, int page, int pageSize) {
        if (profileSources(id).isEmpty()) return Optional.empty();
        long total = count(id, types);
        long offset = (page - 1L) * pageSize;
        if (offset >= total)
            return Optional.of(new Works(id, List.of(), total, page, pageSize, false));
        var ids =
                visible(
                                "SELECT w.id ",
                                id,
                                types,
                                " ORDER BY w.year DESC NULLS LAST,w.id LIMIT :size OFFSET :offset")
                        .param("size", pageSize)
                        .param("offset", offset)
                        .query(UUID.class)
                        .list();
        return Optional.of(
                new Works(id, loadWorks(ids), total, page, pageSize, offset + ids.size() < total));
    }

    private record Row<T>(UUID work, T value) {}

    private <T> Map<UUID, List<T>> grouped(String sql, List<UUID> ids, RowMapper<T> mapper) {
        return jdbc
                .sql(sql)
                .param("ids", ids)
                .query(
                        (rs, n) ->
                                new Row<>(
                                        rs.getObject("parent_id", UUID.class),
                                        mapper.mapRow(rs, n)))
                .list()
                .stream()
                .collect(
                        Collectors.groupingBy(
                                Row::work, Collectors.mapping(Row::value, Collectors.toList())));
    }

    private Map<UUID, List<Byline>> bylines(List<UUID> ids) {
        var affiliations =
                grouped(
                        """
                SELECT c.id parent_id,i.id,i.name FROM contribution c
                JOIN contribution_institution ci ON ci.contribution_id=c.id
                JOIN institution i ON i.id=ci.institution_id
                WHERE c.achievement_id IN (:ids) AND i.is_public
                  AND char_length(i.name) BETWEEN 1 AND 200 ORDER BY i.name,i.id
                """,
                        ids,
                        (rs, n) -> named(rs));
        return grouped(
                """
                SELECT c.achievement_id parent_id,
                       c.raw_name,c.position_no,ARRAY(SELECT unnest(c.roles)) AS roles,c.id,
                       s.id scholar_id,p.id portal_id
                FROM contribution c LEFT JOIN scholar s ON s.id=c.scholar_id AND c.confirmed AND s.is_public
                LEFT JOIN scholar_portal p ON p.scholar_id=s.id AND EXISTS (
                    SELECT 1 %s AND ps.scholar_id=p.scholar_id)
                WHERE c.achievement_id IN (:ids) ORDER BY c.position_no NULLS LAST,c.id
                """
                        .formatted(PROFILE_SOURCES),
                ids,
                (rs, n) ->
                        new Byline(
                                display(rs.getString("raw_name"), "署名已隐藏"),
                                rs.getObject("position_no", Integer.class),
                                labels(rs, "roles"),
                                rs.getObject("scholar_id", UUID.class),
                                rs.getObject("portal_id", UUID.class),
                                affiliations.getOrDefault(
                                        rs.getObject("id", UUID.class), List.of())));
    }

    private List<Work> loadWorks(List<UUID> ids) {
        var authors = bylines(ids);
        var institutions =
                grouped(
                        """
                SELECT ai.achievement_id parent_id,i.id,i.name FROM achievement_institution ai
                JOIN institution i ON i.id=ai.institution_id
                WHERE i.is_public AND ai.achievement_id IN (:ids)
                  AND char_length(i.name) BETWEEN 1 AND 200 ORDER BY i.name,i.id
                """,
                        ids,
                        (rs, n) -> named(rs));
        var domains =
                grouped(
                        """
                SELECT da.achievement_id parent_id,d.id,d.name FROM domain_assignment da
                JOIN domain d ON d.id=da.domain_id
                WHERE d.enabled AND da.achievement_id IN (:ids)
                  AND char_length(d.name) BETWEEN 1 AND 200 ORDER BY da.is_primary DESC,d.name,d.id
                """,
                        ids,
                        (rs, n) -> named(rs));
        var sources =
                grouped(
                        """
                SELECT a.achievement_id parent_id,d.source_name,r.source_url,r.collected_at
                FROM achievement_source a JOIN source_record r ON r.id=a.record_id
                JOIN data_source d ON d.id=r.source_id
                WHERE a.achievement_id IN (:ids) AND %s ORDER BY r.collected_at DESC,r.id
                """
                                .formatted(PUBLIC_SOURCE),
                        ids,
                        (rs, n) -> source(rs));
        var identifiers =
                grouped(
                        """
                SELECT DISTINCT achievement_id parent_id,identifier FROM (
                    SELECT achievement_id,doi identifier FROM paper
                    UNION ALL SELECT achievement_id,application_no FROM patent
                    UNION ALL SELECT patent_id,publication_no FROM patent_document
                    UNION ALL SELECT achievement_id,approval_no FROM research_project
                    UNION ALL SELECT achievement_id,award_no FROM award
                ) codes WHERE achievement_id IN (:ids) AND char_length(identifier) BETWEEN 1 AND 200
                ORDER BY identifier
                """,
                        ids,
                        (rs, n) -> rs.getString("identifier"));
        return jdbc.sql(
                        """
                SELECT id,type,title,year,record_version,updated_at,ARRAY(SELECT unnest(quality_flags)) AS quality_flags FROM achievement
                WHERE id IN (:ids) ORDER BY year DESC NULLS LAST,id
                """)
                .param("ids", ids)
                .query(
                        (rs, n) -> {
                            UUID id = rs.getObject("id", UUID.class);
                            return new Work(
                                    "achievement",
                                    id,
                                    rs.getString("type"),
                                    display(rs.getString("title"), "已隐藏"),
                                    rs.getObject("year", Integer.class),
                                    authors.get(id),
                                    institutions.getOrDefault(id, List.of()),
                                    domains.getOrDefault(id, List.of()),
                                    identifiers.getOrDefault(id, List.of()).stream()
                                            .filter(identifier -> !containsContact(identifier))
                                            .toList(),
                                    sources.get(id),
                                    rs.getLong("record_version"),
                                    rs.getTimestamp("updated_at").toInstant(),
                                    "reviewed",
                                    "public",
                                    labels(rs, "quality_flags"));
                        })
                .list();
    }
}
