package org.scholarflow.portal.infrastructure;

import java.util.List;
import java.util.UUID;
import org.scholarflow.portal.api.PortalManagement;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

class JdbcPortalManagement implements PortalManagement {
    private final JdbcClient jdbc;

    JdbcPortalManagement(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    @Override
    public boolean owned(UUID portalId, UUID accountId) {
        return jdbc.sql(
                        "SELECT EXISTS(SELECT FROM scholar_portal WHERE id=:portal AND owner_id=:owner)")
                .param("portal", portalId)
                .param("owner", accountId)
                .query(Boolean.class)
                .single();
    }

    private void requireOwner(UUID portalId, UUID accountId) {
        if (owned(portalId, accountId)) return;
        if (jdbc.sql("SELECT EXISTS(SELECT FROM scholar_portal WHERE id=:portal)")
                .param("portal", portalId)
                .query(Boolean.class)
                .single()) throw new Forbidden();
        throw new Missing();
    }

    @Override
    public long lockPortalVersion(UUID portalId, UUID accountId) {
        requireOwner(portalId, accountId);
        return jdbc.sql(
                        "SELECT version FROM scholar_portal WHERE id=:portal AND owner_id=:owner FOR UPDATE")
                .param("portal", portalId)
                .param("owner", accountId)
                .query(Long.class)
                .optional()
                .orElseThrow(Forbidden::new);
    }

    @Override
    public long lockItemVersion(UUID portalId, UUID achievementId, UUID accountId) {
        // Serialize inserts for the same portal before checking for an existing item.
        lockPortalVersion(portalId, accountId);
        return jdbc.sql(
                        "SELECT version FROM portal_item WHERE portal_id=:portal AND achievement_id=:work FOR UPDATE")
                .param("portal", portalId)
                .param("work", achievementId)
                .query(Long.class)
                .optional()
                .orElse(0L);
    }

    @Override
    public Settings editSettings(UUID portalId, UUID accountId, Policy policy, String displayText) {
        // The caller already holds the portal row lock in the receipt transaction.
        String sql =
                "UPDATE scholar_portal SET "
                        + (policy == null
                                ? ""
                                : "field_policy=jsonb_build_object('show_orcid',:orcid,'show_research_area',:area),")
                        + (displayText == null ? "" : "display_text=:text,");
        sql =
                sql.substring(0, sql.length() - 1)
                        + " WHERE id=:portal AND owner_id=:owner RETURNING version,"
                        + "coalesce(field_policy->>'show_orcid'='true',false),"
                        + "coalesce(field_policy->>'show_research_area'='true',false),display_text";
        var query = jdbc.sql(sql).param("portal", portalId).param("owner", accountId);
        if (policy != null)
            query =
                    query.param("orcid", policy.showOrcid())
                            .param("area", policy.showResearchArea());
        if (displayText != null) query = query.param("text", displayText);
        return query.query(
                        (rs, n) ->
                                new Settings(
                                        portalId,
                                        rs.getLong(1),
                                        new Policy(rs.getBoolean(2), rs.getBoolean(3)),
                                        rs.getString(4)))
                .single();
    }

    @Override
    public Item saveItem(
            UUID portalId,
            UUID achievementId,
            UUID accountId,
            String visibility,
            String displayText) {
        // A confirmed contribution is the authorization basis; public status is checked by the
        // public view.
        boolean eligible =
                jdbc.sql(
                                "SELECT EXISTS(SELECT FROM scholar_portal p JOIN contribution c "
                                        + "ON c.scholar_id=p.scholar_id JOIN public_work w ON w.id=c.achievement_id "
                                        + "WHERE p.id=:portal AND p.owner_id=:owner AND c.achievement_id=:work AND c.confirmed)")
                        .param("portal", portalId)
                        .param("owner", accountId)
                        .param("work", achievementId)
                        .query(Boolean.class)
                        .single();
        if (!eligible) throw new Ineligible();
        long version =
                jdbc.sql(
                                "INSERT INTO portal_item(portal_id,achievement_id,visibility,display_text) "
                                        + "VALUES (:portal,:work,:visibility,:text) ON CONFLICT (portal_id,achievement_id) "
                                        + "DO UPDATE SET visibility=excluded.visibility,display_text=excluded.display_text "
                                        + "RETURNING version")
                        .param("portal", portalId)
                        .param("work", achievementId)
                        .param("visibility", visibility)
                        .param("text", displayText)
                        .query(Long.class)
                        .single();
        return new Item(achievementId, visibility, version, displayText);
    }

    @Override
    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    public Page items(UUID portalId, UUID accountId, int page, int size) {
        requireOwner(portalId, accountId);
        String predicate =
                " FROM portal_item pi JOIN public_work w ON w.id=pi.achievement_id "
                        + "JOIN scholar_portal p ON p.id=pi.portal_id "
                        + "WHERE pi.portal_id=:portal AND p.owner_id=:owner "
                        + "AND EXISTS (SELECT FROM contribution c WHERE c.achievement_id=w.id "
                        + "AND c.scholar_id=p.scholar_id AND c.confirmed)";
        long total =
                jdbc.sql("SELECT count(*)" + predicate)
                        .param("portal", portalId)
                        .param("owner", accountId)
                        .query(Long.class)
                        .single();
        List<Item> rows =
                jdbc.sql(
                                "SELECT pi.achievement_id,pi.visibility,pi.version,pi.display_text"
                                        + predicate
                                        + " ORDER BY w.year DESC NULLS LAST,pi.achievement_id LIMIT :size OFFSET :offset")
                        .param("portal", portalId)
                        .param("owner", accountId)
                        .param("size", size)
                        .param("offset", (page - 1L) * size)
                        .query(
                                (rs, n) ->
                                        new Item(
                                                (UUID) rs.getObject(1),
                                                rs.getString(2),
                                                rs.getLong(3),
                                                rs.getString(4)))
                        .list();
        return new Page(rows, total, page, size, (long) page * size < total);
    }
}
