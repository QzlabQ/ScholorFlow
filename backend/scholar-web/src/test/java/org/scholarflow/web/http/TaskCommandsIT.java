package org.scholarflow.web.http;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;

import jakarta.servlet.http.Cookie;
import java.nio.file.Path;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.io.TempDir;
import org.scholarflow.auth.api.Accounts;
import org.scholarflow.auth.api.Sessions;
import org.scholarflow.collection.infrastructure.JdbcTaskCommands;
import org.scholarflow.common.api.*;
import org.scholarflow.common.testing.RoleDatabase;
import org.scholarflow.web.WebApplication;
import org.scholarflow.web.application.RequestFingerprint;
import org.scholarflow.web.application.WriteReceipts;
import org.scholarflow.web.security.CsrfTokens;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.datasource.SingleConnectionDataSource;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.context.WebApplicationContext;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class TaskCommandsIT {
    private static final String ROOT = "/api/v1/collection-tasks";
    private final RoleDatabase db = new RoleDatabase();
    private ConfigurableApplicationContext app;
    private JdbcClient web;
    private MockMvc mvc;
    private Client collector, reader;
    private ObjectMapper mapper;

    private record Client(UUID id, Cookie cookie, String csrf) {}

    @BeforeAll
    void start(@TempDir Path storage) throws Exception {
        app = db.start(WebApplication.class, storage, RoleDatabase.Role.WEB);
        web = app.getBean(JdbcClient.class);
        mapper = app.getBean(ObjectMapper.class);
        mvc =
                MockMvcBuilders.webAppContextSetup((WebApplicationContext) app)
                        .alwaysDo(OperationEvidence::capture)
                        .addFilters(app.getBean(ApiFilter.class))
                        .build();
        collector = login("collector");
        reader = login("researcher");
    }

    @AfterAll
    void close() {
        if (app != null) app.close();
        db.close();
    }

    private Client login(String role) {
        String name = role + "_cmd";
        var account = app.getBean(Accounts.class).createResearcher(name, "CorrectHorse1!");
        web.sql("UPDATE user_account SET roles=ARRAY[?]::text[] WHERE id=?")
                .params(role, account.id())
                .update();
        var grant = app.getBean(Sessions.class).login(name, "CorrectHorse1!", false);
        return new Client(
                account.id(),
                new Cookie(CsrfTokens.SESSION_COOKIE, grant.token()),
                app.getBean(CsrfTokens.class).issue(CsrfTokens.sessionBinding(grant.token())));
    }

    private UUID source() {
        return web.sql(
                        "INSERT INTO data_source(source_name,endpoint,license_note,verified_at,enabled) VALUES (?,'https://example.invalid','模拟',now(),true) RETURNING id")
                .param(UUID.randomUUID().toString())
                .query(UUID.class)
                .single();
    }

    private String draft(UUID source, String mode, String scope) {
        return
"""
{"name":"example","source_id":"%s","config_version":"1","mode":"%s","scope":%s}
"""
                .formatted(source, mode, scope)
                .strip();
    }

    private MockHttpServletResponse postCommand(Client client, String path, UUID key, String body)
            throws Exception {
        return mvc.perform(
                        post("https://localhost:443" + ROOT + path)
                                .secure(true)
                                .cookie(client.cookie())
                                .header("Origin", "https://localhost")
                                .header("X-CSRF-Token", client.csrf())
                                .header("Idempotency-Key", key.toString())
                                .contentType("application/json")
                                .content(body))
                .andReturn()
                .getResponse();
    }

    private JsonNode send(Client client, String path, UUID key, String body, int status)
            throws Exception {
        var response = postCommand(client, path, key, body);
        var json = mapper.readTree(response.getContentAsByteArray());
        assertThat(response.getStatus()).as("%s %s", path, json).isEqualTo(status);
        if (status == 202) {
            assertThat(response.getHeader("Location"))
                    .isEqualTo(ROOT + "/" + json.path("task_id").asString());
            assertThat(response.getHeader("Retry-After")).isNotBlank();
            assertThat(json.path("request_id").asString())
                    .isEqualTo(response.getHeader("X-Request-Id"));
            assertThat(json.path("updated_at").asString()).isNotBlank();
        }
        return json;
    }

    private JsonNode command(UUID id, String action, long version, int status) throws Exception {
        return send(
                collector,
                "/" + id + "/" + action + "-requests",
                UUID.randomUUID(),
                "{\"expected_version\":" + version + "}",
                status);
    }

    @Test
    void concurrentStopsCommitOneVersionAndOnlyCollectorCanReplay() throws Exception {
        var created =
                send(
                        collector,
                        "",
                        UUID.randomUUID(),
                        draft(source(), "full", "{\"year_from\":2020}"),
                        202);
        UUID id = UUID.fromString(created.path("task_id").asString());
        String path = "/" + id + "/stop-requests";
        String body = "{\"expected_version\":1}";
        UUID first = UUID.randomUUID(), second = UUID.randomUUID();
        var start = new CyclicBarrier(2);
        try (var pool = Executors.newFixedThreadPool(2)) {
            var left =
                    pool.submit(
                            () -> {
                                start.await(10, TimeUnit.SECONDS);
                                return postCommand(collector, path, first, body).getStatus();
                            });
            var right =
                    pool.submit(
                            () -> {
                                start.await(10, TimeUnit.SECONDS);
                                return postCommand(collector, path, second, body).getStatus();
                            });
            int a = left.get(20, TimeUnit.SECONDS), b = right.get(20, TimeUnit.SECONDS);
            assertThat(new int[] {a, b}).containsExactlyInAnyOrder(202, 409);
            UUID winner = a == 202 ? first : second;
            send(reader, path, winner, body, 403);
            var replay = send(collector, path, winner, body, 202);
            assertThat(replay.path("version").asLong()).isEqualTo(2);
            assertThat(replay.path("state").asString()).isEqualTo("stopped");
        }
        assertThat(
                        web.sql(
                                        "SELECT version FROM collection_task WHERE id=? AND state='stopped'")
                                .param(id)
                                .query(Long.class)
                                .single())
                .isEqualTo(2);
    }

    @Test
    void scheduledReplayStopAndRerun() throws Exception {
        UUID s = source(), key = UUID.randomUUID();
        String raw = draft(s, "full", "{\"year_from\":2020}");
        String body =
                raw.substring(0, raw.length() - 1) + ",\"scheduled_at\":\"2099-01-01T00:00:00Z\"}";
        send(reader, "", key, body, 403);
        var first = send(collector, "", key, body, 202);
        UUID id = UUID.fromString(first.path("task_id").asString());
        assertThat(
                        web.sql("SELECT next_run_at>now() FROM collection_task WHERE id=?")
                                .param(id)
                                .query(Boolean.class)
                                .single())
                .isTrue();
        command(id, "start", 1, 202);
        assertThat(
                        web.sql("SELECT next_run_at<=now() FROM collection_task WHERE id=?")
                                .param(id)
                                .query(Boolean.class)
                                .single())
                .isTrue();
        command(id, "stop", 1, 409);
        send(
                reader,
                "/" + id + "/stop-requests",
                UUID.randomUUID(),
                "{\"expected_version\":2}",
                403);
        String rerun = raw.substring(0, raw.length() - 1) + ",\"previous_task_id\":\"" + id + "\"}";
        send(collector, "", UUID.randomUUID(), rerun, 409);
        assertThat(command(id, "stop", 2, 202).path("state").asString()).isEqualTo("stopped");
        command(id, "retry", 3, 409);
        var replay = send(collector, "", key, body, 202);
        assertThat(replay.path("version").asLong()).isOne();
        assertThat(replay.path("task_id")).isEqualTo(first.path("task_id"));
        send(collector, "", key, raw, 409);
        assertThat(send(collector, "", UUID.randomUUID(), rerun, 202).path("task_id"))
                .isNotEqualTo(first.path("task_id"));
    }

    @Test
    void checksSourceAndMode() throws Exception {
        UUID s = source();
        UUID file =
                web.sql(
                                "INSERT INTO source_import(source_id,uploader_id,raw_ref,size_bytes,file_kind) VALUES (?,?,'example.csv',10,'csv') RETURNING id")
                        .params(s, collector.id())
                        .query(UUID.class)
                        .single();
        String scope = "{\"import_id\":\"" + file + "\"}";
        send(collector, "", UUID.randomUUID(), draft(source(), "file", scope), 404);
        send(collector, "", UUID.randomUUID(), draft(s, "file", scope), 202);
        send(collector, "", UUID.randomUUID(), draft(s, "incremental", "{}"), 400);
        String inc = draft(s, "incremental", "{\"updated_since\":\"2024-01-01T00:00:00Z\"}");
        send(collector, "", UUID.randomUUID(), inc.replace("\"1\"", "\"old\""), 409);
        send(collector, "", UUID.randomUUID(), inc, 202);
    }

    @Test
    void runningStopAndRetryDelay() throws Exception {
        try (var conn = db.openConnection(RoleDatabase.Role.WORKER)) {
            var worker = JdbcClient.create(new SingleConnectionDataSource(conn, true));
            for (boolean stop : new boolean[] {true, false}) {
                var created =
                        send(
                                collector,
                                "",
                                UUID.randomUUID(),
                                draft(source(), "full", "{\"year_to\":2025}"),
                                202);
                UUID id = UUID.fromString(created.path("task_id").asString());
                worker.sql(
                                "UPDATE collection_task SET state='running',started_at=now(),lease_id=gen_random_uuid(),lease_until=now()+interval '90 seconds',checkpoint='p1' WHERE id=?")
                        .param(id)
                        .update();
                if (stop) {
                    var result = command(id, "stop", 2, 202);
                    assertThat(result.path("state").asString()).isEqualTo("running");
                    assertThat(result.path("stop_requested").asBoolean()).isTrue();
                } else {
                    worker.sql(
                                    "UPDATE collection_task SET state='failed',lease_id=NULL,lease_until=NULL,last_error='timeout',failure_stage='fetch',error_code='SOURCE_UNAVAILABLE',failed_at=now(),retryable=true WHERE id=?")
                            .param(id)
                            .update();
                    assertThat(command(id, "retry", 3, 202).path("retry_count").asInt()).isOne();
                    command(id, "start", 4, 409);
                    assertThat(
                                    web.sql(
                                                    "SELECT next_run_at>=failed_at+interval '30 seconds' FROM collection_task WHERE id=?")
                                            .param(id)
                                            .query(Boolean.class)
                                            .single())
                            .isTrue();
                }
                assertThat(
                                web.sql("SELECT checkpoint FROM collection_task WHERE id=?")
                                        .param(id)
                                        .query(String.class)
                                        .single())
                        .isEqualTo("p1");
            }
        }
    }

    @Test
    void auditFailureRollsBackTaskAndReceipt() {
        var audit = mock(AuditTrail.class);
        when(audit.record(any(), any())).thenThrow(new AuditWriteException());
        var tasks = new JdbcTaskCommands(web, audit);
        UUID s = source(), key = UUID.randomUUID();
        var body = mapper.readTree(draft(s, "full", "{\"year_from\":2020}"));
        var context =
                new RequestContext(
                        UUID.randomUUID(), "1.0", Optional.of(new Operator.Human(collector.id())));
        var request =
                new WriteReceipts.Request(
                        context.requestId(), key, "startTask", "POST", ROOT, null);
        var receipts = app.getBean(WriteReceipts.class);
        var content = app.getBean(RequestFingerprint.class).json(body);
        assertThatThrownBy(
                        () ->
                                receipts.execute(
                                        request,
                                        content,
                                        () -> new WriteReceipts.Account(collector.id()),
                                        () -> 0,
                                        k ->
                                                new WriteReceipts.Result(
                                                        202,
                                                        tasks.create(
                                                                        context,
                                                                        collector.id(),
                                                                        TaskInput.parse(body),
                                                                        k)
                                                                .task_id())))
                .isInstanceOf(AuditWriteException.class);
        assertThat(
                        web.sql("SELECT count(*) FROM collection_task WHERE source_id=?")
                                .param(s)
                                .query(Integer.class)
                                .single())
                .isZero();
        assertThat(
                        web.sql("SELECT count(*) FROM request_receipt WHERE request_key=?")
                                .param(key)
                                .query(Integer.class)
                                .single())
                .isZero();
    }
}
