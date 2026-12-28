package org.scholarflow.search.infrastructure;

import static org.scholarflow.search.api.IndexKind.*;

import java.util.*;
import org.scholarflow.search.api.*;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

final class SearchMatches {
    private final SearchRequest r;
    private final String identifier;
    private final Map<UUID, ObjectNode> targets;
    private final Map<UUID, ObjectNode> works;
    private final Map<UUID, List<ObjectNode>> matched = new HashMap<>();

    SearchMatches(
            SearchRequest request, Map<UUID, ObjectNode> targets, Map<UUID, ObjectNode> works) {
        this.r = request;
        this.targets = targets;
        this.works = works;
        identifier = new CandidateQuery(r).identifier();
    }

    static Set<UUID> linked(Collection<ObjectNode> profiles) {
        var ids = new HashSet<UUID>();
        for (var profile : profiles)
            for (var id : profile.path("achievement_ids")) ids.add(UUID.fromString(id.asString()));
        return ids;
    }

    boolean visible(UUID id) {
        var doc = targets.get(id);
        if (doc == null || !keyword(doc)) return false;
        if (r.entityType() == ACHIEVEMENT) return accepts(doc);
        var selected = r.entityType() == SCHOLAR ? r.authorIds() : r.institutionIds();
        if (!selected.isEmpty() && !selected.contains(id)) return false;
        var related =
                linked(List.of(doc)).stream()
                        .map(works::get)
                        .filter(Objects::nonNull)
                        .filter(this::accepts)
                        .toList();
        matched.put(id, related);
        return !r.hasWorkFilters() || !related.isEmpty();
    }

    boolean exact(ObjectNode doc) {
        if (r.q().isEmpty()) return false;
        for (var code : doc.path("identifiers"))
            if (identifier.equals(SearchRequest.normalize(code.asString()))) return true;
        return false;
    }

    private boolean keyword(ObjectNode doc) {
        if (r.q().isEmpty() || exact(doc)) return true;
        var fields =
                r.entityType() == ACHIEVEMENT
                        ? List.of("title", "authors", "institutions", "domains")
                        : List.of("name", "aliases", "domains");
        for (var field : fields) {
            var value = doc.path(field);
            if (value.isString() && contains(value)) return true;
            for (var text : value) if (contains(text)) return true;
        }
        return false;
    }

    private boolean contains(JsonNode value) {
        String text = SearchRequest.normalize(value.asString());
        if (r.q().contains("+") || r.q().contains("#")) return text.contains(r.q());
        for (String term : r.q().split(" ")) if (text.contains(term)) return true;
        return false;
    }

    private boolean accepts(ObjectNode work) {
        int year = work.path("year").asInt(0);
        return (r.types().isEmpty()
                        || r.types()
                                .contains(
                                        SearchRequest.WorkType.valueOf(
                                                work.path("type").asString())))
                && (r.yearFrom() == null || year >= r.yearFrom())
                && (r.yearTo() == null || year > 0 && year <= r.yearTo())
                && any(work.path("domain_ids"), r.domainIds())
                && any(work.path("author_ids"), r.authorIds())
                && any(work.path("institution_ids"), r.institutionIds());
    }

    private static boolean any(JsonNode ids, Set<UUID> selected) {
        if (selected.isEmpty()) return true;
        for (var id : ids) if (selected.contains(UUID.fromString(id.asString()))) return true;
        return false;
    }

    private static final Map<String, String> TYPES =
            Map.of("paper", "论文", "project", "科研项目", "patent", "专利", "award", "获奖");

    ObjectNode facets(List<UUID> visible) {
        var facets = new ObjectMapper().createObjectNode();
        for (var field : List.of("type", "year", "domain_id", "institution_id")) {
            var buckets = facets.putArray(field);
            var counts = new TreeMap<String, Integer>();
            var labels = new HashMap<String, String>();
            for (var id : visible) {
                var keys = new HashSet<String>();
                for (var work : matched.get(id)) {
                    if (field.equals("type") || field.equals("year")) {
                        var key = work.path(field).asString("unknown");
                        keys.add(key);
                        labels.put(
                                key, TYPES.getOrDefault(key, key.equals("unknown") ? "未知年份" : key));
                    } else {
                        int i = 0;
                        for (var value : work.path(field + "s")) {
                            String key = value.asString();
                            keys.add(key);
                            if (field.equals("domain_id"))
                                labels.put(key, work.path("domains").get(i++).asString());
                        }
                    }
                }
                for (var key : keys) counts.merge(key, 1, Integer::sum);
            }
            counts.forEach(
                    (key, count) ->
                            buckets.addObject()
                                    .put("key", key)
                                    .put("label", labels.getOrDefault(key, key))
                                    .put("count", count));
        }
        return facets;
    }
}
