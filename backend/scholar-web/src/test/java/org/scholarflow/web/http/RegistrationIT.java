package org.scholarflow.web.http;

import static org.assertj.core.api.Assertions.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

import jakarta.servlet.http.Cookie;
import java.nio.file.Path;
import java.util.UUID;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Supplier;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.scholarflow.auth.api.Accounts;
import org.scholarflow.auth.api.ResearcherProfile;
import org.scholarflow.auth.api.SessionGrant;
import org.scholarflow.auth.api.Sessions;
import org.scholarflow.common.testing.RoleDatabase;
import org.scholarflow.web.WebApplication;
import org.scholarflow.web.application.RequestFingerprint;
import org.scholarflow.web.application.WriteReceipts;
import org.scholarflow.web.security.CsrfTokens;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.context.WebApplicationContext;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

/** AUTH-04，T-31、T-35。使用网站数据库角色，通过 HTTP 接口取得匿名防伪上下文。 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class RegistrationIT {
    private static final String ROOT = "https://localhost:443/api/v1";
    private final RoleDatabase database = new RoleDatabase();
    private ConfigurableApplicationContext context;
    private MockMvc mvc;
    private JdbcClient jdbc;
    private ObjectMapper mapper;
    private Accounts accounts;

    @BeforeAll
    void start(@TempDir Path storage) throws Exception {
        context = database.start(WebApplication.class, storage, RoleDatabase.Role.WEB);
        mvc =
                MockMvcBuilders.webAppContextSetup((WebApplicationContext) context)
                        .alwaysDo(OperationEvidence::capture)
                        .addFilters(context.getBean(ApiFilter.class))
                        .build();
        jdbc = context.getBean(JdbcClient.class);
        mapper = context.getBean(ObjectMapper.class);
        accounts = context.getBean(Accounts.class);
    }

    @AfterAll
    void stop() {
        try (database) {
            if (context != null) context.close();
        }
    }

    private record Visitor(Cookie cookie, String csrf) {
        @Override
        public String toString() {
            return "Visitor[redacted]";
        }
    }

    private Visitor visitor() throws Exception {
        var response =
                mvc.perform(get(ROOT + "/sessions/csrf").secure(true))
                        .andExpect(status().isOk())
                        .andReturn()
                        .getResponse();
        return new Visitor(
                response.getCookie(CsrfTokens.GUEST_COOKIE),
                mapper.readTree(response.getContentAsByteArray()).get("csrf_token").asString());
    }

    private ObjectNode body(String name) {
        return mapper.createObjectNode()
                .put("login_name", name)
                .put("password", UUID.randomUUID().toString());
    }

    private MockHttpServletRequestBuilder request(Visitor visitor, ObjectNode body) {
        return post(ROOT + "/registrations")
                .secure(true)
                .header("Origin", "https://localhost")
                .cookie(visitor.cookie())
                .contentType(MediaType.APPLICATION_JSON)
                .content(mapper.writeValueAsBytes(body));
    }

    private ResultActions register(Visitor visitor, UUID key, ObjectNode body) throws Exception {
        return mvc.perform(
                request(visitor, body)
                        .header("X-CSRF-Token", visitor.csrf())
                        .header("Idempotency-Key", key.toString()));
    }

    private int count(String query, Object value) {
        return jdbc.sql(query).param(value).query(Integer.class).single();
    }

    private void noReceipt(UUID key) {
        assertThat(count("SELECT count(*) FROM request_receipt WHERE request_key=?", key)).isZero();
    }

    @Test
    void registersOnlyResearcherAndRestoresFirstSession() throws Exception {
        var guest = visitor();
        var key = UUID.randomUUID();
        var input =
                body("  Sample_01 ")
                        .put("display_name", "同名学者")
                        .put("email", "sample@example.org")
                        .put("institution_name", "示例大学")
                        .put("remember_me", true);
        var result =
                register(guest, key, input)
                        .andExpect(status().isCreated())
                        .andExpect(header().string("Location", "/api/v1/sessions/current"))
                        .andExpect(header().string("Cache-Control", "no-store"))
                        .andExpect(jsonPath("$.schema_version").value("1.0"))
                        .andExpect(jsonPath("$.expires_at").isString())
                        .andExpect(jsonPath("$.account.login_name").value("sample_01"))
                        .andExpect(jsonPath("$.account.roles.length()").value(1))
                        .andExpect(jsonPath("$.account.roles[0]").value("researcher"))
                        .andExpect(jsonPath("$.account.managed_portal_id").doesNotExist())
                        .andExpect(cookie().maxAge(CsrfTokens.GUEST_COOKIE, 0))
                        .andExpect(cookie().maxAge(CsrfTokens.SESSION_COOKIE, 2592000))
                        .andReturn()
                        .getResponse();
        var response = mapper.readTree(result.getContentAsByteArray());
        assertThat(response.get("request_id").asString())
                .isEqualTo(result.getHeader("X-Request-Id"));
        var session = result.getCookie(CsrfTokens.SESSION_COOKIE);
        assertThat(session.getSecure() && session.isHttpOnly()).isTrue();
        assertThat(session.getAttribute("SameSite")).isEqualTo("Lax");
        assertThat(session.getPath()).isEqualTo("/");
        assertThat(session.getDomain()).isNull();
        var password = input.get("password").asString();
        var owner = accounts.verify("sample_01", password).orElseThrow();
        assertThat(owner.displayName()).isEqualTo("同名学者");
        assertThat(response.get("account").get("account_id").asString())
                .isEqualTo(owner.id().toString());
        assertThat(
                        count(
                                """
                SELECT count(*) FROM user_account
                WHERE id=? AND email='sample@example.org' AND institution_name='示例大学'
                """,
                                owner.id()))
                .isOne();
        assertThat(count("SELECT count(*) FROM scholar_portal WHERE owner_id=?", owner.id()))
                .isZero();
        mvc.perform(get(ROOT + "/sessions/current").secure(true).cookie(session))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.account.account_id").value(owner.id().toString()))
                .andExpect(jsonPath("$.account.managed_portal_id").doesNotExist());
        var receipt =
                jdbc.sql(
                                """
                SELECT row_to_json(r)::text FROM request_receipt r
                WHERE operation='register' AND request_key=? AND principal LIKE 'guest:%'
                    AND result_code=201 AND result_ref=? AND request_id=? AND completed_at IS NOT NULL
                """)
                        .params(
                                key,
                                owner.id().toString(),
                                UUID.fromString(result.getHeader("X-Request-Id")))
                        .query(String.class)
                        .single();
        for (String text : new String[] {receipt, result.getContentAsString()}) {
            assertThat(text)
                    .doesNotContain(
                            "password",
                            password,
                            "sample@example.org",
                            session.getValue(),
                            guest.cookie().getValue(),
                            guest.csrf());
        }
    }

    @Test
    void lostResponseOrChangedInputCannotCreateASecondSession() throws Exception {
        var guest = visitor();
        var key = UUID.randomUUID();
        var input = body("lost_response").put("password", "😀".repeat(12));
        register(guest, key, input)
                .andExpect(status().isCreated())
                .andExpect(cookie().maxAge(CsrfTokens.SESSION_COOKIE, 604800));
        register(guest, key, input)
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("CONFLICT"))
                .andExpect(
                        jsonPath("$.message").value(org.hamcrest.Matchers.containsString("注册已完成")))
                .andExpect(header().doesNotExist("Set-Cookie"));
        register(guest, key, input.deepCopy().put("password", UUID.randomUUID().toString()))
                .andExpect(status().isConflict())
                .andExpect(
                        jsonPath("$.message").value(org.hamcrest.Matchers.containsString("内容不一致")))
                .andExpect(header().doesNotExist("Set-Cookie"));
        var other = body("other_name");
        register(guest, key, other)
                .andExpect(status().isConflict())
                .andExpect(header().doesNotExist("Set-Cookie"));
        assertThat(accounts.findByLoginName("other_name")).isEmpty();
        var owner = accounts.findByLoginName("lost_response").orElseThrow();
        assertThat(owner.displayName()).isEqualTo("lost_response");
        assertThat(count("SELECT count(*) FROM access_session WHERE account_id=?", owner.id()))
                .isOne();
        assertThat(count("SELECT count(*) FROM request_receipt WHERE request_key=?", key)).isOne();
        register(visitor(), key, other).andExpect(status().isCreated());
    }

    @Test
    void duplicateNamesAcrossVisitorsDoNotReplaceTheFirstCredential() throws Exception {
        var input = body("taken_name");
        register(visitor(), UUID.randomUUID(), input).andExpect(status().isCreated());
        var key = UUID.randomUUID();
        register(visitor(), key, body(" TAKEN_Name "))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("CONFLICT"))
                .andExpect(header().doesNotExist("Set-Cookie"));
        noReceipt(key);
        assertThat(accounts.verify("taken_name", input.get("password").asString())).isPresent();
    }

    @Test
    void rejectsCrossVisitorCsrfAndMissingKeyBeforeWriting() throws Exception {
        var first = visitor();
        var second = visitor();
        var input = body("untrusted_user");
        UUID key = UUID.randomUUID();
        mvc.perform(request(first, input).header("Idempotency-Key", key.toString()))
                .andExpect(status().isForbidden());
        mvc.perform(
                        request(first, input)
                                .header("Idempotency-Key", key.toString())
                                .header("X-CSRF-Token", second.csrf()))
                .andExpect(status().isForbidden())
                .andExpect(header().doesNotExist("Set-Cookie"));
        mvc.perform(request(first, input).header("X-CSRF-Token", first.csrf()))
                .andExpect(status().isBadRequest());
        noReceipt(key);
        assertThat(accounts.findByLoginName("untrusted_user")).isEmpty();
    }

    @ParameterizedTest
    @ValueSource(
            strings = {
                "{\"roles\":[\"admin\"]}",
                "{\"role\":\"admin\"}",
                "{\"managed_portal_id\":\"00000000-0000-4000-8000-000000000001\"}",
                "{\"portal_id\":\"00000000-0000-4000-8000-000000000001\"}",
                "{\"display_name\":\"  \"}",
                "{\"display_name\":null}",
                "{\"email\":\"\"}",
                "{\"email\":\"bad-address\"}",
                "{\"email\":null}",
                "{\"institution_name\":null}",
                "{\"institution_name\":\"  \"}",
                "{\"remember_me\":null}",
                "{\"remember_me\":\"true\"}",
                "{\"password\":null}",
                "{\"login_name\":null}",
                "{\"login_name\":\"abc\"}",
                "{\"login_name\":\"abc中文\"}"
            })
    void invalidOrPrivilegedFieldsLeaveNoAccountOrReceipt(String fields) throws Exception {
        var input = body("invalid_input");
        input.setAll((ObjectNode) mapper.readTree(fields));
        UUID key = UUID.randomUUID();
        register(visitor(), key, input)
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("INVALID_INPUT"))
                .andExpect(header().doesNotExist("Set-Cookie"));
        noReceipt(key);
        assertThat(accounts.findByLoginName("invalid_input")).isEmpty();
    }

    @Test
    void usesCodePointsForPasswordsAndOptionalText() throws Exception {
        var guest = visitor();
        var key = UUID.randomUUID();
        var input = body("unicode_user");
        for (int length : new int[] {11, 129}) {
            register(guest, key, input.put("password", "😀".repeat(length)))
                    .andExpect(status().isBadRequest());
        }
        noReceipt(key);
        register(
                        guest,
                        key,
                        input.put("password", "😀".repeat(128))
                                .put("display_name", "😀".repeat(80))
                                .put("institution_name", "😀".repeat(200)))
                .andExpect(status().isCreated());
        assertThat(accounts.verify("unicode_user", "😀".repeat(128))).isPresent();
    }

    @Test
    void concurrentRegistrationsWithOneKeyOnlyCreateOneAccount() throws Exception {
        var guest = visitor();
        UUID key = UUID.randomUUID();
        var ready = new CyclicBarrier(2);
        Callable<Integer> submit =
                () -> {
                    var input = body("parallel_" + UUID.randomUUID().toString().substring(0, 8));
                    ready.await(10, TimeUnit.SECONDS);
                    return register(guest, key, input).andReturn().getResponse().getStatus();
                };
        try (var pool = Executors.newVirtualThreadPerTaskExecutor()) {
            var first = pool.submit(submit);
            var second = pool.submit(submit);
            assertThat(
                            java.util.List.of(
                                    first.get(15, TimeUnit.SECONDS),
                                    second.get(15, TimeUnit.SECONDS)))
                    .containsExactlyInAnyOrder(201, 409);
        }
        assertThat(count("SELECT count(*) FROM user_account WHERE login_name LIKE ?", "parallel_%"))
                .isOne();
        assertThat(count("SELECT count(*) FROM request_receipt WHERE request_key=?", key)).isOne();
    }

    @Test
    void failedRegistrationRollsBackAccountCredentialSessionAndReceipt() {
        var service = context.getBean(WriteReceipts.class);
        var sessions = context.getBean(Sessions.class);
        var key = UUID.randomUUID();
        var guest = new WriteReceipts.Guest(UUID.randomUUID());
        var accountId = new AtomicReference<UUID>();
        var input = body("rollback_user");
        var content = context.getBean(RequestFingerprint.class).json(input);
        Supplier<SessionGrant> create =
                () ->
                        sessions.register(
                                "rollback_user",
                                input.get("password").asString(),
                                new ResearcherProfile(null, null, null),
                                false);
        Supplier<SessionGrant> failAfterInsert =
                () -> {
                    var grant = create.get();
                    accountId.set(grant.account().id());
                    assertThat(sessions.resolve(grant.token())).isPresent();
                    throw new IllegalStateException("rollback");
                };
        assertThatThrownBy(
                        () ->
                                service.register(
                                        UUID.randomUUID(), key, guest, content, failAfterInsert))
                .isInstanceOf(IllegalStateException.class)
                .hasMessage("rollback");
        noReceipt(key);
        assertThat(accounts.findByLoginName("rollback_user")).isEmpty();
        assertThat(
                        count(
                                "SELECT count(*) FROM account_credential WHERE account_id=?",
                                accountId.get()))
                .isZero();
        assertThat(count("SELECT count(*) FROM access_session WHERE account_id=?", accountId.get()))
                .isZero();
        var grant = service.register(UUID.randomUUID(), key, guest, content, create);
        assertThat(accounts.findByLoginName("rollback_user")).contains(grant.account());
    }
}
