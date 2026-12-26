package org.scholarflow.web;

import static org.assertj.core.api.Assertions.*;

import java.io.ByteArrayInputStream;
import java.nio.file.Path;
import java.util.UUID;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Function;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.io.TempDir;
import org.scholarflow.common.testing.RoleDatabase;
import org.scholarflow.web.application.RequestFingerprint;
import org.scholarflow.web.application.RequestFingerprint.Content;
import org.scholarflow.web.application.WriteReceipts;
import org.scholarflow.web.application.WriteReceipts.*;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.ObjectMapper;

@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class WriteReceiptsTest {
    private final RoleDatabase db = new RoleDatabase();
    private ConfigurableApplicationContext context;
    private JdbcClient jdbc;
    private WriteReceipts service;
    private RequestFingerprint fingerprint;
    private ObjectMapper mapper;
    private final Account actor = new Account(UUID.randomUUID());

    @BeforeAll
    void start(@TempDir Path root) throws Exception {
        context = db.start(WebApplication.class, root, RoleDatabase.Role.WEB);
        service = context.getBean(WriteReceipts.class);
        jdbc = context.getBean(JdbcClient.class);
        mapper = context.getBean(ObjectMapper.class);
        fingerprint = context.getBean(RequestFingerprint.class);
    }

    @AfterAll
    void stop() {
        try (db) {
            if (context != null) context.close();
        }
    }

    private Request request(UUID key) {
        return new Request(
                UUID.randomUUID(),
                key,
                "editSettings",
                "PATCH",
                "/api/v1/portals/" + actor.accountId() + "/settings",
                1L);
    }

    private Content json(String text) {
        return fingerprint.json(mapper.readTree(text));
    }

    private Outcome execute(Request req, Content body, Function<String, Result> write) {
        return service.execute(req, body, () -> actor, () -> 1L, write);
    }

    private Result unexpected(String ignored) {
        throw new AssertionError("unexpected write");
    }

    @Test
    void authorizationPrecedesReplayAndReplayPrecedesVersion() {
        UUID key = UUID.randomUUID();
        var body =
                json(
                        """
                {"policy":{"a":1,"b":2},"flags":[1,2]}
                """);
        Result result = new Result(200, UUID.randomUUID());
        Request first = request(key);
        assertThat(execute(first, body, k -> result).replayed()).isFalse();
        Request retry = request(key);
        var replay =
                service.execute(
                        retry,
                        json(
                                """
                {"flags":[1,2],"policy":{"b":2,"a":1}}
                """),
                        () -> actor,
                        () -> {
                            throw new AssertionError("late version check");
                        },
                        this::unexpected);
        assertThat(replay.replayed()).isTrue();
        assertThat(replay.requestId()).isEqualTo(retry.requestId()).isNotEqualTo(first.requestId());
        assertThat(replay.result()).isEqualTo(result);
        assertThatThrownBy(
                        () ->
                                service.execute(
                                        retry,
                                        body,
                                        () -> {
                                            throw new SecurityException();
                                        },
                                        () -> 1L,
                                        this::unexpected))
                .isInstanceOf(SecurityException.class);
        assertThatThrownBy(
                        () ->
                                execute(
                                        retry,
                                        json(
                                                """
                {"flags":[2,1],"policy":{"b":2,"a":1}}
                """),
                                        this::unexpected))
                .isInstanceOf(Conflict.class);
        assertThatThrownBy(
                        () ->
                                execute(
                                        new Request(
                                                UUID.randomUUID(),
                                                key,
                                                first.operation(),
                                                first.method(),
                                                "/api/v1/portals/"
                                                        + UUID.randomUUID()
                                                        + "/settings",
                                                1L),
                                        body,
                                        this::unexpected))
                .isInstanceOf(Conflict.class);
    }

    @Test
    void replaysContractTextReferenceWithoutParsingItAsUuid() {
        UUID key = UUID.randomUUID();
        var input = json("{}");
        // 与 contract.sql 的文本引用一致。
        execute(request(key), input, k -> new Result(200, "local/receipt"));
        var replay = execute(request(key), input, this::unexpected);
        assertThat(replay.replayed()).isTrue();
        assertThat(replay.result().reference()).isEqualTo("local/receipt");
    }

    @Test
    void staleOuterSnapshotReturnsConflictThenFreshTransactionReplays() {
        UUID key = UUID.randomUUID();
        var input = json("{}");
        var result = new Result(200, UUID.randomUUID());
        var manager = context.getBean(PlatformTransactionManager.class);
        var outer = new TransactionTemplate(manager);
        outer.setIsolationLevel(TransactionDefinition.ISOLATION_REPEATABLE_READ);
        var other = new TransactionTemplate(manager);
        other.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
        assertThatThrownBy(
                        () ->
                                outer.executeWithoutResult(
                                        status -> {
                                            assertThat(
                                                            jdbc.sql(
                                                                            "SELECT count(*) FROM request_receipt WHERE request_key=?")
                                                                    .param(key)
                                                                    .query(Integer.class)
                                                                    .single())
                                                    .isZero();
                                            other.executeWithoutResult(
                                                    s -> execute(request(key), input, k -> result));
                                            execute(request(key), input, this::unexpected);
                                        }))
                .isInstanceOf(Conflict.class);
        var replay = execute(request(key), input, this::unexpected);
        assertThat(replay.replayed()).isTrue();
        assertThat(replay.result()).isEqualTo(result);
    }

    @Test
    void staleFirstAttemptOrBusinessFailureCannotLeaveReceipts() {
        Request req = request(UUID.randomUUID());
        Content body = json("{}");
        assertThatThrownBy(
                        () -> service.execute(req, body, () -> actor, () -> 2L, this::unexpected))
                .isInstanceOf(Conflict.class);
        UUID id = UUID.randomUUID();
        assertThatThrownBy(
                        () ->
                                execute(
                                        req,
                                        body,
                                        k -> {
                                            jdbc.sql(
                                                            "INSERT INTO institution(id,name) VALUES (?,'fixture')")
                                                    .param(id)
                                                    .update();
                                            throw new IllegalStateException("rollback");
                                        }))
                .isInstanceOf(IllegalStateException.class);
        assertThat(
                        jdbc.sql("SELECT count(*) FROM institution WHERE id=?")
                                .param(id)
                                .query(Integer.class)
                                .single())
                .isZero();
        assertThat(
                        jdbc.sql("SELECT count(*) FROM request_receipt WHERE request_key=?")
                                .param(req.key())
                                .query(Integer.class)
                                .single())
                .isZero();
        assertThat(execute(req, body, k -> new Result(200, id)).replayed()).isFalse();
    }

    @Test
    void differentKeysCompetingForOneVersionCommitOnlyOnce() throws Exception {
        var target =
                jdbc.sql("INSERT INTO institution(name) VALUES ('original') RETURNING id")
                        .query(UUID.class)
                        .single();
        var ready = new CyclicBarrier(2);
        var input = json("{}");
        Callable<Boolean> submit =
                () -> {
                    var req =
                            new Request(
                                    UUID.randomUUID(),
                                    UUID.randomUUID(),
                                    "prepareResolution",
                                    "POST",
                                    "/api/v1/corrections/" + target + "/revisions",
                                    1L);
                    ready.await(10, TimeUnit.SECONDS);
                    try {
                        service.execute(
                                req,
                                input,
                                () -> actor,
                                () ->
                                        jdbc.sql(
                                                        "SELECT version FROM institution WHERE id=? FOR UPDATE")
                                                .param(target)
                                                .query(Long.class)
                                                .single(),
                                k -> {
                                    jdbc.sql("UPDATE institution SET version=version+1 WHERE id=?")
                                            .param(target)
                                            .update();
                                    return new Result(201, UUID.randomUUID());
                                });
                        return true;
                    } catch (Conflict stale) {
                        assertThat(stale).hasMessageContaining("版本");
                        return false;
                    }
                };
        try (var executor = Executors.newVirtualThreadPerTaskExecutor()) {
            var a = executor.submit(submit);
            var b = executor.submit(submit);
            assertThat(a.get(10, TimeUnit.SECONDS)).isNotEqualTo(b.get(10, TimeUnit.SECONDS));
        }
        assertThat(
                        jdbc.sql("SELECT version FROM institution WHERE id=?")
                                .param(target)
                                .query(Long.class)
                                .single())
                .isEqualTo(2L);
    }

    @Test
    void sameKeyWhileProcessingDoesNotWaitForCommitOrExecuteTwice() throws Exception {
        UUID key = UUID.randomUUID();
        Content body = json("{}");
        var entered = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        try (var executor = Executors.newVirtualThreadPerTaskExecutor()) {
            var first =
                    executor.submit(
                            () ->
                                    execute(
                                            request(key),
                                            body,
                                            k -> {
                                                entered.countDown();
                                                try {
                                                    assertThat(release.await(10, TimeUnit.SECONDS))
                                                            .isTrue();
                                                } catch (InterruptedException ex) {
                                                    throw new AssertionError(ex);
                                                }
                                                return new Result(200, UUID.randomUUID());
                                            }));
            try {
                assertThat(entered.await(10, TimeUnit.SECONDS)).isTrue();
                var second = executor.submit(() -> execute(request(key), body, this::unexpected));
                assertThatThrownBy(() -> second.get(3, TimeUnit.SECONDS))
                        .hasCauseInstanceOf(Conflict.class);
            } finally {
                release.countDown();
            }
            assertThat(executeAfterCommit(first, request(key), body).replayed()).isTrue();
        }
    }

    private Outcome executeAfterCommit(Future<Outcome> first, Request retry, Content body)
            throws Exception {
        var saved = first.get(10, TimeUnit.SECONDS);
        var replay = execute(retry, body, this::unexpected);
        assertThat(replay.result()).isEqualTo(saved.result());
        return replay;
    }

    @Test
    void guestAndAccountNamespacesAndFileBytesAreIndependent() throws Exception {
        UUID key = UUID.randomUUID();
        var req =
                new Request(
                        UUID.randomUUID(), key, "reportIssue", "POST", "/api/v1/corrections", null);
        var body = json("{}");
        var guest = new Guest(actor.accountId());
        var other = new Guest(UUID.randomUUID());
        for (Principal who : new Principal[] {guest, other, actor}) {
            var result =
                    service.execute(
                            req, body, () -> who, () -> 0, k -> new Result(201, UUID.randomUUID()));
            assertThat(result.replayed()).isFalse();
            assertThat(service.execute(req, body, () -> who, () -> 0, this::unexpected).result())
                    .isEqualTo(result.result());
        }
        var upload =
                new Request(
                        UUID.randomUUID(),
                        key,
                        "uploadProof",
                        "POST",
                        "/api/v1/claims/" + UUID.randomUUID() + "/attachments",
                        null);
        var fields = mapper.createObjectNode().put("type", "application/pdf");
        var content = fingerprint.upload(fields, new ByteArrayInputStream(new byte[] {1, 2}));
        execute(upload, content, k -> new Result(201, UUID.randomUUID()));
        var changed = fingerprint.upload(fields, new ByteArrayInputStream(new byte[] {1, 3}));
        assertThatThrownBy(() -> execute(upload, changed, this::unexpected))
                .isInstanceOf(Conflict.class);
    }

    @Test
    void lostRegistrationResponseNeverReissuesSessionOrStoresCredentials() {
        // T-31：模拟已提交但响应丢失。只有首次调用能进入注册逻辑。
        UUID key = UUID.randomUUID();
        var guest = new Guest(UUID.randomUUID());
        var req =
                new Request(
                        UUID.randomUUID(), key, "register", "POST", "/api/v1/registrations", null);
        String password = UUID.randomUUID().toString();
        var input =
                mapper.createObjectNode().put("login_name", "fixture").put("password", password);
        var body = fingerprint.json(input);
        var count = new AtomicInteger();
        Function<String, Result> create =
                k -> {
                    count.incrementAndGet();
                    return new Result(201, UUID.randomUUID());
                };
        service.execute(req, body, () -> guest, () -> 0, create);
        assertThatThrownBy(() -> service.execute(req, body, () -> guest, () -> 0, create))
                .isInstanceOf(Conflict.class)
                .hasMessageContaining("注册已完成");
        assertThat(count.get()).isOne();
        var row =
                jdbc.sql("SELECT row_to_json(r)::text FROM request_receipt r WHERE request_key=?")
                        .param(key)
                        .query(String.class)
                        .single();
        assertThat(row)
                .doesNotContain(
                        password,
                        "password",
                        "fixture",
                        guest.contextId().toString(),
                        "Set-Cookie");
        var independent = new RequestFingerprint(UUID.randomUUID().toString(), mapper);
        assertThatThrownBy(
                        () ->
                                service.execute(
                                        req, independent.json(input), () -> guest, () -> 0, create))
                .isInstanceOf(Conflict.class)
                .hasMessageContaining("内容不一致");
    }

    @Test
    void staleSnapshotWithIndependentKeysRollsBackOnlyLosingReceipt() {
        var target =
                jdbc.sql("INSERT INTO institution(name) VALUES ('snapshot') RETURNING id")
                        .query(UUID.class)
                        .single();
        var manager = context.getBean(PlatformTransactionManager.class);
        var outer = new TransactionTemplate(manager);
        outer.setIsolationLevel(TransactionDefinition.ISOLATION_REPEATABLE_READ);
        var other = new TransactionTemplate(manager);
        other.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
        var first = request(UUID.randomUUID());
        var second = request(UUID.randomUUID());
        var reviewer = new Account(UUID.randomUUID());
        var body = json("{}");
        java.util.function.LongSupplier lock =
                () ->
                        jdbc.sql("SELECT version FROM institution WHERE id=? FOR UPDATE")
                                .param(target)
                                .query(Long.class)
                                .single();
        assertThatThrownBy(
                        () ->
                                outer.executeWithoutResult(
                                        status -> {
                                            assertThat(version(target)).isEqualTo(1);
                                            other.executeWithoutResult(
                                                    inner ->
                                                            service.execute(
                                                                    first,
                                                                    body,
                                                                    () -> reviewer,
                                                                    lock,
                                                                    k -> {
                                                                        jdbc.sql(
                                                                                        "UPDATE institution SET version=version+1 WHERE id=?")
                                                                                .param(target)
                                                                                .update();
                                                                        return new Result(
                                                                                200, target);
                                                                    }));
                                            service.execute(
                                                    second,
                                                    body,
                                                    () -> actor,
                                                    lock,
                                                    this::unexpected);
                                        }))
                .isInstanceOf(Conflict.class)
                .hasMessageContaining("版本");
        assertThat(version(target)).isEqualTo(2);
        assertThat(
                        jdbc.sql(
                                        "SELECT request_key FROM request_receipt WHERE request_key IN (?,?)")
                                .params(first.key(), second.key())
                                .query(UUID.class)
                                .list())
                .containsExactly(first.key());
        assertThat(service.execute(first, body, () -> reviewer, lock, this::unexpected).replayed())
                .isTrue();
    }

    private long version(UUID target) {
        return jdbc.sql("SELECT version FROM institution WHERE id=?")
                .param(target)
                .query(Long.class)
                .single();
    }

    @Test
    void unrelatedDatabaseFailureStillPropagates() {
        var unavailable =
                new org.springframework.dao.DataAccessResourceFailureException(
                        "offline", new java.sql.SQLException("offline", "08006"));
        assertThatThrownBy(
                        () ->
                                service.execute(
                                        request(UUID.randomUUID()),
                                        json("{}"),
                                        () -> actor,
                                        () -> {
                                            throw unavailable;
                                        },
                                        this::unexpected))
                .isSameAs(unavailable);
    }
}
