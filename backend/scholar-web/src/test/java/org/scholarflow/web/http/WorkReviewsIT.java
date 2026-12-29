package org.scholarflow.web.http;

import static org.assertj.core.api.Assertions.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;

import jakarta.servlet.http.Cookie;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.*;
import java.util.concurrent.*;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.io.TempDir;
import org.scholarflow.auth.api.Accounts;
import org.scholarflow.auth.api.Sessions;
import org.scholarflow.common.api.*;
import org.scholarflow.common.testing.RoleDatabase;
import org.scholarflow.processing.api.WorkReviews;
import org.scholarflow.web.WebApplication;
import org.scholarflow.web.application.RequestFingerprint;
import org.scholarflow.web.application.ReviewDecisions;
import org.scholarflow.web.security.CsrfTokens;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.datasource.SingleConnectionDataSource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.context.WebApplicationContext;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class WorkReviewsIT {
    private static final String API = "https://localhost:443/api/v1";
    private static final String QUEUE = "/achievement-reviews";
    private static final String BULK = "/achievement-approvals";
    private static final String REASON = "已核对原件，审核依据只供办理人查看";
    private final RoleDatabase database = new RoleDatabase();
    private ConfigurableApplicationContext app;
    private MockMvc mvc;
    private ObjectMapper json;
    private JdbcClient db;
    private Client reviewer, admin, reader;
    private Path testStorage;
    private UUID source;

    private record Client(UUID id, Cookie cookie, String csrf) {}

    @BeforeAll
    void start(@TempDir Path root) throws Exception {
        testStorage = root;
        app = database.start(WebApplication.class, root, RoleDatabase.Role.WEB);
        mvc =
                MockMvcBuilders.webAppContextSetup((WebApplicationContext) app)
                        .alwaysDo(OperationEvidence::capture)
                        .addFilters(app.getBean(ApiFilter.class))
                        .build();
        db = app.getBean(JdbcClient.class);
        json = app.getBean(ObjectMapper.class);
        reviewer = login("reviewer");
        admin = login("admin");
        reader = login("researcher");
        source = source(true);
    }

    @AfterAll
    void close() {
        if (app != null) app.close();
        database.close();
    }

    private Client login(String role) {
        return login(role, role + "_review");
    }

    private Client login(String role, String name) {
        var account = app.getBean(Accounts.class).createResearcher(name, "CorrectHorse1!");
        db.sql("UPDATE user_account SET roles=ARRAY[?]::text[] WHERE id=?")
                .params(role, account.id())
                .update();
        var token = app.getBean(Sessions.class).login(name, "CorrectHorse1!", false).token();
        return new Client(
                account.id(),
                new Cookie(CsrfTokens.SESSION_COOKIE, token),
                app.getBean(CsrfTokens.class).issue(CsrfTokens.sessionBinding(token)));
    }

    private UUID source(boolean verified) {
        return db.sql(
                        """
                INSERT INTO data_source(source_name,endpoint,license_note,enabled,verified_at)
                VALUES (?,'https://source.invalid','fixture',?,CASE WHEN ? THEN now() END) RETURNING id
                """)
                .params(UUID.randomUUID().toString(), verified, verified)
                .query(UUID.class)
                .single();
    }

    private JdbcClient fixtureWriter(java.sql.Connection connection) throws java.sql.SQLException {
        connection.setAutoCommit(false);
        var worker = JdbcClient.create(new SingleConnectionDataSource(connection, true));
        worker.sql(
                        "SELECT set_config('sf.request_id',gen_random_uuid()::text,true),set_config('sf.system_actor','fixture',true),set_config('sf.reason','fixture',true)")
                .query((rs, n) -> true)
                .single();
        return worker;
    }

    private UUID paper(String title, UUID... sources) throws Exception {
        try (var connection = database.openConnection(RoleDatabase.Role.WORKER)) {
            UUID id = insertPaper(fixtureWriter(connection), title, sources);
            connection.commit();
            return id;
        }
    }

    private UUID insertPaper(JdbcClient worker, String title, UUID... sources) {
        UUID id = UUID.randomUUID();
        int index = 0;
        for (UUID src : sources.length == 0 ? new UUID[] {source} : sources) {
            UUID record =
                    worker.sql(
                                    """
                        INSERT INTO source_record(source_id,source_url,collected_at,last_seen_at,license_note,raw_ref,digest)
                        VALUES (?,'https://source.invalid/work',now(),now(),'test','private/raw',repeat(md5(gen_random_uuid()::text),2))
                        RETURNING id
                        """)
                            .param(src)
                            .query(UUID.class)
                            .single();
            if (index++ == 0) {
                worker.sql(
                                """
                            INSERT INTO achievement(id,type,title,title_normalized,primary_source_id,quality_flags)
                            VALUES (?,'paper',?,lower(?),?,'{MISSING_YEAR}')
                            """)
                        .params(id, title, title, record)
                        .update();
                worker.sql("INSERT INTO paper(achievement_id) VALUES (?)").param(id).update();
            }
            worker.sql("INSERT INTO achievement_source(achievement_id,record_id) VALUES (?,?)")
                    .params(id, record)
                    .update();
        }
        return id;
    }

    private JsonNode call(MockHttpServletRequestBuilder request, Client client, int status)
            throws Exception {
        if (client != null) request.cookie(client.cookie());
        var response = mvc.perform(request.secure(true)).andReturn().getResponse();
        var result = json.readTree(response.getContentAsByteArray());
        assertThat(response.getStatus()).as("%s", result).isEqualTo(status);
        assertThat(result.path("request_id").asString())
                .isEqualTo(response.getHeader("X-Request-Id"));
        assertThat(result.path("schema_version").asString()).isEqualTo("1.0");
        assertThat(result.toString()).doesNotContain(REASON, "private/raw");
        return result;
    }

    private MockHttpServletRequestBuilder write(String path, Client client, UUID key, Object body) {
        return post(API + path)
                .contentType("application/json")
                .header("Origin", "https://localhost")
                .header("X-CSRF-Token", client.csrf())
                .header("Idempotency-Key", key.toString())
                .content(json.writeValueAsBytes(body));
    }

    private static String path(UUID work) {
        return "/achievements/" + work + "/decisions";
    }

    private static Map<String, Object> decision(long version, String status, String visibility) {
        return Map.of(
                "review_status",
                status,
                "visibility",
                visibility,
                "expected_version",
                version,
                "reason",
                REASON);
    }

    private static Map<String, Object> target(UUID work, long version) {
        return Map.of("achievement_id", work, "expected_version", version);
    }

    private static Map<String, Object> batch(Object... rows) {
        return Map.of("works", List.of(rows), "reason", REASON);
    }

    private int count(String sql, UUID id) {
        return db.sql(sql).param(id).query(Integer.class).single();
    }

    @Test
    void queueChecksAccessFiltersSourcesAndPages() throws Exception {
        UUID extra = source(true);
        UUID a = paper("Quantum   %_ 一", source, extra, extra);
        paper("Quantum   %_ 二");
        paper("Quantum   22");
        call(get(API + QUEUE), null, 401);
        call(get(API + QUEUE), reader, 403);
        var page =
                call(
                        get(API + QUEUE)
                                .param("review_status", "pending")
                                .param("q", " quantum  %_ ")
                                .param("page_size", "1"),
                        reviewer,
                        200);
        assertThat(page.get("total").asInt()).isEqualTo(2);
        assertThat(page.get("has_next").asBoolean()).isTrue();
        var second =
                call(
                        get(API + QUEUE)
                                .param("q", "quantum %_")
                                .param("page", "2")
                                .param("page_size", "1"),
                        admin,
                        200);
        assertThat(second.get("has_next").asBoolean()).isFalse();
        assertThat(page.at("/items/0/achievement_id"))
                .isNotEqualTo(second.at("/items/0/achievement_id"));
        var result =
                call(
                        get(API + QUEUE).param("q", a.toString().toUpperCase(Locale.ROOT)),
                        reviewer,
                        200);
        assertThat(result.get("total").asInt()).isOne();
        assertThat(result.at("/items/0/source_ids").size()).isEqualTo(2);
        assertThat(result.at("/items/0/quality_flags/0").asString()).isEqualTo("MISSING_YEAR");
        assertThat(
                        call(
                                        get(API + QUEUE)
                                                .param("q", a.toString())
                                                .param("review_status", "rejected"),
                                        admin,
                                        200)
                                .get("total")
                                .asInt())
                .isZero();
        call(get(API + QUEUE).param("page", "0"), admin, 400);
        call(get(API + QUEUE).param("page_size", "101"), admin, 400);
        call(get(API + QUEUE).param("review_status", "bad"), admin, 400);
        call(get(API + QUEUE).param("q", "a", "b"), admin, 400);
        call(get(API + QUEUE).param("unknown", "x"), admin, 400);
    }

    @Test
    void t23BulkReviewIsPrivateThenPublicationAndWithdrawalAffectEveryPortal() throws Exception {
        UUID work = paper("T23", source, source(true)), other = paper("同批");
        UUID first = addAuthor(work), second = addAuthor(work);
        UUID institution =
                db.sql("INSERT INTO institution(name,is_public) VALUES ('机构',true) RETURNING id")
                        .query(UUID.class)
                        .single();
        db.sql("INSERT INTO achievement_institution VALUES (?,?)")
                .params(work, institution)
                .update();
        var key = UUID.randomUUID();
        var body = batch(target(other, 1), target(work, 1));
        call(write(BULK, reviewer, key, body), reviewer, 403);
        var accepted = call(write(BULK, admin, key, body), admin, 200);
        assertThat(accepted.at("/items/0/achievement_id").asString()).isEqualTo(other.toString());
        assertThat(accepted.at("/items/1/review_status").asString()).isEqualTo("reviewed");
        assertThat(accepted.at("/items/1/visibility").asString()).isEqualTo("private");
        assertThat(accepted.at("/items/1/record_version").asInt()).isEqualTo(2);
        assertThat(accepted.at("/items/1/source_ids").size()).isEqualTo(2);
        assertPublic(work, institution, 0);
        var publishKey = UUID.randomUUID();
        var publish = decision(2, "reviewed", "public");
        var opened = call(write(path(work), reviewer, publishKey, publish), reviewer, 200);
        assertThat(opened.at("/work/visibility").asString()).isEqualTo("public");
        assertPublic(work, institution, 2);
        var snapshot =
                db.sql(
                                """
                INSERT INTO search_snapshot(entity_type,query_hash,page_size,index_version,candidate_ids,visible_ids)
                VALUES ('achievement','review-test',20,'v1',ARRAY[?]::uuid[],ARRAY[?]::uuid[]) RETURNING id
                """)
                        .params(work, work)
                        .query(UUID.class)
                        .single();
        db.sql("UPDATE portal_item SET visibility='private',version=version+1 WHERE portal_id=?")
                .param(first)
                .update();
        assertPublic(work, institution, 1);
        assertThat(search(snapshot, work).get("total").asInt()).isOne();
        assertThat(count("SELECT count(*) FROM public_portal_item WHERE portal_id=?", second))
                .isOne();
        var closed =
                call(
                        write(
                                path(work),
                                admin,
                                UUID.randomUUID(),
                                decision(3, "reviewed", "private")),
                        admin,
                        200);
        assertThat(closed.at("/work/record_version").asInt()).isEqualTo(4);
        assertPublic(work, institution, 0);
        var filtered = search(snapshot, work);
        assertThat(filtered.get("total").asInt()).isZero();
        assertThat(filtered.get("items").size()).isZero();
        assertThat(filtered.get("visibility_changed").asBoolean()).isTrue();
        var replay = call(write(path(work), reviewer, publishKey, publish), reviewer, 200);
        assertThat(replay.get("work")).isEqualTo(opened.get("work"));
        assertThat(replay.get("request_id")).isNotEqualTo(opened.get("request_id"));
        assertThat(call(write(BULK, admin, key, body), admin, 200).get("items"))
                .isEqualTo(accepted.get("items"));
        call(
                write(path(work), reviewer, publishKey, decision(2, "reviewed", "private")),
                reviewer,
                409);
        assertPublic(work, institution, 0);
        assertThat(
                        db.sql(
                                        """
                SELECT i.action FROM index_task i JOIN update_record u ON i.update_id=u.id
                WHERE u.entity_id=? AND i.state='pending' ORDER BY u.to_version
                """)
                                .param(work)
                                .query(String.class)
                                .list())
                .containsExactly("remove", "upsert", "remove");
        var reason =
                db.sql(
                                """
                SELECT l.reason FROM update_record u JOIN audit_log l ON u.audit_id=l.id
                WHERE u.entity_id=? AND u.to_version=3 AND l.operator_id=? AND l.request_id=?
                """)
                        .params(
                                work,
                                reviewer.id(),
                                UUID.fromString(opened.get("request_id").asString()))
                        .query(String.class)
                        .single();
        assertThat(reason).startsWith("work_review:").doesNotContain(REASON);
        var evidence =
                new ObjectReference(
                        ObjectReference.Area.PROOF, "reviews/" + reason.split(":")[1] + ".txt");
        try (var stream = app.getBean("proofStorage", ObjectStorage.class).open(evidence)) {
            assertThat(new String(stream.readAllBytes(), java.nio.charset.StandardCharsets.UTF_8))
                    .isEqualTo(REASON);
        }
    }

    private JsonNode search(UUID snapshot, UUID work) {
        // 模拟检索目录仍命中旧版本，数据库在返回前按当前公开范围再次核实。
        return json.readTree(
                db.sql("SELECT verify_work_page(?,'review-test',1,ARRAY[?]::uuid[])::text")
                        .params(snapshot, work)
                        .query(String.class)
                        .single());
    }

    private UUID addAuthor(UUID work) {
        UUID scholar =
                db.sql("INSERT INTO scholar(name,is_public) VALUES ('作者',true) RETURNING id")
                        .query(UUID.class)
                        .single();
        db.sql(
                        "INSERT INTO contribution(achievement_id,raw_name,scholar_id,confirmed) VALUES (?,'作者',?,true)")
                .params(work, scholar)
                .update();
        UUID portal =
                db.sql("INSERT INTO scholar_portal(scholar_id) VALUES (?) RETURNING id")
                        .param(scholar)
                        .query(UUID.class)
                        .single();
        db.sql("INSERT INTO portal_item(portal_id,achievement_id,visibility) VALUES (?,?,'public')")
                .params(portal, work)
                .update();
        return portal;
    }

    private void assertPublic(UUID work, UUID institution, int portals) {
        assertThat(count("SELECT count(*) FROM public_portal_item WHERE id=?", work))
                .isEqualTo(portals);
        assertThat(count("SELECT count(*) FROM public_work WHERE id=?", work))
                .isEqualTo(portals > 0 ? 1 : 0);
        assertThat(count("SELECT count(*) FROM institution_ranking WHERE id=?", institution))
                .isEqualTo(portals > 0 ? 1 : 0);
        assertThat(
                        count(
                                """
                SELECT count(*) FROM collaboration WHERE first_id IN
                (SELECT scholar_id FROM contribution WHERE achievement_id=?)
                """,
                                work))
                .isEqualTo(portals > 0 ? 1 : 0);
    }

    @Test
    void invalidOrUnauthorizedDecisionsDoNotAdvanceVersions() throws Exception {
        UUID id = paper("参数检查"), key = UUID.randomUUID();
        var path = path(id);
        var valid = decision(1, "rejected", "private");
        call(write(path, reader, key, valid), reader, 403);
        call(
                post(API + path)
                        .contentType("application/json")
                        .header("Idempotency-Key", key)
                        .content(json.writeValueAsBytes(valid)),
                admin,
                403);
        call(write(path, admin, key, decision(1, "rejected", "public")), admin, 400);
        call(write(path, admin, key, decision(1, "pending", "private")), admin, 400);
        call(write(path, admin, key, decision(0, "reviewed", "private")), admin, 400);
        var bad = new HashMap<>(valid);
        for (Object reason : List.of(1, " ", "\u00a0", "a" + (char) 0, "字".repeat(2001))) {
            bad.put("reason", reason);
            call(write(path, admin, key, bad), admin, 400);
        }
        call(write(path(UUID.randomUUID()), admin, key, valid), admin, 404);
        call(write(path, admin, key, decision(2, "reviewed", "public")), admin, 409);
        var result = call(write(path, admin, key, valid), admin, 200);
        assertThat(result.at("/work/review_status").asString()).isEqualTo("rejected");
        assertThat(result.at("/work/record_version").asInt()).isEqualTo(2);
        assertThat(count("SELECT count(*) FROM public_work WHERE id=?", id)).isZero();
    }

    @Test
    void invalidBatchAndAnyIneligibleMemberCancelEverything() throws Exception {
        UUID id = paper("普通成果"), other = paper("版本冲突"), key = UUID.randomUUID();
        var normal = target(id, 1);
        call(write(BULK, admin, key, batch()), admin, 400);
        call(write(BULK, admin, key, batch(normal, target(id, 2))), admin, 400);
        call(
                write(BULK, admin, key, batch(Collections.nCopies(101, normal).toArray())),
                admin,
                400);
        call(write(BULK, admin, key, batch(normal, target(other, 2))), admin, 409);
        call(write(BULK, admin, key, batch(normal, target(UUID.randomUUID(), 1))), admin, 409);
        var unverified = paper("多来源", source, source(false));
        var disputed = paper("隐私争议");
        db.sql(
                        """
                INSERT INTO correction_request(request_key,target_type,target_id,expected_version,issue_type,reason,evidence_ref,receipt_digest)
                VALUES (gen_random_uuid()::text,'achievement',?,1,'privacy','fixture','fixture',repeat('a',64))
                """)
                .param(disputed)
                .update();
        var candidate = paper("待消歧");
        try (var connection = database.openConnection(RoleDatabase.Role.WORKER)) {
            JdbcClient.create(new SingleConnectionDataSource(connection, true))
                    .sql(
                            """
                    INSERT INTO match_candidate(entity_type,left_id,right_id,evidence_level,evidence_ref,algorithm_version)
                    VALUES ('achievement',?,?,'possible','fixture','v1')
                    """)
                    .params(other, candidate)
                    .update();
        }
        for (UUID bad : List.of(unverified, disputed, candidate, other)) {
            call(write(BULK, admin, key, batch(normal, target(bad, 1))), admin, 409);
        }
        assertThat(count("SELECT count(*) FROM request_receipt WHERE request_key=?", key)).isZero();
        assertThat(count("SELECT count(*) FROM update_record WHERE entity_id=?", id)).isOne();
        call(write(BULK, admin, key, batch(normal)), admin, 200);
        call(write(BULK, admin, UUID.randomUUID(), batch(target(id, 2))), admin, 409);
    }

    @Test
    void activeMergePreventsRepublishingAnAbsorbedWork() throws Exception {
        UUID master = paper("合并保留"), absorbed = paper("合并吸收");
        try (var connection = database.openConnection(RoleDatabase.Role.WORKER)) {
            JdbcClient.create(new SingleConnectionDataSource(connection, true))
                    .sql(
                            """
                    INSERT INTO match_candidate(entity_type,left_id,right_id,evidence_level,evidence_ref,algorithm_version)
                    VALUES ('achievement',?,?,'strong','fixture','v1')
                    """)
                    .params(master, absorbed)
                    .update();
        }
        db.sql("UPDATE match_candidate SET decision='accepted',reviewer_id=? WHERE left_id=?")
                .params(admin.id(), master)
                .update();
        db.sql(
                        """
                WITH logged AS (
                    INSERT INTO audit_log(request_id,object_type,object_id,operator_id,action,reason)
                    VALUES (gen_random_uuid(),'achievement',?,?,'merge','confirmed') RETURNING id)
                INSERT INTO merge_event(candidate_id,master_id,absorbed_id,decision_log_id,before_ref,provenance,algorithm_version)
                SELECT c.id,c.left_id,c.right_id,logged.id,'snapshot','{}',c.algorithm_version
                FROM match_candidate c CROSS JOIN logged WHERE c.left_id=?
                """)
                .params(master, admin.id(), master)
                .update();
        call(
                write(
                        path(absorbed),
                        reviewer,
                        UUID.randomUUID(),
                        decision(1, "reviewed", "public")),
                reviewer,
                409);
        call(
                write(
                        BULK,
                        admin,
                        UUID.randomUUID(),
                        batch(target(master, 1), target(absorbed, 1))),
                admin,
                409);
        assertThat(count("SELECT count(*) FROM update_record WHERE entity_id=?", absorbed)).isOne();
    }

    @Test
    void authorshipDisputeBlocksBulkApprovalOfTheParentWork() throws Exception {
        UUID id = paper("署名争议");
        UUID author =
                db.sql(
                                "INSERT INTO contribution(achievement_id,raw_name) VALUES (?,'作者') RETURNING id")
                        .param(id)
                        .query(UUID.class)
                        .single();
        db.sql(
                        """
                INSERT INTO correction_request(request_key,target_type,target_id,expected_version,issue_type,reason,evidence_ref,receipt_digest)
                VALUES(gen_random_uuid()::text,'contribution',?,1,'authorship','fixture','fixture',repeat('b',64))
                """)
                .param(author)
                .update();
        db.sql("UPDATE correction_request SET state='processing',handler_id=? WHERE target_id=?")
                .params(admin.id(), author)
                .update();
        var body = batch(target(id, 1));
        var key = UUID.randomUUID();
        call(write(BULK, admin, key, body), admin, 409);
        db.sql(
                        "UPDATE correction_request SET state='rejected',decision_reason='fixture' WHERE target_id=?")
                .param(author)
                .update();
        call(write(BULK, admin, key, body), admin, 200);
    }

    @Test
    void competingBatchesLockInStableOrderAndOnlyOneCanCommit() throws Exception {
        UUID a = paper("并发甲"), b = paper("并发乙");
        var gate = new CyclicBarrier(2);
        var another = login("admin", "admin_concurrent");
        try (var pool = Executors.newVirtualThreadPerTaskExecutor()) {
            var one = pool.submit(() -> concurrentApproval(gate, admin, a, b));
            var two = pool.submit(() -> concurrentApproval(gate, another, b, a));
            assertThat(List.of(one.get(15, TimeUnit.SECONDS), two.get(15, TimeUnit.SECONDS)))
                    .containsExactlyInAnyOrder(200, 409);
        }
        for (UUID id : List.of(a, b)) {
            assertThat(count("SELECT count(*) FROM update_record WHERE entity_id=?", id))
                    .isEqualTo(2);
        }
    }

    private int concurrentApproval(CyclicBarrier gate, Client actor, UUID first, UUID second)
            throws Exception {
        var body = batch(target(first, 1), target(second, 1));
        var request =
                write(BULK, actor, UUID.randomUUID(), body).cookie(actor.cookie()).secure(true);
        gate.await(10, TimeUnit.SECONDS);
        return mvc.perform(request).andReturn().getResponse().getStatus();
    }

    @Test
    void oneHundredDistinctRecordsAreReturnedInRequestOrder() throws Exception {
        var ids = new ArrayList<UUID>();
        try (var connection = database.openConnection(RoleDatabase.Role.WORKER)) {
            var worker = fixtureWriter(connection);
            for (int n = 0; n < 100; n++) ids.add(insertPaper(worker, "批量审核 " + n));
            connection.commit();
        }
        var body = batch(ids.stream().map(id -> target(id, 1)).toArray());
        var response = call(write(BULK, admin, UUID.randomUUID(), body), admin, 200);
        assertThat(response.get("items").size()).isEqualTo(100);
        for (int n = 0; n < ids.size(); n++) {
            var item = response.get("items").get(n);
            assertThat(item.get("achievement_id").asString()).isEqualTo(ids.get(n).toString());
            assertThat(item.get("visibility").asString()).isEqualTo("private");
            assertThat(item.get("record_version").asLong()).isEqualTo(2);
        }
    }

    @Test
    void checksTheSessionAgainInsideTheWriteTransaction() throws Exception {
        UUID work = paper("退出后不得提交"), key = UUID.randomUUID();
        var grant = app.getBean(Sessions.class).login("admin_review", "CorrectHorse1!", false);
        var session = app.getBean(Sessions.class).resolve(grant.token()).orElseThrow();
        var context =
                new RequestContext(
                        UUID.randomUUID(), "1.0", Optional.of(new Operator.Human(admin.id())));
        var caller = new ReviewDecisions.Reviewer(context, session.id());
        var service = app.getBean(ReviewDecisions.class);
        var content =
                app.getBean(RequestFingerprint.class)
                        .json(json.valueToTree(batch(target(work, 1))));
        app.getBean(Sessions.class).logout(grant.token());
        assertThatThrownBy(
                        () ->
                                service.approve(
                                        caller,
                                        key,
                                        content,
                                        List.of(new WorkReviews.Target(work, 1)),
                                        REASON))
                .isInstanceOf(org.scholarflow.auth.api.UnauthenticatedException.class);
        assertThat(count("SELECT count(*) FROM request_receipt WHERE request_key=?", key)).isZero();
        assertThat(count("SELECT count(*) FROM update_record WHERE entity_id=?", work)).isOne();
    }

    @Test
    void unavailableEvidenceStorageBlocksNewDecisionsButNotReplay() throws Exception {
        var work = paper("审核依据");
        var key = UUID.randomUUID();
        var body = decision(1, "reviewed", "private");
        var first = call(write(path(work), admin, key, body), admin, 200);
        var dir = testStorage.resolve("proof");
        var offline = testStorage.resolve("offline-proof");
        // 只临时改名本测试类的临时存储目录，不访问本地开发数据。
        Files.move(dir, offline);
        try {
            var replay = call(write(path(work), admin, key, body), admin, 200);
            assertThat(replay.get("work")).isEqualTo(first.get("work"));
            var newKey = UUID.randomUUID();
            call(write(path(work), admin, newKey, decision(2, "reviewed", "public")), admin, 503);
            assertThat(count("SELECT count(*) FROM request_receipt WHERE request_key=?", newKey))
                    .isZero();
            assertThat(count("SELECT count(*) FROM update_record WHERE entity_id=?", work))
                    .isEqualTo(2);
        } finally {
            Files.move(offline, dir);
        }
    }

    @Test
    void t20AuditFailureCancelsPublication() throws Exception {
        var work = paper("回滚");
        var context =
                new RequestContext(
                        UUID.randomUUID(),
                        "1.0",
                        Optional.of(new Operator.Human(UUID.randomUUID())));
        var service = app.getBean(WorkReviews.class);
        var tx = new TransactionTemplate(app.getBean(PlatformTransactionManager.class));
        assertThatThrownBy(
                        () ->
                                tx.executeWithoutResult(
                                        s ->
                                                service.decide(
                                                        context,
                                                        new WorkReviews.Target(work, 1),
                                                        new WorkReviews.Decision(
                                                                WorkReviews.Status.reviewed, true),
                                                        UUID.randomUUID())))
                .isInstanceOf(org.springframework.dao.DataIntegrityViolationException.class)
                .rootCause()
                .isInstanceOfSatisfying(
                        java.sql.SQLException.class,
                        e -> assertThat(e.getSQLState()).isEqualTo("23503"));
        assertThat(count("SELECT count(*) FROM update_record WHERE entity_id=?", work)).isOne();
        assertThat(count("SELECT count(*) FROM public_work WHERE id=?", work)).isZero();
    }
}
