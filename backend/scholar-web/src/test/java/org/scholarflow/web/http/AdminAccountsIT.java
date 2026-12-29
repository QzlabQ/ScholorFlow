package org.scholarflow.web.http;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.patch;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;

import jakarta.servlet.http.Cookie;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;
import org.scholarflow.auth.api.Account;
import org.scholarflow.auth.api.Accounts;
import org.scholarflow.auth.api.AdminAccountException;
import org.scholarflow.auth.api.AdminAccounts;
import org.scholarflow.auth.api.SessionGrant;
import org.scholarflow.auth.api.Sessions;
import org.scholarflow.common.api.AuditWriteException;
import org.scholarflow.common.api.Operator;
import org.scholarflow.common.api.RequestContext;
import org.scholarflow.common.testing.RoleDatabase;
import org.scholarflow.web.WebApplication;
import org.scholarflow.web.security.CsrfTokens;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.context.WebApplicationContext;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

/** AUTH-06：验证后台账号管理接口、T-34 并发降权保护、会话失效与操作记录可追溯。 */
@Timeout(120)
class AdminAccountsIT {
    private static final String BASE = "https://localhost:443";
    private static final String ORIGIN = "https://localhost";

    private record ClientSession(
            UUID accountId, Cookie cookie, String csrfToken, String rawToken) {}

    private MockMvc mvc;
    private ObjectMapper mapper;

    @Test
    void managesAccountsRolesPasswordsAndAudits(@TempDir Path storage) throws Exception {
        try (var db = new RoleDatabase();
                var app = db.start(WebApplication.class, storage, RoleDatabase.Role.WEB)) {
            mvc =
                    MockMvcBuilders.webAppContextSetup((WebApplicationContext) app)
                            .alwaysDo(OperationEvidence::capture)
                            .addFilters(app.getBean(ApiFilter.class))
                            .build();
            mapper = app.getBean(ObjectMapper.class);
            var accounts = app.getBean(Accounts.class);
            var sessions = app.getBean(Sessions.class);
            var csrf = app.getBean(CsrfTokens.class);
            var jdbc = app.getBean(JdbcClient.class);

            ClientSession researcher =
                    createAccountSession(jdbc, accounts, sessions, csrf, "res_mgr", "researcher");
            ClientSession reviewer =
                    createAccountSession(jdbc, accounts, sessions, csrf, "rev_mgr", "reviewer");
            ClientSession collector =
                    createAccountSession(jdbc, accounts, sessions, csrf, "col_mgr", "collector");
            ClientSession admin =
                    createAccountSession(jdbc, accounts, sessions, csrf, "admin_mgr", "admin");

            // 权限控制：未登录 401，非管理员 403，缺少 CSRF 403
            assertThat(performGet("/api/v1/admin/accounts", null).getStatus()).isEqualTo(401);
            for (ClientSession nonAdmin : List.of(researcher, reviewer, collector)) {
                assertThat(performGet("/api/v1/admin/accounts", nonAdmin).getStatus())
                        .isEqualTo(403);
                assertThat(
                                performGet("/api/v1/admin/accounts/" + admin.accountId(), nonAdmin)
                                        .getStatus())
                        .isEqualTo(403);
                assertThat(
                                performWrite(
                                                "POST",
                                                "/api/v1/admin/accounts",
                                                nonAdmin,
                                                UUID.randomUUID(),
                                                createPayload(
                                                        "denied_user",
                                                        "CorrectHorse1!",
                                                        List.of("researcher")))
                                        .getStatus())
                        .isEqualTo(403);
            }
            assertThat(
                            mvc.perform(
                                            post(BASE + "/api/v1/admin/accounts")
                                                    .secure(true)
                                                    .contentType(MediaType.APPLICATION_JSON)
                                                    .header("Origin", ORIGIN)
                                                    .header(
                                                            "Idempotency-Key",
                                                            UUID.randomUUID().toString())
                                                    .cookie(admin.cookie())
                                                    .content("{}"))
                                    .andReturn()
                                    .getResponse()
                                    .getStatus())
                    .isEqualTo(403);

            // 创建新工作人员账号，保留当前管理员会话
            UUID createKey = UUID.randomUUID();
            Map<String, Object> staffPayload = new LinkedHashMap<>();
            staffPayload.put("login_name", "  Staff_One  ");
            staffPayload.put("password", "StaffSecret#2026");
            staffPayload.put("display_name", "审核员 甲");
            staffPayload.put("email", "staff.one@example.edu");
            staffPayload.put("institution_name", "示例大学");
            staffPayload.put("roles", List.of("reviewer", "collector"));

            var createdResp =
                    performWrite("POST", "/api/v1/admin/accounts", admin, createKey, staffPayload);
            assertThat(createdResp.getStatus()).isEqualTo(201);
            JsonNode created = readJson(createdResp);
            String staffId = created.at("/account/account_id").asString();
            assertThat(createdResp.getHeader("Location"))
                    .isEqualTo("/api/v1/admin/accounts/" + staffId);
            assertThat(created.at("/account/login_name").asString()).isEqualTo("staff_one");
            assertThat(created.at("/account/display_name").asString()).isEqualTo("审核员 甲");
            assertThat(created.at("/account/email").asString()).isEqualTo("staff.one@example.edu");
            assertThat(created.at("/account/institution_name").asString()).isEqualTo("示例大学");
            assertThat(created.at("/account/roles").toString())
                    .isEqualTo("[\"collector\",\"reviewer\"]");
            assertThat(created.at("/account/enabled").booleanValue()).isTrue();
            assertThat(created.at("/account/version").longValue()).isEqualTo(1L);
            assertThat(createdResp.getContentAsString())
                    .doesNotContain("password")
                    .doesNotContain("StaffSecret#2026")
                    .doesNotContain("argon2id")
                    .doesNotContain("credential_ref");
            assertThat(createdResp.getHeader("Set-Cookie")).isNull();
            // 当前管理员会话仍然有效
            assertThat(sessions.resolve(admin.rawToken())).isPresent();

            // request_receipt 不含明文密码
            String receiptDigest =
                    jdbc.sql(
                                    "SELECT request_digest FROM request_receipt WHERE operation='createAccount' AND request_key=?")
                            .param(createKey)
                            .query(String.class)
                            .single();
            assertThat(receiptDigest).matches("[a-f0-9]{64}").doesNotContain("StaffSecret");

            // 幂等重放不新增账号；同键不同内容返回 409；重名（忽略大小写）返回 409
            var replayedCreate =
                    performWrite("POST", "/api/v1/admin/accounts", admin, createKey, staffPayload);
            assertThat(replayedCreate.getStatus()).isEqualTo(201);
            assertThat(readJson(replayedCreate).at("/account/account_id").asString())
                    .isEqualTo(staffId);
            assertThat(
                            performWrite(
                                            "POST",
                                            "/api/v1/admin/accounts",
                                            admin,
                                            createKey,
                                            createPayload(
                                                    "staff_other",
                                                    "StaffSecret#2026",
                                                    List.of("reviewer")))
                                    .getStatus())
                    .isEqualTo(409);
            assertThat(
                            performWrite(
                                            "POST",
                                            "/api/v1/admin/accounts",
                                            admin,
                                            UUID.randomUUID(),
                                            createPayload(
                                                    "STAFF_ONE",
                                                    "AnotherSecret#2026",
                                                    List.of("researcher")))
                                    .getStatus())
                    .isEqualTo(409);

            // 参数校验：重复角色、非法角色、未知字段、null 字段、弱密码、非法邮箱
            for (Map<String, Object> bad :
                    List.of(
                            createPayload("bad_dup", "CorrectHorse1!", List.of("admin", "admin")),
                            createPayload("bad_role", "CorrectHorse1!", List.of("superuser")),
                            createPayload("bad_empty", "CorrectHorse1!", List.of()),
                            createPayload("bad_pw", "short", List.of("researcher")))) {
                assertThat(
                                performWrite(
                                                "POST",
                                                "/api/v1/admin/accounts",
                                                admin,
                                                UUID.randomUUID(),
                                                bad)
                                        .getStatus())
                        .as(bad.toString())
                        .isEqualTo(400);
            }
            var withExtra =
                    new LinkedHashMap<>(
                            createPayload("bad_ex", "CorrectHorse1!", List.of("researcher")));
            withExtra.put("managed_portal_id", UUID.randomUUID().toString());
            assertThat(
                            performWrite(
                                            "POST",
                                            "/api/v1/admin/accounts",
                                            admin,
                                            UUID.randomUUID(),
                                            withExtra)
                                    .getStatus())
                    .isEqualTo(400);
            var withNullEmail =
                    new LinkedHashMap<>(
                            createPayload("bad_null", "CorrectHorse1!", List.of("researcher")));
            withNullEmail.put("email", null);
            assertThat(
                            performWrite(
                                            "POST",
                                            "/api/v1/admin/accounts",
                                            admin,
                                            UUID.randomUUID(),
                                            withNullEmail)
                                    .getStatus())
                    .isEqualTo(400);

            // 给新账号关联一个门户，验证 getAccount 返回 managed_portal_id
            UUID portalId = UUID.randomUUID();
            jdbc.sql(
                            """
                            WITH s AS (INSERT INTO scholar.scholar(name) VALUES ('示例学者') RETURNING id)
                            INSERT INTO scholar.scholar_portal(id, scholar_id, owner_id) SELECT ?, id, ? FROM s
                            """)
                    .params(portalId, UUID.fromString(staffId))
                    .update();
            JsonNode fetched = readJson(performGet("/api/v1/admin/accounts/" + staffId, admin));
            assertThat(fetched.at("/account/managed_portal_id").asString())
                    .isEqualTo(portalId.toString());
            assertThat(performGet("/api/v1/admin/accounts/" + UUID.randomUUID(), admin).getStatus())
                    .isEqualTo(404);
            assertThat(performGet("/api/v1/admin/accounts/not-a-uuid", admin).getStatus())
                    .isEqualTo(400);

            // 列表筛选与分页（含通配符转义）
            JsonNode listAll =
                    readJson(performGet("/api/v1/admin/accounts?page=1&page_size=2", admin));
            assertThat(listAll.get("total").longValue()).isEqualTo(5);
            assertThat(listAll.get("items").size()).isEqualTo(2);
            assertThat(listAll.has("has_next")).isFalse();

            JsonNode searchDisplay =
                    readJson(
                            mvc.perform(
                                            get(BASE + "/api/v1/admin/accounts")
                                                    .secure(true)
                                                    .cookie(admin.cookie())
                                                    .queryParam("q", "审核员  甲"))
                                    .andReturn()
                                    .getResponse());
            assertThat(searchDisplay.get("total").longValue()).isEqualTo(1);
            assertThat(searchDisplay.at("/items/0/account_id").asString()).isEqualTo(staffId);

            JsonNode wildcardSearch =
                    readJson(
                            mvc.perform(
                                            get(BASE + "/api/v1/admin/accounts")
                                                    .secure(true)
                                                    .cookie(admin.cookie())
                                                    .queryParam("q", "%"))
                                    .andReturn()
                                    .getResponse());
            assertThat(wildcardSearch.get("total").longValue()).isZero();

            JsonNode beyondEnd =
                    readJson(performGet("/api/v1/admin/accounts?page=10&page_size=20", admin));
            assertThat(beyondEnd.get("items").size()).isZero();
            assertThat(beyondEnd.get("total").longValue()).isEqualTo(5);

            for (String badQuery :
                    List.of(
                            "/api/v1/admin/accounts?page=0",
                            "/api/v1/admin/accounts?page_size=101",
                            "/api/v1/admin/accounts?enabled=yes",
                            "/api/v1/admin/accounts?extra=1",
                            "/api/v1/admin/accounts?enabled=true&enabled=false")) {
                assertThat(performGet(badQuery, admin).getStatus()).as(badQuery).isEqualTo(400);
            }

            // T-34：角色变更使旧会话立即失效（模拟应用时钟领先 DB 时钟）
            SessionGrant staffGrant1 = sessions.login("staff_one", "StaffSecret#2026", false);
            moveSessionIssueIntoFuture(jdbc, UUID.fromString(staffId));
            // 仅调整角色顺序且未变更 enabled 时不误撤销会话
            var sameRolesResp =
                    performWrite(
                            "PATCH",
                            "/api/v1/admin/accounts/" + staffId,
                            admin,
                            UUID.randomUUID(),
                            Map.of(
                                    "expected_version",
                                    1,
                                    "roles",
                                    List.of("collector", "reviewer")));
            assertThat(sameRolesResp.getStatus()).isEqualTo(200);
            assertThat(readJson(sameRolesResp).at("/account/version").longValue()).isEqualTo(2L);
            assertThat(sessions.resolve(staffGrant1.token())).isPresent();

            // 变更角色为 researcher
            var roleChangeResp =
                    performWrite(
                            "PATCH",
                            "/api/v1/admin/accounts/" + staffId,
                            admin,
                            UUID.randomUUID(),
                            Map.of("expected_version", 2, "roles", List.of("researcher")));
            assertThat(roleChangeResp.getStatus()).isEqualTo(200);
            assertThat(readJson(roleChangeResp).at("/account/version").longValue()).isEqualTo(3L);
            assertThat(sessions.resolve(staffGrant1.token())).isEmpty();
            // 重新登录后获得新角色
            SessionGrant staffGrant2 = sessions.login("staff_one", "StaffSecret#2026", false);
            assertThat(staffGrant2.account().roles()).containsExactly(Account.Role.researcher);

            // 旧版本 409、空修改 400
            assertThat(
                            performWrite(
                                            "PATCH",
                                            "/api/v1/admin/accounts/" + staffId,
                                            admin,
                                            UUID.randomUUID(),
                                            Map.of("expected_version", 2, "enabled", false))
                                    .getStatus())
                    .isEqualTo(409);
            assertThat(
                            performWrite(
                                            "PATCH",
                                            "/api/v1/admin/accounts/" + staffId,
                                            admin,
                                            UUID.randomUUID(),
                                            Map.of("expected_version", 3))
                                    .getStatus())
                    .isEqualTo(400);

            // T-34：停用账号撤销旧会话，重新启用后旧会话仍不能恢复
            moveSessionIssueIntoFuture(jdbc, UUID.fromString(staffId));
            var disableResp =
                    performWrite(
                            "PATCH",
                            "/api/v1/admin/accounts/" + staffId,
                            admin,
                            UUID.randomUUID(),
                            Map.of("expected_version", 3, "enabled", false));
            assertThat(disableResp.getStatus()).isEqualTo(200);
            assertThat(readJson(disableResp).at("/account/enabled").booleanValue()).isFalse();
            assertThat(sessions.resolve(staffGrant2.token())).isEmpty();
            assertThat(accounts.verify("staff_one", "StaffSecret#2026")).isEmpty();

            var reEnableResp =
                    performWrite(
                            "PATCH",
                            "/api/v1/admin/accounts/" + staffId,
                            admin,
                            UUID.randomUUID(),
                            Map.of("expected_version", 4, "enabled", true));
            assertThat(reEnableResp.getStatus()).isEqualTo(200);
            assertThat(readJson(reEnableResp).at("/account/enabled").booleanValue()).isTrue();
            assertThat(sessions.resolve(staffGrant2.token())).isEmpty();

            JsonNode disabledList =
                    readJson(performGet("/api/v1/admin/accounts?enabled=false", admin));
            assertThat(disabledList.get("total").longValue()).isZero();

            // 最后一个有效管理员不能被停用或降权
            assertThat(
                            performWrite(
                                            "PATCH",
                                            "/api/v1/admin/accounts/" + admin.accountId(),
                                            admin,
                                            UUID.randomUUID(),
                                            Map.of("expected_version", 2, "enabled", false))
                                    .getStatus())
                    .isEqualTo(409);
            assertThat(
                            performWrite(
                                            "PATCH",
                                            "/api/v1/admin/accounts/" + admin.accountId(),
                                            admin,
                                            UUID.randomUUID(),
                                            Map.of(
                                                    "expected_version",
                                                    2,
                                                    "roles",
                                                    List.of("reviewer")))
                                    .getStatus())
                    .isEqualTo(409);

            // T-33 / T-34：管理员重置密码后双设备旧会话均失效，旧密码不能登录
            var dev1 = sessions.login("staff_one", "StaffSecret#2026", false);
            var dev2 = sessions.login("staff_one", "StaffSecret#2026", false);
            moveSessionIssueIntoFuture(jdbc, UUID.fromString(staffId));
            UUID resetKey = UUID.randomUUID();
            var resetResp =
                    performWrite(
                            "PUT",
                            "/api/v1/admin/accounts/" + staffId + "/password",
                            admin,
                            resetKey,
                            Map.of("expected_version", 5, "new_password", "ResetSecret#2026"));
            assertThat(resetResp.getStatus()).isEqualTo(200);
            JsonNode resetBody = readJson(resetResp);
            assertThat(resetBody.get("account_id").asString()).isEqualTo(staffId);
            assertThat(resetBody.get("version").longValue()).isEqualTo(6L);
            assertThat(resetResp.getContentAsString()).doesNotContain("ResetSecret#2026");
            assertThat(sessions.resolve(dev1.token())).isEmpty();
            assertThat(sessions.resolve(dev2.token())).isEmpty();
            assertThat(accounts.verify("staff_one", "StaffSecret#2026")).isEmpty();
            assertThat(accounts.verify("staff_one", "ResetSecret#2026")).isPresent();

            // 重置密码幂等重放返回最初版本 6；同键不同密码返回 409
            var replayedReset =
                    performWrite(
                            "PUT",
                            "/api/v1/admin/accounts/" + staffId + "/password",
                            admin,
                            resetKey,
                            Map.of("expected_version", 5, "new_password", "ResetSecret#2026"));
            assertThat(replayedReset.getStatus()).isEqualTo(200);
            assertThat(readJson(replayedReset).get("version").longValue()).isEqualTo(6L);
            assertThat(
                            performWrite(
                                            "PUT",
                                            "/api/v1/admin/accounts/" + staffId + "/password",
                                            admin,
                                            resetKey,
                                            Map.of(
                                                    "expected_version",
                                                    5,
                                                    "new_password",
                                                    "DifferentSecret#2026"))
                                    .getStatus())
                    .isEqualTo(409);

            // 历史遗留缺少凭据的账号也可由管理员重置密码
            UUID legacyId =
                    jdbc.sql(
                                    "INSERT INTO scholar.user_account(login_name, credential_ref, roles) VALUES ('legacy_no_cred', 'legacy-ref', ARRAY['researcher']) RETURNING id")
                            .query(UUID.class)
                            .single();
            var legacyReset =
                    performWrite(
                            "PUT",
                            "/api/v1/admin/accounts/" + legacyId + "/password",
                            admin,
                            UUID.randomUUID(),
                            Map.of("expected_version", 1, "new_password", "LegacyFixed#2026"));
            assertThat(legacyReset.getStatus()).isEqualTo(200);
            assertThat(accounts.verify("legacy_no_cred", "LegacyFixed#2026")).isPresent();

            // 核实操作记录完整且不含敏感信息
            var actions =
                    jdbc.sql(
                                    "SELECT action FROM scholar.audit_log WHERE object_type='user_account' AND object_id=? ORDER BY created_at")
                            .param(UUID.fromString(staffId))
                            .query(String.class)
                            .list();
            assertThat(actions)
                    .containsExactly(
                            "account_created",
                            "account_access_updated",
                            "account_access_updated",
                            "account_access_updated",
                            "account_access_updated",
                            "account_password_reset");
            var reasons =
                    jdbc.sql(
                                    "SELECT reason FROM scholar.audit_log WHERE object_type='user_account' AND object_id=?")
                            .param(UUID.fromString(staffId))
                            .query(String.class)
                            .list();
            assertThat(reasons)
                    .allSatisfy(
                            reason ->
                                    assertThat(reason)
                                            .doesNotContain("StaffSecret")
                                            .doesNotContain("ResetSecret")
                                            .doesNotContain("staff.one@example.edu"));
        }
    }

    @Test
    void concurrentMutualDemotionKeepsExactlyOneEnabledAdmin(@TempDir Path storage)
            throws Exception {
        try (var db = new RoleDatabase();
                var app = db.start(WebApplication.class, storage, RoleDatabase.Role.WEB)) {
            var accounts = app.getBean(Accounts.class);
            var sessions = app.getBean(Sessions.class);
            var adminAccounts = app.getBean(AdminAccounts.class);
            var csrf = app.getBean(CsrfTokens.class);
            var jdbc = app.getBean(JdbcClient.class);

            ClientSession adminA =
                    createAccountSession(jdbc, accounts, sessions, csrf, "admin_a", "admin");
            ClientSession adminB =
                    createAccountSession(jdbc, accounts, sessions, csrf, "admin_b", "admin");

            CountDownLatch ready = new CountDownLatch(2);
            CountDownLatch start = new CountDownLatch(1);
            Callable<String> demoteB =
                    () -> {
                        ready.countDown();
                        assertThat(start.await(10, TimeUnit.SECONDS)).isTrue();
                        try {
                            adminAccounts.updateAccess(
                                    humanContext(adminA.accountId()),
                                    adminB.accountId(),
                                    2L,
                                    Set.of(Account.Role.reviewer),
                                    null);
                            return "OK";
                        } catch (AdminAccountException expected) {
                            return expected.kind().name();
                        }
                    };
            Callable<String> demoteA =
                    () -> {
                        ready.countDown();
                        assertThat(start.await(10, TimeUnit.SECONDS)).isTrue();
                        try {
                            adminAccounts.updateAccess(
                                    humanContext(adminB.accountId()),
                                    adminA.accountId(),
                                    2L,
                                    Set.of(Account.Role.reviewer),
                                    null);
                            return "OK";
                        } catch (AdminAccountException expected) {
                            return expected.kind().name();
                        }
                    };

            String r1;
            String r2;
            try (var pool = Executors.newFixedThreadPool(2)) {
                var f1 = pool.submit(demoteB);
                var f2 = pool.submit(demoteA);
                assertThat(ready.await(10, TimeUnit.SECONDS)).isTrue();
                start.countDown();
                r1 = f1.get(30, TimeUnit.SECONDS);
                r2 = f2.get(30, TimeUnit.SECONDS);
            }

            assertThat(List.of(r1, r2)).containsExactlyInAnyOrder("OK", "FORBIDDEN");
            long enabledAdmins =
                    jdbc.sql(
                                    "SELECT count(*) FROM scholar.user_account WHERE enabled AND 'admin' = ANY(roles)")
                            .query(Long.class)
                            .single();
            assertThat(enabledAdmins).isEqualTo(1L);

            if ("OK".equals(r1)) {
                assertThat(sessions.resolve(adminA.rawToken())).isPresent();
                assertThat(sessions.resolve(adminB.rawToken())).isEmpty();
            } else {
                assertThat(sessions.resolve(adminB.rawToken())).isPresent();
                assertThat(sessions.resolve(adminA.rawToken())).isEmpty();
            }
        }
    }

    @Test
    void auditFailureRollsBackAccountChange(@TempDir Path storage) throws Exception {
        try (var db = new RoleDatabase();
                var app = db.start(WebApplication.class, storage, RoleDatabase.Role.WEB)) {
            var accounts = app.getBean(Accounts.class);
            var sessions = app.getBean(Sessions.class);
            var adminAccounts = app.getBean(AdminAccounts.class);
            var csrf = app.getBean(CsrfTokens.class);
            var jdbc = app.getBean(JdbcClient.class);
            var txManager =
                    app.getBean(org.springframework.transaction.PlatformTransactionManager.class);

            ClientSession admin =
                    createAccountSession(jdbc, accounts, sessions, csrf, "admin_aud", "admin");
            ClientSession target =
                    createAccountSession(
                            jdbc, accounts, sessions, csrf, "target_aud", "researcher");

            var failingAudit =
                    new org.scholarflow.common.api.AuditTrail() {
                        @Override
                        public void prepareAchievement(Context context) {}

                        @Override
                        public UUID record(Context context, Action action) {
                            throw new AuditWriteException();
                        }

                        @Override
                        public UUID recordChange(Context context, Action action, Change change) {
                            throw new AuditWriteException();
                        }
                    };
            var serviceWithFailingAudit =
                    new org.scholarflow.auth.application.AdminAccountService(
                            new org.scholarflow.auth.infrastructure.JdbcAdminAccountStore(jdbc),
                            new org.scholarflow.auth.infrastructure.Argon2Passwords(),
                            failingAudit,
                            new org.springframework.transaction.support.TransactionTemplate(
                                    txManager));

            assertThatThrownBy(
                            () ->
                                    serviceWithFailingAudit.updateAccess(
                                            humanContext(admin.accountId()),
                                            target.accountId(),
                                            1L,
                                            null,
                                            false))
                    .isInstanceOf(AuditWriteException.class);

            // 失败后目标账号保持原状态与版本，旧会话仍然有效
            var unchanged = adminAccounts.get(humanContext(admin.accountId()), target.accountId());
            assertThat(unchanged.enabled()).isTrue();
            assertThat(unchanged.version()).isEqualTo(1L);
            assertThat(sessions.resolve(target.rawToken())).isPresent();
        }
    }

    private static RequestContext humanContext(UUID operatorId) {
        return new RequestContext(
                UUID.randomUUID(), "1.0", Optional.of(new Operator.Human(operatorId)));
    }

    private static void moveSessionIssueIntoFuture(JdbcClient jdbc, UUID accountId) {
        jdbc.sql(
                        "UPDATE scholar.access_session SET issued_at = clock_timestamp() + interval '1 second' "
                                + "WHERE account_id = ? AND revoked_at IS NULL")
                .param(accountId)
                .update();
    }

    private ClientSession createAccountSession(
            JdbcClient jdbc,
            Accounts accounts,
            Sessions sessions,
            CsrfTokens csrf,
            String loginName,
            String role) {
        Account created = accounts.createResearcher(loginName, "CorrectHorse1!");
        if (!"researcher".equals(role)) {
            jdbc.sql("UPDATE scholar.user_account SET roles = ARRAY[?]::text[] WHERE id = ?")
                    .params(role, created.id())
                    .update();
        }
        SessionGrant grant = sessions.login(loginName, "CorrectHorse1!", false);
        assertThat(grant.account().roles()).contains(Account.Role.valueOf(role));
        String csrfToken = csrf.issue(CsrfTokens.sessionBinding(grant.token()));
        return new ClientSession(
                created.id(),
                new Cookie(CsrfTokens.SESSION_COOKIE, grant.token()),
                csrfToken,
                grant.token());
    }

    private MockHttpServletResponse performGet(String path, ClientSession session)
            throws Exception {
        MockHttpServletRequestBuilder request = get(BASE + path).secure(true);
        if (session != null) request.cookie(session.cookie());
        return mvc.perform(request).andReturn().getResponse();
    }

    private MockHttpServletResponse performWrite(
            String method, String path, ClientSession session, UUID key, Map<String, Object> body)
            throws Exception {
        String json = mapper.writeValueAsString(body);
        MockHttpServletRequestBuilder request =
                switch (method) {
                    case "POST" -> post(BASE + path);
                    case "PATCH" -> patch(BASE + path);
                    case "PUT" -> put(BASE + path);
                    default -> throw new IllegalArgumentException(method);
                };
        return mvc.perform(
                        request.secure(true)
                                .contentType(MediaType.APPLICATION_JSON)
                                .header("Origin", ORIGIN)
                                .header("X-CSRF-Token", session.csrfToken())
                                .header("Idempotency-Key", key.toString())
                                .cookie(session.cookie())
                                .content(json))
                .andReturn()
                .getResponse();
    }

    private JsonNode readJson(MockHttpServletResponse response) throws Exception {
        assertThat(response.getHeader("X-Schema-Version")).isEqualTo("1.0");
        assertThat(response.getHeader("Cache-Control")).isEqualTo("no-store");
        var node = mapper.readTree(response.getContentAsString());
        assertThat(node.get("request_id").asString()).isEqualTo(response.getHeader("X-Request-Id"));
        return node;
    }

    private static Map<String, Object> createPayload(
            String loginName, String password, List<String> roles) {
        Map<String, Object> map = new LinkedHashMap<>();
        map.put("login_name", loginName);
        map.put("password", password);
        map.put("roles", roles);
        return map;
    }
}
