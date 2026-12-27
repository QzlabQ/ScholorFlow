package org.scholarflow.processing.infrastructure;

import java.sql.Array;
import java.sql.Date;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.LocalDate;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.springframework.jdbc.core.simple.JdbcClient;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/** 读写合并前对象状态与关联快照，供审核合并记录与管理员撤销恢复使用。 */
final class MergeSnapshotSupport {
    private static final JsonMapper JSON = JsonMapper.builder().build();

    private MergeSnapshotSupport() {}

    record SnapshotData(
            String entityType,
            UUID candidateId,
            UUID masterId,
            UUID absorbedId,
            long masterVersion,
            long absorbedVersion,
            String subtype,
            Map<String, Object> masterFields,
            Map<String, Object> absorbedFields,
            List<UUID> movedSourceRecords,
            List<UUID> movedContributions,
            List<UUID> movedAffiliations,
            List<UUID> movedProfileSources,
            List<UUID> movedChildInstitutions,
            List<UUID> movedContributionInstitutions,
            List<UUID> movedAchievementInstitutions) {}

    static SnapshotData capture(
            JdbcClient jdbc, String entityType, UUID candidateId, UUID masterId, UUID absorbedId) {
        return switch (entityType) {
            case "achievement" -> captureAchievement(jdbc, candidateId, masterId, absorbedId);
            case "scholar" -> captureScholar(jdbc, candidateId, masterId, absorbedId);
            case "institution" -> captureInstitution(jdbc, candidateId, masterId, absorbedId);
            default ->
                    throw new IllegalArgumentException("Unsupported merge entity: " + entityType);
        };
    }

    static String serialize(SnapshotData data) {
        return JSON.writeValueAsString(data);
    }

    static boolean matches(SnapshotData actual, String expectedJson) {
        try {
            return JSON.readTree(serialize(actual)).equals(JSON.readTree(expectedJson));
        } catch (RuntimeException invalid) {
            return false;
        }
    }

    static SnapshotData deserialize(String json) {
        JsonNode root = JSON.readTree(json);
        return new SnapshotData(
                root.path("entityType").asString(),
                UUID.fromString(root.path("candidateId").asString()),
                UUID.fromString(root.path("masterId").asString()),
                UUID.fromString(root.path("absorbedId").asString()),
                root.path("masterVersion").asLong(),
                root.path("absorbedVersion").asLong(),
                root.path("subtype").isNull() ? null : root.path("subtype").asString(),
                readMap(root.path("masterFields")),
                readMap(root.path("absorbedFields")),
                uuidList(root.path("movedSourceRecords")),
                uuidList(root.path("movedContributions")),
                uuidList(root.path("movedAffiliations")),
                uuidList(root.path("movedProfileSources")),
                uuidList(root.path("movedChildInstitutions")),
                uuidList(root.path("movedContributionInstitutions")),
                uuidList(root.path("movedAchievementInstitutions")));
    }

    private static SnapshotData captureAchievement(
            JdbcClient jdbc, UUID candidateId, UUID masterId, UUID absorbedId) {
        Map<String, Object> master = achievementFields(jdbc, masterId);
        Map<String, Object> absorbed = achievementFields(jdbc, absorbedId);
        String type = (String) master.get("type");
        UUID absorbedPrimary = (UUID) absorbed.get("primary_source_id");
        List<UUID> movedSources =
                jdbc.sql(
                                """
                        SELECT record_id FROM achievement_source
                        WHERE achievement_id=:absorbed AND record_id<>:primary
                        ORDER BY record_id
                        """)
                        .param("absorbed", absorbedId)
                        .param("primary", absorbedPrimary)
                        .query(UUID.class)
                        .list();
        return new SnapshotData(
                "achievement",
                candidateId,
                masterId,
                absorbedId,
                ((Number) master.get("record_version")).longValue(),
                ((Number) absorbed.get("record_version")).longValue(),
                type,
                master,
                absorbed,
                movedSources,
                List.of(),
                List.of(),
                List.of(),
                List.of(),
                List.of(),
                List.of());
    }

    static Map<String, Object> achievementFields(JdbcClient jdbc, UUID id) {
        Map<String, Object> map =
                jdbc.sql(
                                """
                        SELECT id,type,title,title_normalized,year,primary_source_id,
                               review_status,visibility,record_version,quality_flags,classified,
                               abstract,keywords
                        FROM achievement WHERE id=:id
                        """)
                        .param("id", id)
                        .query(
                                (rs, n) -> {
                                    var m = new LinkedHashMap<String, Object>();
                                    m.put("type", rs.getString("type"));
                                    m.put("title", rs.getString("title"));
                                    m.put("title_normalized", rs.getString("title_normalized"));
                                    m.put("year", rs.getObject("year", Integer.class));
                                    m.put(
                                            "primary_source_id",
                                            rs.getObject("primary_source_id", UUID.class));
                                    m.put("review_status", rs.getString("review_status"));
                                    m.put("visibility", rs.getString("visibility"));
                                    m.put("record_version", rs.getLong("record_version"));
                                    m.put("quality_flags", strings(rs.getArray("quality_flags")));
                                    m.put("classified", rs.getBoolean("classified"));
                                    m.put("abstract", rs.getString("abstract"));
                                    m.put("keywords", strings(rs.getArray("keywords")));
                                    return m;
                                })
                        .single();
        switch ((String) map.get("type")) {
            case "paper" ->
                    jdbc.sql("SELECT doi,venue FROM paper WHERE achievement_id=:id")
                            .param("id", id)
                            .query(
                                    rs -> {
                                        map.put("doi", rs.getString("doi"));
                                        map.put("venue", rs.getString("venue"));
                                    });
            case "patent" ->
                    jdbc.sql(
                                    "SELECT country_code,application_no FROM patent WHERE achievement_id=:id")
                            .param("id", id)
                            .query(
                                    rs -> {
                                        map.put("country_code", rs.getString("country_code"));
                                        map.put("application_no", rs.getString("application_no"));
                                    });
            case "project" ->
                    jdbc.sql(
                                    "SELECT funder,approval_no,start_on,end_on,start_year,end_year FROM research_project WHERE achievement_id=:id")
                            .param("id", id)
                            .query(
                                    rs -> {
                                        map.put("funder", rs.getString("funder"));
                                        map.put("approval_no", rs.getString("approval_no"));
                                        map.put("start_on", localDate(rs, "start_on"));
                                        map.put("end_on", localDate(rs, "end_on"));
                                        map.put(
                                                "start_year",
                                                rs.getObject("start_year", Integer.class));
                                        map.put(
                                                "end_year",
                                                rs.getObject("end_year", Integer.class));
                                    });
            case "award" ->
                    jdbc.sql(
                                    "SELECT issuer,award_year,award_no,grade FROM award WHERE achievement_id=:id")
                            .param("id", id)
                            .query(
                                    rs -> {
                                        map.put("issuer", rs.getString("issuer"));
                                        map.put(
                                                "award_year",
                                                rs.getObject("award_year", Integer.class));
                                        map.put("award_no", rs.getString("award_no"));
                                        map.put("grade", rs.getString("grade"));
                                    });
            default -> throw new IllegalStateException("Unknown achievement type");
        }
        return map;
    }

    private static SnapshotData captureScholar(
            JdbcClient jdbc, UUID candidateId, UUID masterId, UUID absorbedId) {
        Map<String, Object> master = scholarFields(jdbc, masterId);
        Map<String, Object> absorbed = scholarFields(jdbc, absorbedId);
        List<UUID> contributions =
                jdbc.sql("SELECT id FROM contribution WHERE scholar_id=:id ORDER BY id")
                        .param("id", absorbedId)
                        .query(UUID.class)
                        .list();
        List<UUID> affiliations =
                jdbc.sql("SELECT id FROM affiliation WHERE scholar_id=:id ORDER BY id")
                        .param("id", absorbedId)
                        .query(UUID.class)
                        .list();
        List<UUID> profileSources =
                jdbc.sql(
                                """
                        SELECT p.id FROM profile_source p
                        WHERE p.scholar_id=:absorbed
                          AND NOT EXISTS (
                              SELECT FROM profile_source m
                              WHERE m.scholar_id=:master AND m.record_id=p.record_id)
                        ORDER BY p.id
                        """)
                        .param("absorbed", absorbedId)
                        .param("master", masterId)
                        .query(UUID.class)
                        .list();
        return new SnapshotData(
                "scholar",
                candidateId,
                masterId,
                absorbedId,
                ((Number) master.get("version")).longValue(),
                ((Number) absorbed.get("version")).longValue(),
                null,
                master,
                absorbed,
                List.of(),
                contributions,
                affiliations,
                profileSources,
                List.of(),
                List.of(),
                List.of());
    }

    static Map<String, Object> scholarFields(JdbcClient jdbc, UUID id) {
        return jdbc.sql(
                        "SELECT name,orcid,research_area,version,is_public FROM scholar WHERE id=:id")
                .param("id", id)
                .query(
                        (rs, n) -> {
                            var m = new LinkedHashMap<String, Object>();
                            m.put("name", rs.getString("name"));
                            m.put("orcid", rs.getString("orcid"));
                            m.put("research_area", rs.getString("research_area"));
                            m.put("version", rs.getLong("version"));
                            m.put("is_public", rs.getBoolean("is_public"));
                            return m;
                        })
                .single();
    }

    private static SnapshotData captureInstitution(
            JdbcClient jdbc, UUID candidateId, UUID masterId, UUID absorbedId) {
        Map<String, Object> master = institutionFields(jdbc, masterId);
        Map<String, Object> absorbed = institutionFields(jdbc, absorbedId);
        List<UUID> affiliations =
                jdbc.sql("SELECT id FROM affiliation WHERE institution_id=:id ORDER BY id")
                        .param("id", absorbedId)
                        .query(UUID.class)
                        .list();
        List<UUID> children =
                jdbc.sql("SELECT id FROM institution WHERE parent_id=:id ORDER BY id")
                        .param("id", absorbedId)
                        .query(UUID.class)
                        .list();
        List<UUID> contributionInsts =
                jdbc.sql(
                                """
                        SELECT ci.contribution_id FROM contribution_institution ci
                        WHERE ci.institution_id=:absorbed
                          AND NOT EXISTS (
                              SELECT FROM contribution_institution m
                              WHERE m.contribution_id=ci.contribution_id AND m.institution_id=:master)
                        ORDER BY ci.contribution_id
                        """)
                        .param("absorbed", absorbedId)
                        .param("master", masterId)
                        .query(UUID.class)
                        .list();
        List<UUID> achievementInsts =
                jdbc.sql(
                                """
                        SELECT ai.achievement_id FROM achievement_institution ai
                        WHERE ai.institution_id=:absorbed
                          AND NOT EXISTS (
                              SELECT FROM achievement_institution m
                              WHERE m.achievement_id=ai.achievement_id AND m.institution_id=:master)
                        ORDER BY ai.achievement_id
                        """)
                        .param("absorbed", absorbedId)
                        .param("master", masterId)
                        .query(UUID.class)
                        .list();
        List<UUID> profileSources =
                jdbc.sql(
                                """
                        SELECT p.id FROM profile_source p
                        WHERE p.institution_id=:absorbed
                          AND NOT EXISTS (
                              SELECT FROM profile_source m
                              WHERE m.institution_id=:master AND m.record_id=p.record_id)
                        ORDER BY p.id
                        """)
                        .param("absorbed", absorbedId)
                        .param("master", masterId)
                        .query(UUID.class)
                        .list();
        return new SnapshotData(
                "institution",
                candidateId,
                masterId,
                absorbedId,
                ((Number) master.get("version")).longValue(),
                ((Number) absorbed.get("version")).longValue(),
                null,
                master,
                absorbed,
                List.of(),
                List.of(),
                affiliations,
                profileSources,
                children,
                contributionInsts,
                achievementInsts);
    }

    static Map<String, Object> institutionFields(JdbcClient jdbc, UUID id) {
        return jdbc.sql(
                        "SELECT name,country_code,parent_id,authority_key,version,is_public FROM institution WHERE id=:id")
                .param("id", id)
                .query(
                        (rs, n) -> {
                            var m = new LinkedHashMap<String, Object>();
                            m.put("name", rs.getString("name"));
                            m.put("country_code", rs.getString("country_code"));
                            UUID parentId = rs.getObject("parent_id", UUID.class);
                            m.put("parent_id", parentId == null ? null : parentId.toString());
                            m.put("authority_key", rs.getString("authority_key"));
                            m.put("version", rs.getLong("version"));
                            m.put("is_public", rs.getBoolean("is_public"));
                            return m;
                        })
                .single();
    }

    private static List<String> strings(Array array) throws SQLException {
        if (array == null) return List.of();
        return Arrays.asList((String[]) array.getArray());
    }

    private static String localDate(ResultSet rs, String column) throws SQLException {
        Date date = rs.getDate(column);
        return date == null ? null : date.toLocalDate().toString();
    }

    static LocalDate asLocalDate(Object value) {
        return value == null ? null : LocalDate.parse(value.toString());
    }

    static Integer asInt(Object value) {
        return value == null ? null : ((Number) value).intValue();
    }

    static UUID asUuid(Object value) {
        return value == null ? null : UUID.fromString(value.toString());
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> readMap(JsonNode node) {
        return JSON.convertValue(node, LinkedHashMap.class);
    }

    private static List<UUID> uuidList(JsonNode node) {
        if (node == null || !node.isArray()) return List.of();
        return java.util.stream.StreamSupport.stream(node.spliterator(), false)
                .map(item -> UUID.fromString(item.asString()))
                .toList();
    }
}
