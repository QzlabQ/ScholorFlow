package org.scholarflow.web.http;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;

import jakarta.servlet.http.Cookie;
import java.nio.file.Path;
import java.util.List;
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
import org.scholarflow.notification.api.DeliveryQueue;
import org.scholarflow.notification.infrastructure.DeliveryConfiguration;
import org.scholarflow.web.WebApplication;
import org.scholarflow.web.security.CsrfTokens;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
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
                            .alwaysDo(OperationEvidence::capture)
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

    private record Fixture(JdbcClient jdbc, Client admin, Client reporter, UUID work) {}

    private Fixture prepareCase(
            RoleDatabase database, org.springframework.context.ConfigurableApplicationContext app)
            throws Exception {
        mvc =
                MockMvcBuilders.webAppContextSetup((WebApplicationContext) app)
                        .alwaysDo(OperationEvidence::capture)
                        .addFilters(app.getBean(ApiFilter.class))
                        .build();
        mapper = app.getBean(ObjectMapper.class);
        var jdbc = app.getBean(JdbcClient.class);
        var accounts = app.getBean(Accounts.class);
        var sessions = app.getBean(Sessions.class);
        var csrf = app.getBean(CsrfTokens.class);
        Client admin = createAccount(accounts, sessions, jdbc, csrf, "decision_admin", "admin");
        Client reporter =
                createAccount(accounts, sessions, jdbc, csrf, "decision_user", "researcher");
        UUID work;
        try (var connection = database.openConnection(RoleDatabase.Role.WORKER)) {
            connection.setAutoCommit(false);
            var worker = JdbcClient.create(new SingleConnectionDataSource(connection, true));
            worker.sql(
                            "SELECT set_config('sf.request_id',?::text,true),set_config('sf.system_actor','fixture',true),set_config('sf.reason','fixture',true)")
                    .param(UUID.randomUUID())
                    .query((r, n) -> r.getString(1))
                    .single();
            work = createPublicAchievement(jdbc, worker);
            connection.commit();
        }
        return new Fixture(jdbc, admin, reporter, work);
    }

    @Test
    void t19OnlyCommitsVerifiedRevisionWithHistoryIndexAndNotice(@TempDir Path storage)
            throws Exception {
        try (var database = new RoleDatabase();
                var app = database.start(WebApplication.class, storage, RoleDatabase.Role.WEB)) {
            var setup = prepareCase(database, app);
            var jdbc = setup.jdbc();
            var admin = setup.admin();
            var reporter = setup.reporter();
            var work = setup.work();
            String path = submitCase(jdbc, reporter, "achievement", work, 1);
            String other = submitCase(jdbc, reporter, "achievement", work, 1);
            String decide = path + "/decisions";
            String revisions = path + "/revisions";
            var start = decision("processing", 1);
            var proposal = draft(1, "title", "Corrected Title");
            assertThat(write(decide, reporter, UUID.randomUUID(), start).getStatus())
                    .isEqualTo(403);
            assertThat(write(revisions, admin, UUID.randomUUID(), proposal).getStatus())
                    .isEqualTo(409);
            var startKey = UUID.randomUUID();
            assertThat(write(decide, admin, startKey, start).getStatus()).isEqualTo(200);
            assertThat(write(decide, admin, UUID.randomUUID(), start).getStatus()).isEqualTo(409);
            assertThat(
                            write(
                                            revisions,
                                            admin,
                                            UUID.randomUUID(),
                                            draft(1, "raw_name", "wrong"))
                                    .getStatus())
                    .isEqualTo(400);
            var key = UUID.randomUUID();
            var saved = write(revisions, admin, key, proposal);
            assertThat(saved.getStatus()).isEqualTo(201);
            String ref = readJson(saved).path("resolution_ref").asString();
            String location = revisions + "/" + ref;
            assertThat(saved.getHeader("Location")).isEqualTo(location);
            assertThat(write(revisions, admin, key, proposal).getHeader("Location"))
                    .isEqualTo(location);
            assertThat(get(location, reporter).getStatus()).isEqualTo(403);
            assertThat(get(other + "/revisions/" + ref, admin).getStatus()).isEqualTo(404);
            var loaded = readJson(get(location, admin));
            assertThat(loaded.path("proposed").path("changes").get(0).path("new_value").asString())
                    .isEqualTo("Corrected Title");
            assertThat(loaded.path("revision").path("resolution_ref").asString()).isEqualTo(ref);
            assertThat(write(other + "/decisions", admin, UUID.randomUUID(), start).getStatus())
                    .isEqualTo(200);
            var accept = decision("accepted", 1);
            accept.put("resolution_ref", ref);
            assertThat(write(other + "/decisions", admin, UUID.randomUUID(), accept).getStatus())
                    .isEqualTo(409);
            var otherSaved = write(other + "/revisions", admin, UUID.randomUUID(), proposal);
            var stale = decision("accepted", 1);
            stale.put("resolution_ref", readJson(otherSaved).path("resolution_ref").asString());

            // 仅在当前测试容器内模拟最后一步登记通知失败，验证此前的写入全部回滚。
            UUID acceptKey = UUID.randomUUID();
            try (var migration = database.openMigrationConnection();
                    var sql = migration.createStatement()) {
                sql.execute(
                        "ALTER TABLE scholar.notification_event ADD CONSTRAINT fail_accept CHECK (status<>'accepted')");
                assertThat(write(decide, admin, acceptKey, accept).getStatus()).isBetween(500, 599);
                sql.execute("ALTER TABLE scholar.notification_event DROP CONSTRAINT fail_accept");
            }
            assertThat(
                            jdbc.sql("SELECT title FROM achievement WHERE id=?")
                                    .param(work)
                                    .query(String.class)
                                    .single())
                    .isEqualTo("公开成果");
            assertThat(readJson(get(path, admin)).path("state").asString()).isEqualTo("processing");
            assertThat(jdbc.sql("SELECT count(*) FROM index_task").query(Integer.class).single())
                    .isEqualTo(1);
            assertThat(write(decide, admin, acceptKey, accept).getStatus()).isEqualTo(200);
            assertThat(readJson(write(decide, admin, acceptKey, accept)).path("state").asString())
                    .isEqualTo("accepted");
            assertThat(readJson(write(decide, admin, startKey, start)).path("state").asString())
                    .isEqualTo("processing");
            assertThat(readJson(get(path, reporter)).path("decision_reason").asString())
                    .isEqualTo("核对原件 accepted");
            assertThat(
                            jdbc.sql(
                                            """
                    SELECT count(*) FROM achievement a JOIN update_record r ON r.entity_id=a.id
                      JOIN audit_log l ON l.id=r.audit_id JOIN index_task t ON t.update_id=r.id
                    WHERE a.id=? AND a.record_version=2 AND r.to_version=2 AND t.action='upsert'
                      AND a.title='Corrected Title' AND a.title_normalized='corrected title'
                      AND l.operator_id IS NOT NULL
                    """)
                                    .param(work)
                                    .query(Integer.class)
                                    .single())
                    .isEqualTo(1);
            assertThat(
                            jdbc.sql(
                                            """
                    SELECT count(*) FROM notification_event n JOIN audit_log l ON l.id=n.audit_id
                    JOIN delivery_attempt d ON d.event_id=n.id
                    WHERE n.status='accepted' AND n.target_id=l.object_id AND d.state='pending'
                    """)
                                    .query(Integer.class)
                                    .single())
                    .isEqualTo(1);
            assertThat(write(other + "/decisions", admin, UUID.randomUUID(), stale).getStatus())
                    .isEqualTo(409);
            assertThat(readJson(get(other, admin)).path("state").asString())
                    .isEqualTo("processing");
            // 正式提交之后再模拟渠道故障。投递失败只增加重试记录。
            try (var connection = database.openConnection(RoleDatabase.Role.WORKER);
                    var workerContext = new AnnotationConfigApplicationContext()) {
                connection.setAutoCommit(false);
                var worker = JdbcClient.create(new SingleConnectionDataSource(connection, true));
                workerContext.registerBean(JdbcClient.class, () -> worker);
                workerContext.register(DeliveryConfiguration.class);
                workerContext.refresh();
                var queue = workerContext.getBean(DeliveryQueue.class);
                for (int i = 0; i < 3; i++) {
                    assertThat(queue.deliverNext((channel, message) -> DeliveryQueue.Result.FAILED))
                            .isTrue();
                }
                connection.commit();
            }
            assertThat(
                            jdbc.sql(
                                            """
                    SELECT count(*) FROM notification_event n JOIN delivery_attempt d ON d.event_id=n.id
                    WHERE n.status='accepted' AND d.state='pending' AND d.attempt_no=2
                    """)
                                    .query(Integer.class)
                                    .single())
                    .isOne();
            assertThat(readJson(get(path, reporter)).path("state").asString())
                    .isEqualTo("accepted");
            verifyRedelivery(database, jdbc, admin, reporter, path);
            String rejected = submitCase(jdbc, reporter, "achievement", work, 2);
            assertThat(
                            write(
                                            rejected + "/decisions",
                                            admin,
                                            UUID.randomUUID(),
                                            decision("processing", 2))
                                    .getStatus())
                    .isEqualTo(200);
            assertThat(
                            write(
                                            rejected + "/decisions",
                                            admin,
                                            UUID.randomUUID(),
                                            decision("rejected", 2))
                                    .getStatus())
                    .isEqualTo(200);
            assertThat(
                            jdbc.sql("SELECT record_version FROM achievement WHERE id=?")
                                    .param(work)
                                    .query(Long.class)
                                    .single())
                    .isEqualTo(2);
        }
    }

    private void verifyRedelivery(
            RoleDatabase database, JdbcClient jdbc, Client admin, Client reporter, String path)
            throws Exception {
        UUID target = UUID.fromString(path.substring(path.lastIndexOf('/') + 1));
        UUID event =
                jdbc.sql(
                                "SELECT id FROM notification_event WHERE target_id=? AND status='accepted'")
                        .param(target)
                        .query(UUID.class)
                        .single();
        String endpoint = "/api/v1/notifications/" + event + "/redeliveries";
        Map<String, Object> body =
                Map.of("channel", "email", "expected_attempt_no", 4, "reason", "渠道已恢复");
        try (var connection = database.openConnection(RoleDatabase.Role.WORKER);
                var context = new AnnotationConfigApplicationContext()) {
            connection.setAutoCommit(false);
            var worker = JdbcClient.create(new SingleConnectionDataSource(connection, true));
            context.registerBean(JdbcClient.class, () -> worker);
            context.register(DeliveryConfiguration.class);
            context.refresh();
            var queue = context.getBean(DeliveryQueue.class);
            // 只推进本申请的计划时间，不等待真实退避间隔。
            for (int attempt = 2; attempt <= 4; attempt++) {
                assertThat(
                                worker.sql(
                                                "UPDATE delivery_attempt SET scheduled_at=now() WHERE event_id=? AND attempt_no=? AND state='pending'")
                                        .params(event, attempt)
                                        .update())
                        .isOne();
                assertThat(
                                queue.deliverNext(
                                        (channel, message) -> {
                                            assertThat(message.targetId()).isEqualTo(target);
                                            return DeliveryQueue.Result.TIMEOUT;
                                        }))
                        .isTrue();
                connection.commit();
            }
            assertThat(write(endpoint, reporter, UUID.randomUUID(), body).getStatus())
                    .isEqualTo(403);
            var key = UUID.randomUUID();
            assertThat(write(endpoint, admin, key, body).getStatus()).isEqualTo(202);
            assertThat(
                            queue.deliverNext(
                                    (channel, message) -> {
                                        assertThat(message.targetId()).isEqualTo(target);
                                        assertThat(channel).isEqualTo("email");
                                        return DeliveryQueue.Result.SENT;
                                    }))
                    .isTrue();
            connection.commit();
            assertThat(write(endpoint, admin, key, body).getStatus()).isEqualTo(202);
            assertThat(write(endpoint, admin, UUID.randomUUID(), body).getStatus()).isEqualTo(409);
            assertThat(
                            jdbc.sql(
                                            "SELECT state FROM delivery_attempt WHERE event_id=? ORDER BY attempt_no")
                                    .param(event)
                                    .query(String.class)
                                    .list())
                    .containsExactly("failed", "failed", "failed", "failed", "sent");
            assertThat(readJson(get(path, reporter)).path("state").asString())
                    .isEqualTo("accepted");
        }
    }

    private String submitCase(JdbcClient jdbc, Client user, String type, UUID target, long version)
            throws Exception {
        var response =
                performWrite(
                        user,
                        UUID.randomUUID(),
                        report(
                                type,
                                target,
                                version,
                                "metadata",
                                "请核实原文",
                                "https://example.org/source"));
        assertThat(response.getStatus()).isEqualTo(201);
        UUID receipt = UUID.fromString(readJson(response).path("receipt_no").asString());
        return "/api/v1/corrections/"
                + jdbc.sql("SELECT id FROM correction_request WHERE receipt_no=?")
                        .param(receipt)
                        .query(UUID.class)
                        .single();
    }

    @Test
    void t19RechecksAttributionAndNeverGrantsOwnershipFromAnAppealAlone(@TempDir Path storage)
            throws Exception {
        try (var database = new RoleDatabase();
                var app = database.start(WebApplication.class, storage, RoleDatabase.Role.WEB)) {
            var setup = prepareCase(database, app);
            var jdbc = setup.jdbc();
            var admin = setup.admin();
            var reporter = setup.reporter();
            var work = setup.work();
            UUID person =
                    jdbc.sql("INSERT INTO scholar(name,is_public) VALUES ('原姓名',true) RETURNING id")
                            .query(UUID.class)
                            .single();
            UUID institution =
                    jdbc.sql(
                                    "INSERT INTO institution(name,is_public) VALUES ('原单位',true) RETURNING id")
                            .query(UUID.class)
                            .single();
            UUID byline =
                    jdbc.sql(
                                    "INSERT INTO contribution(achievement_id,raw_name) VALUES (?,'旧署名') RETURNING id")
                            .param(work)
                            .query(UUID.class)
                            .single();
            String bylinePath = submitCase(jdbc, reporter, "contribution", byline, 1);
            var changes =
                    List.of(
                            change("raw_name", "署名"),
                            change("scholar_id", person.toString()),
                            change("institution_id", institution.toString()));
            assertThat(
                            process(
                                    admin,
                                    bylinePath,
                                    1,
                                    Map.of(
                                            "expected_version",
                                            1,
                                            "changes",
                                            changes,
                                            "reason",
                                            "复核署名和机构")))
                    .isEqualTo(200);
            assertThat(
                            jdbc.sql(
                                            "SELECT scholar_id FROM contribution WHERE id=? AND confirmed AND raw_name='署名'")
                                    .param(byline)
                                    .query(UUID.class)
                                    .single())
                    .isEqualTo(person);
            assertThat(
                            jdbc.sql(
                                            "SELECT institution_id FROM achievement_institution WHERE achievement_id=?")
                                    .param(work)
                                    .query(UUID.class)
                                    .single())
                    .isEqualTo(institution);
            String personPath = submitCase(jdbc, reporter, "scholar", person, 1);
            String orgPath = submitCase(jdbc, reporter, "institution", institution, 1);
            assertThat(process(admin, personPath, 1, draft(1, "name", "新姓名"))).isEqualTo(200);
            assertThat(process(admin, orgPath, 1, draft(1, "name", "新单位"))).isEqualTo(200);
            assertThat(
                            jdbc.sql("SELECT name FROM scholar WHERE id=? AND version=2")
                                    .param(person)
                                    .query(String.class)
                                    .single())
                    .isEqualTo("新姓名");
            assertThat(
                            jdbc.sql("SELECT name FROM institution WHERE id=? AND version=2")
                                    .param(institution)
                                    .query(String.class)
                                    .single())
                    .isEqualTo("新单位");
            assertThat(
                            jdbc.sql("SELECT record_version FROM achievement WHERE id=?")
                                    .param(work)
                                    .query(Long.class)
                                    .single())
                    .isEqualTo(4);
            String workPath = submitCase(jdbc, reporter, "achievement", work, 4);
            var fields =
                    List.of(
                            change("year", "2024"),
                            change("doi", "10.1234/DOI"),
                            change("visibility", "private"));
            assertThat(
                            process(
                                    admin,
                                    workPath,
                                    4,
                                    Map.of(
                                            "expected_version",
                                            4,
                                            "changes",
                                            fields,
                                            "reason",
                                            "核实论文信息")))
                    .isEqualTo(200);
            assertThat(
                            jdbc.sql(
                                            """
                SELECT count(*) FROM achievement a JOIN paper p ON p.achievement_id=a.id
                JOIN update_record r ON r.entity_id=a.id AND r.to_version=a.record_version
                JOIN index_task i ON i.update_id=r.id WHERE a.id=? AND a.year=2024 AND a.record_version=5
                    AND a.visibility='private' AND p.doi='10.1234/doi' AND i.action='remove'
                """)
                                    .param(work)
                                    .query(Integer.class)
                                    .single())
                    .isOne();

            UUID portal =
                    jdbc.sql("INSERT INTO scholar_portal(scholar_id) VALUES (?) RETURNING id")
                            .param(person)
                            .query(UUID.class)
                            .single();
            var response =
                    performWrite(
                            reporter,
                            UUID.randomUUID(),
                            report(
                                    "portal",
                                    portal,
                                    1,
                                    "ownership",
                                    "复核门户归属",
                                    "https://example.org/proof"));
            assertThat(response.getStatus()).isEqualTo(201);
            var item =
                    jdbc.sql("SELECT id,reporter_id FROM correction_request WHERE target_id=?")
                            .param(portal)
                            .query()
                            .singleRow();
            String path = "/api/v1/corrections/" + item.get("id");
            assertThat(
                            process(
                                    admin,
                                    path,
                                    1,
                                    draft(1, "owner_id", item.get("reporter_id").toString())))
                    .isEqualTo(409);
            assertThat(
                            jdbc.sql("SELECT owner_id IS NULL FROM scholar_portal WHERE id=?")
                                    .param(portal)
                                    .query(Boolean.class)
                                    .single())
                    .isTrue();
            assertThat(readJson(get(path, admin)).path("state").asString()).isEqualTo("processing");
        }
    }

    @Test
    void t19InstitutionChangeKeepsExactlyTheAffiliationsStillInUse(@TempDir Path storage)
            throws Exception {
        try (var database = new RoleDatabase();
                var app = database.start(WebApplication.class, storage, RoleDatabase.Role.WEB)) {
            var setup = prepareCase(database, app);
            var jdbc = setup.jdbc();
            UUID work = setup.work();
            UUID a = addInstitution(jdbc, "甲大学");
            UUID b = addInstitution(jdbc, "乙大学");
            UUID first = addByline(jdbc, work, a, "作者甲");
            UUID second = addByline(jdbc, work, b, "作者乙");

            // 两位作者都属于乙大学时，成果只应关联一次乙大学。
            String path = submitCase(jdbc, setup.reporter(), "contribution", first, 1);
            assertThat(process(setup.admin(), path, 1, draft(1, "institution_id", b.toString())))
                    .isEqualTo(200);
            assertThat(
                            jdbc.sql(
                                            "SELECT institution_id FROM achievement_institution WHERE achievement_id=?")
                                    .param(work)
                                    .query(UUID.class)
                                    .list())
                    .containsExactly(b);
            assertThat(
                            jdbc.sql(
                                            "SELECT contribution_id FROM contribution_institution WHERE institution_id=?")
                                    .param(b)
                                    .query(UUID.class)
                                    .list())
                    .containsExactlyInAnyOrder(first, second);

            // 第一位作者改回甲大学，第二位作者仍在乙大学，成果应同时计入两家机构。
            String back = submitCase(jdbc, setup.reporter(), "contribution", first, 2);
            assertThat(process(setup.admin(), back, 2, draft(2, "institution_id", a.toString())))
                    .isEqualTo(200);
            assertThat(
                            jdbc.sql(
                                            "SELECT institution_id FROM achievement_institution WHERE achievement_id=?")
                                    .param(work)
                                    .query(UUID.class)
                                    .list())
                    .containsExactlyInAnyOrder(a, b);
            assertThat(
                            jdbc.sql(
                                            "SELECT institution_id FROM contribution_institution WHERE contribution_id=?")
                                    .param(second)
                                    .query(UUID.class)
                                    .single())
                    .isEqualTo(b);
            assertThat(
                            jdbc.sql("SELECT record_version FROM achievement WHERE id=?")
                                    .param(work)
                                    .query(Long.class)
                                    .single())
                    .isEqualTo(3);
        }
    }

    private UUID addInstitution(JdbcClient jdbc, String name) {
        return jdbc.sql("INSERT INTO institution(name,is_public) VALUES (?,true) RETURNING id")
                .param(name)
                .query(UUID.class)
                .single();
    }

    private UUID addByline(JdbcClient jdbc, UUID work, UUID institution, String name) {
        UUID id =
                jdbc.sql(
                                "INSERT INTO contribution(achievement_id,raw_name) VALUES (?,?) RETURNING id")
                        .params(work, name)
                        .query(UUID.class)
                        .single();
        jdbc.sql(
                        "INSERT INTO contribution_institution(contribution_id,institution_id) VALUES (?,?)")
                .params(id, institution)
                .update();
        jdbc.sql("INSERT INTO achievement_institution(achievement_id,institution_id) VALUES (?,?)")
                .params(work, institution)
                .update();
        return id;
    }

    private int process(Client admin, String path, long version, Map<String, Object> proposal)
            throws Exception {
        assertThat(
                        write(
                                        path + "/decisions",
                                        admin,
                                        UUID.randomUUID(),
                                        decision("processing", version))
                                .getStatus())
                .isEqualTo(200);
        var saved = write(path + "/revisions", admin, UUID.randomUUID(), proposal);
        assertThat(saved.getStatus()).isEqualTo(201);
        var accept = decision("accepted", version);
        accept.put("resolution_ref", readJson(saved).path("resolution_ref").asString());
        return write(path + "/decisions", admin, UUID.randomUUID(), accept).getStatus();
    }

    private Map<String, Object> change(String property, String value) {
        return Map.of(
                "property",
                property,
                "new_value",
                value,
                "evidence_url",
                "https://example.org/source");
    }

    private Map<String, Object> decision(String state, long version) {
        Map<String, Object> body = new java.util.HashMap<>();
        body.put("expected_state", state.equals("processing") ? "submitted" : "processing");
        body.put("expected_version", version);
        body.put("decision", state);
        body.put("reason", "核对原件 " + state);
        return body;
    }

    private Map<String, Object> draft(long version, String property, String value) {
        return Map.of(
                "expected_version",
                version,
                "reason",
                "由原件核实",
                "changes",
                List.of(change(property, value)));
    }

    private MockHttpServletResponse performWrite(Client session, UUID key, Map<String, Object> body)
            throws Exception {
        return write("/api/v1/corrections", session, key, body);
    }

    private MockHttpServletResponse write(
            String path, Client session, UUID key, Map<String, Object> body) throws Exception {
        return mvc.perform(
                        post(BASE + path)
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
