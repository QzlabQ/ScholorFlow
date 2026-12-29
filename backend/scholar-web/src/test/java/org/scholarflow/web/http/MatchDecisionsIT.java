package org.scholarflow.web.http;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;

import jakarta.servlet.http.Cookie;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.SQLException;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.junit.jupiter.api.io.TempDir;
import org.scholarflow.auth.api.Accounts;
import org.scholarflow.auth.api.Sessions;
import org.scholarflow.common.api.Operator;
import org.scholarflow.common.api.RequestContext;
import org.scholarflow.common.testing.RoleDatabase;
import org.scholarflow.processing.api.MatchDecisions;
import org.scholarflow.web.WebApplication;
import org.scholarflow.web.security.CsrfTokens;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.datasource.SingleConnectionDataSource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.context.WebApplicationContext;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class MatchDecisionsIT {
    private static final String API = "https://localhost:443/api/v1";
    private static final String REASON = "已核对原始文献与版本信息，确认处理决定";
    private final RoleDatabase database = new RoleDatabase();
    private ConfigurableApplicationContext app;
    private MockMvc mvc;
    private ObjectMapper json;
    private JdbcClient db;
    private Client reviewer, admin, researcher;
    private Path storageRoot;
    private UUID sourceA, sourceB;

    private record Client(UUID id, Cookie cookie, String csrf) {}

    @BeforeAll
    void start(@TempDir Path root) throws Exception {
        storageRoot = root;
        app = database.start(WebApplication.class, root, RoleDatabase.Role.WEB);
        mvc =
                MockMvcBuilders.webAppContextSetup((WebApplicationContext) app)
                        .alwaysDo(OperationEvidence::capture)
                        .addFilters(app.getBean(ApiFilter.class))
                        .build();
        db = app.getBean(JdbcClient.class);
        json = app.getBean(ObjectMapper.class);
        reviewer = login("reviewer", "rev_match");
        admin = login("admin", "adm_match");
        researcher = login("researcher", "res_match");
        sourceA = createSource("source-a");
        sourceB = createSource("source-b");
    }

    @AfterAll
    void stop() {
        if (app != null) app.close();
        database.close();
    }

    private Client login(String role, String name) {
        var account = app.getBean(Accounts.class).createResearcher(name, "CorrectHorse1!");
        db.sql("UPDATE user_account SET roles=ARRAY[?]::text[] WHERE id=?")
                .params(role, account.id())
                .update();
        var token = app.getBean(Sessions.class).login(name, "CorrectHorse1!", false).token();
        return new Client(
                account.id(),
                new Cookie(CsrfTokens.SESSION_COOKIE, token),
                app.getBean(CsrfTokens.class).issue(CsrfTokens.sessionBinding(token)));
    }

    private UUID createSource(String name) {
        return db.sql(
                        """
                INSERT INTO data_source(source_name,endpoint,license_note,verified_at,enabled)
                VALUES (?,'https://source.invalid','fixture',now(),true) RETURNING id
                """)
                .param(name + "-" + UUID.randomUUID())
                .query(UUID.class)
                .single();
    }

    private JdbcClient workerClient(java.sql.Connection connection) throws SQLException {
        connection.setAutoCommit(false);
        var worker = JdbcClient.create(new SingleConnectionDataSource(connection, true));
        worker.sql(
                        "SELECT set_config('sf.request_id',gen_random_uuid()::text,true),"
                                + "set_config('sf.system_actor','fixture',true),"
                                + "set_config('sf.reason','fixture',true)")
                .query((rs, n) -> true)
                .single();
        return worker;
    }

    private UUID insertPaper(
            UUID sourceId, String title, Integer year, String doi, String venue, boolean isPublic)
            throws Exception {
        UUID workId = UUID.randomUUID();
        try (var conn = database.openConnection(RoleDatabase.Role.WORKER)) {
            var worker = workerClient(conn);
            UUID recordId =
                    worker.sql(
                                    """
                    INSERT INTO source_record(source_id,source_url,collected_at,last_seen_at,license_note,raw_ref,digest)
                    VALUES (?,'https://source.invalid/item',now(),now(),'fixture','private/raw',repeat(md5(gen_random_uuid()::text),2))
                    RETURNING id
                    """)
                            .param(sourceId)
                            .query(UUID.class)
                            .single();
            worker.sql(
                            """
                    INSERT INTO achievement(id,type,title,title_normalized,year,primary_source_id,review_status,visibility)
                    VALUES (?,'paper',?,lower(?),?,?,?,?)
                    """)
                    .params(
                            workId,
                            title,
                            title,
                            year,
                            recordId,
                            isPublic ? "reviewed" : "pending",
                            isPublic ? "public" : "private")
                    .update();
            worker.sql("INSERT INTO achievement_source(achievement_id,record_id) VALUES (?,?)")
                    .params(workId, recordId)
                    .update();
            worker.sql("INSERT INTO paper(achievement_id,doi,venue) VALUES (?,?,?)")
                    .params(workId, doi, venue)
                    .update();
            conn.commit();
        }
        return workId;
    }

    private UUID insertCandidate(
            String entityType,
            UUID leftId,
            UUID rightId,
            String evidenceLevel,
            String algorithm,
            String evidenceJson)
            throws Exception {
        UUID id = UUID.randomUUID();
        try (var conn = database.openConnection(RoleDatabase.Role.WORKER);
                var stmt =
                        conn.prepareStatement(
                                """
                        INSERT INTO match_candidate(id,entity_type,left_id,right_id,feature_scores,score,
                            evidence_level,evidence_ref,algorithm_version,decision,evidence)
                        VALUES (?,?,?,?,'{"name":0.9}'::jsonb,0.90000,?,'matching/test',?,'pending',?::jsonb)
                        """)) {
            stmt.setObject(1, id);
            stmt.setString(2, entityType);
            stmt.setObject(3, leftId);
            stmt.setObject(4, rightId);
            stmt.setString(5, evidenceLevel);
            stmt.setString(6, algorithm);
            stmt.setString(7, evidenceJson);
            stmt.executeUpdate();
        }
        return id;
    }

    private JsonNode postJson(String path, Client client, UUID key, Object body, int expectedStatus)
            throws Exception {
        MockHttpServletRequestBuilder req =
                post(API + path)
                        .secure(true)
                        .contentType("application/json")
                        .header("Origin", "https://localhost")
                        .header("Idempotency-Key", key.toString())
                        .content(json.writeValueAsBytes(body));
        if (client != null) {
            req.cookie(client.cookie()).header("X-CSRF-Token", client.csrf());
        } else {
            String guest = "a".repeat(43);
            req.cookie(new Cookie(CsrfTokens.GUEST_COOKIE, guest))
                    .header(
                            "X-CSRF-Token",
                            app.getBean(CsrfTokens.class).issue(CsrfTokens.guestBinding(guest)));
        }
        var resp = mvc.perform(req).andReturn().getResponse();
        var tree = json.readTree(resp.getContentAsByteArray());
        assertThat(resp.getStatus()).as("%s -> %s", path, tree).isEqualTo(expectedStatus);
        assertThat(tree.path("request_id").asString()).isEqualTo(resp.getHeader("X-Request-Id"));
        assertThat(tree.path("schema_version").asString()).isEqualTo("1.0");
        assertThat(tree.toString()).doesNotContain(REASON, "private/raw");
        return tree;
    }

    private Map<String, Object> decisionBody(
            String decision,
            long leftVer,
            long rightVer,
            UUID masterId,
            List<Map<String, Object>> choices) {
        var map = new LinkedHashMap<String, Object>();
        map.put("decision", decision);
        map.put("left_version", leftVer);
        map.put("right_version", rightVer);
        map.put("algorithm_version", "match-v1");
        map.put("reason", REASON);
        if (masterId != null) map.put("master_id", masterId);
        if (choices != null) map.put("choices", choices);
        return map;
    }

    private Map<String, Object> undoBody(long expectedVersion) {
        return Map.of("expected_version", expectedVersion, "reason", REASON);
    }

    @Test
    void checksAuthRolesValidationAndMissingTargets() throws Exception {
        UUID scholarId =
                db.sql("INSERT INTO scholar(name) VALUES ('林一') RETURNING id")
                        .query(UUID.class)
                        .single();
        UUID otherScholar =
                db.sql("INSERT INTO scholar(name) VALUES ('林一') RETURNING id")
                        .query(UUID.class)
                        .single();
        UUID cid = insertCandidate("scholar", scholarId, otherScholar, "review", "match-v1", null);

        postJson(
                "/match-candidates/" + cid + "/decisions",
                null,
                UUID.randomUUID(),
                decisionBody("rejected", 1, 1, null, null),
                401);
        postJson(
                "/match-candidates/" + cid + "/decisions",
                researcher,
                UUID.randomUUID(),
                decisionBody("rejected", 1, 1, null, null),
                403);
        postJson(
                "/merges/" + UUID.randomUUID() + "/reversals",
                reviewer,
                UUID.randomUUID(),
                undoBody(1),
                403);
        postJson(
                "/match-candidates/" + UUID.randomUUID() + "/decisions",
                admin,
                UUID.randomUUID(),
                decisionBody("rejected", 1, 1, null, null),
                404);
        postJson(
                "/merges/" + UUID.randomUUID() + "/reversals",
                admin,
                UUID.randomUUID(),
                undoBody(1),
                404);
        postJson(
                "/match-candidates/not-a-uuid/decisions",
                reviewer,
                UUID.randomUUID(),
                decisionBody("rejected", 1, 1, null, null),
                400);
        postJson(
                "/match-candidates/" + cid + "/decisions",
                reviewer,
                UUID.randomUUID(),
                decisionBody("accepted", 1, 1, null, null),
                400);
        postJson(
                "/match-candidates/" + cid + "/decisions",
                reviewer,
                UUID.randomUUID(),
                decisionBody("rejected", 1, 1, scholarId, null),
                400);
        postJson(
                "/match-candidates/" + cid + "/decisions",
                reviewer,
                UUID.randomUUID(),
                Map.of(
                        "decision", "rejected",
                        "left_version", 1,
                        "right_version", 1,
                        "algorithm_version", "match-v1",
                        "reason", "  "),
                400);
    }

    @Test
    void t28ConfirmsAndRejectsContributionToScholarAndBlocksOrcidConflict() throws Exception {
        UUID scholarA =
                db.sql(
                                "INSERT INTO scholar(name,orcid) VALUES ('张明','0000-0002-1825-0097') RETURNING id")
                        .query(UUID.class)
                        .single();
        UUID scholarB =
                db.sql(
                                "INSERT INTO scholar(name,orcid) VALUES ('张明','0000-0001-5109-3700') RETURNING id")
                        .query(UUID.class)
                        .single();
        UUID work = insertPaper(sourceA, "同名作者论文", 2024, "10.1234/t28", "Journal A", true);
        UUID contribA =
                db.sql(
                                "INSERT INTO contribution(achievement_id,raw_name,position_no) VALUES (?,'张明',1) RETURNING id")
                        .param(work)
                        .query(UUID.class)
                        .single();
        UUID candConfirm =
                insertCandidate(
                        "contribution_scholar", contribA, scholarA, "review", "match-v1", null);
        UUID candReject =
                insertCandidate(
                        "contribution_scholar", contribA, scholarB, "review", "match-v1", null);

        // 确认署名不得传 master_id
        postJson(
                "/match-candidates/" + candConfirm + "/decisions",
                reviewer,
                UUID.randomUUID(),
                decisionBody("accepted", 1, 1, scholarA, null),
                400);

        // 驳回另一个学者候选
        var rejected =
                postJson(
                        "/match-candidates/" + candReject + "/decisions",
                        reviewer,
                        UUID.randomUUID(),
                        decisionBody("rejected", 1, 1, null, null),
                        200);
        assertThat(rejected.at("/candidate/decision").asString()).isEqualTo("rejected");
        assertThat(rejected.has("merge_id")).isFalse();

        // 确认署名并检查成果版本推进与不可重复确认
        var confirmed =
                postJson(
                        "/match-candidates/" + candConfirm + "/decisions",
                        reviewer,
                        UUID.randomUUID(),
                        decisionBody("accepted", 1, 1, null, null),
                        200);
        assertThat(confirmed.at("/candidate/decision").asString()).isEqualTo("accepted");
        assertThat(confirmed.has("merge_id")).isFalse();
        assertThat(confirmed.get("record_version").asLong()).isEqualTo(2L);
        assertThat(
                        db.sql("SELECT confirmed FROM contribution WHERE id=?")
                                .param(contribA)
                                .query(Boolean.class)
                                .single())
                .isTrue();
        assertThat(
                        db.sql("SELECT scholar_id FROM contribution WHERE id=?")
                                .param(contribA)
                                .query(UUID.class)
                                .single())
                .isEqualTo(scholarA);

        // ORCID 互斥冲突必须先解决
        UUID contribConflict =
                db.sql(
                                "INSERT INTO contribution(achievement_id,raw_name,position_no) VALUES (?,'张明',2) RETURNING id")
                        .param(work)
                        .query(UUID.class)
                        .single();
        String conflictEvidence =
                """
                {"left":{"id":"%s","version":2,"author":{"rawName":"张明","orcid":"0000-0001-5109-3700"}},
                 "right":{"id":"%s","version":1,"author":{"rawName":"张明","orcid":"0000-0002-1825-0097"}},
                 "conflicts":["ORCID"]}
                """
                        .formatted(contribConflict, scholarA);
        UUID candConflict =
                insertCandidate(
                        "contribution_scholar",
                        contribConflict,
                        scholarA,
                        "conflict",
                        "match-v1",
                        conflictEvidence);
        postJson(
                "/match-candidates/" + candConflict + "/decisions",
                reviewer,
                UUID.randomUUID(),
                decisionBody("accepted", 2, 1, null, null),
                409);
    }

    @Test
    void t26AndT17MergeWithChoicesUndoToHigherVersionAndBlockPostMergeRevision() throws Exception {
        UUID master = insertPaper(sourceA, "论文甲", 2024, "10.1234/t26", "Journal 甲", true);
        UUID absorbed = insertPaper(sourceB, "论文乙", 2025, null, "Journal 乙", false);
        UUID independent = insertPaper(sourceB, "独立保留论文", 2024, null, "Journal 丙", false);

        // T-17 驳回候选后原记录独立保留
        UUID rejectCand =
                insertCandidate("achievement", master, independent, "review", "match-v1", null);
        postJson(
                "/match-candidates/" + rejectCand + "/decisions",
                reviewer,
                UUID.randomUUID(),
                decisionBody("rejected", 1, 1, null, null),
                200);
        assertThat(
                        db.sql("SELECT record_version FROM achievement WHERE id=?")
                                .param(master)
                                .query(Long.class)
                                .single())
                .isEqualTo(1L);

        // T-26 采纳乙的内容到甲（v1 -> v2）
        UUID mergeCand = insertCandidate("achievement", master, absorbed, "high", "match-v1", null);
        UUID mergeKey = UUID.randomUUID();
        var mergeBody =
                decisionBody(
                        "accepted",
                        1,
                        1,
                        master,
                        List.of(
                                Map.of("property", "title", "source_id", sourceB),
                                Map.of("property", "year", "source_id", sourceB),
                                Map.of("property", "venue", "source_id", sourceB)));
        var merged =
                postJson(
                        "/match-candidates/" + mergeCand + "/decisions",
                        admin,
                        mergeKey,
                        mergeBody,
                        200);
        UUID mergeId = UUID.fromString(merged.get("merge_id").asString());
        assertThat(merged.get("record_version").asLong()).isEqualTo(2L);
        assertThat(
                        db.sql("SELECT title FROM achievement WHERE id=?")
                                .param(master)
                                .query(String.class)
                                .single())
                .isEqualTo("论文乙");
        assertThat(
                        db.sql("SELECT count(*) FROM public_work WHERE id=?")
                                .param(absorbed)
                                .query(Integer.class)
                                .single())
                .isZero();
        // v2 更新记录同时记录甲和乙的来源
        assertThat(
                        db.sql(
                                        """
                        SELECT count(DISTINCT r.source_id) FROM update_record u
                        JOIN update_source s ON s.update_id=u.id
                        JOIN source_record r ON r.id=s.record_id
                        WHERE u.entity_type='achievement' AND u.entity_id=? AND u.to_version=2
                        """)
                                .param(master)
                                .query(Integer.class)
                                .single())
                .isEqualTo(2);

        // 幂等重放仍返回 v2
        var replayedMerge =
                postJson(
                        "/match-candidates/" + mergeCand + "/decisions",
                        admin,
                        mergeKey,
                        mergeBody,
                        200);
        assertThat(replayedMerge.get("merge_id").asString()).isEqualTo(mergeId.toString());
        assertThat(replayedMerge.get("record_version").asLong()).isEqualTo(2L);

        // 撤销前检查预期版本冲突返回 409
        postJson("/merges/" + mergeId + "/reversals", admin, UUID.randomUUID(), undoBody(1), 409);

        // T-26 / T-17 管理员撤销合并恢复甲，版本升至 v3，同时产生高于 v2 的同步待办
        UUID undoKey = UUID.randomUUID();
        var undone =
                postJson("/merges/" + mergeId + "/reversals", admin, undoKey, undoBody(2), 200);
        assertThat(undone.get("merge_id").asString()).isEqualTo(mergeId.toString());
        assertThat(undone.get("master_id").asString()).isEqualTo(master.toString());
        assertThat(undone.get("restored_id").asString()).isEqualTo(absorbed.toString());
        assertThat(undone.get("record_version").asLong()).isEqualTo(3L);
        assertThat(
                        db.sql("SELECT record_version FROM achievement WHERE id=?")
                                .param(absorbed)
                                .query(Long.class)
                                .single())
                .isEqualTo(2L);
        assertThat(
                        db.sql(
                                        """
                                SELECT count(*) FROM update_record u JOIN index_task t ON t.update_id=u.id
                                WHERE u.entity_type='achievement' AND u.entity_id=?
                                  AND u.to_version=2 AND t.action='remove'
                                """)
                                .param(absorbed)
                                .query(Integer.class)
                                .single())
                .isOne();
        assertThat(
                        db.sql("SELECT rollback_log_id IS NOT NULL FROM merge_event WHERE id=?")
                                .param(mergeId)
                                .query(Boolean.class)
                                .single())
                .isTrue();
        assertThat(
                        db.sql(
                                        """
                                SELECT r.source_id FROM achievement_source s
                                JOIN source_record r ON r.id=s.record_id
                                WHERE s.achievement_id=?
                                """)
                                .param(master)
                                .query(UUID.class)
                                .list())
                .containsExactly(sourceA);
        assertThat(
                        db.sql(
                                        """
                                SELECT r.source_id FROM achievement_source s
                                JOIN source_record r ON r.id=s.record_id
                                WHERE s.achievement_id=?
                                """)
                                .param(absorbed)
                                .query(UUID.class)
                                .list())
                .containsExactly(sourceB);
        assertThat(
                        db.sql("SELECT title FROM achievement WHERE id=?")
                                .param(master)
                                .query(String.class)
                                .single())
                .isEqualTo("论文甲");
        assertThat(
                        db.sql("SELECT venue FROM paper WHERE achievement_id=?")
                                .param(master)
                                .query(String.class)
                                .single())
                .isEqualTo("Journal 甲");
        assertThat(
                        db.sql(
                                        """
                        SELECT count(*) FROM update_record u JOIN index_task t ON t.update_id=u.id
                        WHERE u.entity_type='achievement' AND u.entity_id=? AND u.to_version=3 AND t.action='upsert'
                        """)
                                .param(master)
                                .query(Integer.class)
                                .single())
                .isOne();

        // 撤销幂等重放成功，新键重复撤销返回 409
        var replayedUndo =
                postJson("/merges/" + mergeId + "/reversals", admin, undoKey, undoBody(2), 200);
        assertThat(replayedUndo.get("record_version").asLong()).isEqualTo(3L);
        postJson("/merges/" + mergeId + "/reversals", admin, UUID.randomUUID(), undoBody(3), 409);

        // 合并后已有后续修订时撤销必须交人工处理（409）
        UUID master2 = insertPaper(sourceA, "修订前", 2024, "10.1234/rev1", "V1", true);
        UUID absorbed2 = insertPaper(sourceB, "修订吸收", 2024, null, "V2", false);
        UUID cand2 = insertCandidate("achievement", master2, absorbed2, "high", "match-v1", null);
        var merged2 =
                postJson(
                        "/match-candidates/" + cand2 + "/decisions",
                        admin,
                        UUID.randomUUID(),
                        decisionBody("accepted", 1, 1, master2, null),
                        200);
        UUID mergeId2 = UUID.fromString(merged2.get("merge_id").asString());
        postJson(
                "/achievements/" + master2 + "/decisions",
                admin,
                UUID.randomUUID(),
                Map.of(
                        "review_status",
                        "reviewed",
                        "visibility",
                        "private",
                        "expected_version",
                        2,
                        "reason",
                        REASON),
                200);
        postJson("/merges/" + mergeId2 + "/reversals", admin, UUID.randomUUID(), undoBody(3), 409);
    }

    @Test
    void blocksIdentifierConflictPublicAbsorbedAndInstitutionHierarchyConflict() throws Exception {
        // 互斥 DOI 冲突
        UUID p1 = insertPaper(sourceA, "冲突论文", 2024, "10.1234/c1", "J1", true);
        UUID p2 = insertPaper(sourceB, "冲突论文", 2024, "10.1234/c2", "J2", false);
        UUID doiCand = insertCandidate("achievement", p1, p2, "conflict", "match-v1", null);
        postJson(
                "/match-candidates/" + doiCand + "/decisions",
                admin,
                UUID.randomUUID(),
                decisionBody("accepted", 1, 1, p1, null),
                409);

        // 被合并对象尚未停止公开
        UUID p3 = insertPaper(sourceA, "均公开", 2024, "10.1234/pub1", "J1", true);
        UUID p4 = insertPaper(sourceB, "均公开", 2024, null, "J2", true);
        UUID pubCand = insertCandidate("achievement", p3, p4, "high", "match-v1", null);
        postJson(
                "/match-candidates/" + pubCand + "/decisions",
                admin,
                UUID.randomUUID(),
                decisionBody("accepted", 1, 1, p3, null),
                409);

        // 机构上下级层级冲突
        UUID parentInst =
                db.sql("INSERT INTO institution(name,is_public) VALUES ('甲大学',true) RETURNING id")
                        .query(UUID.class)
                        .single();
        UUID childInst =
                db.sql(
                                "INSERT INTO institution(name,parent_id,is_public) VALUES ('甲大学计算机系',?,false) RETURNING id")
                        .param(parentInst)
                        .query(UUID.class)
                        .single();
        UUID instCand =
                insertCandidate("institution", parentInst, childInst, "review", "match-v1", null);
        postJson(
                "/match-candidates/" + instCand + "/decisions",
                admin,
                UUID.randomUUID(),
                decisionBody("accepted", 1, 1, parentInst, null),
                409);
    }

    @Test
    void mergesAndUndoesScholarsAndInstitutionsWithMovedAssociations() throws Exception {
        UUID instMaster =
                db.sql("INSERT INTO institution(name,is_public) VALUES ('主机构',true) RETURNING id")
                        .query(UUID.class)
                        .single();
        UUID instAbsorbed =
                db.sql("INSERT INTO institution(name,is_public) VALUES ('旧机构',false) RETURNING id")
                        .query(UUID.class)
                        .single();
        UUID subInst =
                db.sql(
                                "INSERT INTO institution(name,parent_id,is_public) VALUES ('子机构',?,false) RETURNING id")
                        .param(instAbsorbed)
                        .query(UUID.class)
                        .single();
        UUID instCand =
                insertCandidate("institution", instMaster, instAbsorbed, "high", "match-v1", null);
        var instMerged =
                postJson(
                        "/match-candidates/" + instCand + "/decisions",
                        admin,
                        UUID.randomUUID(),
                        decisionBody("accepted", 1, 1, instMaster, null),
                        200);
        UUID instMergeId = UUID.fromString(instMerged.get("merge_id").asString());
        assertThat(
                        db.sql("SELECT parent_id FROM institution WHERE id=?")
                                .param(subInst)
                                .query(UUID.class)
                                .single())
                .isEqualTo(instMaster);
        postJson(
                "/merges/" + instMergeId + "/reversals",
                admin,
                UUID.randomUUID(),
                undoBody(2),
                200);
        assertThat(
                        db.sql("SELECT parent_id FROM institution WHERE id=?")
                                .param(subInst)
                                .query(UUID.class)
                                .single())
                .isEqualTo(instAbsorbed);

        UUID schMaster =
                db.sql("INSERT INTO scholar(name,is_public) VALUES ('李青',true) RETURNING id")
                        .query(UUID.class)
                        .single();
        UUID schAbsorbed =
                db.sql(
                                "INSERT INTO scholar(name,orcid,is_public) VALUES ('李青','0000-0003-1111-2222',false) RETURNING id")
                        .query(UUID.class)
                        .single();
        UUID affId =
                db.sql(
                                "INSERT INTO affiliation(scholar_id,institution_id,evidence_ref) VALUES (?,?,'ref') RETURNING id")
                        .params(schAbsorbed, instMaster)
                        .query(UUID.class)
                        .single();
        UUID work = insertPaper(sourceA, "学者合并论文", 2024, "10.1234/sch1", "J", true);
        UUID contribId =
                db.sql(
                                "INSERT INTO contribution(achievement_id,raw_name,position_no,scholar_id,confirmed) VALUES (?,'李青',1,?,true) RETURNING id")
                        .params(work, schAbsorbed)
                        .query(UUID.class)
                        .single();
        UUID schCand = insertCandidate("scholar", schMaster, schAbsorbed, "high", "match-v1", null);
        var schMerged =
                postJson(
                        "/match-candidates/" + schCand + "/decisions",
                        admin,
                        UUID.randomUUID(),
                        decisionBody("accepted", 1, 1, schMaster, null),
                        200);
        UUID schMergeId = UUID.fromString(schMerged.get("merge_id").asString());
        assertThat(
                        db.sql("SELECT scholar_id FROM affiliation WHERE id=?")
                                .param(affId)
                                .query(UUID.class)
                                .single())
                .isEqualTo(schMaster);
        assertThat(
                        db.sql("SELECT scholar_id FROM contribution WHERE id=?")
                                .param(contribId)
                                .query(UUID.class)
                                .single())
                .isEqualTo(schMaster);
        assertThat(
                        db.sql("SELECT record_version FROM achievement WHERE id=?")
                                .param(work)
                                .query(Long.class)
                                .single())
                .isEqualTo(2L);

        postJson(
                "/merges/" + schMergeId + "/reversals", admin, UUID.randomUUID(), undoBody(2), 200);
        assertThat(
                        db.sql("SELECT scholar_id FROM affiliation WHERE id=?")
                                .param(affId)
                                .query(UUID.class)
                                .single())
                .isEqualTo(schAbsorbed);
        assertThat(
                        db.sql("SELECT scholar_id FROM contribution WHERE id=?")
                                .param(contribId)
                                .query(UUID.class)
                                .single())
                .isEqualTo(schAbsorbed);
    }

    @Test
    void handlesConcurrencyAndUnavailableEvidenceStorage() throws Exception {
        UUID a = insertPaper(sourceA, "并发甲", 2024, null, "J1", true);
        UUID b = insertPaper(sourceB, "并发乙", 2024, null, "J2", false);
        UUID cid = insertCandidate("achievement", a, b, "review", "match-v1", null);
        var another = login("admin", "adm_conc");
        var barrier = new CyclicBarrier(2);
        try (var pool = Executors.newVirtualThreadPerTaskExecutor()) {
            var f1 =
                    pool.submit(
                            () -> {
                                barrier.await(10, TimeUnit.SECONDS);
                                return mvc.perform(
                                                post(API
                                                                + "/match-candidates/"
                                                                + cid
                                                                + "/decisions")
                                                        .secure(true)
                                                        .cookie(admin.cookie())
                                                        .header("Origin", "https://localhost")
                                                        .header("X-CSRF-Token", admin.csrf())
                                                        .header(
                                                                "Idempotency-Key",
                                                                UUID.randomUUID().toString())
                                                        .contentType("application/json")
                                                        .content(
                                                                json.writeValueAsBytes(
                                                                        decisionBody(
                                                                                "accepted",
                                                                                1,
                                                                                1,
                                                                                a,
                                                                                null))))
                                        .andReturn()
                                        .getResponse()
                                        .getStatus();
                            });
            var f2 =
                    pool.submit(
                            () -> {
                                barrier.await(10, TimeUnit.SECONDS);
                                return mvc.perform(
                                                post(API
                                                                + "/match-candidates/"
                                                                + cid
                                                                + "/decisions")
                                                        .secure(true)
                                                        .cookie(another.cookie())
                                                        .header("Origin", "https://localhost")
                                                        .header("X-CSRF-Token", another.csrf())
                                                        .header(
                                                                "Idempotency-Key",
                                                                UUID.randomUUID().toString())
                                                        .contentType("application/json")
                                                        .content(
                                                                json.writeValueAsBytes(
                                                                        decisionBody(
                                                                                "accepted",
                                                                                1,
                                                                                1,
                                                                                a,
                                                                                null))))
                                        .andReturn()
                                        .getResponse()
                                        .getStatus();
                            });
            assertThat(List.of(f1.get(15, TimeUnit.SECONDS), f2.get(15, TimeUnit.SECONDS)))
                    .containsExactlyInAnyOrder(200, 409);
        }

        // 证明存储不可用时拒绝新提交但允许已有回执重放
        UUID c = insertPaper(sourceA, "存储甲", 2024, null, "J1", true);
        UUID d = insertPaper(sourceB, "存储乙", 2024, null, "J2", false);
        UUID cid2 = insertCandidate("achievement", c, d, "review", "match-v1", null);
        UUID key = UUID.randomUUID();
        var body = decisionBody("rejected", 1, 1, null, null);
        var first = postJson("/match-candidates/" + cid2 + "/decisions", admin, key, body, 200);
        Path dir = storageRoot.resolve("proof");
        Path offline = storageRoot.resolve("offline-proof-match");
        Files.move(dir, offline);
        try {
            var replay =
                    postJson("/match-candidates/" + cid2 + "/decisions", admin, key, body, 200);
            assertThat(replay.get("candidate")).isEqualTo(first.get("candidate"));
            postJson(
                    "/match-candidates/" + cid2 + "/decisions",
                    admin,
                    UUID.randomUUID(),
                    body,
                    503);
        } finally {
            Files.move(offline, dir);
        }
    }

    private UUID insertProfileSource(UUID scholarId, UUID institutionId) throws Exception {
        try (var conn = database.openConnection(RoleDatabase.Role.WORKER)) {
            var worker = workerClient(conn);
            UUID recordId =
                    worker.sql(
                                    """
                    INSERT INTO source_record(source_id,source_url,collected_at,last_seen_at,license_note,raw_ref,digest)
                    VALUES (?,'https://source.invalid/profile',now(),now(),'fixture','private/raw',repeat(md5(gen_random_uuid()::text),2))
                    RETURNING id
                    """)
                            .param(sourceA)
                            .query(UUID.class)
                            .single();
            UUID profileSourceId =
                    worker.sql(
                                    """
                    INSERT INTO profile_source(scholar_id,institution_id,record_id,display_allowed)
                    VALUES (?,?,?,false) RETURNING id
                    """)
                            .params(scholarId, institutionId, recordId)
                            .query(UUID.class)
                            .single();
            conn.commit();
            return profileSourceId;
        }
    }

    @Test
    void rejectsStaleSnapshotAfterLateAssociationAndRestoresOnUndoRetry() throws Exception {
        var matchDecisions = app.getBean(MatchDecisions.class);
        var tx = app.getBean(TransactionTemplate.class);

        UUID inst =
                db.sql(
                                "INSERT INTO institution(name,is_public) VALUES ('关联核对机构',true) RETURNING id")
                        .query(UUID.class)
                        .single();
        UUID schMaster =
                db.sql("INSERT INTO scholar(name,is_public) VALUES ('周恒',true) RETURNING id")
                        .query(UUID.class)
                        .single();
        UUID schAbsorbed =
                db.sql("INSERT INTO scholar(name,is_public) VALUES ('周恒',false) RETURNING id")
                        .query(UUID.class)
                        .single();
        UUID schCand = insertCandidate("scholar", schMaster, schAbsorbed, "high", "match-v1", null);

        var staleScholarSnapshot =
                matchDecisions.prepareMergeSnapshot(schCand, schMaster).orElseThrow();
        UUID lateAffId =
                db.sql(
                                "INSERT INTO affiliation(scholar_id,institution_id,evidence_ref) VALUES (?,?,'late-aff') RETURNING id")
                        .params(schAbsorbed, inst)
                        .query(UUID.class)
                        .single();
        UUID lateScholarProfileSourceId = insertProfileSource(schAbsorbed, null);
        assertThat(
                        db.sql("SELECT version FROM scholar WHERE id=?")
                                .param(schAbsorbed)
                                .query(Long.class)
                                .single())
                .isEqualTo(1L);

        assertThatThrownBy(
                        () ->
                                tx.executeWithoutResult(
                                        status ->
                                                matchDecisions.decide(
                                                        new RequestContext(
                                                                UUID.randomUUID(),
                                                                "1.0",
                                                                Optional.of(
                                                                        new Operator.Human(
                                                                                admin.id()))),
                                                        schCand,
                                                        new MatchDecisions.Request(
                                                                MatchDecisions.Decision.accepted,
                                                                1L,
                                                                1L,
                                                                "match-v1",
                                                                schMaster,
                                                                List.of()),
                                                        UUID.randomUUID(),
                                                        "matching/merges/stale.json",
                                                        staleScholarSnapshot.json())))
                .isInstanceOf(MatchDecisions.Conflict.class);
        assertThat(
                        db.sql("SELECT decision FROM match_candidate WHERE id=?")
                                .param(schCand)
                                .query(String.class)
                                .single())
                .isEqualTo("pending");

        var schMerged =
                postJson(
                        "/match-candidates/" + schCand + "/decisions",
                        admin,
                        UUID.randomUUID(),
                        decisionBody("accepted", 1, 1, schMaster, null),
                        200);
        UUID schMergeId = UUID.fromString(schMerged.get("merge_id").asString());
        assertThat(
                        db.sql("SELECT scholar_id FROM affiliation WHERE id=?")
                                .param(lateAffId)
                                .query(UUID.class)
                                .single())
                .isEqualTo(schMaster);
        assertThat(
                        db.sql("SELECT scholar_id FROM profile_source WHERE id=?")
                                .param(lateScholarProfileSourceId)
                                .query(UUID.class)
                                .single())
                .isEqualTo(schMaster);

        postJson(
                "/merges/" + schMergeId + "/reversals", admin, UUID.randomUUID(), undoBody(2), 200);
        assertThat(
                        db.sql("SELECT scholar_id FROM affiliation WHERE id=?")
                                .param(lateAffId)
                                .query(UUID.class)
                                .single())
                .isEqualTo(schAbsorbed);
        assertThat(
                        db.sql("SELECT scholar_id FROM profile_source WHERE id=?")
                                .param(lateScholarProfileSourceId)
                                .query(UUID.class)
                                .single())
                .isEqualTo(schAbsorbed);

        UUID instMaster =
                db.sql("INSERT INTO institution(name,is_public) VALUES ('保留院系',true) RETURNING id")
                        .query(UUID.class)
                        .single();
        UUID instAbsorbed =
                db.sql("INSERT INTO institution(name,is_public) VALUES ('合并院系',false) RETURNING id")
                        .query(UUID.class)
                        .single();
        UUID instCand =
                insertCandidate("institution", instMaster, instAbsorbed, "high", "match-v1", null);
        var staleInstSnapshot =
                matchDecisions.prepareMergeSnapshot(instCand, instMaster).orElseThrow();
        UUID lateInstAffId =
                db.sql(
                                "INSERT INTO affiliation(scholar_id,institution_id,evidence_ref) VALUES (?,?,'late-inst-aff') RETURNING id")
                        .params(schMaster, instAbsorbed)
                        .query(UUID.class)
                        .single();
        UUID lateInstProfileSourceId = insertProfileSource(null, instAbsorbed);
        assertThat(
                        db.sql("SELECT version FROM institution WHERE id=?")
                                .param(instAbsorbed)
                                .query(Long.class)
                                .single())
                .isEqualTo(1L);

        assertThatThrownBy(
                        () ->
                                tx.executeWithoutResult(
                                        status ->
                                                matchDecisions.decide(
                                                        new RequestContext(
                                                                UUID.randomUUID(),
                                                                "1.0",
                                                                Optional.of(
                                                                        new Operator.Human(
                                                                                admin.id()))),
                                                        instCand,
                                                        new MatchDecisions.Request(
                                                                MatchDecisions.Decision.accepted,
                                                                1L,
                                                                1L,
                                                                "match-v1",
                                                                instMaster,
                                                                List.of()),
                                                        UUID.randomUUID(),
                                                        "matching/merges/stale-inst.json",
                                                        staleInstSnapshot.json())))
                .isInstanceOf(MatchDecisions.Conflict.class);

        var instMerged =
                postJson(
                        "/match-candidates/" + instCand + "/decisions",
                        admin,
                        UUID.randomUUID(),
                        decisionBody("accepted", 1, 1, instMaster, null),
                        200);
        UUID instMergeId = UUID.fromString(instMerged.get("merge_id").asString());
        assertThat(
                        db.sql("SELECT institution_id FROM affiliation WHERE id=?")
                                .param(lateInstAffId)
                                .query(UUID.class)
                                .single())
                .isEqualTo(instMaster);
        assertThat(
                        db.sql("SELECT institution_id FROM profile_source WHERE id=?")
                                .param(lateInstProfileSourceId)
                                .query(UUID.class)
                                .single())
                .isEqualTo(instMaster);

        postJson(
                "/merges/" + instMergeId + "/reversals",
                admin,
                UUID.randomUUID(),
                undoBody(2),
                200);
        assertThat(
                        db.sql("SELECT institution_id FROM affiliation WHERE id=?")
                                .param(lateInstAffId)
                                .query(UUID.class)
                                .single())
                .isEqualTo(instAbsorbed);
        assertThat(
                        db.sql("SELECT institution_id FROM profile_source WHERE id=?")
                                .param(lateInstProfileSourceId)
                                .query(UUID.class)
                                .single())
                .isEqualTo(instAbsorbed);
    }
}
