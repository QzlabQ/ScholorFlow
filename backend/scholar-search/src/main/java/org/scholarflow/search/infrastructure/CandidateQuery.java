package org.scholarflow.search.infrastructure;

import static org.scholarflow.search.api.IndexKind.*;

import java.util.ArrayList;
import java.util.List;
import org.scholarflow.search.api.SearchRequest;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

/** 所有查询结构和字段名均由服务端生成，输入只作为文本或筛选值。 */
final class CandidateQuery {
    private static final ObjectMapper JSON = new ObjectMapper();
    private final SearchRequest request;
    private final boolean joinWorks;
    private final String identifier;

    CandidateQuery(SearchRequest request) {
        this.request = request;
        joinWorks = request.entityType() != ACHIEVEMENT && request.hasWorkFilters();
        identifier =
                switch (request.entityType()) {
                    case ACHIEVEMENT ->
                            request.q()
                                    .replaceFirst(
                                            "^(?:https?://(?:dx\\.)?doi\\.org/|doi:\\s*)(?=10\\.)",
                                            "");
                    case SCHOLAR ->
                            request.q().replaceFirst("^https?://orcid\\.org/(?=\\d{4}-)", "");
                    case INSTITUTION -> request.q();
                };
    }

    String identifier() {
        return identifier;
    }

    String indices() {
        return request.entityType().alias() + (joinWorks ? "," + ACHIEVEMENT.alias() : "");
    }

    boolean joinWorks() {
        return joinWorks;
    }

    ObjectNode body() {
        var kind = request.entityType();
        var body = JSON.createObjectNode().put("size", 100).put("track_total_hits", true);
        var fields = body.putArray("_source");
        for (String field :
                List.of(
                        kind.idField(),
                        "record_version",
                        "year",
                        "quality_flags",
                        kind == ACHIEVEMENT ? "title_normalized" : "name")) fields.add(field);
        if (joinWorks) fields.add("achievement_id").add("achievement_ids");
        var root = body.putObject("query").putObject("bool");
        var filters = root.putArray("filter");
        filters.addObject().putObject("term").put("visibility", "public");
        filters.addObject().putObject("term").put("review_status", "reviewed");

        var target = root;
        if (joinWorks) {
            // 资料上的年份仅代表最近一项成果。把满足全部条件的成果和资料放进同一次滚动查询。
            var branches = root.putArray("should");
            root.put("minimum_should_match", 1);
            target = branches.addObject().putObject("bool");
            var objects = target.putArray("filter");
            objects.addObject().putObject("exists").put("field", kind.idField());
            terms(
                    objects,
                    kind.idField(),
                    kind == SCHOLAR ? request.authorIds() : request.institutionIds());
            var works = branches.addObject().putObject("bool").putArray("filter");
            works.addObject().putObject("exists").put("field", "achievement_id");
            filterWorks(works);
        } else if (kind == ACHIEVEMENT) {
            filterWorks(filters);
        }

        if (!request.q().isEmpty()) keyword(target);
        var order = body.putArray("sort");
        order.addObject().put("_score", "desc");
        sortId(order, kind.idField());
        if (joinWorks) sortId(order, "achievement_id");
        return body;
    }

    private static void sortId(ArrayNode order, String field) {
        order.addObject().putObject(field).put("order", "asc").put("unmapped_type", "keyword");
    }

    private void filterWorks(ArrayNode filters) {
        terms(filters, "type", request.types());
        terms(filters, "domain_ids", request.domainIds());
        terms(filters, "author_ids", request.authorIds());
        terms(filters, "institution_ids", request.institutionIds());
        if (request.yearFrom() != null || request.yearTo() != null) {
            var year = filters.addObject().putObject("range").putObject("year");
            if (request.yearFrom() != null) year.put("gte", request.yearFrom());
            if (request.yearTo() != null) year.put("lte", request.yearTo());
        }
    }

    private static void terms(ArrayNode filters, String field, java.util.Set<?> values) {
        if (values.isEmpty()) return;
        var list = filters.addObject().putObject("terms").putArray(field);
        values.stream().map(Object::toString).sorted().forEach(list::add);
    }

    private void keyword(ObjectNode target) {
        var kind = request.entityType();
        var q = request.q();
        var fields = new ArrayList<String>();
        String suffix = q.codePointCount(0, q.length()) == 1 ? ".chars" : "";
        if (kind == ACHIEVEMENT) {
            fields.add("title" + suffix + "^3");
            fields.add("authors" + suffix + "^2");
            fields.add("institutions" + suffix + "^1.5");
        } else {
            fields.add("name" + suffix + "^3");
            if (kind == INSTITUTION) fields.add("aliases" + suffix + "^3");
        }
        fields.add("domains" + suffix);

        var alternatives = target.putArray("should");
        target.put("minimum_should_match", 1);
        var clause = alternatives.addObject();
        // CJK 分词会把 C++ 和 C 都拆成 c。对含符号的关键词还要核对保留原文的子项。
        if (q.contains("+") || q.contains("#")) {
            var check = clause.putObject("bool");
            var literal = check.putArray("filter").addObject().putObject("bool");
            var options = literal.putArray("should");
            String pattern =
                    "*" + q.replace("\\", "\\\\").replace("*", "\\*").replace("?", "\\?") + "*";
            for (String field : fields) {
                String original = field.split("[.^]", 2)[0] + ".exact";
                options.addObject()
                        .putObject("wildcard")
                        .putObject(original)
                        .put("value", pattern)
                        .put("case_insensitive", true);
            }
            clause = check.putArray("must").addObject();
        }
        var text = clause.putObject("multi_match");
        text.put("query", q).put("type", kind == ACHIEVEMENT ? "most_fields" : "best_fields");
        text.set("fields", JSON.valueToTree(fields));
        // 精确命中单独标记，不能再把标识的匹配分计入文本分。
        var exact = alternatives.addObject().putObject("constant_score");
        exact.put("boost", 0).put("_name", "exact");
        exact.putObject("filter")
                .putObject("term")
                .putObject("identifiers")
                .put("value", identifier)
                .put("case_insensitive", true);
    }
}
