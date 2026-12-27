package org.scholarflow.web.http;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;

import jakarta.servlet.http.Cookie;
import java.nio.file.Path;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;
import org.scholarflow.auth.api.Account;
import org.scholarflow.auth.api.Accounts;
import org.scholarflow.auth.api.SessionGrant;
import org.scholarflow.auth.api.Sessions;
import org.scholarflow.common.testing.RoleDatabase;
import org.scholarflow.web.WebApplication;
import org.scholarflow.web.security.CsrfTokens;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.datasource.SingleConnectionDataSource;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.context.WebApplicationContext;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

@Timeout(90)
class CorrectionsIT {
    private static final String BASE = "https://localhost:443";
    private static final String ORIGIN = "https://localhost";

    private record Client(Cookie cookie, String csrfToken) {}

    private MockMvc mvc;
    private ObjectMapper mapper;

    @Test
    void acceptsPublicReportsAndLimitsReceiptAndCorrectionDetails(@TempDir Path storage)
            throws Exception {
        try (var database = new RoleDatabase();
                var app = database.start(WebApplication.class, storage, RoleDatabase.Role.WEB)) {
            mvc =
                    MockMvcBuilders.webAppContextSetup((WebApplicationContext) app)
                            .addFilters(app.getBean(ApiFilter.class))
                            .build();
            mapper = app.getBean(ObjectMapper.class);
            JdbcClient jdbc = app.getBean(JdbcClient.class);
            Accounts accounts = app.getBean(Accounts.class);
            Sessions sessions = app.getBean(Sessions.class);
            CsrfTokens csrf = app.getBean(CsrfTokens.class);

            UUID publicScholar =
                    jdbc.sql(
                                    "INSERT INTO scholar(name,is_public) VALUES ('公开学者',true) RETURNING id")
                            .query(UUID.class)
                            .single();
            UUID hiddenScholar =
                    jdbc.sql(
                                    "INSERT INTO scholar(name,is_public) VALUES ('隐藏学者',false) RETURNING id")
                            .query(UUID.class)
                            .single();
            UUID publicInstitution =
                    jdbc.sql(
                                    "INSERT INTO institution(name,is_public) VALUES ('公开机构',true) RETURNING id")
                            .query(UUID.class)
                            .single();
            UUID publicAchievement;
            UUID publicContribution;
            try (var workerConnection = database.openConnection(RoleDatabase.Role.WORKER)) {
                workerConnection.setAutoCommit(false);
                JdbcClient workerJdbc =
                        JdbcClient.create(new SingleConnectionDataSource(workerConnection, true));
                workerJdbc
                        .sql("SELECT set_config('sf.request_id', ?, true)")
                        .param(UUID.randomUUID().toString())
                        .query(String.class)
                        .single();
                workerJdbc
                        .sql("SELECT set_config('sf.system_actor', 'correction-test', true)")
                        .query(String.class)
                        .single();
                workerJdbc
                        .sql("SELECT set_config('sf.reason', 'fixture', true)")
                        .query(String.class)
                        .single();
                publicAchievement = createPublicAchievement(jdbc, workerJdbc);
                publicContribution =
                        workerJdbc
                                .sql(
                                        "INSERT INTO contribution(achievement_id,raw_name) VALUES (?, '公开署名') RETURNING id")
                                .param(publicAchievement)
                                .query(UUID.class)
                                .single();
                workerConnection.commit();
            }
            UUID portal =
                    jdbc.sql("INSERT INTO scholar_portal(scholar_id) VALUES (?) RETURNING id")
                            .param(publicScholar)
                            .query(UUID.class)
                            .single();

            Client guest = createGuest(csrf);
            Client firstResearcher =
                    createAccount(accounts, sessions, jdbc, csrf, "correction_one", "researcher");
            Client secondResearcher =
                    createAccount(accounts, sessions, jdbc, csrf, "correction_two", "researcher");
            Client admin =
                    createAccount(accounts, sessions, jdbc, csrf, "correction_admin", "admin");

            assertThat(get("/api/v1/corrections", null).getStatus()).isEqualTo(401);

            Map<String, Object> publicReport =
                    report(
                            "scholar",
                            publicScholar,
                            1,
                            "metadata",
                            "请核对公开姓名",
                            "https://example.org/evidence");
            UUID guestKey = UUID.randomUUID();
            var accepted = performWrite(guest, guestKey, publicReport);
            assertThat(accepted.getStatus()).isEqualTo(201);
            String receiptToken = accepted.getHeader("Receipt-Token");
            assertThat(receiptToken).hasSize(43);
            JsonNode acceptedBody = readJson(accepted);
            assertThat(acceptedBody.get("state").asString()).isEqualTo("submitted");
            assertThat(acceptedBody.propertyNames())
                    .containsExactlyInAnyOrder(
                            "request_id", "schema_version", "receipt_no", "state");
            String receiptNo = acceptedBody.get("receipt_no").asString();
            assertThat(accepted.getHeader("Location")).isEqualTo("/api/v1/receipts/" + receiptNo);

            assertThat(
                            performWrite(
                                            guest,
                                            UUID.randomUUID(),
                                            report(
                                                    "scholar",
                                                    publicScholar,
                                                    1,
                                                    "metadata",
                                                    "无效\u0000理由",
                                                    "https://example.org/evidence"))
                                    .getStatus())
                    .isEqualTo(400);
            assertThat(
                            performWrite(
                                            guest,
                                            UUID.randomUUID(),
                                            report(
                                                    "scholar",
                                                    publicScholar,
                                                    1,
                                                    "metadata",
                                                    "合法理由",
                                                    "HTTPS://example.org/evidence"))
                                    .getStatus())
                    .isEqualTo(400);

            assertThat(
                            get("/api/v1/receipts/" + receiptNo, guest, "incorrect-private-token")
                                    .getStatus())
                    .isEqualTo(404);
            var receipt = get("/api/v1/receipts/" + receiptNo, guest, receiptToken);
            assertThat(receipt.getStatus()).isEqualTo(200);
            assertThat(readJson(receipt).get("state").asString()).isEqualTo("submitted");

            // 匿名重放只在同一匿名上下文内沿用原回执及原凭据。
            var replay = performWrite(guest, guestKey, publicReport);
            assertThat(replay.getStatus()).isEqualTo(201);
            assertThat(readJson(replay).get("receipt_no").asString()).isEqualTo(receiptNo);
            assertThat(readJson(replay).get("state").asString()).isEqualTo("submitted");
            assertThat(replay.getHeader("Receipt-Token")).isEqualTo(receiptToken);
            assertThat(
                            performWrite(
                                            guest,
                                            guestKey,
                                            report(
                                                    "scholar",
                                                    publicScholar,
                                                    1,
                                                    "metadata",
                                                    "不同内容",
                                                    "https://example.org/evidence"))
                                    .getStatus())
                    .isEqualTo(409);

            assertThat(
                            performWrite(
                                            guest,
                                            UUID.randomUUID(),
                                            report(
                                                    "portal",
                                                    portal,
                                                    1,
                                                    "ownership",
                                                    "该门户归属需要核验",
                                                    "https://example.org/ownership"))
                                    .getStatus())
                    .isEqualTo(401);
            assertThat(
                            performWrite(
                                            guest,
                                            UUID.randomUUID(),
                                            report(
                                                    "scholar",
                                                    hiddenScholar,
                                                    1,
                                                    "metadata",
                                                    "不可公开对象",
                                                    "https://example.org/evidence"))
                                    .getStatus())
                    .isEqualTo(404);
            assertThat(
                            performWrite(
                                            guest,
                                            UUID.randomUUID(),
                                            report(
                                                    "scholar",
                                                    publicScholar,
                                                    2,
                                                    "metadata",
                                                    "旧版本",
                                                    "https://example.org/evidence"))
                                    .getStatus())
                    .isEqualTo(409);
            assertThat(
                            performWrite(
                                            guest,
                                            UUID.randomUUID(),
                                            report(
                                                    "institution",
                                                    publicInstitution,
                                                    1,
                                                    "affiliation",
                                                    "请核对公开单位",
                                                    "https://example.org/institution"))
                                    .getStatus())
                    .isEqualTo(201);
            assertThat(
                            performWrite(
                                            guest,
                                            UUID.randomUUID(),
                                            report(
                                                    "achievement",
                                                    publicAchievement,
                                                    1,
                                                    "metadata",
                                                    "请核对公开成果",
                                                    "https://example.org/achievement"))
                                    .getStatus())
                    .isEqualTo(201);
            assertThat(
                            performWrite(
                                            guest,
                                            UUID.randomUUID(),
                                            report(
                                                    "contribution",
                                                    publicContribution,
                                                    1,
                                                    "authorship",
                                                    "请核对公开署名",
                                                    "https://example.org/contribution"))
                                    .getStatus())
                    .isEqualTo(201);

            UUID researcherKey = UUID.randomUUID();
            var ownReport =
                    performWrite(
                            firstResearcher,
                            researcherKey,
                            report(
                                    "portal",
                                    portal,
                                    1,
                                    "ownership",
                                    "申请核验门户归属",
                                    "https://example.org/ownership"));
            assertThat(ownReport.getStatus()).isEqualTo(201);
            assertThat(readJson(ownReport).get("state").asString()).isEqualTo("submitted");

            var ownList = get("/api/v1/corrections", firstResearcher);
            assertThat(ownList.getStatus()).isEqualTo(200);
            JsonNode ownListBody = readJson(ownList);
            assertThat(ownListBody.get("total").asLong()).isEqualTo(1);
            UUID correctionId =
                    UUID.fromString(ownListBody.at("/items/0/correction_id").asString());
            assertThat(readJson(get("/api/v1/corrections", secondResearcher)).get("total").asLong())
                    .isZero();
            assertThat(get("/api/v1/corrections?reporter_only=false", firstResearcher).getStatus())
                    .isEqualTo(403);
            JsonNode queue = readJson(get("/api/v1/corrections?reporter_only=false", admin));
            assertThat(queue.get("total").asLong()).isEqualTo(5);

            var ownerDetail = get("/api/v1/corrections/" + correctionId, firstResearcher);
            assertThat(ownerDetail.getStatus()).isEqualTo(200);
            assertThat(readJson(ownerDetail).get("reason").asString()).isEqualTo("申请核验门户归属");
            assertThat(get("/api/v1/corrections/" + correctionId, secondResearcher).getStatus())
                    .isEqualTo(404);
            assertThat(get("/api/v1/corrections/" + correctionId, admin).getStatus())
                    .isEqualTo(200);
        }
    }

    private Client createGuest(CsrfTokens csrf) {
        String token = CsrfTokens.newGuestToken();
        return new Client(
                new Cookie(CsrfTokens.GUEST_COOKIE, token),
                csrf.issue(CsrfTokens.guestBinding(token)));
    }

    private UUID createPublicAchievement(JdbcClient webJdbc, JdbcClient workerJdbc) {
        UUID sourceId =
                webJdbc.sql(
                                "INSERT INTO data_source(source_name,endpoint,license_note,verified_at,enabled) VALUES ('纠错测试来源','https://example.org','测试许可',clock_timestamp(),true) RETURNING id")
                        .query(UUID.class)
                        .single();
        UUID recordId =
                workerJdbc
                        .sql(
                                """
                        INSERT INTO source_record(
                            source_id,source_url,collected_at,last_seen_at,license_note,raw_ref,digest)
                        VALUES (?, 'https://example.org/record', clock_timestamp(), clock_timestamp(),
                            '测试许可', 'test/source-record',
                            'aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa')
                        RETURNING id
                        """)
                        .param(sourceId)
                        .query(UUID.class)
                        .single();
        UUID achievementId =
                workerJdbc
                        .sql(
                                """
                        INSERT INTO achievement(
                            type,title,title_normalized,primary_source_id,review_status,visibility)
                        VALUES ('paper','公开成果','公开成果',?,'reviewed','public')
                        RETURNING id
                        """)
                        .param(recordId)
                        .query(UUID.class)
                        .single();
        workerJdbc
                .sql("INSERT INTO paper(achievement_id) VALUES (?)")
                .param(achievementId)
                .update();
        workerJdbc
                .sql("INSERT INTO achievement_source(record_id,achievement_id) VALUES (?,?)")
                .params(recordId, achievementId)
                .update();
        return achievementId;
    }

    private Client createAccount(
            Accounts accounts,
            Sessions sessions,
            JdbcClient jdbc,
            CsrfTokens csrf,
            String name,
            String role) {
        Account created = accounts.createResearcher(name, "CorrectHorse1!");
        if (!"researcher".equals(role)) {
            jdbc.sql("UPDATE user_account SET roles=ARRAY[?]::text[] WHERE id=?")
                    .params(role, created.id())
                    .update();
        }
        SessionGrant grant = sessions.login(name, "CorrectHorse1!", false);
        return new Client(
                new Cookie(CsrfTokens.SESSION_COOKIE, grant.token()),
                csrf.issue(CsrfTokens.sessionBinding(grant.token())));
    }

    private MockHttpServletResponse performWrite(Client session, UUID key, Map<String, Object> body)
            throws Exception {
        return mvc.perform(
                        post(BASE + "/api/v1/corrections")
                                .secure(true)
                                .contentType(MediaType.APPLICATION_JSON)
                                .header("Origin", ORIGIN)
                                .header("X-CSRF-Token", session.csrfToken())
                                .header("Idempotency-Key", key.toString())
                                .cookie(session.cookie())
                                .content(mapper.writeValueAsString(body)))
                .andReturn()
                .getResponse();
    }

    private MockHttpServletResponse get(String path, Client session) throws Exception {
        return get(path, session, null);
    }

    private MockHttpServletResponse get(String path, Client session, String receiptToken)
            throws Exception {
        MockHttpServletRequestBuilder request =
                org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get(BASE + path)
                        .secure(true);
        if (session != null) request.cookie(session.cookie());
        if (receiptToken != null) request.header("Receipt-Token", receiptToken);
        return mvc.perform(request).andReturn().getResponse();
    }

    private JsonNode readJson(MockHttpServletResponse response) throws Exception {
        assertThat(response.getHeader("X-Schema-Version")).isEqualTo("1.0");
        assertThat(response.getHeader("Cache-Control")).isEqualTo("no-store");
        JsonNode result = mapper.readTree(response.getContentAsString());
        assertThat(result.get("request_id").asString())
                .isEqualTo(response.getHeader("X-Request-Id"));
        return result;
    }

    private static Map<String, Object> report(
            String targetType,
            UUID targetId,
            long expectedVersion,
            String issueType,
            String reason,
            String evidenceUrl) {
        return Map.of(
                "target_type", targetType,
                "target_id", targetId,
                "expected_version", expectedVersion,
                "issue_type", issueType,
                "reason", reason,
                "evidence_url", evidenceUrl);
    }
}
