package org.scholarflow.web.infrastructure;

import java.time.OffsetDateTime;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import org.scholarflow.processing.api.RevisionValues;
import org.scholarflow.web.application.CorrectionDecisions.Decision;
import org.scholarflow.web.application.CorrectionService;
import org.scholarflow.web.application.RevisionStore;
import org.scholarflow.web.application.WriteReceipts.Conflict;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

@Repository
class JdbcRevisionStore implements RevisionStore {
    private final JdbcClient jdbc;
    private final ObjectMapper mapper;

    JdbcRevisionStore(JdbcClient jdbc, ObjectMapper mapper) {
        this.jdbc = jdbc;
        this.mapper = mapper;
    }

    @Override
    public Case lock(UUID id) {
        return jdbc.sql(
                        """
            SELECT state,target_type,target_id,expected_version,reporter_id,issue_type
            FROM correction_request WHERE id=? FOR UPDATE
            """)
                .param(id)
                .query(
                        (rs, n) ->
                                new Case(
                                        id,
                                        rs.getString(1),
                                        rs.getString(2),
                                        rs.getObject(3, UUID.class),
                                        rs.getLong(4),
                                        rs.getObject(5, UUID.class),
                                        rs.getString(6)))
                .optional()
                .orElseThrow(CorrectionService.NotFound::new);
    }

    @Override
    public UUID save(Case item, UUID actor, JsonNode changes, String reason) {
        if (changes.values().stream().anyMatch(c -> "doi".equals(c.path("property").asString()))
                && !jdbc.sql("SELECT EXISTS(SELECT FROM paper WHERE achievement_id=?)")
                        .param(item.target())
                        .query(Boolean.class)
                        .single()) throw new RevisionValues.Invalid();
        return jdbc.sql(
                        """
            INSERT INTO correction_revision(correction_id,expected_version,handler_id,changes,reason)
            VALUES (?,?,?,?::jsonb,?) RETURNING id
            """)
                .params(
                        item.id(),
                        item.version(),
                        actor,
                        mapper.writeValueAsString(changes),
                        reason)
                .query(UUID.class)
                .single();
    }

    @Override
    public Optional<Revision> find(UUID correction, UUID ref) {
        return jdbc.sql(
                        """
            SELECT expected_version,created_at,changes,reason FROM correction_revision
            WHERE correction_id=? AND id=?
            """)
                .params(correction, ref)
                .query(
                        (rs, n) ->
                                new Revision(
                                        ref,
                                        correction,
                                        rs.getLong(1),
                                        rs.getObject(2, OffsetDateTime.class).toInstant(),
                                        mapper.readTree(rs.getString(3)),
                                        rs.getString(4)))
                .optional();
    }

    @Override
    public void decide(UUID id, UUID actor, Decision decision) {
        requireOne(
                jdbc.sql(
                                """
            UPDATE correction_request SET state=?,handler_id=?,decision_reason=?,resolution_ref=?
            WHERE id=? AND state=?
            """)
                        .param(decision.state())
                        .param(actor)
                        .param(decision.reason())
                        .param(decision.ref())
                        .param(id)
                        .param(decision.expected())
                        .update());
    }

    @Override
    public void revise(Case item, Map<String, String> values) {
        switch (item.type()) {
            case "achievement" -> achievement(item, values);
            case "contribution" -> byline(item, values);
            case "scholar", "institution" -> rename(item, values.get("name"));
            case "portal" -> {
                UUID owner = UUID.fromString(values.get("owner_id"));
                if (!"ownership".equals(item.issue()) || !owner.equals(item.reporter()))
                    throw new Conflict("门户管理权需另行核实身份");
                // 纠错不能代替认领审核，也不能用旧的认领记录覆盖现任管理者。
                requireOne(
                        jdbc.sql(
                                        """
                    UPDATE scholar_portal p SET owner_id=:owner
                    WHERE p.id=:id AND p.version=:version AND p.owner_id IS NULL
                    AND EXISTS(SELECT FROM claim_application c JOIN user_account u ON u.id=c.applicant_id
                        WHERE c.portal_id=p.id AND c.applicant_id=:owner AND c.state='approved'
                            AND c.reviewer_id IS NOT NULL AND u.enabled)
                    """)
                                .param("owner", owner)
                                .param("id", item.target())
                                .param("version", item.version())
                                .update());
            }
            default -> throw new RevisionValues.Invalid();
        }
    }

    private void achievement(Case item, Map<String, String> values) {
        if (values.containsKey("doi")) {
            requireOne(
                    jdbc.sql("UPDATE paper SET doi=? WHERE achievement_id=?")
                            .param(values.get("doi"))
                            .param(item.target())
                            .update());
        }
        requireOne(
                jdbc.sql(
                                """
            UPDATE achievement SET title=coalesce(:title,title),title_normalized=coalesce(:normalized,title_normalized),
                year=CASE WHEN :hasYear THEN cast(:year AS smallint) ELSE year END,
                visibility=coalesce(:visibility,visibility),record_version=record_version+1
            WHERE id=:id AND record_version=:version AND review_status='reviewed'
            """)
                        .param("title", values.get("title"))
                        .param("normalized", values.get("title_normalized"))
                        .param("hasYear", values.containsKey("year"))
                        .param("year", values.get("year"))
                        .param("visibility", values.get("visibility"))
                        .param("id", item.target())
                        .param("version", item.version())
                        .update());
    }

    private void byline(Case item, Map<String, String> values) {
        UUID work =
                jdbc.sql("SELECT achievement_id FROM contribution WHERE id=? FOR UPDATE")
                        .param(item.target())
                        .query(UUID.class)
                        .single();
        String scholar = values.get("scholar_id");
        if (scholar != null
                && !jdbc.sql("SELECT EXISTS(SELECT FROM scholar WHERE id=? AND is_public)")
                        .param(UUID.fromString(scholar))
                        .query(Boolean.class)
                        .single()) throw new Conflict("学者不存在或未公开");
        requireOne(
                jdbc.sql(
                                """
            UPDATE contribution SET raw_name=coalesce(:name,raw_name),
                scholar_id=CASE WHEN :change THEN cast(:scholar AS uuid) ELSE scholar_id END,
                confirmed=CASE WHEN :change THEN cast(:scholar AS uuid) IS NOT NULL ELSE confirmed END
            WHERE id=:id
            """)
                        .param("name", values.get("raw_name"))
                        .param("change", values.containsKey("scholar_id"))
                        .param("scholar", scholar)
                        .param("id", item.target())
                        .update());
        if (values.containsKey("institution_id"))
            institution(item.target(), work, UUID.fromString(values.get("institution_id")));
        requireOne(
                jdbc.sql(
                                "UPDATE achievement SET record_version=record_version+1 WHERE id=? AND record_version=?")
                        .params(work, item.version())
                        .update());
    }

    private void institution(UUID contribution, UUID work, UUID institution) {
        if (!jdbc.sql("SELECT EXISTS(SELECT FROM institution WHERE id=? AND is_public)")
                .param(institution)
                .query(Boolean.class)
                .single()) throw new Conflict("机构不存在或未公开");
        var previous =
                jdbc.sql(
                                "SELECT institution_id FROM contribution_institution WHERE contribution_id=? FOR UPDATE")
                        .param(contribution)
                        .query(UUID.class)
                        .list();
        // 接口只给出一个新单位，多个旧单位时不能猜测要替换哪一个。
        if (previous.size() > 1) throw new Conflict("这条署名有多个单位，请先核实需要调整的单位");
        if (previous.isEmpty()) {
            jdbc.sql(
                            "INSERT INTO contribution_institution(contribution_id,institution_id) VALUES (?,?)")
                    .params(contribution, institution)
                    .update();
        } else {
            UUID old = previous.getFirst();
            jdbc.sql("UPDATE contribution_institution SET institution_id=? WHERE contribution_id=?")
                    .params(institution, contribution)
                    .update();
            jdbc.sql(
                            """
                UPDATE achievement_institution SET institution_id=:next
                WHERE achievement_id=:work AND institution_id=:old AND NOT EXISTS(
                    SELECT FROM contribution c JOIN contribution_institution ci ON ci.contribution_id=c.id
                    WHERE c.achievement_id=:work AND ci.institution_id=:old)
                """)
                    .param("next", institution)
                    .param("old", old)
                    .param("work", work)
                    .update();
        }
        jdbc.sql(
                        "INSERT INTO achievement_institution(achievement_id,institution_id) VALUES (?,?) ON CONFLICT DO NOTHING")
                .params(work, institution)
                .update();
    }

    private void rename(Case item, String name) {
        boolean person = item.type().equals("scholar");
        requireOne(
                jdbc.sql(
                                person
                                        ? "UPDATE scholar SET name=?,version=version+1 WHERE id=? AND version=?"
                                        : "UPDATE institution SET name=?,version=version+1 WHERE id=? AND version=?")
                        .params(name, item.target(), item.version())
                        .update());
        // 机构和学者名称也出现在成果检索结果里，同一项成果只推进一次版本。
        jdbc.sql(
                        person
                                ? """
            UPDATE achievement SET record_version=record_version+1
            WHERE id IN (SELECT achievement_id FROM contribution WHERE scholar_id=? AND confirmed)
            """
                                : """
            UPDATE achievement SET record_version=record_version+1
            WHERE id IN (SELECT achievement_id FROM achievement_institution WHERE institution_id=?
                UNION SELECT c.achievement_id FROM contribution c JOIN contribution_institution ci
                    ON ci.contribution_id=c.id WHERE ci.institution_id=?)
            """)
                .params(
                        person
                                ? new Object[] {item.target()}
                                : new Object[] {item.target(), item.target()})
                .update();
    }

    private static void requireOne(int count) {
        if (count != 1) throw new Conflict("目标已发生变化或缺少已核实的依据");
    }
}
