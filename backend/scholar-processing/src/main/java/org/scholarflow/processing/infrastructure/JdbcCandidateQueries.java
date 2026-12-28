package org.scholarflow.processing.infrastructure;

import java.math.BigDecimal;
import java.net.URI;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import org.scholarflow.processing.api.CandidateEvidenceUnavailableException;
import org.scholarflow.processing.api.CandidateQueries;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/** 列表与详情只查询候选；快照逐项投影，避免把存储引用或原始 JSON 返回给浏览器。 */
@Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
public class JdbcCandidateQueries implements CandidateQueries {
    private static final JsonMapper JSON = JsonMapper.builder().build();
    private static final String COLUMNS =
            "id,entity_type,left_id,right_id,score,algorithm_version,decision,evidence_level";
    private final JdbcClient jdbc;

    public JdbcCandidateQueries(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    @Override
    public Page list(String decision, int page, int pageSize) {
        String where = decision == null ? "" : " WHERE decision=:decision";
        Map<String, ?> parameters = decision == null ? Map.of() : Map.of("decision", decision);
        long total =
                jdbc.sql("SELECT count(*) FROM match_candidate" + where)
                        .params(parameters)
                        .query(Long.class)
                        .single();
        List<Candidate> items =
                jdbc.sql(
                                "SELECT "
                                        + COLUMNS
                                        + " FROM match_candidate"
                                        + where
                                        + " ORDER BY score DESC NULLS LAST,id LIMIT :size OFFSET :offset")
                        .params(parameters)
                        .param("size", pageSize)
                        .param("offset", (page - 1L) * pageSize)
                        .query((rs, n) -> candidate(rs))
                        .list();
        return new Page(
                items, total, page, pageSize, (page - 1L) * pageSize + items.size() < total);
    }

    @Override
    public Optional<Detail> detail(UUID candidateId) {
        return jdbc.sql(
                        "SELECT "
                                + COLUMNS
                                + ",feature_scores::text AS scores,evidence::text AS snapshot"
                                + " FROM match_candidate WHERE id=:id")
                .param("id", candidateId)
                .query((rs, n) -> detail(rs))
                .optional();
    }

    private Detail detail(ResultSet rs) throws SQLException {
        Candidate candidate = candidate(rs);
        String snapshot = rs.getString("snapshot");
        if (snapshot == null) throw new CandidateEvidenceUnavailableException();
        JsonNode evidence = JSON.readTree(snapshot);
        Original left =
                original(evidence.path("left"), candidate.entityType(), candidate.leftId(), true);
        Original right =
                original(
                        evidence.path("right"), candidate.entityType(), candidate.rightId(), false);
        List<String> conflicts = strings(evidence.path("conflicts"));
        List<FeatureScore> scores = scores(rs.getString("scores"));
        return new Detail(
                candidate,
                left.label(),
                right.label(),
                left,
                right,
                strings(evidence.path("missingLeft")),
                strings(evidence.path("missingRight")),
                conflicts.isEmpty() ? "保留比对时的两端资料和分项得分。" : "存在标识或资料冲突，需人工核实。",
                scores,
                currentVersion(candidate.entityType(), candidate.leftId(), true),
                currentVersion(candidate.entityType(), candidate.rightId(), false),
                conflicts);
    }

    static Original original(JsonNode snapshot, String entityType, UUID id, boolean left) {
        if (snapshot.isMissingNode() || snapshot.isNull())
            throw new CandidateEvidenceUnavailableException();
        String kind =
                entityType.equals("contribution_scholar")
                        ? (left ? "contribution" : "scholar")
                        : entityType;
        JsonNode record = snapshot.path("record");
        JsonNode author = snapshot.path("author");
        JsonNode source = record.path("source");
        String label =
                switch (kind) {
                    case "achievement" -> text(record.path("title"));
                    case "scholar", "contribution" -> text(author.path("rawName"));
                    case "institution" -> text(snapshot.path("name"));
                    default -> null;
                };
        if (label == null || label.isBlank()) throw new CandidateEvidenceUnavailableException();
        List<Identifier> identifiers = new ArrayList<>();
        for (JsonNode item : record.path("identifiers")) {
            String type = text(item.path("kind"));
            String value = text(item.path("value"));
            if (type != null && value != null)
                identifiers.add(new Identifier(type.toLowerCase(java.util.Locale.ROOT), value));
        }
        String orcid = text(author.path("orcid"));
        if (orcid != null && !orcid.isBlank()) identifiers.add(new Identifier("orcid", orcid));
        List<String> authors = new ArrayList<>();
        for (JsonNode item : record.path("authors")) {
            String name = text(item.path("rawName"));
            if (name != null && !name.isBlank()) authors.add(name);
        }
        List<String> institutions = new ArrayList<>();
        for (JsonNode item : record.path("institutions")) {
            String name = text(item.path("rawName"));
            if (name != null && !name.isBlank()) institutions.add(name);
        }
        for (JsonNode item : author.path("institutionNames")) {
            String name = text(item);
            if (name != null && !name.isBlank()) institutions.add(name);
        }
        List<Affiliation> affiliations = new ArrayList<>();
        for (JsonNode item : snapshot.path("affiliations")) {
            String institution = text(item.path("institutionId"));
            if (institution != null)
                affiliations.add(
                        new Affiliation(
                                UUID.fromString(institution),
                                date(item.path("start")),
                                date(item.path("end"))));
        }
        long version =
                kind.equals("achievement")
                        ? record.path("recordVersion").asLong()
                        : snapshot.path("version").asLong();
        if (version < 0) throw new CandidateEvidenceUnavailableException();
        String sourceUrl = safeSourceUrl(text(source.path("sourceUrl")));
        String collected = text(source.path("collectedAt"));
        return new Original(
                id,
                uuid(text(record.path("recordId"))),
                kind,
                label,
                version,
                record.path("year").isNumber() ? record.path("year").asInt() : null,
                List.copyOf(identifiers),
                List.copyOf(authors),
                List.copyOf(institutions),
                text(snapshot.path("venue").path("normalizedName")),
                List.copyOf(affiliations),
                text(source.path("sourceName")),
                text(source.path("sourceRecordId")),
                sourceUrl,
                collected == null ? null : Instant.parse(collected));
    }

    private long currentVersion(String entityType, UUID id, boolean left) {
        String sql =
                switch (entityType) {
                    case "achievement" -> "SELECT record_version FROM achievement WHERE id=:id";
                    case "scholar" -> "SELECT version FROM scholar WHERE id=:id";
                    case "institution" -> "SELECT version FROM institution WHERE id=:id";
                    case "contribution_scholar" ->
                            left
                                    ? "SELECT a.record_version FROM contribution c JOIN achievement a ON a.id=c.achievement_id WHERE c.id=:id"
                                    : "SELECT version FROM scholar WHERE id=:id";
                    default -> throw new CandidateEvidenceUnavailableException();
                };
        return jdbc.sql(sql)
                .param("id", id)
                .query(Long.class)
                .optional()
                .orElseThrow(CandidateEvidenceUnavailableException::new);
    }

    private static Candidate candidate(ResultSet rs) throws SQLException {
        return new Candidate(
                rs.getObject("id", UUID.class),
                rs.getString("entity_type"),
                rs.getObject("left_id", UUID.class),
                rs.getObject("right_id", UUID.class),
                rs.getBigDecimal("score"),
                rs.getString("algorithm_version"),
                rs.getString("decision"),
                rs.getString("evidence_level"));
    }

    @SuppressWarnings("unchecked")
    private static List<FeatureScore> scores(String raw) {
        Map<String, Object> values = JSON.readValue(raw, Map.class);
        return values.entrySet().stream()
                .map(
                        entry ->
                                new FeatureScore(
                                        entry.getKey(),
                                        entry.getValue() == null
                                                ? null
                                                : new BigDecimal(entry.getValue().toString())))
                .toList();
    }

    private static List<String> strings(JsonNode values) {
        List<String> result = new ArrayList<>();
        for (JsonNode item : values) result.add(item.asString());
        return List.copyOf(result);
    }

    private static String text(JsonNode node) {
        return node.isMissingNode() || node.isNull() ? null : node.asString();
    }

    private static LocalDate date(JsonNode node) {
        String value = text(node);
        return value == null ? null : LocalDate.parse(value);
    }

    private static UUID uuid(String value) {
        return value == null ? null : UUID.fromString(value);
    }

    private static String safeSourceUrl(String value) {
        if (value == null || value.length() > 2_000) return null;
        try {
            URI uri = URI.create(value);
            if (!List.of("http", "https").contains(uri.getScheme())
                    || uri.getHost() == null
                    || uri.getUserInfo() != null
                    || uri.getQuery() != null
                    || uri.getFragment() != null) return null;
            return value;
        } catch (IllegalArgumentException malformed) {
            return null;
        }
    }
}
