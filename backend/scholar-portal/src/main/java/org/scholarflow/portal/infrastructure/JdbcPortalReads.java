package org.scholarflow.portal.infrastructure;

import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.scholarflow.portal.api.PortalReads;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

class JdbcPortalReads implements PortalReads {
    private static final String SAFE_URL =
            "r.source_url ~ '^https?://[^/@[:space:]]+' AND r.source_url !~ '@'";
    private static final String PORTAL =
            """
            SELECT jsonb_strip_nulls(jsonb_build_object(
              'portal_id',p.id,'claimed',p.owner_id IS NOT NULL,'version',p.version,
              'display_text',nullif(btrim(p.display_text),''),'visible_count',
                (SELECT count(*) FROM public_portal_item w WHERE w.portal_id=p.id),
              'updated_at',p.updated_at,
              'orcid_display_status',CASE WHEN nullif(btrim(s.orcid),'') IS NULL THEN 'missing'
                WHEN p.field_policy->>'show_orcid'='true' THEN 'public' ELSE 'protected' END,
              'research_area_display_status',CASE WHEN nullif(btrim(s.research_area),'') IS NULL THEN 'missing'
                WHEN p.field_policy->>'show_research_area'='true' THEN 'public' ELSE 'protected' END,
              'scholar',jsonb_strip_nulls(jsonb_build_object(
                'entity_type','scholar','scholar_id',s.id,'portal_id',p.id,'name',s.name,
                'orcid',CASE WHEN p.field_policy->>'show_orcid'='true' THEN s.orcid END,
                'research_area',CASE WHEN p.field_policy->>'show_research_area'='true' THEN s.research_area END,
                'institutions',coalesce((SELECT jsonb_agg(jsonb_build_object('id',i.id,'name',i.name) ORDER BY i.name,i.id)
                  FROM (SELECT DISTINCT institution_id FROM affiliation WHERE scholar_id=s.id) a
                  JOIN institution i ON i.id=a.institution_id WHERE i.is_public),'[]'::jsonb),
                'sources',coalesce((SELECT jsonb_agg(jsonb_build_object(
                  'source_name',d.source_name,'source_url',r.source_url,'collected_at',r.collected_at)
                  ORDER BY r.collected_at DESC,r.id)
                  FROM profile_source ps JOIN source_record r ON r.id=ps.record_id
                  JOIN data_source d ON d.id=r.source_id
                  WHERE ps.scholar_id=s.id AND ps.display_allowed AND
            """
                    + SAFE_URL
                    + """
                  ),'[]'::jsonb),
                'record_version',s.version,'updated_at',coalesce((SELECT max(r.collected_at)
                  FROM profile_source ps JOIN source_record r ON r.id=ps.record_id
                  WHERE ps.scholar_id=s.id AND ps.display_allowed),p.updated_at),
                'review_status','reviewed','visibility','public','quality_flags','[]'::jsonb
              ))))::text
            FROM scholar_portal p JOIN scholar s ON s.id=p.scholar_id
            WHERE p.id=:id AND s.is_public
            """;
    private static final String SETTINGS =
            """
            SELECT jsonb_build_object('portal_id',p.id,'version',p.version,
              'display_text',p.display_text,'field_policy',jsonb_build_object(
                'show_orcid',coalesce(p.field_policy->>'show_orcid'='true',false),
                'show_research_area',coalesce(p.field_policy->>'show_research_area'='true',false)))::text
            FROM scholar_portal p WHERE p.id=:id AND p.owner_id=:owner
            """;
    private static final String WORK =
            """
            SELECT jsonb_build_object(
              'entity_type','achievement','achievement_id',w.id,'type',w.type,'title',w.title,
              'year',w.year,'record_version',w.record_version,'updated_at',w.updated_at,
              'review_status','reviewed','visibility','public','quality_flags',a.quality_flags,
              'authors',coalesce((SELECT jsonb_agg(jsonb_build_object(
                'raw_name',c.raw_name,'position_no',c.position_no,'roles',c.roles,
                'institutions',coalesce((SELECT jsonb_agg(jsonb_build_object('id',i.id,'name',i.name) ORDER BY i.name,i.id)
                  FROM contribution_institution ci JOIN institution i ON i.id=ci.institution_id
                  WHERE ci.contribution_id=c.id AND i.is_public),'[]'::jsonb)) || jsonb_strip_nulls(jsonb_build_object(
                'scholar_id',CASE WHEN c.confirmed AND s.is_public THEN s.id END,
                'portal_id',CASE WHEN c.confirmed AND s.is_public THEN sp.id END))
                ORDER BY c.position_no NULLS LAST,c.id)
                FROM contribution c LEFT JOIN scholar s ON s.id=c.scholar_id
                LEFT JOIN scholar_portal sp ON sp.scholar_id=s.id
                WHERE c.achievement_id=w.id),'[]'::jsonb),
              'institutions',coalesce((SELECT jsonb_agg(jsonb_build_object('id',i.id,'name',i.name) ORDER BY i.name,i.id)
                FROM achievement_institution ai JOIN institution i ON i.id=ai.institution_id
                WHERE ai.achievement_id=w.id AND i.is_public),'[]'::jsonb),
              'domains',coalesce((SELECT jsonb_agg(jsonb_build_object('id',d.id,'name',d.name) ORDER BY d.name,d.id)
                FROM domain_assignment da JOIN domain d ON d.id=da.domain_id
                WHERE da.achievement_id=w.id AND d.enabled),'[]'::jsonb),
              'identifiers',coalesce((SELECT jsonb_agg(code ORDER BY code) FROM (
                SELECT doi AS code FROM paper WHERE achievement_id=w.id
                UNION SELECT application_no FROM patent WHERE achievement_id=w.id
                UNION SELECT publication_no FROM patent_document WHERE patent_id=w.id
                UNION SELECT approval_no FROM research_project WHERE achievement_id=w.id
                UNION SELECT award_no FROM award WHERE achievement_id=w.id
              ) codes WHERE code IS NOT NULL AND btrim(code)<>'' AND code !~ '@'),'[]'::jsonb),
              'sources',coalesce((SELECT jsonb_agg(jsonb_build_object(
                'source_name',d.source_name,'source_url',r.source_url,'collected_at',r.collected_at)
                ORDER BY r.collected_at DESC,r.id)
                FROM achievement_source src JOIN source_record r ON r.id=src.record_id
                JOIN data_source d ON d.id=r.source_id
                WHERE src.achievement_id=w.id AND
            """
                    + SAFE_URL
                    + """
                ),'[]'::jsonb)
            )::text
            FROM public_portal_item w JOIN achievement a ON a.id=w.id
            WHERE w.portal_id=:id AND (CAST(:type AS text) IS NULL OR w.type=:type)
            ORDER BY w.year DESC NULLS LAST,w.id LIMIT :size OFFSET :offset
            """;
    private static final String COUNT =
            """
            SELECT count(*) FROM public_portal_item w
            WHERE w.portal_id=:id AND (CAST(:type AS text) IS NULL OR w.type=:type)
            """;
    private final JdbcClient jdbc;
    private final ObjectMapper mapper;

    JdbcPortalReads(JdbcClient jdbc, ObjectMapper mapper) {
        this.jdbc = jdbc;
        this.mapper = mapper;
    }

    @Override
    public boolean exists(UUID id) {
        return jdbc.sql("SELECT EXISTS(SELECT FROM scholar_portal WHERE id=:id)")
                .param("id", id)
                .query(Boolean.class)
                .single();
    }

    @Override
    public boolean publicExists(UUID id) {
        return jdbc.sql(
                        "SELECT EXISTS(SELECT FROM scholar_portal p "
                                + "JOIN scholar s ON s.id=p.scholar_id WHERE p.id=:id AND s.is_public)")
                .param("id", id)
                .query(Boolean.class)
                .single();
    }

    @Override
    public boolean hasProfileSourceRows(UUID id) {
        return jdbc.sql(
                        "SELECT EXISTS(SELECT FROM profile_source ps JOIN scholar_portal p "
                                + "ON p.scholar_id=ps.scholar_id WHERE p.id=:id)")
                .param("id", id)
                .query(Boolean.class)
                .single();
    }

    @Override
    public Optional<JsonNode> portal(UUID id) {
        return jdbc.sql(PORTAL).param("id", id).query(String.class).optional().map(this::complete);
    }

    @Override
    public Optional<JsonNode> settings(UUID id, UUID owner) {
        return jdbc.sql(SETTINGS)
                .param("id", id)
                .param("owner", owner)
                .query(String.class)
                .optional()
                .map(mapper::readTree);
    }

    @Override
    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    public Page works(UUID id, String type, int page, int size) {
        long total = jdbc.sql(COUNT).param("id", id).param("type", type).query(Long.class).single();
        List<JsonNode> items =
                jdbc
                        .sql(WORK)
                        .param("id", id)
                        .param("type", type)
                        .param("size", size)
                        .param("offset", (page - 1L) * size)
                        .query(String.class)
                        .list()
                        .stream()
                        .map(this::complete)
                        .toList();
        return new Page(id, items, total, page, size, (long) page * size < total);
    }

    private JsonNode complete(String text) {
        JsonNode node = PortalPublicText.sanitize(mapper.readTree(text));
        JsonNode sources =
                node.has("scholar") ? node.path("scholar").path("sources") : node.path("sources");
        if (!sources.isArray() || sources.isEmpty()) throw new Incomplete();
        return node;
    }
}
