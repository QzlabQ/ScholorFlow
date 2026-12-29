package org.scholarflow.web.http;

import static org.assertj.core.api.Assertions.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

import jakarta.servlet.http.Cookie;
import java.nio.file.Path;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.*;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.scholarflow.auth.api.Account;
import org.scholarflow.auth.api.AccountProfiles;
import org.scholarflow.auth.api.Accounts;
import org.scholarflow.auth.api.Sessions;
import org.scholarflow.common.testing.RoleDatabase;
import org.scholarflow.web.WebApplication;
import org.scholarflow.web.security.CsrfTokens;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.transaction.IllegalTransactionStateException;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.context.WebApplicationContext;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

/** AUTH-05，T-33、T-35、T-36。真实会话、受限网站角色及 PostgreSQL 触发器。 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class ProfileIT {
    private static final String ME = "https://localhost:443/api/v1/accounts/me";
    private final RoleDatabase db = new RoleDatabase();
    private ConfigurableApplicationContext app;
    private Accounts accounts;
    private Sessions sessions;
    private JdbcClient jdbc;
    private MockMvc mvc;
    private ObjectMapper mapper;
    private Account owner;
    private String password;
    private Cookie device;

    @BeforeAll
    void start(@TempDir Path storage) throws Exception {
        app = db.start(WebApplication.class, storage, RoleDatabase.Role.WEB);
        accounts = app.getBean(Accounts.class);
        sessions = app.getBean(Sessions.class);
        jdbc = app.getBean(JdbcClient.class);
        mapper = app.getBean(ObjectMapper.class);
        mvc =
                MockMvcBuilders.webAppContextSetup((WebApplicationContext) app)
                        .alwaysDo(OperationEvidence::capture)
                        .addFilters(app.getBean(ApiFilter.class))
                        .build();
    }

    @AfterAll
    void stop() {
        try (db) {
            if (app != null) app.close();
        }
    }

    @BeforeEach
    void createAccount() {
        password = UUID.randomUUID().toString();
        owner =
                accounts.createResearcher(
                        "profile_"
                                + UUID.randomUUID().toString().substring(0, 12).replace("-", "_"),
                        password);
        device = login(owner, password);
    }

    private Cookie login(Account user, String value) {
        return new Cookie(
                CsrfTokens.SESSION_COOKIE, sessions.login(user.loginName(), value, false).token());
    }

    private String csrf(Cookie cookie) throws Exception {
        return json(mvc.perform(
                                get("https://localhost:443/api/v1/sessions/csrf")
                                        .secure(true)
                                        .cookie(cookie))
                        .andExpect(status().isOk()))
                .get("csrf_token")
                .asString();
    }

    private JsonNode json(ResultActions action) throws Exception {
        var response = action.andReturn().getResponse();
        JsonNode body = mapper.readTree(response.getContentAsByteArray());
        assertThat(body.get("request_id").asString()).isEqualTo(response.getHeader("X-Request-Id"));
        assertThat(body.get("schema_version").asString()).isEqualTo("1.0");
        return body;
    }

    private JsonNode profile(Cookie cookie) throws Exception {
        return json(mvc.perform(get(ME).secure(true).cookie(cookie))
                        .andExpect(status().isOk())
                        .andExpect(header().string("Cache-Control", "no-store")))
                .get("account");
    }

    private ResultActions write(MockHttpServletRequestBuilder request, ObjectNode input, UUID key)
            throws Exception {
        return mvc.perform(
                request.secure(true)
                        .cookie(device)
                        .header("Origin", "https://localhost")
                        .header("X-CSRF-Token", csrf(device))
                        .header("Idempotency-Key", key.toString())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(mapper.writeValueAsBytes(input)));
    }

    private ObjectNode edit(long version) {
        return mapper.createObjectNode().put("expected_version", version);
    }

    private ObjectNode change(long version, String current, String replacement) {
        return edit(version).put("current_password", current).put("new_password", replacement);
    }

    private int count(String sql, UUID value) {
        return jdbc.sql(sql).param(value).query(Integer.class).single();
    }

    private String receipt(UUID key) {
        return jdbc.sql("SELECT row_to_json(r)::text FROM request_receipt r WHERE request_key=?")
                .param(key)
                .query(String.class)
                .single();
    }

    @Test
    void readsAndEditsOnlySelfWithoutChangingAttribution() throws Exception {
        var portal = seedWork();
        var original = profile(device);
        assertThat(original.get("account_id").asString()).isEqualTo(owner.id().toString());
        assertThat(original.get("managed_portal_id").asString()).isEqualTo(portal.toString());
        assertThat(original.get("display_name").asString()).isEqualTo(owner.loginName());
        assertThat(original.get("enabled").asBoolean()).isTrue();
        assertThat(original.has("email") || original.has("institution_name")).isFalse();
        assertThat(original.toString())
                .doesNotContain("password", "credential", "token", device.getValue());
        var key = UUID.randomUUID();
        var input =
                edit(1).put("display_name", "个人昵称")
                        .put("email", "private@example.org")
                        .put("institution_name", "自述单位");
        var saved = json(write(patch(ME), input, key).andExpect(status().isOk())).get("account");
        assertThat(saved.get("display_name").asString()).isEqualTo("个人昵称");
        assertThat(saved.get("email").asString()).isEqualTo("private@example.org");
        assertThat(saved.get("institution_name").asString()).isEqualTo("自述单位");
        assertThat(saved.get("version").intValue()).isEqualTo(2);
        assertThat(saved.get("roles")).isEqualTo(original.get("roles"));
        assertThat(saved.get("managed_portal_id")).isEqualTo(original.get("managed_portal_id"));
        assertThat(profile(device)).isEqualTo(saved);
        assertThat(
                        count(
                                """
                SELECT count(*) FROM scholar_portal p
                JOIN scholar s ON s.id=p.scholar_id
                JOIN contribution c ON c.scholar_id=s.id
                JOIN contribution_institution ci ON ci.contribution_id=c.id
                JOIN institution i ON i.id=ci.institution_id
                WHERE p.owner_id=? AND s.name='学者姓名' AND c.raw_name='原始署名'
                  AND c.confirmed AND c.position_no=1 AND i.name='署名单位'
                """,
                                owner.id()))
                .isOne();
        assertThat(receipt(key))
                .doesNotContain("个人昵称", "private@example.org", "自述单位", device.getValue());
        assertThat(
                        jdbc.sql(
                                        "SELECT row_to_json(a)::text FROM audit_log a WHERE object_id=? AND operator_id=?")
                                .params(owner.id(), owner.id())
                                .query(String.class)
                                .single())
                .contains("updateProfile")
                .doesNotContain("个人昵称", "private@example.org", "自述单位");
    }

    @Test
    void omissionKeepsValuesAndNullClearsThem() throws Exception {
        write(
                        patch(ME),
                        edit(1).put("display_name", "😀".repeat(80))
                                .put("email", "private@example.org")
                                .put("institution_name", "😀".repeat(200)),
                        UUID.randomUUID())
                .andExpect(status().isOk());
        write(patch(ME), edit(2).putNull("email"), UUID.randomUUID()).andExpect(status().isOk());
        var partial = profile(device);
        assertThat(partial.has("email")).isFalse();
        assertThat(partial.get("display_name").asString()).isEqualTo("😀".repeat(80));
        assertThat(partial.get("institution_name").asString()).isEqualTo("😀".repeat(200));
        write(
                        patch(ME),
                        edit(3).putNull("display_name").putNull("institution_name"),
                        UUID.randomUUID())
                .andExpect(status().isOk());
        var cleared = profile(device);
        assertThat(cleared.get("display_name").asString()).isEqualTo(owner.loginName());
        assertThat(cleared.has("institution_name")).isFalse();
    }

    @Test
    void replaysOriginalResultWithFreshRequestIdAndRejectsStaleOrDifferentInput() throws Exception {
        var key = UUID.randomUUID();
        var input = edit(1).put("display_name", "首次昵称");
        var first = json(write(patch(ME), input, key).andExpect(status().isOk()));
        write(patch(ME), edit(1).put("display_name", "旧版本"), UUID.randomUUID())
                .andExpect(status().isConflict());
        write(patch(ME), edit(2).put("display_name", "当前昵称"), UUID.randomUUID())
                .andExpect(status().isOk());
        var replay = json(write(patch(ME), input, key).andExpect(status().isOk()));
        assertThat(replay.get("request_id")).isNotEqualTo(first.get("request_id"));
        assertThat(replay.get("account")).isEqualTo(first.get("account"));
        write(patch(ME), input.putNull("email"), key).andExpect(status().isConflict());
        assertThat(profile(device).get("display_name").asString()).isEqualTo("当前昵称");
        assertThat(count("SELECT count(*) FROM audit_log WHERE object_id=?", owner.id()))
                .isEqualTo(2);
    }

    @Test
    void rejectsAnonymousAndCrossDeviceWrites() throws Exception {
        mvc.perform(get(ME)).andExpect(status().isUnauthorized());
        mvc.perform(patch(ME)).andExpect(status().isUnauthorized());
        mvc.perform(put(ME + "/password")).andExpect(status().isUnauthorized());
        var second = login(owner, password);
        mvc.perform(
                        patch(ME)
                                .secure(true)
                                .cookie(device)
                                .header("Origin", "https://localhost")
                                .header("X-CSRF-Token", csrf(second))
                                .header("Idempotency-Key", UUID.randomUUID().toString())
                                .contentType(MediaType.APPLICATION_JSON)
                                .content("{\"expected_version\":1,\"email\":null}"))
                .andExpect(status().isForbidden());
        mvc.perform(
                        put(ME + "/password")
                                .secure(true)
                                .cookie(device)
                                .header("Origin", "https://localhost")
                                .header("X-CSRF-Token", csrf(device))
                                .contentType(MediaType.APPLICATION_JSON)
                                .content(
                                        mapper.writeValueAsBytes(
                                                change(1, password, UUID.randomUUID().toString()))))
                .andExpect(status().isBadRequest());
        assertThat(profile(device).get("version").intValue()).isOne();
    }

    @ParameterizedTest
    @ValueSource(
            strings = {
                "{\"roles\":[\"admin\"]}",
                "{\"enabled\":false}",
                "{\"managed_portal_id\":null}",
                "{\"login_name\":\"other\"}",
                "{\"account_id\":null}",
                "{\"display_name\":\" \"}",
                "{\"email\":\"\"}",
                "{\"email\":\"invalid\"}",
                "{\"institution_name\":123}",
                "{\"display_name\":true}",
                "{\"display_name\":\"ignored\",\"expected_version\":0}",
                "{\"display_name\":null,\"expected_version\":\"1\"}",
                "{}"
            })
    void rejectsForbiddenOrInvalidFields(String fields) throws Exception {
        var before = profile(device);
        var input = edit(1);
        input.setAll((ObjectNode) mapper.readTree(fields));
        var key = UUID.randomUUID();
        write(patch(ME), input, key)
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("INVALID_INPUT"));
        assertThat(profile(device)).isEqualTo(before);
        assertThat(count("SELECT count(*) FROM request_receipt WHERE request_key=?", key)).isZero();
    }

    @Test
    void identicalRequestKeysAreScopedToTheCurrentAccount() throws Exception {
        var key = UUID.randomUUID();
        var input = edit(1).put("display_name", "昵称");
        var first = json(write(patch(ME), input, key).andExpect(status().isOk()));
        String otherPassword = UUID.randomUUID().toString();
        var other = accounts.createResearcher("another_researcher", otherPassword);
        device = login(other, otherPassword);
        var second = json(write(patch(ME), input, key).andExpect(status().isOk()));
        assertThat(first.at("/account/account_id").asString()).isEqualTo(owner.id().toString());
        assertThat(second.at("/account/account_id").asString()).isEqualTo(other.id().toString());
        assertThat(count("SELECT count(*) FROM request_receipt WHERE request_key=?", key))
                .isEqualTo(2);
    }

    @Test
    void refusesInvalidPasswordOrMissingVersionWithoutWriting() throws Exception {
        var key = UUID.randomUUID();
        var input = change(1, password, UUID.randomUUID().toString());
        write(put(ME + "/password"), input.deepCopy().putNull("current_password"), key)
                .andExpect(status().isBadRequest());
        write(
                        put(ME + "/password"),
                        input.deepCopy().put("current_password", "😀".repeat(1025)),
                        key)
                .andExpect(status().isBadRequest());
        write(put(ME + "/password"), input.deepCopy().putNull("new_password"), key)
                .andExpect(status().isBadRequest());
        input.remove("expected_version");
        write(put(ME + "/password"), input, key).andExpect(status().isBadRequest());
        write(patch(ME), mapper.createObjectNode().put("display_name", "改名"), key)
                .andExpect(status().isBadRequest());
        assertThat(count("SELECT count(*) FROM request_receipt WHERE request_key=?", key)).isZero();
        assertThat(profile(device).get("version").intValue()).isOne();
    }

    @Test
    void oneWriterWinsAVersionRace() throws Exception {
        var ready = new CyclicBarrier(2);
        Callable<Integer> update =
                () -> {
                    ready.await(10, TimeUnit.SECONDS);
                    return write(
                                    patch(ME),
                                    edit(1).put("display_name", UUID.randomUUID().toString()),
                                    UUID.randomUUID())
                            .andReturn()
                            .getResponse()
                            .getStatus();
                };
        try (var pool = Executors.newVirtualThreadPerTaskExecutor()) {
            var a = pool.submit(update);
            var b = pool.submit(update);
            assertThat(List.of(a.get(15, TimeUnit.SECONDS), b.get(15, TimeUnit.SECONDS)))
                    .containsExactlyInAnyOrder(200, 409);
        }
        assertThat(profile(device).get("version").intValue()).isEqualTo(2);
    }

    @Test
    void passwordPreparationCannotRunInsideTheWriteTransaction() {
        var profiles = app.getBean(AccountProfiles.class);
        var session = sessions.resolve(device.getValue()).orElseThrow();
        var tx = new TransactionTemplate(app.getBean(PlatformTransactionManager.class));
        String next = UUID.randomUUID().toString();
        assertThatThrownBy(
                        () ->
                                tx.execute(
                                        status ->
                                                profiles.preparePassword(session, password, next)))
                .isInstanceOf(IllegalTransactionStateException.class);
        var prepared = profiles.preparePassword(session, password, next);
        assertThatThrownBy(() -> profiles.changePassword(session, prepared))
                .isInstanceOf(IllegalTransactionStateException.class);
    }

    @Test
    void rejectsUnchangedPasswordWithoutRevokingSessionsOrConsumingKey() throws Exception {
        var key = UUID.randomUUID();
        write(put(ME + "/password"), change(1, password, password), key)
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("INVALID_INPUT"))
                .andExpect(jsonPath("$.message").value("新密码不能与原密码相同"))
                .andExpect(header().doesNotExist("Set-Cookie"));
        assertThat(profile(device).get("version").intValue()).isOne();
        assertThat(count("SELECT count(*) FROM request_receipt WHERE request_key=?", key)).isZero();
        assertThat(count("SELECT count(*) FROM audit_log WHERE object_id=?", owner.id())).isZero();
        write(put(ME + "/password"), change(1, password, UUID.randomUUID().toString()), key)
                .andExpect(status().isOk());
    }

    @Test
    void limitsWrongCurrentPasswordsAcrossDevicesButNotOtherAccounts() throws Exception {
        String next = UUID.randomUUID().toString();
        for (int i = 0; i < 5; i++) {
            write(put(ME + "/password"), change(1, "wrong", next), UUID.randomUUID())
                    .andExpect(status().isUnauthorized());
        }
        device = login(owner, password);
        var key = UUID.randomUUID();
        var limited =
                write(put(ME + "/password"), change(1, password, next), key)
                        .andExpect(status().isTooManyRequests())
                        .andExpect(jsonPath("$.code").value("RATE_LIMITED"))
                        .andExpect(header().doesNotExist("Set-Cookie"))
                        .andReturn()
                        .getResponse();
        assertThat(Integer.parseInt(limited.getHeader("Retry-After"))).isBetween(1, 900);
        assertThat(count("SELECT count(*) FROM request_receipt WHERE request_key=?", key)).isZero();
        assertThat(profile(device).get("version").intValue()).isOne();
        var other = accounts.createResearcher("separate_limits", password);
        device = login(other, password);
        write(put(ME + "/password"), change(1, password, next), key).andExpect(status().isOk());
    }

    @Test
    void checksOldPasswordAndVersionBeforeRevokingOnlyOwnersSessions() throws Exception {
        var second = login(owner, password);
        var portal = seedWork();
        String otherPassword = UUID.randomUUID().toString();
        var other = accounts.createResearcher("unrelated_owner", otherPassword);
        var unrelated = login(other, otherPassword);
        var key = UUID.randomUUID();
        String next = "😀".repeat(128);
        write(put(ME + "/password"), change(1, "wrong", next), key)
                .andExpect(status().isUnauthorized())
                .andExpect(header().doesNotExist("Set-Cookie"));
        write(put(ME + "/password"), change(2, password, next), key)
                .andExpect(status().isConflict());
        for (int n : new int[] {11, 129})
            write(put(ME + "/password"), change(1, password, "😀".repeat(n)), key)
                    .andExpect(status().isBadRequest());
        assertThat(count("SELECT count(*) FROM request_receipt WHERE request_key=?", key)).isZero();
        assertThat(profile(second).get("version").intValue()).isOne();
        var updated =
                json(
                        write(put(ME + "/password"), change(1, password, next), key)
                                .andExpect(status().isOk())
                                .andExpect(cookie().maxAge(CsrfTokens.SESSION_COOKIE, 0)));
        assertThat(updated.get("account_id").asString()).isEqualTo(owner.id().toString());
        assertThat(updated.get("version").intValue()).isEqualTo(2);
        assertThat(updated.toString()).doesNotContain("password", "hash", "credential", "token");
        for (var old : List.of(device, second))
            mvc.perform(get(ME).cookie(old)).andExpect(status().isUnauthorized());
        assertThat(profile(unrelated).get("account_id").asString())
                .isEqualTo(other.id().toString());
        assertThat(accounts.verify(owner.loginName(), password)).isEmpty();
        device = login(owner, next);
        assertThat(profile(device).get("managed_portal_id").asString())
                .isEqualTo(portal.toString());
        assertThat(
                        count(
                                """
               SELECT count(*) FROM contribution c JOIN scholar_portal p ON p.scholar_id=c.scholar_id
               WHERE p.owner_id=? AND c.raw_name='原始署名' AND c.confirmed
               """,
                                owner.id()))
                .isOne();
        var replay =
                json(
                        write(put(ME + "/password"), change(1, password, next), key)
                                .andExpect(status().isOk()));
        assertThat(replay.get("version").intValue()).isEqualTo(2);
        assertThat(profile(device).get("version").intValue()).isEqualTo(2);
        write(put(ME + "/password"), change(1, password, UUID.randomUUID().toString()), key)
                .andExpect(status().isConflict());
        assertThat(count("SELECT count(*) FROM audit_log WHERE object_id=?", owner.id())).isOne();
        assertThat(receipt(key))
                .doesNotContain(
                        next,
                        password,
                        "password_hash",
                        "current_password",
                        "new_password",
                        device.getValue());
    }

    @Test
    void failedHistoryInsertRollsBackPasswordSessionsAndReceipt() throws Exception {
        jdbc.sql(
                        """
                WITH entry AS (
                    INSERT INTO audit_log(request_id,object_type,object_id,operator_id,action,reason)
                    VALUES(gen_random_uuid(),'user_account',?,?,'fixture','fixture') RETURNING id)
                INSERT INTO update_record(entity_type,entity_id,from_version,to_version,audit_id,reason)
                SELECT 'user_account',?,1,2,id,'fixture' FROM entry
                """)
                .params(owner.id(), owner.id(), owner.id())
                .update();
        var key = UUID.randomUUID();
        write(put(ME + "/password"), change(1, password, UUID.randomUUID().toString()), key)
                .andExpect(status().isInternalServerError())
                .andExpect(jsonPath("$.code").value("AUDIT_WRITE_FAILED"))
                .andExpect(header().doesNotExist("Set-Cookie"));
        assertThat(profile(device).get("version").intValue()).isOne();
        assertThat(accounts.verify(owner.loginName(), password)).isPresent();
        assertThat(count("SELECT count(*) FROM request_receipt WHERE request_key=?", key)).isZero();
    }

    private UUID seedWork() throws Exception {
        var author =
                jdbc.sql("INSERT INTO scholar(name) VALUES ('学者姓名') RETURNING id")
                        .query(UUID.class)
                        .single();
        jdbc.sql(
                        "INSERT INTO data_source(source_name,endpoint,license_note) VALUES(?,'https://example.invalid','test')")
                .param(author.toString())
                .update();
        try (var worker = db.openConnection(RoleDatabase.Role.WORKER);
                var seed = worker.createStatement()) {
            seed.execute(
                    """
                DO $$
                DECLARE author uuid := '%s'; paper_id uuid; org uuid; credit uuid; original uuid;
                BEGIN
                    PERFORM set_config('sf.request_id',gen_random_uuid()::text,true),
                        set_config('sf.system_actor','test',true),set_config('sf.reason','fixture',true);
                    INSERT INTO institution(name) VALUES ('署名单位') RETURNING id INTO org;
                    INSERT INTO source_record(source_id,source_url,collected_at,last_seen_at,license_note,raw_ref,digest)
                    SELECT id,endpoint,now(),now(),'test',source_name,repeat('a',64) FROM data_source WHERE source_name=author::text RETURNING id INTO original;
                    INSERT INTO achievement(type,title,title_normalized,primary_source_id)
                    VALUES ('paper','Paper','paper',original) RETURNING id INTO paper_id;
                    INSERT INTO achievement_source VALUES(original,paper_id);
                    INSERT INTO paper(achievement_id) VALUES(paper_id);
                    INSERT INTO contribution(achievement_id,raw_name,position_no,scholar_id,confirmed)
                    VALUES (paper_id,'原始署名',1,author,true) RETURNING id INTO credit;
                    INSERT INTO contribution_institution VALUES(credit,org);
                END $$;
                """
                            .formatted(author));
        }
        return jdbc.sql("INSERT INTO scholar_portal(scholar_id,owner_id) VALUES(?,?) RETURNING id")
                .params(author, owner.id())
                .query(UUID.class)
                .single();
    }
}
