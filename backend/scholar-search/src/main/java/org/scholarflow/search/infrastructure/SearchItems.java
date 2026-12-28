package org.scholarflow.search.infrastructure;

import java.util.*;
import org.scholarflow.search.api.IndexKind;
import org.springframework.jdbc.core.simple.JdbcClient;
import tools.jackson.databind.*;
import tools.jackson.databind.node.*;

final class SearchItems {
    private static final ObjectMapper JSON = new ObjectMapper();
    private final JdbcClient jdbc;

    SearchItems(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    private Map<String, String> names(Collection<UUID> ids) {
        var names = new HashMap<String, String>();
        if (!ids.isEmpty())
            jdbc.sql("SELECT id,name FROM institution WHERE is_public AND id=ANY(?::uuid[])")
                    .param((Object) ids.toArray(UUID[]::new))
                    .query(
                            (rs, n) ->
                                    Map.entry(
                                            rs.getString(1),
                                            PublicDocuments.display(rs.getString(2), "已隐藏")))
                    .list()
                    .forEach(row -> names.put(row.getKey(), row.getValue()));
        return names;
    }

    void cleanLabels(JsonNode facets) {
        var ids = new HashSet<UUID>();
        for (var bucket : facets.path("institution_id"))
            ids.add(UUID.fromString(bucket.path("key").asString()));
        var names = names(ids);
        for (var bucket : facets.path("institution_id")) {
            String key = bucket.path("key").asString();
            ((ObjectNode) bucket).put("label", names.getOrDefault(key, key));
        }
        for (var bucket : facets.path("domain_id"))
            ((ObjectNode) bucket)
                    .put("label", PublicDocuments.display(bucket.path("label").asString(), "已隐藏"));
    }

    ArrayNode items(IndexKind kind, List<UUID> window, Map<UUID, ObjectNode> docs) {
        var items = JSON.createArrayNode();
        var bylines = kind == IndexKind.ACHIEVEMENT ? authors(window) : Map.<UUID, ArrayNode>of();
        var ids = new HashSet<UUID>();
        for (var id : window)
            for (var org : docs.get(id).path("institution_ids"))
                ids.add(UUID.fromString(org.asString()));
        var names = names(ids);
        for (var id : window) {
            var doc = docs.get(id);
            var item =
                    items.addObject()
                            .put("entity_type", kind.name().toLowerCase(Locale.ROOT))
                            .put(kind.idField(), id.toString());
            for (var field :
                    List.of(
                            "record_version",
                            "updated_at",
                            "review_status",
                            "visibility",
                            "quality_flags")) item.set(field, doc.get(field));
            var source = item.putArray("sources").addObject();
            for (var field : List.of("source_name", "source_url", "collected_at"))
                source.set(field, doc.get(field));
            if (kind != IndexKind.INSTITUTION) {
                var orgs = item.putArray("institutions");
                for (var org : doc.path("institution_ids"))
                    orgs.addObject()
                            .put("id", org.asString())
                            .put("name", names.get(org.asString()));
            }
            if (kind == IndexKind.ACHIEVEMENT) {
                for (var field : List.of("title", "type", "identifiers", "year"))
                    item.set(field, doc.get(field));
                item.set("authors", bylines.getOrDefault(id, JSON.createArrayNode()));
                var domains = item.putArray("domains");
                int i = 0;
                for (var domain : doc.path("domain_ids"))
                    domains.addObject()
                            .put("id", domain.asString())
                            .put("name", doc.path("domains").get(i++).asString());
            } else {
                item.set("name", doc.get("name"));
                if (kind == IndexKind.INSTITUTION) item.set("aliases", doc.get("aliases"));
                if (!doc.path("identifiers").isEmpty())
                    item.set(
                            kind == IndexKind.SCHOLAR ? "orcid" : "authority_key",
                            doc.path("identifiers").get(0));
            }
        }
        return items;
    }

    private Map<UUID, ArrayNode> authors(List<UUID> window) {
        var authors = new HashMap<UUID, ArrayNode>();
        if (window.isEmpty()) return authors;
        jdbc.sql(
                        """
 SELECT c.achievement_id,c.raw_name,c.position_no,to_json(c.roles)::text,s.id,
 (SELECT coalesce(json_agg(json_build_object('id',i.id,'name',i.name) ORDER BY i.id),'[]')
 FROM contribution_institution ci JOIN institution i ON i.id=ci.institution_id
 WHERE ci.contribution_id=c.id AND i.is_public)::text
 FROM contribution c LEFT JOIN scholar s ON c.confirmed AND c.scholar_id=s.id AND s.is_public
 WHERE c.achievement_id=ANY(?::uuid[]) ORDER BY c.achievement_id,c.position_no NULLS LAST,c.id
 """)
                .param((Object) window.toArray(UUID[]::new))
                .query(
                        (rs, n) -> {
                            var author =
                                    authors.computeIfAbsent(
                                                    rs.getObject(1, UUID.class),
                                                    key -> JSON.createArrayNode())
                                            .addObject();
                            author.put(
                                    "raw_name", PublicDocuments.display(rs.getString(2), "署名已隐藏"));
                            author.set("position_no", JSON.valueToTree(rs.getObject(3)));
                            var roles = author.putArray("roles");
                            for (var role : JSON.readTree(rs.getString(4)))
                                roles.add(PublicDocuments.display(role.asString(), "已隐藏"));
                            if (rs.getString(5) != null) author.put("scholar_id", rs.getString(5));
                            var orgs = JSON.readTree(rs.getString(6));
                            for (var org : orgs)
                                ((ObjectNode) org)
                                        .put(
                                                "name",
                                                PublicDocuments.display(
                                                        org.path("name").asString(), "已隐藏"));
                            author.set("institutions", orgs);
                            return author;
                        })
                .list();
        return authors;
    }
}
