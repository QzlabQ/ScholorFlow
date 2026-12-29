package org.scholarflow.web.http;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;

import jakarta.servlet.http.Cookie;
import java.nio.file.Path;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.io.TempDir;
import org.scholarflow.auth.api.Accounts;
import org.scholarflow.auth.api.Sessions;
import org.scholarflow.common.testing.RoleDatabase;
import org.scholarflow.web.WebApplication;
import org.scholarflow.web.security.CsrfTokens;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.datasource.SingleConnectionDataSource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.context.WebApplicationContext;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class TaskQueriesIT {
    private static final String TASKS = "/collection-tasks";
    private static final String STATS = "/collection-task-counts";
    private final RoleDatabase db = new RoleDatabase();
    private ConfigurableApplicationContext app;
    private JdbcClient web;
    private MockMvc mvc;
    private Cookie collector, admin, researcher;

    @BeforeAll
    void start(@TempDir Path storage) throws Exception {
        app = db.start(WebApplication.class, storage, RoleDatabase.Role.WEB);
        web = app.getBean(JdbcClient.class);
        mvc =
                MockMvcBuilders.webAppContextSetup((WebApplicationContext) app)
                        .alwaysDo(OperationEvidence::capture)
                        .addFilters(app.getBean(ApiFilter.class))
                        .build();
        collector = login("collector");
        admin = login("admin");
        researcher = login("researcher");
    }

    @AfterAll
    void stop() {
        if (app != null) app.close();
        db.close();
    }

    private Cookie login(String role) {
        var name = role + "_task";
        var account = app.getBean(Accounts.class).createResearcher(name, "CorrectHorse1!");
        web.sql("UPDATE user_account SET roles=ARRAY[?]::text[] WHERE id=?")
                .params(role, account.id())
                .update();
        return new Cookie(
                CsrfTokens.SESSION_COOKIE,
                app.getBean(Sessions.class).login(name, "CorrectHorse1!", false).token());
    }

    private JsonNode read(String path, Cookie cookie, int status) throws Exception {
        var request = get("https://localhost:443/api/v1" + path).secure(true);
        if (cookie != null) request.cookie(cookie);
        var response = mvc.perform(request).andReturn().getResponse();
        var body = app.getBean(ObjectMapper.class).readTree(response.getContentAsByteArray());
        assertThat(response.getStatus()).as("%s %s", path, body).isEqualTo(status);
        assertThat(body.path("request_id").asString())
                .isEqualTo(response.getHeader("X-Request-Id"));
        assertThat(body.toString())
                .doesNotContain(
                        "private-marker",
                        "raw_ref",
                        "lease_id",
                        "start_position",
                        "next_position",
                        "request_key");
        if (body.has("state")) {
            if (List.of("stopped", "success").contains(body.path("state").asString()))
                assertThat(response.getHeader("Retry-After")).isNull();
            else assertThat(response.getHeader("Retry-After")).isNotNull();
        }
        return body;
    }

    private UUID source(String name) {
        return web.sql(
                        """
            INSERT INTO data_source(source_name,endpoint,license_note,verified_at,enabled)
            VALUES (?,'https://example.invalid','模拟',now(),true) RETURNING id
            """)
                .param(name)
                .query(UUID.class)
                .single();
    }

    private UUID task(UUID source, String name, int days) {
        return web.sql(
                        """
            INSERT INTO collection_task(source_id,name,mode,scope,config_version,request_key,created_at,checkpoint)
            VALUES (?,?,'full','{"year_from":2020,"cursor":"private-marker","cutoff":"private-marker"}','1',
              gen_random_uuid()::text,(date_trunc('day',now() AT TIME ZONE 'Asia/Shanghai')-make_interval(days=>?))
              AT TIME ZONE 'Asia/Shanghai','private-marker') RETURNING id
            """)
                .params(source, name, days)
                .query(UUID.class)
                .single();
    }

    @Test
    void checksRolesPathsAndFilterBounds() throws Exception {
        String missing = TASKS + "/" + UUID.randomUUID();
        for (String path :
                List.of(
                        TASKS,
                        STATS,
                        missing,
                        missing + "/batches",
                        missing + "/batches/" + UUID.randomUUID() + "/entries")) {
            read(path, null, 401);
            read(path, researcher, 403);
        }
        read(missing, admin, 404);
        read(missing + "/batches", admin, 404);
        for (String query :
                List.of(
                        "?q=a&q=b",
                        "?page_size=101",
                        "?page=0",
                        "?page=9999999999",
                        "?state=unknown",
                        "?q=" + "a".repeat(201),
                        "?source_id=no",
                        "?cursor=1",
                        "/bad")) {
            read(TASKS + query, collector, 400);
        }
        read(STATS + "?page=1", admin, 400);
    }

    @Test
    void filtersAndPaginatesByCreationTimeAndCountsBeijingDays() throws Exception {
        UUID s = source("Example   Catalog");
        var first = task(s, "年报 2025", 1);
        var second = task(s, "年报 2026", 0);
        String scope = "?source_id=" + s;
        var result =
                read(TASKS + scope + "&state=queued&page_size=1&q=Example   Catalog", admin, 200);
        assertThat(result.path("total").asLong()).isEqualTo(2);
        assertThat(result.at("/items/0/task_id").asString()).isEqualTo(second.toString());
        assertThat(result.path("has_next").asBoolean()).isTrue();
        assertThat(
                        read(TASKS + scope + "&page_size=1&page=2", collector, 200)
                                .at("/items/0/task_id")
                                .asString())
                .isEqualTo(first.toString());
        for (String q : List.of("年报   2026", second.toString())) {
            assertThat(read(TASKS + scope + "&q=" + q, collector, 200).path("total").asLong())
                    .isOne();
        }
        assertThat(read(TASKS + scope + "&state=running", collector, 200).path("total").asLong())
                .isZero();
        var counts = read(STATS + scope, collector, 200);
        assertThat(counts.path("pending").asLong()).isEqualTo(2);
        assertThat(counts.path("today").asLong()).isOne();
        assertThat(read(STATS, admin, 200).path("pending").asLong()).isGreaterThanOrEqualTo(2);
        var detail = read(TASKS + "/" + first, collector, 200);
        assertThat(detail.path("scope").size()).isOne();
        assertThat(detail.at("/scope/year_from").asInt()).isEqualTo(2020);
        assertThat(detail.has("last_error")).isFalse();
        assertThat(detail.has("started_at")).isFalse();
    }

    @Test
    void showsOnlyCommittedBatchesAndKeepsErrorsSeparateFromRowCounts() throws Exception {
        UUID s = source("模拟批次"), task = task(s, "批次", 0), other = task(s, "其他", 0);
        String detail = TASKS + "/" + task, batches = detail + "/batches";
        try (var conn = db.openConnection(RoleDatabase.Role.WORKER)) {
            var worker = JdbcClient.create(new SingleConnectionDataSource(conn, true));
            worker.sql(
                            """
                UPDATE collection_task SET state='running',lease_id=gen_random_uuid(),lease_until=now()+interval '90 seconds',started_at=now()
                WHERE id=?
                """)
                    .param(task)
                    .update();
            conn.setAutoCommit(false);
            UUID batch =
                    worker.sql(
                                    """
                INSERT INTO processing_batch(task_id,source_id,batch_no,next_position) VALUES(?,?,1,'private-marker') RETURNING id
                """)
                            .params(task, s)
                            .query(UUID.class)
                            .single();
            var record =
                    worker.sql(
                                    """
                INSERT INTO source_record(source_id,source_url,collected_at,last_seen_at,license_note,raw_ref,digest)
                VALUES (?,'https://example.invalid',now(),now(),'模拟','private-marker',repeat('a',64)) RETURNING id
                """)
                            .param(s)
                            .query(UUID.class)
                            .single();
            worker.sql(
                            """
                INSERT INTO processing_entry(batch_id,row_no,source_id,record_id,result,raw_ref,rule_version,warnings,errors)
                SELECT ?,n,?,CASE WHEN n<>2 THEN CAST(? AS uuid) END,result,'private-marker','v1',
                    CASE WHEN n=1 THEN ARRAY['提醒一','提醒二'] ELSE '{}'::text[] END,
                    CASE WHEN n=2 THEN ARRAY['缺少标题','缺少日期'] ELSE '{}'::text[] END
                FROM (VALUES (4,'held'),(3,'duplicate'),(2,'rejected'),(1,'accepted')) r(n,result)
                """)
                    .params(batch, s, record)
                    .update();
            String entries = batches + "/" + batch + "/entries";
            assertThat(read(detail, admin, 200).at("/counts/processed_count").asLong()).isZero();
            assertThat(read(batches, collector, 200).path("total").asLong()).isZero();
            read(entries, admin, 404);
            conn.commit();
            var result = read(detail, collector, 200);
            assertThat(result.path("last_batch_id").asString()).isEqualTo(batch.toString());
            assertThat(result.at("/counts/processed_count").asInt()).isEqualTo(4);
            for (String key :
                    List.of("accepted", "held", "duplicate", "rejected", "warning", "error"))
                assertThat(result.at("/counts/" + key + "_count").asInt()).isOne();
            assertThat(read(batches, collector, 200).at("/items/0/counts"))
                    .isEqualTo(result.path("counts"));
            var page = read(entries + "?page=2&page_size=1", collector, 200);
            assertThat(page.path("batch_id").asString()).isEqualTo(batch.toString());
            assertThat(page.at("/items/0/row_no").asInt()).isEqualTo(2);
            assertThat(page.at("/items/0/errors").size()).isEqualTo(2);
            assertThat(page.at("/items/0").has("record_id")).isFalse();
            read(TASKS + "/" + other + "/batches/" + batch + "/entries", admin, 404);
            worker.sql(
                            """
                UPDATE collection_task SET state='failed',lease_id=NULL,lease_until=NULL,
                    last_error='private-marker',failure_stage='fetch',error_code='SOURCE_RATE_LIMITED',
                    failed_at=now(),retryable=true WHERE id=?
                """)
                    .param(task)
                    .update();
            conn.commit();
            assertThat(read(detail, admin, 200).at("/last_error/code").asString())
                    .isEqualTo("SOURCE_RATE_LIMITED");
            assertThat(read(STATS + "?source_id=" + s, admin, 200).path("failed").asInt()).isOne();
            worker.sql("UPDATE collection_task SET state='stopped',finished_at=now() WHERE id=?")
                    .param(task)
                    .update();
            conn.commit();
            assertThat(read(detail, admin, 200).has("finished_at")).isTrue();
        }
    }
}
