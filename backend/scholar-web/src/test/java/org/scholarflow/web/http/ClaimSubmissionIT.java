package org.scholarflow.web.http;

import static org.assertj.core.api.Assertions.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

import jakarta.servlet.http.Cookie;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.Statement;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.*;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.io.TempDir;
import org.scholarflow.auth.api.Accounts;
import org.scholarflow.auth.api.Sessions;
import org.scholarflow.common.testing.RoleDatabase;
import org.scholarflow.web.WebApplication;
import org.scholarflow.web.security.CsrfTokens;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.dao.DataAccessException;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.context.WebApplicationContext;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

/** PORT-05，T-19、T-22。覆盖正式提交、历史材料读取、驳回重提、放弃草稿及撤回与批准并发竞争。 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class ClaimSubmissionIT {
    private static final String ROOT = "https://localhost:443/api/v1/claims";
    private final RoleDatabase db = new RoleDatabase();
    private ConfigurableApplicationContext app;
    private JdbcClient jdbc;
    private ObjectMapper mapper;
    private MockMvc mvc;
    private User me, other, reviewer;
    private UUID portal;

    private record User(UUID id, Cookie session, String csrf) {
        @Override
        public String toString() {
            return "User[redacted]";
        }
    }

    @BeforeAll
    void start(@TempDir Path storage) throws Exception {
        app = db.start(WebApplication.class, storage, RoleDatabase.Role.WEB);
        jdbc = app.getBean(JdbcClient.class);
        mapper = app.getBean(ObjectMapper.class);
        mvc =
                MockMvcBuilders.webAppContextSetup((WebApplicationContext) app)
                        .alwaysDo(OperationEvidence::capture)
                        .addFilters(app.getBean(ApiFilter.class))
                        .build();
        reviewer = user(true);
    }

    @AfterAll
    void stop() {
        try (db) {
            if (app != null) app.close();
        }
    }

    @BeforeEach
    void prepare() throws Exception {
        me = user(false);
        other = user(false);
        portal = portal();
    }

    private User user(boolean reviewing) throws Exception {
        String password = UUID.randomUUID().toString();
        var account =
                app.getBean(Accounts.class)
                        .createResearcher("scholar_" + password.substring(0, 8), password);
        if (reviewing)
            jdbc.sql("UPDATE user_account SET roles=ARRAY['reviewer','researcher'] WHERE id=?")
                    .param(account.id())
                    .update();
        String token =
                app.getBean(Sessions.class).login(account.loginName(), password, false).token();
        var cookie = new Cookie(CsrfTokens.SESSION_COOKIE, token);
        var csrf =
                json(
                        mvc.perform(
                                get("https://localhost:443/api/v1/sessions/csrf")
                                        .secure(true)
                                        .cookie(cookie)),
                        200);
        return new User(account.id(), cookie, csrf.get("csrf_token").asString());
    }

    private UUID portal() {
        return jdbc.sql(
                        """
                WITH s AS (INSERT INTO scholar(name,is_public) VALUES('测试学者',true) RETURNING id)
                INSERT INTO scholar_portal(scholar_id) SELECT id FROM s RETURNING id
                """)
                .query(UUID.class)
                .single();
    }

    private JsonNode json(ResultActions result, int status) throws Exception {
        var response =
                result.andExpect(status().is(status))
                        .andExpect(header().string("Cache-Control", "no-store"))
                        .andReturn()
                        .getResponse();
        var body = mapper.readTree(response.getContentAsByteArray());
        assertThat(body.path("request_id").asString())
                .isEqualTo(response.getHeader("X-Request-Id"));
        assertThat(body.path("schema_version").asString()).isEqualTo("1.0");
        return body;
    }

    private JsonNode read(User user, String path, int status) throws Exception {
        return json(mvc.perform(get(ROOT + path).secure(true).cookie(user.session())), status);
    }

    private ResultActions write(
            User user, MockHttpServletRequestBuilder request, UUID key, ObjectNode input)
            throws Exception {
        return mvc.perform(
                request.secure(true)
                        .cookie(user.session())
                        .header("Origin", "https://localhost")
                        .header("X-CSRF-Token", user.csrf())
                        .header("Idempotency-Key", key.toString())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(mapper.writeValueAsBytes(input)));
    }

    private UUID create(User user, UUID target) throws Exception {
        return UUID.fromString(
                json(
                                write(
                                        user,
                                        post(ROOT),
                                        UUID.randomUUID(),
                                        mapper.createObjectNode()
                                                .put("portal_id", target.toString())),
                                201)
                        .get("application_id")
                        .asString());
    }

    private JsonNode save(User user, UUID id, long version, long draft, String text)
            throws Exception {
        var input =
                mapper.createObjectNode()
                        .put("expected_version", version)
                        .put("expected_draft_version", draft)
                        .put("statement", text);
        input.putObject("evidence").put("doi", "10.1234/shared");
        return json(write(user, patch(ROOT + "/" + id), UUID.randomUUID(), input), 200);
    }

    private UUID uploadPdf(User user, UUID id, byte[] bytes, String filename) throws Exception {
        var response =
                mvc.perform(
                        multipart(ROOT + "/" + id + "/attachments")
                                .file(new MockMultipartFile("file", filename, "text/plain", bytes))
                                .secure(true)
                                .cookie(user.session())
                                .header("Origin", "https://localhost")
                                .header("X-CSRF-Token", user.csrf())
                                .header("Idempotency-Key", UUID.randomUUID().toString()));
        return UUID.fromString(json(response, 201).get("attachment_id").asString());
    }

    private void advance(UUID id, String state) {
        jdbc.sql("UPDATE claim_application SET state=?,version=version+1 WHERE id=?")
                .params(state, id)
                .update();
        jdbc.sql(
                        """
                    INSERT INTO audit_log(request_id,object_type,object_id,system_actor,action,after_ref,reason)
                    SELECT gen_random_uuid(),'claim',id,'fixture',state,jsonb_build_object('state',state,'version',version),'internal'
                    FROM claim_application WHERE id=?
                    """)
                .param(id)
                .update();
    }

    private ObjectNode submissionBody(
            long version,
            long draftVersion,
            String statement,
            String orcid,
            String institutionUrl,
            String doi,
            List<UUID> attachments,
            boolean consent) {
        var input =
                mapper.createObjectNode()
                        .put("expected_version", version)
                        .put("expected_draft_version", draftVersion)
                        .put("statement", statement)
                        .put("consent", consent);
        var evidence = input.putObject("evidence");
        if (orcid != null) evidence.put("orcid", orcid);
        if (institutionUrl != null) evidence.put("institution_url", institutionUrl);
        if (doi != null) evidence.put("doi", doi);
        if (attachments != null) {
            var array = evidence.putArray("attachment_ids");
            for (UUID attachment : attachments) array.add(attachment.toString());
        }
        return input;
    }

    private ObjectNode versionCheck(long version) {
        return mapper.createObjectNode().put("expected_version", version);
    }

    @Test
    void submitsWithoutOrcidIdempotentlyAndValidatesEvidenceAndPermissions() throws Exception {
        UUID id = create(me, portal);
        UUID otherClaim = create(other, portal());
        byte[] pdf = "%PDF-1.7\nproof-v1".getBytes(StandardCharsets.US_ASCII);
        UUID ownAttachment = uploadPdf(me, id, pdf, "proof.pdf");
        UUID foreignAttachment = uploadPdf(other, otherClaim, pdf, "other.pdf");

        mvc.perform(post(ROOT + "/" + id + "/submissions")).andExpect(status().isUnauthorized());
        mvc.perform(post(ROOT + "/" + id + "/withdrawals")).andExpect(status().isUnauthorized());
        mvc.perform(get(ROOT + "/" + id + "/submissions/1")).andExpect(status().isUnauthorized());
        mvc.perform(post(ROOT + "/" + id + "/submissions").cookie(me.session()))
                .andExpect(status().isForbidden());

        // 仅提供 DOI 或缺少真实性确认、空白说明、他人附件时拒绝提交。
        json(
                write(
                        me,
                        post(ROOT + "/" + id + "/submissions"),
                        UUID.randomUUID(),
                        submissionBody(1, 0, "只有DOI", null, null, "10.1234/only", null, true)),
                400);
        json(
                write(
                        me,
                        post(ROOT + "/" + id + "/submissions"),
                        UUID.randomUUID(),
                        submissionBody(
                                1,
                                0,
                                "未确认真实性",
                                null,
                                "https://example.edu/people/li",
                                null,
                                null,
                                false)),
                400);
        json(
                write(
                        me,
                        post(ROOT + "/" + id + "/submissions"),
                        UUID.randomUUID(),
                        submissionBody(
                                1,
                                0,
                                "   \n  ",
                                null,
                                "https://example.edu/people/li",
                                null,
                                null,
                                true)),
                400);
        json(
                write(
                        me,
                        post(ROOT + "/" + id + "/submissions"),
                        UUID.randomUUID(),
                        submissionBody(
                                1,
                                0,
                                "引用他人附件",
                                null,
                                "https://example.edu/people/li",
                                null,
                                List.of(foreignAttachment),
                                true)),
                400);
        json(
                write(
                        other,
                        post(ROOT + "/" + id + "/submissions"),
                        UUID.randomUUID(),
                        submissionBody(
                                1,
                                0,
                                "越权提交",
                                null,
                                "https://example.edu/people/li",
                                null,
                                null,
                                true)),
                403);

        // 先保存草稿再检查版本不匹配，随后携带最新草稿版本提交。
        save(me, id, 1, 0, "draft text");
        json(
                write(
                        me,
                        post(ROOT + "/" + id + "/submissions"),
                        UUID.randomUUID(),
                        submissionBody(
                                1,
                                0,
                                "旧草稿版本",
                                null,
                                "https://example.edu/people/li",
                                null,
                                null,
                                true)),
                409);

        UUID submitKey = UUID.randomUUID();
        ObjectNode valid =
                submissionBody(
                        1,
                        1,
                        "本人任职于示例大学，主页列出代表作",
                        null,
                        "https://example.edu/people/li",
                        "10.1234/paper-1",
                        List.of(ownAttachment),
                        true);
        var created = write(me, post(ROOT + "/" + id + "/submissions"), submitKey, valid);
        JsonNode receipt = json(created, 201);
        created.andExpect(header().string("Location", "/api/v1/claims/" + id + "/submissions/1"));
        assertThat(receipt.get("state").asString()).isEqualTo("submitted");
        assertThat(receipt.get("version").asLong()).isEqualTo(2);
        assertThat(receipt.get("material_version").asInt()).isOne();
        assertThat(receipt.get("draft_version").asLong()).isZero();
        assertThat(
                        jdbc.sql("SELECT count(*) FROM claim_draft WHERE application_id=?")
                                .param(id)
                                .query(Integer.class)
                                .single())
                .isZero();

        // 相同请求键幂等重放，不同请求正文返回 409。
        var replay = write(me, post(ROOT + "/" + id + "/submissions"), submitKey, valid);
        JsonNode replayed = json(replay, 201);
        replay.andExpect(header().string("Location", "/api/v1/claims/" + id + "/submissions/1"));
        assertThat(replayed.get("updated_at")).isEqualTo(receipt.get("updated_at"));
        assertThat(replayed.get("material_version").asInt()).isOne();
        json(
                write(
                        me,
                        post(ROOT + "/" + id + "/submissions"),
                        submitKey,
                        submissionBody(
                                1,
                                1,
                                "篡改后的说明",
                                null,
                                "https://example.edu/people/li",
                                null,
                                null,
                                true)),
                409);

        // 申请人与审核人可读取历史材料，其他账号返回 404，无效版本号返回 400。
        JsonNode material = read(me, "/" + id + "/submissions/1", 200);
        assertThat(material.get("material_version").asInt()).isOne();
        assertThat(material.get("statement").asString()).isEqualTo("本人任职于示例大学，主页列出代表作");
        assertThat(material.at("/evidence/institution_url").asString())
                .isEqualTo("https://example.edu/people/li");
        assertThat(material.at("/evidence/doi").asString()).isEqualTo("10.1234/paper-1");
        assertThat(material.at("/evidence/attachment_ids/0").asString())
                .isEqualTo(ownAttachment.toString());
        assertThat(read(reviewer, "/" + id + "/submissions/1", 200).get("statement").asString())
                .isEqualTo("本人任职于示例大学，主页列出代表作");
        read(other, "/" + id + "/submissions/1", 404);
        read(me, "/" + id + "/submissions/0", 400);
        read(me, "/" + id + "/submissions/abc", 400);
        read(me, "/" + id + "/submissions/99", 404);
    }

    @Test
    void resubmittingAfterRejectionKeepsPriorMaterialVersionsImmutable() throws Exception {
        UUID id = create(me, portal);
        byte[] pdf1 = "%PDF-1.7\nv1".getBytes(StandardCharsets.US_ASCII);
        byte[] pdf2 = "%PDF-1.7\nv2".getBytes(StandardCharsets.US_ASCII);
        UUID att1 = uploadPdf(me, id, pdf1, "v1.pdf");
        json(
                write(
                        me,
                        post(ROOT + "/" + id + "/submissions"),
                        UUID.randomUUID(),
                        submissionBody(
                                1,
                                0,
                                "首次说明",
                                null,
                                "https://example.edu/old",
                                null,
                                List.of(att1),
                                true)),
                201);
        advance(id, "verifying");
        advance(id, "reviewing");
        jdbc.sql("SELECT decide_claim(?,4,?,'rejected','请补充学校官网院系教师主页链接',gen_random_uuid())")
                .params(id, reviewer.id())
                .query(Long.class)
                .single();

        // 驳回后暂存草稿仍保留原决定，随后上传新附件并重提生成第 2 版材料。
        JsonNode drafted = save(me, id, 5, 0, "补充草稿");
        assertThat(drafted.get("decision_reason").asString()).isEqualTo("请补充学校官网院系教师主页链接");
        UUID att2 = uploadPdf(me, id, pdf2, "v2.pdf");
        var resubmitted =
                write(
                        me,
                        post(ROOT + "/" + id + "/submissions"),
                        UUID.randomUUID(),
                        submissionBody(
                                5,
                                1,
                                "补充后的正式说明",
                                "0000-0002-1825-0097",
                                "https://faculty.example.edu/li",
                                "10.1234/paper-2",
                                List.of(att2),
                                true));
        JsonNode v2Receipt = json(resubmitted, 201);
        resubmitted.andExpect(
                header().string("Location", "/api/v1/claims/" + id + "/submissions/2"));
        assertThat(v2Receipt.get("state").asString()).isEqualTo("submitted");
        assertThat(v2Receipt.get("version").asLong()).isEqualTo(6);
        assertThat(v2Receipt.get("material_version").asInt()).isEqualTo(2);
        assertThat(v2Receipt.get("draft_version").asLong()).isZero();
        assertThat(v2Receipt.has("decision_reason")).isFalse();

        // 第 1 版材料与附件保持原样，第 2 版记录新内容。
        JsonNode v1 = read(me, "/" + id + "/submissions/1", 200);
        assertThat(v1.get("statement").asString()).isEqualTo("首次说明");
        assertThat(v1.at("/evidence/institution_url").asString())
                .isEqualTo("https://example.edu/old");
        assertThat(v1.at("/evidence/attachment_ids/0").asString()).isEqualTo(att1.toString());
        assertThat(v1.at("/evidence/attachment_ids").size()).isOne();

        JsonNode v2 = read(reviewer, "/" + id + "/submissions/2", 200);
        assertThat(v2.get("statement").asString()).isEqualTo("补充后的正式说明");
        assertThat(v2.at("/evidence/orcid").asString()).isEqualTo("0000-0002-1825-0097");
        assertThat(v2.at("/evidence/attachment_ids/0").asString()).isEqualTo(att2.toString());
        assertThat(v2.at("/evidence/attachment_ids").size()).isOne();
    }

    @Test
    void abandonsDraftWithdrawsInActiveStatesAndHandlesConcurrentDecisions() throws Exception {
        // 放弃初始草稿（含草稿清理），并允许本人重新发起认领。
        UUID draftId = create(me, portal);
        save(me, draftId, 1, 0, "abandoned draft");
        JsonNode abandoned =
                json(
                        write(
                                me,
                                post(ROOT + "/" + draftId + "/withdrawals"),
                                UUID.randomUUID(),
                                versionCheck(1)),
                        200);
        assertThat(abandoned.get("state").asString()).isEqualTo("withdrawn");
        assertThat(abandoned.get("version").asLong()).isEqualTo(2);
        assertThat(
                        jdbc.sql("SELECT count(*) FROM claim_draft WHERE application_id=?")
                                .param(draftId)
                                .query(Integer.class)
                                .single())
                .isZero();
        json(
                write(
                        me,
                        post(ROOT + "/" + draftId + "/withdrawals"),
                        UUID.randomUUID(),
                        versionCheck(2)),
                409);

        // 在 submitted 和 verifying 状态也允许申请人主动撤回。
        UUID submittedId = create(me, portal());
        json(
                write(
                        me,
                        post(ROOT + "/" + submittedId + "/submissions"),
                        UUID.randomUUID(),
                        submissionBody(
                                1,
                                0,
                                "submitted withdrawal",
                                null,
                                "https://example.edu/sub",
                                null,
                                null,
                                true)),
                201);
        assertThat(
                        json(
                                        write(
                                                me,
                                                post(ROOT + "/" + submittedId + "/withdrawals"),
                                                UUID.randomUUID(),
                                                versionCheck(2)),
                                        200)
                                .get("state")
                                .asString())
                .isEqualTo("withdrawn");

        UUID verifyingId = create(me, portal());
        json(
                write(
                        me,
                        post(ROOT + "/" + verifyingId + "/submissions"),
                        UUID.randomUUID(),
                        submissionBody(
                                1,
                                0,
                                "verifying withdrawal",
                                null,
                                "https://example.edu/ver",
                                null,
                                null,
                                true)),
                201);
        advance(verifyingId, "verifying");
        assertThat(
                        json(
                                        write(
                                                me,
                                                post(ROOT + "/" + verifyingId + "/withdrawals"),
                                                UUID.randomUUID(),
                                                versionCheck(3)),
                                        200)
                                .get("state")
                                .asString())
                .isEqualTo("withdrawn");

        // 两个申请人同时提交同一门户，仅先拿到锁者成功，另一方返回 409。
        UUID mine = create(me, portal);
        UUID theirs = create(other, portal);
        var gate = new CyclicBarrier(2);
        try (var pool = Executors.newVirtualThreadPerTaskExecutor()) {
            var s1 =
                    pool.submit(
                            () -> {
                                gate.await(10, TimeUnit.SECONDS);
                                return write(
                                                me,
                                                post(ROOT + "/" + mine + "/submissions"),
                                                UUID.randomUUID(),
                                                submissionBody(
                                                        1,
                                                        0,
                                                        "me claim",
                                                        null,
                                                        "https://example.edu/me",
                                                        null,
                                                        null,
                                                        true))
                                        .andReturn()
                                        .getResponse()
                                        .getStatus();
                            });
            var s2 =
                    pool.submit(
                            () -> {
                                gate.await(10, TimeUnit.SECONDS);
                                return write(
                                                other,
                                                post(ROOT + "/" + theirs + "/submissions"),
                                                UUID.randomUUID(),
                                                submissionBody(
                                                        1,
                                                        0,
                                                        "other claim",
                                                        null,
                                                        "https://example.edu/other",
                                                        null,
                                                        null,
                                                        true))
                                        .andReturn()
                                        .getResponse()
                                        .getStatus();
                            });
            assertThat(List.of(s1.get(15, TimeUnit.SECONDS), s2.get(15, TimeUnit.SECONDS)))
                    .containsExactlyInAnyOrder(201, 409);
        }

        // T-22: 撤回先成功时，后续批准失败且门户没有新增管理者。
        UUID pWithdrawFirst = portal();
        UUID c1 = create(me, pWithdrawFirst);
        json(
                write(
                        me,
                        post(ROOT + "/" + c1 + "/submissions"),
                        UUID.randomUUID(),
                        submissionBody(
                                1,
                                0,
                                "无ORCID申请1",
                                null,
                                "https://example.edu/p1",
                                null,
                                null,
                                true)),
                201);
        advance(c1, "verifying");
        advance(c1, "reviewing");

        UUID withdrawKey = UUID.randomUUID();
        JsonNode withdrawn =
                json(
                        write(
                                me,
                                post(ROOT + "/" + c1 + "/withdrawals"),
                                withdrawKey,
                                versionCheck(4)),
                        200);
        assertThat(withdrawn.get("state").asString()).isEqualTo("withdrawn");
        assertThat(withdrawn.get("version").asLong()).isEqualTo(5);
        assertThat(
                        json(
                                        write(
                                                me,
                                                post(ROOT + "/" + c1 + "/withdrawals"),
                                                withdrawKey,
                                                versionCheck(4)),
                                        200)
                                .get("state")
                                .asString())
                .isEqualTo("withdrawn");
        read(reviewer, "/" + c1 + "/submissions/1", 404);
        assertThat(read(me, "/" + c1 + "/submissions/1", 200).get("statement").asString())
                .isEqualTo("无ORCID申请1");
        assertThatThrownBy(
                        () ->
                                jdbc.sql(
                                                "SELECT decide_claim(?,4,?,'approved',NULL,gen_random_uuid())")
                                        .params(c1, reviewer.id())
                                        .query(Long.class)
                                        .single())
                .isInstanceOf(DataAccessException.class);
        assertThat(
                        jdbc.sql("SELECT owner_id FROM scholar_portal WHERE id=?")
                                .param(pWithdrawFirst)
                                .query(UUID.class)
                                .optional())
                .isEmpty();

        // T-22: 批准先成功时，撤回返回 409 且门户授予原申请人。
        UUID pApproveFirst = portal();
        UUID c2 = create(other, pApproveFirst);
        json(
                write(
                        other,
                        post(ROOT + "/" + c2 + "/submissions"),
                        UUID.randomUUID(),
                        submissionBody(
                                1,
                                0,
                                "无ORCID申请2",
                                null,
                                "https://example.edu/p2",
                                null,
                                null,
                                true)),
                201);
        advance(c2, "verifying");
        advance(c2, "reviewing");
        jdbc.sql("SELECT decide_claim(?,4,?,'approved',NULL,gen_random_uuid())")
                .params(c2, reviewer.id())
                .query(Long.class)
                .single();
        json(
                write(
                        other,
                        post(ROOT + "/" + c2 + "/withdrawals"),
                        UUID.randomUUID(),
                        versionCheck(4)),
                409);
        json(
                write(
                        other,
                        post(ROOT + "/" + c2 + "/withdrawals"),
                        UUID.randomUUID(),
                        versionCheck(5)),
                409);
        assertThat(
                        jdbc.sql("SELECT owner_id FROM scholar_portal WHERE id=?")
                                .param(pApproveFirst)
                                .query(UUID.class)
                                .single())
                .isEqualTo(other.id());

        // T-22: 并发撤回与批准竞争同一版本，仅一方成功且门户归属与状态一致。
        User third = user(false);
        UUID pRace = portal();
        UUID c3 = create(third, pRace);
        json(
                write(
                        third,
                        post(ROOT + "/" + c3 + "/submissions"),
                        UUID.randomUUID(),
                        submissionBody(
                                1, 0, "并发竞争", null, "https://example.edu/p3", null, null, true)),
                201);
        advance(c3, "verifying");
        advance(c3, "reviewing");

        var raceGate = new CyclicBarrier(2);
        try (var pool = Executors.newVirtualThreadPerTaskExecutor()) {
            var withdrawTask =
                    pool.submit(
                            () -> {
                                raceGate.await(10, TimeUnit.SECONDS);
                                return write(
                                                third,
                                                post(ROOT + "/" + c3 + "/withdrawals"),
                                                UUID.randomUUID(),
                                                versionCheck(4))
                                        .andReturn()
                                        .getResponse()
                                        .getStatus();
                            });
            var approveTask =
                    pool.submit(
                            () -> {
                                raceGate.await(10, TimeUnit.SECONDS);
                                try {
                                    jdbc.sql(
                                                    "SELECT decide_claim(?,4,?,'approved',NULL,gen_random_uuid())")
                                            .params(c3, reviewer.id())
                                            .query(Long.class)
                                            .single();
                                    return 200;
                                } catch (DataAccessException conflict) {
                                    return 409;
                                }
                            });
            int withdrawStatus = withdrawTask.get(15, TimeUnit.SECONDS);
            int approveStatus = approveTask.get(15, TimeUnit.SECONDS);
            assertThat(List.of(withdrawStatus, approveStatus)).containsExactlyInAnyOrder(200, 409);
            String finalState =
                    jdbc.sql("SELECT state FROM claim_application WHERE id=?")
                            .param(c3)
                            .query(String.class)
                            .single();
            var owner =
                    jdbc.sql("SELECT owner_id FROM scholar_portal WHERE id=?")
                            .param(pRace)
                            .query(UUID.class)
                            .optional();
            if (withdrawStatus == 200) {
                assertThat(finalState).isEqualTo("withdrawn");
                assertThat(owner).isEmpty();
            } else {
                assertThat(finalState).isEqualTo("approved");
                assertThat(owner).contains(third.id());
            }
        }
    }

    private UUID reviewing(User applicant, UUID target) throws Exception {
        UUID id = create(applicant, target);
        json(
                write(
                        applicant,
                        post(ROOT + "/" + id + "/submissions"),
                        UUID.randomUUID(),
                        submissionBody(
                                1,
                                0,
                                "机构主页已核验",
                                null,
                                "https://example.edu/people/claimant",
                                null,
                                null,
                                true)),
                201);
        advance(id, "verifying");
        advance(id, "reviewing");
        return id;
    }

    private ObjectNode decision(long version, String state, boolean checked, String reason) {
        var body =
                mapper.createObjectNode()
                        .put("expected_version", version)
                        .put("decision", state)
                        .put("evidence_checked", checked);
        if (reason != null) body.put("reason", reason);
        return body;
    }

    @Test
    void reviewerApprovesOnceAndReplayReturnsOriginalReceipt() throws Exception {
        UUID id = reviewing(me, portal);
        UUID key = UUID.randomUUID();
        ObjectNode body = decision(4, "approved", true, null);
        JsonNode first =
                json(write(reviewer, post(ROOT + "/" + id + "/decisions"), key, body), 200);
        JsonNode replay =
                json(write(reviewer, post(ROOT + "/" + id + "/decisions"), key, body), 200);
        assertThat(first.get("state").asString()).isEqualTo("approved");
        assertThat(first.get("version").asLong()).isEqualTo(5);
        assertThat(replay.get("updated_at").asString())
                .isEqualTo(first.get("updated_at").asString());
        assertThat(
                        jdbc.sql("SELECT owner_id FROM scholar_portal WHERE id=?")
                                .param(portal)
                                .query(UUID.class)
                                .single())
                .isEqualTo(me.id());
        assertThat(
                        jdbc.sql(
                                        "SELECT count(*) FROM audit_log WHERE object_type='claim' AND object_id=? AND action='approved'")
                                .param(id)
                                .query(Long.class)
                                .single())
                .isEqualTo(1);
        assertThat(
                        jdbc.sql(
                                        "SELECT count(*) FROM notification_event WHERE target_id=? AND status='approved'")
                                .param(id)
                                .query(Long.class)
                                .single())
                .isEqualTo(1);
        assertThat(
                        jdbc.sql(
                                        "SELECT count(*) FROM delivery_attempt WHERE event_id IN (SELECT id FROM notification_event WHERE target_id=?)")
                                .param(id)
                                .query(Long.class)
                                .single())
                .isZero();
        json(
                write(
                        reviewer,
                        post(ROOT + "/" + id + "/decisions"),
                        key,
                        decision(4, "rejected", false, "申请材料未能核验身份")),
                409);
        json(
                write(
                        reviewer,
                        post(ROOT + "/" + id + "/decisions"),
                        UUID.randomUUID(),
                        decision(5, "approved", true, null)),
                409);
    }

    @Test
    void rejectsUnauthorizedAndUnverifiedDecisionsWithoutChangingClaim() throws Exception {
        UUID id = reviewing(me, portal);
        String path = ROOT + "/" + id + "/decisions";
        json(write(me, post(path), UUID.randomUUID(), decision(4, "approved", true, null)), 403);
        json(write(other, post(path), UUID.randomUUID(), decision(4, "approved", true, null)), 403);
        json(
                write(
                        reviewer,
                        post(path),
                        UUID.randomUUID(),
                        decision(4, "approved", false, null)),
                400);
        json(
                write(
                        reviewer,
                        post(path),
                        UUID.randomUUID(),
                        decision(4, "rejected", false, "太短")),
                400);
        assertThat(
                        jdbc.sql("SELECT state FROM claim_application WHERE id=?")
                                .param(id)
                                .query(String.class)
                                .single())
                .isEqualTo("reviewing");
        assertThat(
                        jdbc.sql("SELECT owner_id FROM scholar_portal WHERE id=?")
                                .param(portal)
                                .query(UUID.class)
                                .optional())
                .isEmpty();
        JsonNode rejected =
                json(
                        write(
                                reviewer,
                                post(path),
                                UUID.randomUUID(),
                                decision(4, "rejected", false, "  机构主页无法证实申请人身份  ")),
                        200);
        assertThat(rejected.get("state").asString()).isEqualTo("rejected");
        assertThat(rejected.get("decision_reason").asString()).isEqualTo("机构主页无法证实申请人身份");
    }

    @Test
    void concurrentReviewersAndWithdrawalsAcceptOnlyTheFirstDecision() throws Exception {
        User secondReviewer = user(true);
        UUID id = reviewing(me, portal);
        String path = ROOT + "/" + id + "/decisions";
        var gate = new CyclicBarrier(2);
        try (var pool = Executors.newVirtualThreadPerTaskExecutor()) {
            var first =
                    pool.submit(
                            () -> {
                                gate.await(10, TimeUnit.SECONDS);
                                return write(
                                                reviewer,
                                                post(path),
                                                UUID.randomUUID(),
                                                decision(4, "approved", true, null))
                                        .andReturn()
                                        .getResponse()
                                        .getStatus();
                            });
            var second =
                    pool.submit(
                            () -> {
                                gate.await(10, TimeUnit.SECONDS);
                                return write(
                                                secondReviewer,
                                                post(path),
                                                UUID.randomUUID(),
                                                decision(4, "approved", true, null))
                                        .andReturn()
                                        .getResponse()
                                        .getStatus();
                            });
            assertThat(List.of(first.get(15, TimeUnit.SECONDS), second.get(15, TimeUnit.SECONDS)))
                    .containsExactlyInAnyOrder(200, 409);
        }
        assertThat(
                        jdbc.sql(
                                        "SELECT count(*) FROM notification_event WHERE target_id=? AND status='approved'")
                                .param(id)
                                .query(Long.class)
                                .single())
                .isEqualTo(1);
        json(
                write(
                        me,
                        post(ROOT + "/" + id + "/withdrawals"),
                        UUID.randomUUID(),
                        versionCheck(4)),
                409);

        UUID otherPortal = portal();
        UUID withdrawn = reviewing(other, otherPortal);
        json(
                write(
                        other,
                        post(ROOT + "/" + withdrawn + "/withdrawals"),
                        UUID.randomUUID(),
                        versionCheck(4)),
                200);
        json(
                write(
                        reviewer,
                        post(ROOT + "/" + withdrawn + "/decisions"),
                        UUID.randomUUID(),
                        decision(4, "approved", true, null)),
                409);
        assertThat(
                        jdbc.sql("SELECT owner_id FROM scholar_portal WHERE id=?")
                                .param(otherPortal)
                                .query(UUID.class)
                                .optional())
                .isEmpty();
    }

    @Test
    void applicantCannotGainTwoPortalManagementGrants() throws Exception {
        UUID first = reviewing(me, portal);
        UUID secondPortal = portal();
        UUID second = reviewing(me, secondPortal);
        json(
                write(
                        reviewer,
                        post(ROOT + "/" + first + "/decisions"),
                        UUID.randomUUID(),
                        decision(4, "approved", true, null)),
                200);
        json(
                write(
                        reviewer,
                        post(ROOT + "/" + second + "/decisions"),
                        UUID.randomUUID(),
                        decision(4, "approved", true, null)),
                409);
        assertThat(
                        jdbc.sql("SELECT state FROM claim_application WHERE id=?")
                                .param(second)
                                .query(String.class)
                                .single())
                .isEqualTo("reviewing");
        assertThat(
                        jdbc.sql("SELECT owner_id FROM scholar_portal WHERE id=?")
                                .param(secondPortal)
                                .query(UUID.class)
                                .optional())
                .isEmpty();
    }

    @Test
    void auditWriteFailureRollsBackGrantAndCanBeRetried() throws Exception {
        UUID id = reviewing(me, portal);
        UUID key = UUID.randomUUID();
        ObjectNode body = decision(4, "approved", true, null);
        try (Connection admin = db.openMigrationConnection();
                Statement statement = admin.createStatement()) {
            statement.execute(
                    """
                    CREATE FUNCTION scholar.reject_claim_audit() RETURNS trigger LANGUAGE plpgsql AS $$
                    BEGIN
                      IF NEW.object_type='claim' AND NEW.object_id='%s'::uuid AND NEW.action='approved'
                      THEN RAISE EXCEPTION 'injected audit failure'
                        USING ERRCODE='23502', SCHEMA='scholar', TABLE='audit_log';
                      END IF;
                      RETURN NEW;
                    END$$
                    """
                            .formatted(id));
            statement.execute(
                    "CREATE TRIGGER reject_claim_audit BEFORE INSERT ON scholar.audit_log "
                            + "FOR EACH ROW EXECUTE FUNCTION scholar.reject_claim_audit()");
            try {
                JsonNode failure =
                        json(write(reviewer, post(ROOT + "/" + id + "/decisions"), key, body), 500);
                assertThat(failure.get("code").asString()).isEqualTo("AUDIT_WRITE_FAILED");
                assertThat(
                                jdbc.sql("SELECT state FROM claim_application WHERE id=?")
                                        .param(id)
                                        .query(String.class)
                                        .single())
                        .isEqualTo("reviewing");
                assertThat(
                                jdbc.sql("SELECT owner_id FROM scholar_portal WHERE id=?")
                                        .param(portal)
                                        .query(UUID.class)
                                        .optional())
                        .isEmpty();
                assertThat(
                                jdbc.sql(
                                                "SELECT count(*) FROM notification_event WHERE target_id=?")
                                        .param(id)
                                        .query(Long.class)
                                        .single())
                        .isZero();
            } finally {
                statement.execute("DROP TRIGGER reject_claim_audit ON scholar.audit_log");
                statement.execute("DROP FUNCTION scholar.reject_claim_audit()");
            }
        }
        json(write(reviewer, post(ROOT + "/" + id + "/decisions"), key, body), 200);
    }
}
