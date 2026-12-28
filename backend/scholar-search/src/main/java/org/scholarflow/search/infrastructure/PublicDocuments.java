package org.scholarflow.search.infrastructure;

import java.net.URI;
import java.text.Normalizer;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import java.util.regex.Pattern;
import org.scholarflow.search.api.IndexKind;
import org.springframework.jdbc.core.simple.JdbcClient;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

/** 每份文档在一个 SQL 快照中生成。只投影映射允许的字段，不序列化整行或原件。 */
final class PublicDocuments {
    private final JdbcClient jdbc;

    PublicDocuments(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    Optional<String> load(IndexKind kind, UUID id) {
        var statement =
                switch (kind) {
                    case ACHIEVEMENT -> jdbc.sql(WORK);
                    case SCHOLAR -> jdbc.sql(SCHOLAR + PROFILE_FIELDS).param("entity", "scholar");
                    case INSTITUTION ->
                            jdbc.sql(INSTITUTION + PROFILE_FIELDS).param("entity", "institution");
                };
        return statement
                .param("id", Objects.requireNonNull(id))
                .query(
                        (row, n) -> {
                            checkSource(row.getString("source_url"));
                            return publicText(row.getString("document")).toString();
                        })
                .optional();
    }

    // 批量复核复用索引的公开投影，查询条件只使用绑定参数。
    java.util.Map<UUID, ObjectNode> current(IndexKind kind, java.util.Collection<UUID> ids) {
        var records = new java.util.HashMap<UUID, ObjectNode>();
        if (ids.isEmpty()) return records;
        String projection =
                switch (kind) {
                    case ACHIEVEMENT -> WORK;
                    case SCHOLAR -> SCHOLAR + PROFILE_FIELDS;
                    case INSTITUTION -> INSTITUTION + PROFILE_FIELDS;
                };
        var query =
                jdbc.sql(
                                "SELECT candidate.id,doc.* FROM unnest(CAST(:ids AS uuid[])) candidate(id) CROSS JOIN LATERAL ("
                                        + projection.replace(":id", "candidate.id")
                                        + ") doc")
                        .param("ids", ids.toArray(UUID[]::new));
        if (kind != IndexKind.ACHIEVEMENT)
            query = query.param("entity", kind.name().toLowerCase(java.util.Locale.ROOT));
        query.query(
                        (row, n) -> {
                            checkSource(row.getString("source_url"));
                            var id = row.getObject("id", UUID.class);
                            records.put(id, publicText(row.getString("document")));
                            return id;
                        })
                .list();
        return records;
    }

    private static final ObjectMapper JSON = new ObjectMapper();
    private static final Pattern EMAIL =
            Pattern.compile("[\\p{L}\\p{N}._%+-]+@[\\p{L}\\p{N}.-]+[.]\\p{L}{2,}");
    private static final Pattern AT_SIGN = Pattern.compile("@");
    private static final Pattern PHONE = Pattern.compile("[0-9](?:[\\s.()/_-]*[0-9]){6}");
    private static final Pattern YEAR_RANGE =
            Pattern.compile(
                    "(?<![0-9])(?:18|19|20|21)[0-9]{2}\\s*[-–—]\\s*(?:18|19|20|21)[0-9]{2}(?![0-9])");

    private static boolean containsContact(String normalized) {
        if (EMAIL.matcher(normalized).find() || AT_SIGN.matcher(normalized).find()) return true;
        String withoutYearRanges = YEAR_RANGE.matcher(normalized).replaceAll("");
        return PHONE.matcher(withoutYearRanges).find();
    }

    // 只处理展示文字，DOI、ORCID 等结构化标识和对象编号保持原值。
    static String display(String text, String fallback) {
        String normalized = Normalizer.normalize(text, Normalizer.Form.NFKC);
        if (!containsContact(normalized)) return text;
        String cleaned = EMAIL.matcher(normalized).replaceAll("").strip();
        return cleaned.isEmpty() || containsContact(cleaned) ? fallback : cleaned;
    }

    private static ObjectNode publicText(String raw) {
        ObjectNode doc = (ObjectNode) JSON.readTree(raw);
        for (String key : List.of("name", "source_name", "title", "title_normalized")) {
            if (doc.has(key)) doc.put(key, display(doc.path(key).asString(), "已隐藏"));
        }
        for (String key : List.of("authors", "institutions", "aliases", "domains")) {
            if (!doc.has(key)) continue;
            var entries = doc.path(key);
            var safe = doc.putArray(key);
            for (var entry : entries) {
                safe.add(display(entry.asString(), key.equals("authors") ? "署名已隐藏" : "已隐藏"));
            }
        }
        return doc;
    }

    // 来源链接只允许公开路径和明确的记录编号。拒绝片段、联系方式和再次编码的内容。
    private static final Pattern PUBLIC_PATH = Pattern.compile("[A-Za-z0-9_./~():+,-]*");
    private static final Pattern PUBLIC_QUERY =
            Pattern.compile(
                    "id=(?:[A-Za-z]?[0-9]{1,10}|[0-9a-fA-F]{8}-(?:[0-9a-fA-F]{4}-){3}[0-9a-fA-F]{12})");
    // 仅按已核准的端点识别书目编号，普通路径不能借 DOI 片段跳过联系方式检查。
    private static final String DOI = "10[.][0-9]{4,9}/[-._;():+~,A-Za-z0-9]+";
    private static final Pattern BIBLIOGRAPHIC_URL =
            Pattern.compile(
                    "https://(?:openalex[.]org/W[0-9]{1,10}"
                            + "|api[.]openalex[.]org/works/(?:W[0-9]{1,10}|https://doi[.]org/"
                            + DOI
                            + ")"
                            + "(?:[?]select=id,doi,title,publication_year,publication_date)?"
                            + "|api[.]crossref[.]org/works/"
                            + DOI
                            + ")|(?i:https?://(?:dx[.])?doi[.]org/"
                            + DOI
                            + ")");

    private static void checkSource(String url) {
        try {
            if (url.length() <= 2048 && BIBLIOGRAPHIC_URL.matcher(url).matches()) return;
            URI uri = URI.create(url);
            if (url.length() <= 2048
                    && ("https".equals(uri.getScheme()) || "http".equals(uri.getScheme()))
                    && uri.getHost() != null
                    && uri.getUserInfo() == null
                    && uri.getRawFragment() == null
                    && PUBLIC_PATH.matcher(uri.getPath()).matches()
                    && !containsContact(uri.getPath())
                    && (uri.getRawQuery() == null
                            || PUBLIC_QUERY.matcher(uri.getQuery()).matches())) return;
        } catch (IllegalArgumentException ignored) {
            // URI 异常中含原始地址。
        }
        throw new IllegalStateException("公开出处地址无效或含敏感信息");
    }

    // 署名单位参与文本匹配，只有已确认的成果归属进入机构筛选，不能用当前任职单位代替。
    private static final String WORK =
            """
            WITH authors AS (
                SELECT c.raw_name,c.position_no,c.id,s.id scholar_id
                FROM contribution c LEFT JOIN scholar s ON c.scholar_id=s.id AND c.confirmed AND s.is_public
                WHERE c.achievement_id=:id
            ), orgs AS (
                SELECT institution_id FROM achievement_institution WHERE achievement_id=:id
            ), affiliations AS (
                SELECT institution_id FROM orgs
                UNION
                SELECT ci.institution_id FROM contribution_institution ci JOIN authors c ON c.id=ci.contribution_id
            ), topics AS (
                SELECT d.id,d.name,a.is_primary FROM domain_assignment a JOIN domain d ON d.id=a.domain_id
                WHERE a.achievement_id=:id AND d.enabled
            ), codes(identifier_type,code) AS (
                SELECT 'doi',doi FROM paper WHERE achievement_id=:id
                UNION SELECT 'patent_application',application_no FROM patent WHERE achievement_id=:id
                UNION SELECT 'patent_publication',publication_no FROM patent_document WHERE patent_id=:id
                UNION SELECT 'project_approval',approval_no FROM research_project WHERE achievement_id=:id
                UNION SELECT 'award',award_no FROM award WHERE achievement_id=:id
            ), checked_codes AS (
                -- 统一全角字符后检查联系方式。长数字仅按对应专利编号格式放行。
                SELECT identifier_type,code,
                    normalize(code,NFKC) !~ '@|[0-9]([^[:alnum:]]*[0-9]){6}' AS contact_free
                FROM codes
            )
            SELECT jsonb_strip_nulls(jsonb_build_object(
                'achievement_id',w.id,'type',w.type,'title',w.title,'title_normalized',a.title_normalized,
                'record_version',w.record_version,'updated_at',w.updated_at,'year',w.year,
                'visibility','public','review_status','reviewed',
                'source_name',d.source_name,'source_url',r.source_url,'collected_at',r.collected_at,
                'quality_flags',ARRAY(SELECT flag FROM unnest(a.quality_flags) flag WHERE flag ~ '^[A-Z][A-Z0-9_]{0,63}$'),
                'identifiers',ARRAY(SELECT code FROM checked_codes
                    WHERE btrim(code)<>'' AND CASE identifier_type
                        WHEN 'doi' THEN code ~ '^10[.][0-9]{4,9}/[^[:space:]]+$'
                            AND code !~* '[[:alnum:]._%+-]+@[[:alnum:].-]+[.][[:alpha:]]{2,}'
                        WHEN 'patent_application' THEN
                            code ~* '^(CN|ZL)?(19|20)[0-9]{10}([.][0-9X])?$' OR contact_free
                        WHEN 'patent_publication' THEN
                            code ~* '^(CN)?[1-9][0-9]{8}([A-Z][0-9]?)?$' OR contact_free
                        WHEN 'project_approval' THEN contact_free
                        WHEN 'award' THEN contact_free
                        ELSE false
                    END ORDER BY code),
                'authors',ARRAY(SELECT raw_name FROM authors ORDER BY position_no NULLS LAST,id),
                'author_ids',ARRAY(SELECT DISTINCT scholar_id FROM authors WHERE scholar_id IS NOT NULL ORDER BY scholar_id),
                'institution_ids',ARRAY(SELECT i.id FROM orgs o JOIN institution i ON i.id=o.institution_id
                    WHERE i.is_public ORDER BY i.id),
                'institutions',ARRAY(SELECT i.name FROM affiliations f JOIN institution i ON i.id=f.institution_id
                    WHERE i.is_public ORDER BY i.id),
                'domain_ids',ARRAY(SELECT id FROM topics ORDER BY id),
                'domains',ARRAY(SELECT name FROM topics ORDER BY id),
                'primary_domain_id',(SELECT id FROM topics WHERE is_primary)
            ))::text AS document,r.source_url
            FROM public_work w JOIN achievement a ON a.id=w.id
            JOIN source_record r ON r.id=a.primary_source_id JOIN data_source d ON d.id=r.source_id
            WHERE w.id=:id
            """;

    private static final String SCHOLAR =
            """
            WITH works AS (
                SELECT w.id,w.year FROM public_work w WHERE EXISTS (
                    SELECT FROM contribution c WHERE c.achievement_id=w.id AND c.confirmed AND c.scholar_id=:id)
            ), orgs AS (
                SELECT DISTINCT i.id,i.name FROM affiliation a JOIN institution i ON i.id=a.institution_id
                WHERE a.scholar_id=:id AND i.is_public
            ), profile AS (
                SELECT s.id,s.name,s.version,s.orcid identifier,'scholar_orcid' identifier_type,ps.record_id,
                    jsonb_build_object('scholar_id',s.id,
                        'institution_ids',ARRAY(SELECT id FROM orgs ORDER BY id),
                        'institutions',ARRAY(SELECT name FROM orgs ORDER BY id)) fields
                FROM scholar s JOIN profile_source ps ON ps.scholar_id=s.id
                WHERE s.id=:id AND s.is_public AND ps.display_allowed
            )
            """;

    private static final String INSTITUTION =
            """
            WITH works AS (
                SELECT w.id,w.year FROM public_work w JOIN achievement_institution ai ON ai.achievement_id=w.id
                WHERE ai.institution_id=:id
            ), profile AS (
                SELECT i.id,i.name,i.version,i.authority_key identifier,'institution_authority_key' identifier_type,ps.record_id,
                    jsonb_build_object('institution_id',i.id,'institution_ids',ARRAY[i.id],
                        'aliases',ARRAY(SELECT alias FROM institution_alias
                        WHERE institution_id=i.id AND approved_by IS NOT NULL ORDER BY alias)) fields
                FROM institution i JOIN profile_source ps ON ps.institution_id=i.id
                WHERE i.id=:id AND i.is_public AND ps.display_allowed
            )
            """;

    // 资料没有当前版本的更新历史时采用最近获准公开的出处时间。
    private static final String PROFILE_FIELDS =
            """
            , topics AS (
                SELECT DISTINCT d.id,d.name FROM works w JOIN domain_assignment a ON a.achievement_id=w.id
                JOIN domain d ON d.id=a.domain_id WHERE d.enabled
            )
            SELECT jsonb_strip_nulls(p.fields || jsonb_build_object(
                'name',p.name,'record_version',p.version,'review_status','reviewed','visibility','public',
                'source_name',d.source_name,'source_url',r.source_url,'collected_at',r.collected_at,
                'updated_at',coalesce((SELECT max(u.changed_at) FROM update_record u
                    WHERE u.entity_type=:entity AND u.entity_id=p.id AND u.to_version=p.version),r.collected_at),
                'identifiers',ARRAY(SELECT p.identifier WHERE btrim(p.identifier)<>'' AND CASE p.identifier_type
                    WHEN 'scholar_orcid' THEN true
                    WHEN 'institution_authority_key' THEN
                        p.identifier !~* '[[:alnum:]._%+-]+@[[:alnum:].-]+[.][[:alpha:]]{2,}'
                    ELSE false
                END),
                'quality_flags','[]'::jsonb,
                'year',(SELECT max(year) FROM works),
                'achievement_ids',ARRAY(SELECT id FROM works ORDER BY id),
                'domain_ids',ARRAY(SELECT id FROM topics ORDER BY id),
                'domains',ARRAY(SELECT name FROM topics ORDER BY id)
            ))::text AS document,r.source_url
            FROM profile p JOIN source_record r ON r.id=p.record_id JOIN data_source d ON d.id=r.source_id
            ORDER BY r.collected_at DESC,r.id LIMIT 1
            """;
}
