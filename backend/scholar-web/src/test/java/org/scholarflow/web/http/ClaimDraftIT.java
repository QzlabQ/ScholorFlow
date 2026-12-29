package org.scholarflow.web.http;

import static org.assertj.core.api.Assertions.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

import jakarta.servlet.http.Cookie;
import java.nio.file.Files;
import java.nio.file.Path;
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

/** PORT-03，T-21、T-22、T-32、T-35。以真实会话访问隔离数据库中的申请。 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class ClaimDraftIT {
    private static final String ROOT = "https://localhost:443/api/v1/claims";
    private final RoleDatabase db = new RoleDatabase();
    private ConfigurableApplicationContext app;
    private JdbcClient jdbc;
    private ObjectMapper mapper;
    private MockMvc mvc;
    private User me, other, reviewer;
    private UUID portal;
    private Path storageRoot;

    private record User(UUID id, Cookie session, String csrf) {
        @Override
        public String toString() {
            return "User[redacted]";
        }
    }

    @BeforeAll
    void start(@TempDir Path storage) throws Exception {
        storageRoot = storage;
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
        return login(account, password);
    }

    private User login(org.scholarflow.auth.api.Account account, String password) throws Exception {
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

    private ObjectNode start(UUID target) {
        return mapper.createObjectNode().put("portal_id", target.toString());
    }

    private UUID create(User user, UUID target) throws Exception {
        return UUID.fromString(
                json(write(user, post(ROOT), UUID.randomUUID(), start(target)), 201)
                        .get("application_id")
                        .asString());
    }

    private ObjectNode edit(long version, long draft, String text) {
        var input =
                mapper.createObjectNode()
                        .put("expected_version", version)
                        .put("expected_draft_version", draft)
                        .put("statement", text);
        input.putObject("evidence").put("doi", "10.1234/shared");
        return input;
    }

    private JsonNode save(User user, UUID id, ObjectNode input, int status) throws Exception {
        return json(write(user, patch(ROOT + "/" + id), UUID.randomUUID(), input), status);
    }

    private ResultActions upload(User user, UUID id, UUID key, byte[] bytes, String filename)
            throws Exception {
        return mvc.perform(
                multipart(ROOT + "/" + id + "/attachments")
                        .file(new MockMultipartFile("file", filename, "text/plain", bytes))
                        .secure(true)
                        .cookie(user.session())
                        .header("Origin", "https://localhost")
                        .header("X-CSRF-Token", user.csrf())
                        .header("Idempotency-Key", key.toString()));
    }

    @Test
    void uploadsPrivateProofWithIdempotentReceiptAndChecksOwnershipOnDownload() throws Exception {
        UUID application = create(me, portal());
        byte[] pdf = "%PDF-1.7\nprivate proof".getBytes(java.nio.charset.StandardCharsets.US_ASCII);
        UUID key = UUID.randomUUID();

        var uploaded = upload(me, application, key, pdf, "proof.pdf");
        var receipt = json(uploaded, 201);
        UUID attachment = UUID.fromString(receipt.get("attachment_id").asString());
        uploaded.andExpect(
                header().string(
                                "Location",
                                "/api/v1/claims/" + application + "/attachments/" + attachment));

        var replay = json(upload(me, application, key, pdf, "proof.pdf"), 201);
        assertThat(replay.get("attachment_id").asString()).isEqualTo(attachment.toString());
        json(upload(me, application, key, "%PDF-1.7\nchanged".getBytes(), "proof.pdf"), 409);

        var downloaded =
                mvc.perform(
                                get(ROOT + "/" + application + "/attachments/" + attachment)
                                        .secure(true)
                                        .cookie(me.session()))
                        .andExpect(status().isOk())
                        .andExpect(header().string("Content-Type", "application/pdf"))
                        .andReturn()
                        .getResponse()
                        .getContentAsByteArray();
        assertThat(downloaded).isEqualTo(pdf);
        json(
                mvc.perform(
                        get(ROOT + "/" + application + "/attachments/" + attachment)
                                .secure(true)
                                .cookie(other.session())),
                404);

        json(
                mvc.perform(
                        get(ROOT + "/" + application + "/attachments/" + attachment)
                                .secure(true)
                                .cookie(reviewer.session())),
                404);
    }

    @Test
    void rejectsMultipleProofPartsBeforeWritingAnAttachment() throws Exception {
        UUID application = create(me, portal());
        byte[] pdf = "%PDF-1.7\nprivate proof".getBytes(java.nio.charset.StandardCharsets.US_ASCII);
        var response =
                mvc.perform(
                        multipart(ROOT + "/" + application + "/attachments")
                                .file(
                                        new MockMultipartFile(
                                                "file", "one.pdf", "application/pdf", pdf))
                                .file(
                                        new MockMultipartFile(
                                                "file", "two.pdf", "application/pdf", pdf))
                                .secure(true)
                                .cookie(me.session())
                                .header("Origin", "https://localhost")
                                .header("X-CSRF-Token", me.csrf())
                                .header("Idempotency-Key", UUID.randomUUID().toString()));
        json(response, 400);
        assertThat(
                        jdbc.sql("SELECT count(*) FROM claim_attachment WHERE application_id=?")
                                .param(application)
                                .query(Integer.class)
                                .single())
                .isZero();
    }

    @Test
    void storageFailureReturns503KeepsDraftAndAllowsRetry() throws Exception {
        UUID application = create(me, portal());
        byte[] pdf = "%PDF-1.7\nprivate proof".getBytes(java.nio.charset.StandardCharsets.US_ASCII);
        UUID key = UUID.randomUUID();
        Path proof = storageRoot.resolve("proof");
        Path unavailable = storageRoot.resolve("proof-disabled");
        Files.move(proof, unavailable);
        try {
            json(upload(me, application, key, pdf, "proof.pdf"), 503);
            var detail = read(me, "/" + application, 200);
            assertThat(detail.at("/claim/state").asText()).isEqualTo("draft");
            assertThat(detail.at("/draft_version").asLong()).isZero();
            assertThat(
                            jdbc.sql("SELECT count(*) FROM claim_attachment WHERE application_id=?")
                                    .param(application)
                                    .query(Integer.class)
                                    .single())
                    .isZero();
        } finally {
            Files.move(unavailable, proof);
        }
        json(upload(me, application, key, pdf, "proof.pdf"), 201);
    }

    @Test
    void reviewerCannotDownloadSubmittedProofAfterApplicationIsWithdrawn() throws Exception {
        UUID application = create(me, portal());
        byte[] pdf = "%PDF-1.7\nprivate proof".getBytes(java.nio.charset.StandardCharsets.US_ASCII);
        JsonNode receipt = json(upload(me, application, UUID.randomUUID(), pdf, "proof.pdf"), 201);
        UUID attachment = UUID.fromString(receipt.get("attachment_id").asString());
        submit(application, me, attachment);

        mvc.perform(
                        get(ROOT + "/" + application + "/attachments/" + attachment)
                                .secure(true)
                                .cookie(reviewer.session()))
                .andExpect(status().isOk());

        advance(application, "withdrawn");

        json(
                mvc.perform(
                        get(ROOT + "/" + application + "/attachments/" + attachment)
                                .secure(true)
                                .cookie(reviewer.session())),
                404);
        mvc.perform(
                        get(ROOT + "/" + application + "/attachments/" + attachment)
                                .secure(true)
                                .cookie(me.session()))
                .andExpect(status().isOk());
    }

    @Test
    void rejectsForgedTypesAndUploadsOutsideDraftStates() throws Exception {
        UUID application = create(me, portal());
        var forged =
                upload(me, application, UUID.randomUUID(), "not a pdf".getBytes(), "proof.pdf");
        json(forged, 415);

        UUID someoneElsesApplication = create(other, portal());
        json(
                upload(
                        me,
                        someoneElsesApplication,
                        UUID.randomUUID(),
                        "%PDF-x".getBytes(),
                        "proof.pdf"),
                403);
    }

    @Test
    void replaysOriginalReceiptsAndKeepsApplicationAndDraftVersionsSeparate() throws Exception {
        var key = UUID.randomUUID();
        var created = write(me, post(ROOT), key, start(portal));
        var first = json(created, 201);
        String id = first.get("application_id").asString();
        created.andExpect(header().string("Location", "/api/v1/claims/" + id));
        assertThat(first.get("draft_version").asLong()).isZero();
        assertThat(first.get("material_version").asInt()).isOne();
        var before = read(me, "/" + id, 200);
        assertThat(before.get("statement").asString()).isEmpty();
        assertThat(before.get("history").size()).isOne();
        var patchKey = UUID.randomUUID();
        var input = edit(1, 0, "private draft");
        var saved = json(write(me, patch(ROOT + "/" + id), patchKey, input), 200);
        assertThat(saved.get("draft_version").asLong()).isOne();
        assertThat(saved.get("version").asLong()).isOne();
        save(me, UUID.fromString(id), edit(1, 1, "second"), 200);
        var replay = json(write(me, patch(ROOT + "/" + id), patchKey, input), 200);
        assertThat(replay.get("updated_at")).isEqualTo(saved.get("updated_at"));
        assertThat(replay.get("request_id")).isNotEqualTo(saved.get("request_id"));
        assertThat(replay.get("draft_version").asLong()).isOne();
        assertThat(json(write(me, post(ROOT), key, start(portal)), 201).get("application_id"))
                .isEqualTo(first.get("application_id"));
        json(write(me, post(ROOT), key, start(portal())), 409);
        json(write(me, patch(ROOT + "/" + id), patchKey, edit(1, 0, "changed")), 409);
        save(me, UUID.fromString(id), edit(2, 2, "stale"), 409);
        save(me, UUID.fromString(id), edit(1, 1, "stale"), 409);
        var detail = read(me, "/" + id, 200);
        assertThat(detail.get("statement").asString()).isEqualTo("second");
        assertThat(detail.get("draft_version").asLong()).isEqualTo(2);
        assertThat(detail.at("/evidence/doi").asString()).isEqualTo("10.1234/shared");
        assertThat(
                        jdbc.sql(
                                        "SELECT string_agg(row_to_json(r)::text,',') FROM request_receipt r WHERE principal=?")
                                .param("account:" + me.id())
                                .query(String.class)
                                .single())
                .doesNotContain("private draft", "10.1234/shared");
        assertThat(
                        jdbc.sql(
                                        "SELECT count(*) FROM audit_log WHERE object_type='claim' AND object_id=?")
                                .param(UUID.fromString(id))
                                .query(Integer.class)
                                .single())
                .isEqualTo(3);
    }

    @Test
    void validatesInputAndSeparatesAccountsEvenWithTheSameKey() throws Exception {
        var key = UUID.randomUUID();
        var request = start(portal).put("statement", "😀".repeat(2000));
        request.putObject("evidence").put("institution_url", "https://example.org/people/lin");
        var first = json(write(me, post(ROOT), key, request), 201);
        assertThat(first.get("draft_version").asLong()).isOne();
        String id = first.get("application_id").asString();
        var second = json(write(other, post(ROOT), key, request), 201);
        assertThat(second.get("application_id")).isNotEqualTo(first.get("application_id"));
        read(other, "/" + id, 404);
        read(reviewer, "/" + id, 404);
        save(other, UUID.fromString(id), edit(1, 1, "forbidden"), 403);
        read(me, "?applicant_only=false", 403);
        json(write(me, post(ROOT), UUID.randomUUID(), start(portal)), 409);
        json(write(me, post(ROOT), UUID.randomUUID(), start(UUID.randomUUID())), 404);
        var page = read(me, "?state=draft", 200);
        assertThat(page.get("total").asLong()).isOne();
        assertThat(page.at("/items/0/application_id").asString()).isEqualTo(id);
        assertThat(page.toString()).doesNotContain("evidence", "statement", other.id().toString());
        for (var invalid :
                List.of(
                        "?page=0",
                        "?applicant_only=no",
                        "?page_size=101",
                        "?state=bad",
                        "?page=1&page=2",
                        "?applicant_id=x",
                        "/bad",
                        "/" + id + "?state=draft")) read(me, invalid, 400);
        app.getBean(Sessions.class).logout(me.session().getValue());
        read(me, "/" + id, 401);
        json(write(me, post(ROOT), key, request), 401);
    }

    @Test
    void rejectsMalformedRequestsAndCrossClaimAttachments() throws Exception {
        mvc.perform(post(ROOT)).andExpect(status().isUnauthorized());
        mvc.perform(post(ROOT).cookie(me.session())).andExpect(status().isForbidden());
        var id = create(me, portal);
        for (var input :
                List.of(
                        start(portal).put("applicant_id", other.id().toString()),
                        start(portal).putNull("statement"),
                        start(portal).put("statement", "a".repeat(2001)),
                        start(portal).put("portal_id", "short")))
            json(write(me, post(ROOT), UUID.randomUUID(), input), 400);
        var missing = edit(1, 0, "");
        missing.remove("expected_draft_version");
        save(me, id, missing, 400);
        for (String url : List.of("https:///invalid", "ftp://example.org", "https://a b")) {
            var invalid = edit(1, 0, "");
            invalid.putObject("evidence").put("institution_url", url);
            save(me, id, invalid, 400);
        }
        var attachment =
                jdbc.sql(
                                """
                INSERT INTO claim_attachment(application_id,applicant_id,raw_ref,media_type,size_bytes)
                VALUES (?,?,'private-proof','application/pdf',100) RETURNING id
                """)
                        .params(id, me.id())
                        .query(UUID.class)
                        .single();
        var withFile = edit(1, 0, "proof");
        var files =
                withFile.putObject("evidence")
                        .putArray("attachment_ids")
                        .add(attachment.toString());
        var another = create(me, portal());
        save(me, another, withFile, 400);
        save(me, id, withFile, 200);
        files.add(attachment.toString());
        save(me, id, withFile, 400);
        var detail = read(me, "/" + id, 200);
        assertThat(detail.at("/evidence/attachment_ids/0").asString())
                .isEqualTo(attachment.toString());
        assertThat(detail.toString()).doesNotContain("private-proof");
    }

    @Test
    void concurrentCreationAndEditsOnlyCommitOnce() throws Exception {
        var gate = new CyclicBarrier(2);
        Callable<Integer> create =
                () -> {
                    gate.await(10, TimeUnit.SECONDS);
                    return write(me, post(ROOT), UUID.randomUUID(), start(portal))
                            .andReturn()
                            .getResponse()
                            .getStatus();
                };
        try (var pool = Executors.newVirtualThreadPerTaskExecutor()) {
            var first = pool.submit(create);
            var second = pool.submit(create);
            assertThat(List.of(first.get(15, TimeUnit.SECONDS), second.get(15, TimeUnit.SECONDS)))
                    .containsExactlyInAnyOrder(201, 409);
            String id = read(me, "", 200).at("/items/0/application_id").asString();
            Callable<Integer> update =
                    () -> {
                        gate.await(10, TimeUnit.SECONDS);
                        return write(
                                        me,
                                        patch(ROOT + "/" + id),
                                        UUID.randomUUID(),
                                        edit(1, 0, UUID.randomUUID().toString()))
                                .andReturn()
                                .getResponse()
                                .getStatus();
                    };
            var left = pool.submit(update);
            var right = pool.submit(update);
            assertThat(List.of(left.get(15, TimeUnit.SECONDS), right.get(15, TimeUnit.SECONDS)))
                    .containsExactlyInAnyOrder(200, 409);
            assertThat(read(me, "/" + id, 200).get("draft_version").asLong()).isOne();
            assertThat(
                            jdbc.sql("SELECT count(*) FROM request_receipt WHERE principal=?")
                                    .param("account:" + me.id())
                                    .query(Integer.class)
                                    .single())
                    .isEqualTo(2);
        }
    }

    private void submit(UUID id, User owner) {
        submit(id, owner, null);
    }

    private void submit(UUID id, User owner, UUID attachment) {
        jdbc.sql(
                        """
                INSERT INTO claim_submission(application_id,applicant_id,material_version,request_key,
                    statement,evidence_refs,institution_url,consent)
                VALUES (?,?,1,?,'original',ARRAY['restricted-ref'],'https://example.org/profile',true)
                """)
                .params(id, owner.id(), UUID.randomUUID().toString())
                .update();
        if (attachment != null)
            jdbc.sql(
                            "INSERT INTO submission_attachment(application_id,material_version,position_no,attachment_id) "
                                    + "VALUES (?,1,1,?)")
                    .params(id, attachment)
                    .update();
        jdbc.sql(
                        "UPDATE claim_application SET state='submitted',version=version+1,statement='original' WHERE id=?")
                .param(id)
                .update();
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

    @Test
    void queueIncludesSubmittedAndVerifyingClaimsWithTheirSubmittedMaterials() throws Exception {
        var id = create(me, portal);
        var own = create(reviewer, portal());
        var draft = create(other, portal());
        byte[] pdf = "%PDF-1.7\nreviewer".getBytes(java.nio.charset.StandardCharsets.US_ASCII);
        var upload = json(upload(me, id, UUID.randomUUID(), pdf, "proof.pdf"), 201);
        UUID attachment = UUID.fromString(upload.get("attachment_id").asString());
        submit(id, me, attachment);
        var reviewerDownload =
                mvc.perform(
                                get(ROOT + "/" + id + "/attachments/" + attachment)
                                        .secure(true)
                                        .cookie(reviewer.session()))
                        .andExpect(status().isOk())
                        .andReturn()
                        .getResponse()
                        .getContentAsByteArray();
        assertThat(reviewerDownload).isEqualTo(pdf);
        submit(own, reviewer);
        assertPendingQueue(id, own, draft, "submitted");
        advance(id, "verifying");
        advance(own, "verifying");
        assertPendingQueue(id, own, draft, "verifying");
    }

    private void assertPendingQueue(UUID id, UUID own, UUID draft, String state) throws Exception {
        var queue = read(reviewer, "?applicant_only=false&state=" + state, 200);
        assertThat(queue.get("total").asLong()).isOne();
        assertThat(queue.at("/items/0/application_id").asString()).isEqualTo(id.toString());
        assertThat(queue.at("/items/0/state").asString()).isEqualTo(state);
        assertThat(read(reviewer, "?applicant_only=false", 200).toString())
                .contains(id.toString())
                .doesNotContain(own.toString(), draft.toString(), "restricted-ref");
        var detail = read(reviewer, "/" + id, 200);
        assertThat(detail.at("/claim/state").asString()).isEqualTo(state);
        assertThat(detail.get("statement").asString()).isEqualTo("original");
        assertThat(detail.toString()).doesNotContain("draft_version", "restricted-ref", "internal");
        read(other, "/" + id, 404);
    }

    @Test
    void queueShowsOnlySubmittedMaterialsAndNeverPrivateSupplements() throws Exception {
        var id = create(me, portal);
        var parallel = create(other, portal);
        submit(id, me);
        read(reviewer, "/" + parallel, 404);
        save(me, id, edit(2, 0, "late"), 409);
        save(other, parallel, edit(1, 0, "late"), 409);
        var conflict = json(write(other, post(ROOT), UUID.randomUUID(), start(portal)), 409);
        assertThat(conflict.toString())
                .doesNotContain(id.toString(), me.id().toString(), "original");
        var own = create(reviewer, portal());
        submit(own, reviewer);
        for (String state : List.of("verifying", "reviewing")) {
            advance(id, state);
            advance(own, state);
        }
        var queue = read(reviewer, "?applicant_only=false&state=reviewing", 200);
        assertThat(queue.toString())
                .contains(id.toString())
                .doesNotContain(own.toString(), parallel.toString(), "restricted-ref");
        assertThat(read(reviewer, "", 200).toString())
                .contains(own.toString())
                .doesNotContain(id.toString());
        var detail = read(reviewer, "/" + id, 200);
        assertThat(detail.at("/history/0/state").asString()).isEqualTo("draft");
        assertThat(detail.at("/history/1/state").asString()).isEqualTo("submitted");
        assertThat(detail.at("/history/2/state").asString()).isEqualTo("verifying");
        assertThat(detail.at("/history/3/state").asString()).isEqualTo("reviewing");
        assertThat(detail.toString()).doesNotContain("restricted-ref", "internal", "draft_version");
        assertThat(detail.at("/evidence/institution_url").asString())
                .isEqualTo("https://example.org/profile");
        jdbc.sql("SELECT decide_claim(?,4,?,'rejected','机构主页未能确认本人身份',gen_random_uuid())")
                .params(id, reviewer.id())
                .query(Long.class)
                .single();
        var saved = save(me, id, edit(5, 0, "supplement"), 200);
        assertThat(saved.get("decision_reason").asString()).isEqualTo("机构主页未能确认本人身份");
        assertThat(saved.get("state").asString()).isEqualTo("rejected");
        var self = read(me, "/" + id, 200);
        assertThat(self.get("draft_statement").asString()).isEqualTo("supplement");
        assertThat(self.at("/draft_evidence/doi").asString()).isEqualTo("10.1234/shared");
        assertThat(self.get("statement").asString()).isEqualTo("original");
        assertThat(self.at("/claim/material_version").asInt()).isOne();
        assertThat(self.at("/history/4/state").asString()).isEqualTo("rejected");
        assertThat(read(reviewer, "/" + id, 200).toString())
                .contains("original")
                .doesNotContain("supplement", "draft_version", "10.1234/shared");
        assertThat(read(reviewer, "?applicant_only=false&state=rejected", 200).toString())
                .contains(id.toString());
        save(reviewer, id, edit(5, 1, "denied"), 403);
    }

    @Test
    void invalidInitialAttachmentRollsBackClaimAndAllowsRetry() throws Exception {
        var key = UUID.randomUUID();
        var input = start(portal).put("statement", "first");
        input.putObject("evidence").putArray("attachment_ids").add(UUID.randomUUID().toString());
        json(write(me, post(ROOT), key, input), 400);
        assertThat(read(me, "", 200).get("total").asInt()).isZero();
        assertThat(
                        jdbc.sql("SELECT count(*) FROM request_receipt WHERE request_key=?")
                                .param(key)
                                .query(Integer.class)
                                .single())
                .isZero();
        assertThat(
                        jdbc.sql(
                                        "SELECT count(*) FROM audit_log WHERE object_type='claim' AND operator_id=?")
                                .param(me.id())
                                .query(Integer.class)
                                .single())
                .isZero();
        input.remove("evidence");
        var created = json(write(me, post(ROOT), key, input), 201);
        assertThat(created.get("draft_version").asLong()).isOne();
        String path = "/" + created.get("application_id").asString();
        assertThat(read(me, path, 200).get("statement").asString()).isEqualTo("first");
    }

    @Test
    void reauthenticatesBeforeReplayingOrContinuingAnotherSession() throws Exception {
        String password = UUID.randomUUID().toString();
        var account = app.getBean(Accounts.class).createResearcher("returning_author", password);
        var initial = login(account, password);
        var id = create(initial, portal);
        var key = UUID.randomUUID();
        var input = edit(1, 0, "private text");
        input.putObject("evidence").put("orcid", "0000-0002-1825-0097");
        String url = ROOT + "/" + id;
        json(write(initial, patch(url), key, input), 200);
        app.getBean(Sessions.class).logout(initial.session().getValue());
        json(write(initial, patch(url), key, input), 401);
        json(write(other, patch(url), key, input), 403);
        var back = login(account, password);
        var replay = json(write(back, patch(url), key, input), 200);
        assertThat(replay.get("draft_version").asLong()).isOne();
        assertThat(read(back, "/" + id, 200).at("/evidence/orcid").asString())
                .isEqualTo("0000-0002-1825-0097");
        var clear = edit(1, 1, "");
        clear.putObject("evidence");
        save(back, id, clear, 200);
        var current = read(back, "/" + id, 200);
        assertThat(current.get("draft_version").asLong()).isEqualTo(2);
        assertThat(current.get("statement").asString()).isEmpty();
        assertThat(current.get("evidence").size()).isZero();
    }

    @Test
    void paginationUsesOneScopeAndClaimedPortalsRefuseNewDrafts() throws Exception {
        var one = create(me, portal);
        var two = create(me, portal());
        var first = read(me, "?page_size=1", 200);
        assertThat(first.get("total").asLong()).isEqualTo(2);
        assertThat(first.path("has_next").asBoolean()).isTrue();
        var second = read(me, "?page_size=1&page=2", 200);
        assertThat(second.path("has_next").asBoolean()).isFalse();
        assertThat(
                        List.of(
                                first.at("/items/0/application_id").asString(),
                                second.at("/items/0/application_id").asString()))
                .containsExactlyInAnyOrder(one.toString(), two.toString());
        assertThat(read(me, "?page=2147483647", 200).get("items").size()).isZero();
        jdbc.sql("UPDATE scholar_portal SET owner_id=?,version=version+1 WHERE id=?")
                .params(other.id(), portal)
                .update();
        json(write(me, post(ROOT), UUID.randomUUID(), start(portal)), 409);
        json(write(other, post(ROOT), UUID.randomUUID(), start(portal())), 409);
        save(me, one, edit(1, 0, "changed"), 409);
    }
}
