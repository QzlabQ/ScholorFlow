package org.scholarflow.web.http;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

import jakarta.servlet.http.Cookie;
import java.nio.file.Path;
import java.time.Instant;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.*;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.io.TempDir;
import org.scholarflow.auth.api.ResearcherProfile;
import org.scholarflow.auth.api.SessionGrant;
import org.scholarflow.auth.api.Sessions;
import org.scholarflow.common.api.Operator;
import org.scholarflow.common.api.RequestContext;
import org.scholarflow.common.testing.RoleDatabase;
import org.scholarflow.web.WebApplication;
import org.scholarflow.web.application.RequestFingerprint;
import org.scholarflow.web.application.ResendNotice;
import org.scholarflow.web.security.CsrfTokens;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.context.WebApplicationContext;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

/** MSG-02、MSG-03，T-19、T-20、T-30。通过会话和网站角色访问独立 PostgreSQL。 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class NotificationRecordsIT {
    private static final String ROOT = "https://localhost:443/api/v1";
    private static final String INBOX = "/notifications";
    private static final String LOGS = "/audit-logs";
    private static final String READ = "{\"read\":true}";
    private static final String RESEND =
            """
            {"channel":"email","expected_attempt_no":4,"reason":"secret-proof"}
            """;
    private final RoleDatabase database = new RoleDatabase();
    private ConfigurableApplicationContext context;
    private MockMvc mvc;
    private ObjectMapper mapper;
    private JdbcClient jdbc;
    private Sessions sessions;
    private SessionGrant admin;
    private SessionGrant other;

    @BeforeAll
    void start(@TempDir Path storage) throws Exception {
        context = database.start(WebApplication.class, storage, RoleDatabase.Role.WEB);
        jdbc = context.getBean(JdbcClient.class);
        sessions = context.getBean(Sessions.class);
        mapper = context.getBean(ObjectMapper.class);
        mvc =
                MockMvcBuilders.webAppContextSetup((WebApplicationContext) context)
                        .alwaysDo(OperationEvidence::capture)
                        .addFilters(context.getBean(ApiFilter.class))
                        .build();
        admin = login("admin");
        other = login("reviewer");
    }

    @AfterAll
    void stop() {
        try (database) {
            if (context != null) context.close();
        }
    }

    private SessionGrant login(String role) {
        String name = "u" + UUID.randomUUID().toString().substring(0, 8);
        String secret = UUID.randomUUID().toString();
        var grant = sessions.register(name, secret, new ResearcherProfile(null, null, null), false);
        if (role.equals("researcher")) return grant;
        jdbc.sql("UPDATE user_account SET roles=ARRAY[?] WHERE id=?")
                .params(role, grant.account().id())
                .update();
        return sessions.login(name, secret, false);
    }

    private UUID log(UUID object, UUID request) {
        return jdbc.sql(
                        """
                INSERT INTO audit_log(request_id,object_type,object_id,operator_id,action,reason,before_ref,after_ref)
                VALUES (?,'claim',?,?,'approve','secret-proof','{"email":"private@example.invalid"}','{"token":"hidden"}')
                RETURNING id
                """)
                .params(request, object, admin.account().id())
                .query(UUID.class)
                .single();
    }

    private UUID event(SessionGrant recipient, String time) {
        UUID target = UUID.randomUUID();
        return jdbc.sql(
                        """
                INSERT INTO notification_event(audit_id,recipient_id,target_id,status,created_at)
                VALUES (?,?,?,'approved',?::timestamptz) RETURNING id
                """)
                .params(log(target, UUID.randomUUID()), recipient.account().id(), target, time)
                .query(UUID.class)
                .single();
    }

    private Cookie cookie(SessionGrant grant) {
        return new Cookie(CsrfTokens.SESSION_COOKIE, grant.token());
    }

    private JsonNode call(MockHttpServletRequestBuilder request, int expected) throws Exception {
        var response =
                mvc.perform(request.secure(true))
                        .andExpect(status().is(expected))
                        .andExpect(header().string("Cache-Control", "no-store"))
                        .andExpect(header().string("X-Schema-Version", "1.0"))
                        .andReturn()
                        .getResponse();
        var body = mapper.readTree(response.getContentAsByteArray());
        assertThat(body.path("request_id").asString())
                .isEqualTo(response.getHeader("X-Request-Id"));
        assertThat(body.path("schema_version").asString()).isEqualTo("1.0");
        assertThat(body.toString())
                .doesNotContain(
                        "secret-proof",
                        "private@example.invalid",
                        "before_ref",
                        "after_ref",
                        "recipient_id",
                        "audit_id",
                        "13800000000");
        return body;
    }

    private JsonNode query(SessionGrant user, String path, int expected) throws Exception {
        return call(get(ROOT + path).cookie(cookie(user)), expected);
    }

    private MockHttpServletRequestBuilder write(SessionGrant user, UUID event, String body)
            throws Exception {
        String csrf = query(user, "/sessions/csrf", 200).get("csrf_token").asString();
        return put(ROOT + INBOX + "/" + event + "/read-status")
                .cookie(cookie(user))
                .header("Origin", "https://localhost")
                .header("X-CSRF-Token", csrf)
                .contentType(MediaType.APPLICATION_JSON)
                .content(body);
    }

    private JsonNode read(SessionGrant user, UUID event, UUID key, int expected) throws Exception {
        return call(write(user, event, READ).header("Idempotency-Key", key.toString()), expected);
    }

    @Test
    void inboxIsPersonalAndReadingIsExplicit() throws Exception {
        var owner = login("researcher");
        UUID first = event(owner, "2025-01-01"), last = event(owner, "2025-01-02");
        event(other, "2025-01-03");
        var page = query(owner, INBOX + "?page_size=1", 200);
        assertThat(page.path("total").asInt()).isEqualTo(2);
        assertThat(page.path("has_next").asBoolean()).isTrue();
        assertThat(page.at("/items/0/event_id").asString()).isEqualTo(last.toString());
        assertThat(page.at("/items/0/read_at").isNull()).isTrue();
        assertThat(page.at("/items/0").size()).isEqualTo(5);
        var second = query(owner, INBOX + "?page_size=1&page=2", 200);
        assertThat(second.at("/items/0/event_id").asString()).isEqualTo(first.toString());
        assertThat(second.path("has_next").asBoolean()).isFalse();
        var empty = query(owner, INBOX + "?page=2147483647&page_size=100", 200);
        assertThat(empty.path("items").size()).isZero();
        assertThat(empty.path("total").asInt()).isEqualTo(2);
        assertThat(query(owner, INBOX + "?unread_only=true", 200).path("total").asInt())
                .isEqualTo(2);

        var key = UUID.randomUUID();
        var result = read(owner, last, key, 200);
        var replay = read(owner, last, key, 200);
        assertThat(replay.get("request_id")).isNotEqualTo(result.get("request_id"));
        assertThat(replay.get("notice")).isEqualTo(result.get("notice"));
        assertThat(read(owner, last, UUID.randomUUID(), 200).get("notice"))
                .isEqualTo(result.get("notice"));
        assertThat(Instant.parse(result.at("/notice/read_at").asString())).isNotNull();
        read(owner, first, key, 409);
        assertThat(
                        query(owner, INBOX + "?unread_only=true", 200)
                                .at("/items/0/event_id")
                                .asString())
                .isEqualTo(first.toString());
        assertThat(query(owner, INBOX + "?unread_only=false", 200).path("total").asInt())
                .isEqualTo(2);
        assertThat(
                        jdbc.sql(
                                        "SELECT count(*) FROM request_receipt WHERE request_key=? AND operation='readNotice' AND result_ref=?")
                                .params(key, last.toString())
                                .query(Integer.class)
                                .single())
                .isOne();
    }

    @Test
    void concurrentKeysKeepOneFirstReadTime() throws Exception {
        var owner = login("researcher");
        UUID id = event(owner, "2025-01-01");
        var start = new CyclicBarrier(2);
        Callable<JsonNode> attempt =
                () -> {
                    var request =
                            write(owner, id, READ)
                                    .header("Idempotency-Key", UUID.randomUUID().toString());
                    start.await(10, TimeUnit.SECONDS);
                    return call(request, 200).at("/notice/read_at");
                };
        try (var pool = Executors.newFixedThreadPool(2)) {
            var a = pool.submit(attempt);
            var b = pool.submit(attempt);
            var first = a.get(15, TimeUnit.SECONDS);
            assertThat(first.isString()).isTrue();
            assertThat(b.get(15, TimeUnit.SECONDS)).isEqualTo(first);
            assertThat(query(owner, INBOX, 200).at("/items/0/read_at")).isEqualTo(first);
        }
    }

    @Test
    void evenAdminCannotReadAnotherInboxOrReuseTheirReceipt() throws Exception {
        var owner = login("researcher");
        UUID id = event(owner, "2025-01-01"), key = UUID.randomUUID();
        for (var path : new String[] {INBOX, LOGS, INBOX + "/" + id + "/attempts"})
            call(get(ROOT + path), 401);
        query(other, LOGS, 403);
        query(other, INBOX + "/" + id + "/attempts", 403);
        query(other, INBOX + "/" + UUID.randomUUID() + "/attempts", 403);
        read(admin, id, key, 404);
        read(owner, UUID.randomUUID(), key, 404);
        assertThat(query(owner, INBOX, 200).at("/items/0/read_at").isNull()).isTrue();
        read(owner, id, key, 200);
        read(other, id, key, 404);
        read(other, event(other, "2025-01-01"), key, 200);
        sessions.logout(owner.token());
        query(owner, INBOX, 401);
    }

    @Test
    void revokedAdministratorSessionCannotReadLogsOrAttempts() throws Exception {
        var former = login("admin");
        UUID event = event(other, "2025-01-01");
        query(former, LOGS, 200);
        jdbc.sql("UPDATE user_account SET roles='{researcher}' WHERE id=?")
                .param(former.account().id())
                .update();
        query(former, LOGS, 401);
        query(former, INBOX + "/" + event + "/attempts", 401);
    }

    @Test
    void sameTimeEventsHaveStablePagesAndSensitiveCodesStayPrivate() throws Exception {
        var owner = login("researcher");
        UUID first = event(owner, "2025-01-01");
        UUID target = UUID.randomUUID();
        UUID second =
                jdbc.sql(
                                """
                INSERT INTO notification_event(audit_id,recipient_id,target_id,status,created_at)
                VALUES (?,?,?,'private@example.invalid','2025-01-01'::timestamptz) RETURNING id
                """)
                        .params(log(target, UUID.randomUUID()), owner.account().id(), target)
                        .query(UUID.class)
                        .single();
        var a = query(owner, INBOX + "?page_size=1", 200).at("/items/0");
        var b = query(owner, INBOX + "?page_size=1&page=2", 200).at("/items/0");
        assertThat(java.util.List.of(a.get("event_id").asString(), b.get("event_id").asString()))
                .containsExactlyInAnyOrder(first.toString(), second.toString());
        assertThat(query(owner, INBOX + "?page_size=1", 200).at("/items/0")).isEqualTo(a);
        jdbc.sql(
                        "INSERT INTO delivery_attempt(event_id,channel,attempt_no,state) VALUES (?,'13800000000',1,'pending')")
                .param(first)
                .update();
        var attempts = query(admin, INBOX + "/" + first + "/attempts", 200);
        assertThat(attempts.at("/items/0/channel").asString()).isEqualTo("redacted");
    }

    @Test
    void rejectsInvalidInputsBeforeWriting() throws Exception {
        var owner = login("researcher");
        UUID id = event(owner, "2025-01-01");
        for (String suffix :
                new String[] {
                    "?unread_only=1",
                    "?page=0",
                    "?page_size=101",
                    "?page=1&page=2",
                    "?recipient_id=" + id,
                    "?unread_only="
                }) query(owner, INBOX + suffix, 400);
        query(admin, LOGS + "?object_id=0-0-0-0-1", 400);
        query(admin, LOGS + "?request_id=abc", 400);
        query(admin, INBOX + "/bad/attempts", 400);
        for (String body :
                new String[] {
                    "{}",
                    "null",
                    "{\"read\":false}",
                    "{\"read\":\"true\"}",
                    "{\"read\":1}",
                    "{\"read\":true,\"recipient_id\":0}"
                })
            call(
                    write(owner, id, body).header("Idempotency-Key", UUID.randomUUID().toString()),
                    400);
        call(write(owner, id, READ), 400);
        call(
                write(owner, id, READ)
                        .contentType(MediaType.TEXT_PLAIN)
                        .header("Idempotency-Key", UUID.randomUUID().toString()),
                415);
        call(
                put(ROOT + INBOX + "/" + id + "/read-status")
                        .cookie(cookie(owner))
                        .content(READ)
                        .contentType(MediaType.APPLICATION_JSON)
                        .header("Idempotency-Key", UUID.randomUUID().toString()),
                403);
        assertThat(query(owner, INBOX, 200).at("/items/0/read_at").isNull()).isTrue();
    }

    @Test
    void adminFiltersLogsWithoutExposingSnapshotsOrReasons() throws Exception {
        UUID target = UUID.randomUUID(), trace = UUID.randomUUID(), request = UUID.randomUUID();
        UUID id = log(target, trace);
        log(UUID.randomUUID(), trace);
        jdbc.sql(
                        """
            INSERT INTO audit_log(request_id,object_type,object_id,system_actor,action,reason)
            VALUES (gen_random_uuid(),'claim',?,'worker','update','secret-proof')
            """)
                .param(target)
                .update();
        var body =
                call(
                        get(ROOT + LOGS + "?object_id=" + target + "&request_id=" + trace)
                                .cookie(cookie(admin))
                                .header("X-Request-Id", request.toString()),
                        200);
        assertThat(body.path("request_id").asString()).isEqualTo(request.toString());
        assertThat(body.path("total").asInt()).isOne();
        assertThat(body.at("/items/0/log_id").asString()).isEqualTo(id.toString());
        assertThat(body.at("/items/0/operator_id").asString())
                .isEqualTo(admin.account().id().toString());
        assertThat(body.at("/items/0/related_request_id").asString()).isEqualTo(trace.toString());
        assertThat(body.at("/items/0/system_actor").isMissingNode()).isTrue();
        assertThat(query(admin, LOGS + "?request_id=" + trace, 200).path("total").asInt())
                .isEqualTo(2);
        var logs = query(admin, LOGS + "?object_id=" + target, 200);
        assertThat(logs.path("total").asInt()).isEqualTo(2);
        assertThat(logs.at("/items/0/system_actor").asString()).isEqualTo("worker");
        assertThat(query(admin, LOGS, 200).path("page_size").asInt()).isEqualTo(20);
    }

    @Test
    void adminSeesDeliveryHistoryInChannelAndAttemptOrder() throws Exception {
        var id = event(other, "2025-01-01");
        var path = INBOX + "/" + id + "/attempts";
        query(admin, INBOX + "/" + UUID.randomUUID() + "/attempts", 404);
        assertThat(query(admin, path, 200).path("total").asInt()).isZero();
        jdbc.sql(
                        "INSERT INTO delivery_attempt(event_id,channel,attempt_no,state) VALUES (?,'sms',1,'pending')")
                .param(id)
                .update();
        exhaust(id);
        jdbc.sql(
                        "INSERT INTO delivery_attempt(event_id,channel,attempt_no,state,requested_by,resend_reason) VALUES (?,'email',5,'pending',?,'secret-proof')")
                .params(id, admin.account().id())
                .update();
        var page = query(admin, path + "?page_size=4", 200);
        assertThat(page.path("total").asInt()).isEqualTo(6);
        assertThat(page.path("has_next").asBoolean()).isTrue();
        assertThat(page.at("/items/0/error_code").asString()).isEqualTo("TIMEOUT");
        assertThat(page.at("/items/1/error_code").isMissingNode()).isTrue();
        assertThat(page.at("/items/3/attempt_no").asInt()).isEqualTo(4);
        var last = query(admin, path + "?page_size=4&page=2", 200);
        assertThat(last.at("/items/0/requested_by").asString())
                .isEqualTo(admin.account().id().toString());
        assertThat(last.at("/items/0/attempted_at").isMissingNode()).isTrue();
        assertThat(last.at("/items/1/channel").asString()).isEqualTo("sms");
    }

    private void finish(UUID id, int attempt, boolean sent) throws Exception {
        try (var worker = database.openConnection(RoleDatabase.Role.WORKER);
                var update =
                        worker.prepareStatement(
                                """
                        UPDATE delivery_attempt SET state=?,attempted_at=now(),error_code=?
                        WHERE event_id=? AND channel='email' AND attempt_no=?
                        """)) {
            update.setString(1, sent ? "sent" : "failed");
            update.setString(2, sent ? null : attempt == 1 ? "TIMEOUT" : "private@example.invalid");
            update.setObject(3, id);
            update.setInt(4, attempt);
            assertThat(update.executeUpdate()).isOne();
        }
    }

    private void exhaust(UUID id) throws Exception {
        for (int i = 1; i <= 4; i++) {
            jdbc.sql(
                            "INSERT INTO delivery_attempt(event_id,channel,attempt_no,state) VALUES (?,'email',?,'pending')")
                    .params(id, i)
                    .update();
            finish(id, i, false);
        }
    }

    private MockHttpServletRequestBuilder resend(
            SessionGrant actor, UUID event, UUID key, String body) throws Exception {
        String csrf = query(actor, "/sessions/csrf", 200).path("csrf_token").asString();
        return post(ROOT + INBOX + "/" + event + "/redeliveries")
                .cookie(cookie(actor))
                .header("Origin", "https://localhost")
                .header("X-CSRF-Token", csrf)
                .header("Idempotency-Key", key.toString())
                .contentType(MediaType.APPLICATION_JSON)
                .content(body);
    }

    @Test
    void resendRequiresAdminValidInputAndExhaustedChannel() throws Exception {
        UUID event = event(other, "2025-01-01"), key = UUID.randomUUID();
        String guest = CsrfTokens.newGuestToken();
        String token = context.getBean(CsrfTokens.class).issue(CsrfTokens.guestBinding(guest));
        call(
                post(ROOT + INBOX + "/" + event + "/redeliveries")
                        .cookie(new Cookie(CsrfTokens.GUEST_COOKIE, guest))
                        .header("Origin", "https://localhost")
                        .header("X-CSRF-Token", token)
                        .header("Idempotency-Key", key.toString())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(RESEND),
                401);
        call(resend(other, event, key, RESEND), 403);
        call(resend(admin, event, key, RESEND).header("X-CSRF-Token", "wrong"), 403);
        call(resend(admin, UUID.randomUUID(), key, RESEND), 404);
        for (String body :
                new String[] {
                    RESEND.replace("4", "3"),
                    RESEND.replace("4", "32767"),
                    RESEND.replace("4", "4.1"),
                    RESEND.replace("4", "\"4\""),
                    RESEND.replace("secret-proof", " 　"),
                    RESEND.replace("secret-proof", "x".repeat(2001)),
                    RESEND.replace("email", "x".repeat(201)),
                    RESEND.replace("email", ""),
                    RESEND.replace("}", ",\"requested_by\":false}"),
                    "{}"
                }) call(resend(admin, event, key, body), 400);
        call(resend(admin, event, key, RESEND), 409);
        exhaust(event);
        call(resend(admin, event, key, RESEND.replace("email", "sms")), 409);
        assertThat(query(admin, INBOX + "/" + event + "/attempts", 200).path("total").asInt())
                .isEqualTo(4);
    }

    @Test
    void resendRecordsReasonOnceAndReplaysReceiptEvenAfterSuccess() throws Exception {
        UUID id = event(other, "2025-01-01"), key = UUID.randomUUID(), trace = UUID.randomUUID();
        exhaust(id);
        var response =
                mvc.perform(
                                resend(admin, id, key, RESEND)
                                        .secure(true)
                                        .header("X-Request-Id", trace.toString()))
                        .andExpect(status().isAccepted())
                        .andExpect(
                                header().string(
                                                "Location",
                                                "/api/v1/notifications/" + id + "/attempts"))
                        .andExpect(header().string("Retry-After", "1"))
                        .andExpect(header().string("Cache-Control", "no-store"))
                        .andReturn()
                        .getResponse();
        var body = mapper.readTree(response.getContentAsByteArray());
        assertThat(body.size()).isEqualTo(6);
        assertThat(body.path("request_id").asString()).isEqualTo(trace.toString());
        assertThat(body.path("event_id").asString()).isEqualTo(id.toString());
        assertThat(body.path("channel").asString()).isEqualTo("email");
        assertThat(body.path("attempt_no").asInt()).isEqualTo(5);
        assertThat(body.path("state").asString()).isEqualTo("pending");
        assertThat(
                        jdbc.sql(
                                        "SELECT resend_reason FROM delivery_attempt WHERE event_id=? AND requested_by=? AND attempt_no=5")
                                .params(id, admin.account().id())
                                .query(String.class)
                                .single())
                .isEqualTo("secret-proof");
        String sixth = RESEND.replace("4", "5");
        call(resend(admin, id, UUID.randomUUID(), sixth), 409);
        call(resend(admin, id, key, RESEND.replace("secret-proof", "changed")), 409);
        finish(id, 5, true);
        var replay = call(resend(admin, id, key, RESEND), 202);
        assertThat(replay.path("attempt_no").asInt()).isEqualTo(5);
        assertThat(replay.path("request_id").asString()).isNotEqualTo(trace.toString());
        call(resend(admin, id, UUID.randomUUID(), sixth), 409);
        var log = query(admin, LOGS + "?object_id=" + id, 200);
        assertThat(log.path("total").asInt()).isOne();
        assertThat(log.at("/items/0/related_request_id").asString()).isEqualTo(trace.toString());
        assertThat(query(admin, INBOX + "/" + id + "/attempts", 200).path("total").asInt())
                .isEqualTo(5);
    }

    @Test
    void concurrentAdminsQueueOnlyOneAttemptAndNeedFreshNumberAfterFailure() throws Exception {
        UUID id = event(other, "2025-01-01");
        exhaust(id);
        var second = login("admin");
        var start = new CyclicBarrier(2);
        try (var pool = Executors.newFixedThreadPool(2)) {
            var a = pool.submit(() -> compete(admin, id, start));
            var b = pool.submit(() -> compete(second, id, start));
            assertThat(java.util.List.of(a.get(15, TimeUnit.SECONDS), b.get(15, TimeUnit.SECONDS)))
                    .containsExactlyInAnyOrder(202, 409);
        }
        finish(id, 5, false);
        call(resend(admin, id, UUID.randomUUID(), RESEND), 409);
        assertThat(
                        call(resend(admin, id, UUID.randomUUID(), RESEND.replace("4", "5")), 202)
                                .path("attempt_no")
                                .asInt())
                .isEqualTo(6);
        assertThat(query(admin, INBOX + "/" + id + "/attempts", 200).path("total").asInt())
                .isEqualTo(6);
    }

    @Test
    void rollbackRemovesAttemptLogAndReceiptAndRevocationPreventsReplay() throws Exception {
        var actor = login("admin");
        UUID event = event(other, "2025-01-01"), key = UUID.randomUUID();
        exhaust(event);
        var service = context.getBean(ResendNotice.class);
        var request =
                new RequestContext(
                        UUID.randomUUID(),
                        "1.0",
                        Optional.of(new Operator.Human(actor.account().id())));
        var content = context.getBean(RequestFingerprint.class).json(mapper.readTree(RESEND));
        var tx = new TransactionTemplate(context.getBean(PlatformTransactionManager.class));
        tx.executeWithoutResult(
                status -> {
                    assertThat(
                                    service.execute(
                                            request,
                                            event,
                                            key,
                                            content,
                                            "email",
                                            4,
                                            "secret-proof"))
                            .isEqualTo(5);
                    status.setRollbackOnly();
                });
        assertThat(query(admin, INBOX + "/" + event + "/attempts", 200).path("total").asInt())
                .isEqualTo(4);
        assertThat(query(admin, LOGS + "?object_id=" + event, 200).path("total").asInt()).isZero();
        assertThat(
                        jdbc.sql("SELECT count(*) FROM request_receipt WHERE request_key=?")
                                .param(key)
                                .query(Integer.class)
                                .single())
                .isZero();
        call(resend(actor, event, key, RESEND), 202);
        jdbc.sql("UPDATE user_account SET roles='{researcher}' WHERE id=?")
                .param(actor.account().id())
                .update();
        // 即使请求在角色变更前已通过网站入口，重放回执前仍需检查数据库里的权限。
        assertThatThrownBy(
                        () ->
                                service.execute(
                                        request, event, key, content, "email", 4, "secret-proof"))
                .isInstanceOf(ResendNotice.Forbidden.class);
    }

    private int compete(SessionGrant actor, UUID event, CyclicBarrier start) throws Exception {
        var request = resend(actor, event, UUID.randomUUID(), RESEND).secure(true);
        start.await(10, TimeUnit.SECONDS);
        return mvc.perform(request).andReturn().getResponse().getStatus();
    }
}
