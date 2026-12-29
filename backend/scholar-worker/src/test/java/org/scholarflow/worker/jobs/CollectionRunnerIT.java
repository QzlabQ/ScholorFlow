package org.scholarflow.worker.jobs;

import static java.nio.charset.StandardCharsets.UTF_8;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.awaitility.Awaitility.await;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.AdditionalAnswers.delegatesTo;
import static org.mockito.Mockito.*;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.net.URI;
import java.net.http.HttpHeaders;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import javax.net.ssl.SSLSession;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;
import org.scholarflow.collection.api.BatchCommits;
import org.scholarflow.collection.api.CollectionFailure;
import org.scholarflow.collection.api.CollectionRunner;
import org.scholarflow.collection.api.SourceHttpClient;
import org.scholarflow.collection.api.TaskIndexSync;
import org.scholarflow.collection.api.TaskLeases;
import org.scholarflow.collection.api.TaskLeases.Lease;
import org.scholarflow.collection.api.TaskQueries;
import org.scholarflow.collection.infrastructure.CrossrefReader;
import org.scholarflow.collection.infrastructure.JdbcBatchCommits;
import org.scholarflow.collection.infrastructure.OpenAlexReader;
import org.scholarflow.collection.infrastructure.ScheduledCollectionRunner;
import org.scholarflow.common.api.AuditTrail;
import org.scholarflow.common.api.AuditWriteException;
import org.scholarflow.common.api.ObjectReference;
import org.scholarflow.common.api.ObjectStorage;
import org.scholarflow.common.api.Operator;
import org.scholarflow.common.api.RequestContext;
import org.scholarflow.common.testing.RoleDatabase;
import org.scholarflow.notification.infrastructure.AuditConfiguration;
import org.scholarflow.processing.api.MatchDecisions;
import org.scholarflow.processing.api.RecordCleaner;
import org.scholarflow.processing.api.WorkReviews;
import org.scholarflow.processing.api.WorkWriter;
import org.scholarflow.processing.infrastructure.JdbcMatchDecisions;
import org.scholarflow.processing.infrastructure.JdbcWorkReviews;
import org.scholarflow.search.api.PublicDetails;
import org.scholarflow.search.api.SearchReader;
import org.scholarflow.search.infrastructure.PublicDetailsConfiguration;
import org.scholarflow.worker.WorkerApplication;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.datasource.SingleConnectionDataSource;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/** COL-10 端到端调度集成测试：覆盖 full/incremental/file 三种模式、区间重叠、编号复查、空批次、停止后重跑、数量汇总与 T-26。 */
@Timeout(90)
class CollectionRunnerIT {
    private final RoleDatabase database = new RoleDatabase();
    private ConfigurableApplicationContext app;
    private SingleConnectionDataSource webConnection;
    private JdbcClient web;
    private JdbcClient db;
    private TaskLeases leases;
    private BatchCommits commits;
    private ObjectStorage storage;
    private RecordCleaner cleaner;
    private OpenAlexReader openAlex;
    private CrossrefReader crossref;
    private TaskQueries queries;
    private TaskIndexSync indexSync;
    private UUID collectorId;

    @BeforeEach
    void start(@TempDir Path storageRoot) throws Exception {
        app = database.start(WorkerApplication.class, storageRoot, RoleDatabase.Role.WORKER);
        webConnection =
                new SingleConnectionDataSource(
                        database.openConnection(RoleDatabase.Role.WEB), true);
        web = JdbcClient.create(webConnection);
        db = app.getBean(JdbcClient.class);
        leases = app.getBean(TaskLeases.class);
        commits = app.getBean(BatchCommits.class);
        storage = app.getBean(ObjectStorage.class);
        cleaner = app.getBean(RecordCleaner.class);
        openAlex = app.getBean(OpenAlexReader.class);
        crossref = app.getBean(CrossrefReader.class);
        queries = app.getBean(TaskQueries.class);
        indexSync = app.getBean(TaskIndexSync.class);
        collectorId =
                web.sql(
                                "INSERT INTO user_account(login_name,credential_ref,roles) VALUES ('col_runner','ref','{collector,admin}') RETURNING id")
                        .query(UUID.class)
                        .single();
    }

    @AfterEach
    void stop() {
        if (webConnection != null) webConnection.destroy();
        if (app != null) app.close();
        database.close();
    }

    @Test
    void fullIncrementalOverlapEmptyBatchAndRecordIdRecheck() {
        UUID sourceId = createSource("D01 OpenAlex 作品", "https://api.openalex.org/works", "CC0");
        var requested = new ArrayList<URI>();
        var runner =
                new ScheduledCollectionRunner(
                        db,
                        (lease, uri, headers) -> {
                            requested.add(uri);
                            if (requested.size() == 1) {
                                return ok(
                                        """
                                        {"meta":{"next_cursor":"c2"},"results":[
                                          {"id":"https://openalex.org/W1","title":"Paper One","publication_year":2024,"doi":"https://doi.org/10.1000/oa-1","authorships":[{"author":{"display_name":"林甲"}}]},
                                          {"id":"https://openalex.org/W2","title":"   ","publication_year":2024}
                                        ]}""");
                            }
                            if (requested.size() == 2) {
                                return ok(
                                        """
                                        {"meta":{"next_cursor":null},"results":[
                                          {"id":"https://openalex.org/W3","title":"Missing Year","authorships":[{"author":{"display_name":"周乙"}}]}
                                        ]}""");
                            }
                            return ok("{\"meta\":{\"next_cursor\":null},\"results\":[]}");
                        },
                        commits,
                        storage,
                        cleaner,
                        openAlex,
                        crossref,
                        indexSync,
                        "open-alex-secret",
                        Clock.systemUTC());

        // 1. full 模式多页抓取（含正常行、空标题拒绝行、缺年份警告行），且 API Key 不落库
        UUID fullTask = enqueueTask(sourceId, "full-1", "full", "{\"year_from\":2020}", null, null);
        runOnce(runner, fullTask);
        var fullSummary = queries.getTask(fullTask).orElseThrow();
        assertThat(fullSummary.summary().state()).isEqualTo("success");
        assertThat(fullSummary.summary().counts().processedCount()).isEqualTo(3);
        assertThat(fullSummary.summary().counts().acceptedCount()).isEqualTo(2);
        assertThat(fullSummary.summary().counts().rejectedCount()).isEqualTo(1);
        assertThat(fullSummary.summary().counts().warningCount()).isEqualTo(1);
        assertThat(fullSummary.summary().counts().errorCount()).isEqualTo(1);
        assertThat(
                        db.sql(
                                        "SELECT count(*) FROM source_record WHERE source_url LIKE '%open-alex-secret%'")
                                .query(Integer.class)
                                .single())
                .isZero();

        // 2. incremental 首次与二次运行：第二次从上次成功 cutoff 向前重叠 1 天，且空批次正常结束
        UUID inc1 =
                enqueueTask(
                        sourceId,
                        "inc-1",
                        "incremental",
                        "{\"year_from\":2020,\"updated_since\":\"2026-12-20T00:00:00Z\",\"cutoff\":\"2026-12-22T10:00:00Z\"}",
                        null,
                        null);
        runOnce(runner, inc1);
        assertThat(queries.getTask(inc1).orElseThrow().summary().state()).isEqualTo("success");
        assertThat(queries.getTask(inc1).orElseThrow().summary().counts().processedCount())
                .isZero();

        UUID inc2 =
                enqueueTask(
                        sourceId,
                        "inc-2",
                        "incremental",
                        "{\"year_from\":2020,\"updated_since\":\"2026-12-22T00:00:00Z\",\"cutoff\":\"2026-12-23T08:00:00Z\"}",
                        null,
                        null);
        runOnce(runner, inc2);
        assertThat(requested.getLast().toString())
                .contains("from_updated_date%3A2026-12-21")
                .contains("to_updated_date%3A2026-12-23");
        assertThat(queries.getTask(inc2).orElseThrow().summary().state()).isEqualTo("success");

        // 3. Crossref 按 record_ids 与空库已有编号复查
        UUID crossrefSource =
                createSource("D03 Crossref 出版登记", "https://api.crossref.org/works", "Crossref");
        var crRunner =
                new ScheduledCollectionRunner(
                        db,
                        (lease, uri, headers) ->
                                ok(
                                        """
                                        {"status":"ok","message":{"DOI":"10.1000/sf-cr-1","title":["Crossref Work"],"published":{"date-parts":[[2024,5]]}}}"""),
                        commits,
                        storage,
                        cleaner,
                        openAlex,
                        crossref,
                        indexSync,
                        "",
                        Clock.systemUTC());
        UUID crFull =
                enqueueTask(
                        crossrefSource,
                        "cr-recheck",
                        "full",
                        "{\"record_ids\":[\"10.1000/sf-cr-1\"]}",
                        null,
                        null);
        runOnce(crRunner, crFull);
        assertThat(queries.getTask(crFull).orElseThrow().summary().counts().acceptedCount())
                .isEqualTo(1);

        // incremental 无显式 record_ids 时，自动复查 source_record 中已有编号并判重
        UUID crInc =
                enqueueTask(
                        crossrefSource,
                        "cr-existing",
                        "incremental",
                        "{\"updated_since\":\"2026-12-20T00:00:00Z\",\"cutoff\":\"2026-12-21T00:00:00Z\"}",
                        null,
                        null);
        runOnce(crRunner, crInc);
        assertThat(queries.getTask(crInc).orElseThrow().summary().counts().duplicateCount())
                .isEqualTo(1);
    }

    // QA-04 / T-20、T-25。对同一个任务连续注入故障，避免把重新导入误判为断点恢复。
    @Test
    void resumesFromCommittedPageAfterStorageFailureRollbackAndWorkerExit() throws Exception {
        UUID source = createSource("D01 OpenAlex 作品", "https://api.openalex.org/works", "CC0");
        UUID task = enqueueTask(source, "recovery", "full", "{\"year_from\":2020}", null, null);
        var cursors = new ArrayList<String>();
        var originals = new ArrayList<ObjectReference>();
        var runner = recoveryRunner(cursors, originals);
        var initial = leases.claim().orElseThrow();
        var failure =
                assertThrows(
                        CollectionFailure.class,
                        () -> runner.run(initial, () -> leases.active(initial)));
        assertThat(failure.failure().kind()).isEqualTo(TaskLeases.FailureKind.NETWORK);
        assertThat(leases.fail(initial, failure.failure())).isTrue();
        assertThat(originals).hasSize(1);
        assertFirstPageOnly(task);

        var retry = claimRetry(task, "c2");
        // 只在隔离测试库拒绝下一次批次审计。此时原件已保存，正式变更必须一起回滚。
        try (var connection = database.openMigrationConnection();
                var sql = connection.createStatement()) {
            sql.execute(
                    "ALTER TABLE audit_log ADD CONSTRAINT reject_batch CHECK (action <> 'commit_batch') NOT VALID");
            try {
                assertThatThrownBy(() -> runner.run(retry, () -> leases.active(retry)))
                        .isInstanceOf(AuditWriteException.class);
            } finally {
                sql.execute("ALTER TABLE audit_log DROP CONSTRAINT reject_batch");
            }
        }
        assertThat(originals).hasSize(2);
        var second = originals.getLast();
        assertThat(second).isNotEqualTo(originals.getFirst());
        byte[] saved;
        try (var raw = storage.open(second)) {
            saved = raw.readAllBytes();
        }
        assertThat(new String(saved, UTF_8)).contains("https://openalex.org/W2");
        assertThat(leases.fail(retry)).isTrue();
        assertFirstPageOnly(task);

        var interrupted = claimRetry(task, "c2");
        runner.run(interrupted, () -> leases.active(interrupted));
        assertThat(originals).hasSize(3);
        assertThat(originals.getLast()).isEqualTo(second);
        try (var raw = storage.open(second)) {
            assertThat(raw.readAllBytes()).isEqualTo(saved);
        }
        var last = commits.latest(interrupted).orElseThrow();
        assertThat(last.number()).isEqualTo(2);
        assertThat(last.next()).isNull();

        // 末批已提交，进程在确认任务成功前退出，不再续期。
        assertThat(
                        db.sql(
                                        """
                UPDATE collection_task SET lease_until=clock_timestamp()+interval '1 second'
                WHERE id=? AND lease_id=?
                """)
                                .params(task, interrupted.leaseId())
                                .update())
                .isOne();
        await().atMost(Duration.ofSeconds(8)).until(leases::recoverOne);
        var successor = claimRetry(task, null);
        assertThat(commits.latest(successor)).contains(last);
        assertThat(leases.complete(interrupted)).isFalse();
        var stale =
                new BatchCommits.Batch(interrupted, UUID.randomUUID(), 3, null, "stale", List.of());
        assertThatThrownBy(() -> commits.commit(stale)).isInstanceOf(BatchCommits.Conflict.class);
        runner.run(successor, () -> leases.active(successor));
        assertThat(leases.complete(successor)).isTrue();

        assertThat(cursors).containsExactly("*", "c2", "c2", "c2");
        assertThat(
                        db.sql(
                                        "SELECT lease_id FROM task_attempt WHERE task_id=? AND ended_at IS NOT NULL ORDER BY retry_count")
                                .param(task)
                                .query(UUID.class)
                                .list())
                .doesNotHaveDuplicates()
                .containsExactly(
                        initial.leaseId(),
                        retry.leaseId(),
                        interrupted.leaseId(),
                        successor.leaseId());
        var summary = queries.getTask(task).orElseThrow().summary();
        assertThat(summary.state()).isEqualTo("success");
        assertThat(summary.retryCount()).isEqualTo(3);
        assertThat(summary.counts().processedCount()).isEqualTo(2);
        assertThat(summary.counts().acceptedCount()).isEqualTo(2);
        assertThat(db.sql("SELECT count(*) FROM achievement").query(Integer.class).single())
                .isEqualTo(2);
        assertThat(db.sql("SELECT raw_ref FROM source_record").query(String.class).list())
                .containsExactlyInAnyOrder(originals.getFirst().key(), second.key());
    }

    private Lease claimRetry(UUID task, String checkpoint) {
        assertThat(
                        db.sql(
                                        "UPDATE collection_task SET next_run_at=clock_timestamp() WHERE id=? AND state='retry'")
                                .param(task)
                                .update())
                .isOne();
        var next = leases.claim().orElseThrow();
        assertThat(next.taskId()).isEqualTo(task);
        assertThat(next.checkpoint()).isEqualTo(checkpoint);
        return next;
    }

    private void assertFirstPageOnly(UUID task) {
        assertThat(
                        db.sql("SELECT checkpoint FROM collection_task WHERE id=?")
                                .param(task)
                                .query(String.class)
                                .single())
                .isEqualTo("c2");
        assertThat(queries.getTask(task).orElseThrow().summary().counts().processedCount()).isOne();
        for (String table :
                List.of("processing_batch", "source_record", "achievement", "update_record"))
            assertThat(db.sql("SELECT count(*) FROM " + table).query(Integer.class).single())
                    .as(table)
                    .isOne();
    }

    private CollectionRunner recoveryRunner(List<String> cursors, List<ObjectReference> originals)
            throws IOException {
        var objects = mock(ObjectStorage.class, delegatesTo(storage));
        var writes = new AtomicInteger();
        doAnswer(
                        invocation -> {
                            if (writes.incrementAndGet() == 2)
                                throw new IOException("storage unavailable");
                            var ref =
                                    storage.put(
                                            invocation.getArgument(0),
                                            invocation.getArgument(1),
                                            invocation.getArgument(2));
                            originals.add(ref);
                            return ref;
                        })
                .when(objects)
                .put(anyString(), any(), anyString());
        var batches =
                new JdbcBatchCommits(
                        db,
                        app.getBean(PlatformTransactionManager.class),
                        leases,
                        objects,
                        app.getBean(WorkWriter.class),
                        app.getBean(AuditTrail.class));
        return new ScheduledCollectionRunner(
                db,
                (lease, uri, headers) -> {
                    String cursor =
                            Arrays.stream(uri.getQuery().split("&"))
                                    .filter(part -> part.startsWith("cursor="))
                                    .findFirst()
                                    .orElseThrow()
                                    .substring("cursor=".length());
                    cursors.add(cursor);
                    return ok(
                            switch (cursor) {
                                case "*" ->
                                        """
                                {"meta":{"next_cursor":"c2"},"results":[
                                  {"id":"https://openalex.org/W1","title":"First paper","publication_year":2024,"authorships":[{"author":{"display_name":"林甲"}}]}]}""";
                                case "c2" ->
                                        """
                                {"meta":{"next_cursor":null},"results":[
                                  {"id":"https://openalex.org/W2","title":"Second paper","publication_year":2025,"authorships":[{"author":{"display_name":"周乙"}}]}]}""";
                                default -> throw new AssertionError("未预期的分页位置");
                            });
                },
                batches,
                storage,
                cleaner,
                openAlex,
                crossref,
                indexSync,
                "fixture",
                Clock.systemUTC());
    }

    @Test
    void fileModeStopThenRerunAndSummaryCountsAcrossFourTypes() throws Exception {
        // 105 行 CSV 在第 1 批（100 行）提交后请求停止，随后以 previous_task_id 重跑
        UUID sourceId = createSource("模拟D02", "文件导入，快照 D02", "仅测试");
        var csv =
                new StringBuilder(
                        "source_name,file_version,source_record_id,source_url,title,authors,year,doi\n");
        for (int i = 1; i <= 105; i++) {
            String title = i == 2 ? " " : "Paper " + i;
            String year = i == 3 ? "" : "2024";
            csv.append(
                    "模拟D02,sim-v1,id-%d,https://data.invalid/p/%d,%s,林甲|周乙,%s,10.1000/f-%d\n"
                            .formatted(i, i, title, year, i));
        }
        UUID importId = saveImport(sourceId, "csv", csv.toString().getBytes(UTF_8));
        UUID firstTask =
                enqueueTask(
                        sourceId,
                        "file-stop",
                        "file",
                        "{\"import_id\":\"" + importId + "\"}",
                        importId,
                        null);
        Lease lease = leases.claim().orElseThrow();
        assertThat(lease.taskId()).isEqualTo(firstTask);
        var stoppedCommits = new AtomicInteger();
        var runner =
                new ScheduledCollectionRunner(
                        db,
                        (l, u, h) -> ok("{}"),
                        new BatchCommits() {
                            @Override
                            public ObjectReference saveOriginal(Lease l, byte[] payload)
                                    throws java.io.IOException {
                                return commits.saveOriginal(l, payload);
                            }

                            @Override
                            public Committed commit(Batch batch) throws java.io.IOException {
                                Committed committed = commits.commit(batch);
                                if (stoppedCommits.incrementAndGet() == 1) {
                                    // 第 1 批提交后触发停止请求，第 2 批不得提交
                                    web.sql(
                                                    "SELECT control_task(id, version, ?, 'stop', gen_random_uuid()) FROM collection_task WHERE id = ?")
                                            .params(collectorId, firstTask)
                                            .query(Long.class)
                                            .single();
                                }
                                return committed;
                            }

                            @Override
                            public Optional<Committed> find(Lease l, int number, String start) {
                                return commits.find(l, number, start);
                            }

                            @Override
                            public Optional<Committed> latest(Lease l) {
                                return commits.latest(l);
                            }
                        },
                        storage,
                        cleaner,
                        openAlex,
                        crossref,
                        indexSync,
                        "",
                        Clock.systemUTC());
        runner.run(lease, () -> leases.active(lease));
        assertThat(leases.complete(lease)).isFalse();
        var stoppedDetail = queries.getTask(firstTask).orElseThrow();
        assertThat(stoppedDetail.summary().state()).isEqualTo("stopped");
        assertThat(stoppedDetail.summary().counts().processedCount()).isEqualTo(100);
        assertThat(stoppedDetail.summary().counts().acceptedCount()).isEqualTo(99);
        assertThat(stoppedDetail.summary().counts().rejectedCount()).isEqualTo(1);
        assertThat(stoppedDetail.summary().counts().warningCount()).isEqualTo(1);

        // 停止后以 previous_task_id 重跑同一导入文件：前 99 条有效记录判重，剩余 5 条新增入库
        UUID rerunTask =
                enqueueTask(
                        sourceId,
                        "file-rerun",
                        "file",
                        "{\"import_id\":\"" + importId + "\"}",
                        importId,
                        firstTask);
        var realRunner = app.getBean(CollectionRunner.class);
        runOnce(realRunner, rerunTask);
        var rerunCounts = queries.getTask(rerunTask).orElseThrow().summary().counts();
        assertThat(rerunCounts.processedCount()).isEqualTo(105);
        assertThat(rerunCounts.duplicateCount()).isEqualTo(99);
        assertThat(rerunCounts.acceptedCount()).isEqualTo(5);
        assertThat(rerunCounts.rejectedCount()).isEqualTo(1);
        assertThat(db.sql("SELECT count(*) FROM achievement").query(Integer.class).single())
                .isEqualTo(104);

        // 同时验证 D05 项目、D06 专利、D07 奖励文件通过真实 Runner 入库
        for (var spec :
                List.of(
                        List.of("模拟D05", "D05.jsonl", "1"),
                        List.of("模拟D06", "D06.jsonl", "2"),
                        List.of("模拟D07", "D07.jsonl", "1"))) {
            UUID src = createSource(spec.get(0), "文件导入，" + spec.get(0), "仅测试");
            byte[] data =
                    Files.readAllBytes(Path.of("../../tests/fixtures/sources/mock", spec.get(1)));
            UUID imp = saveImport(src, "jsonl", data);
            UUID task =
                    enqueueTask(
                            src,
                            "file-" + spec.get(0),
                            "file",
                            "{\"import_id\":\"" + imp + "\"}",
                            imp,
                            null);
            runOnce(realRunner, task);
            assertThat(queries.getTask(task).orElseThrow().summary().counts().acceptedCount())
                    .isEqualTo(Integer.parseInt(spec.get(2)));
        }
    }

    @Test
    void issue101ResumesSameFileTaskAfterCommittedBatchAndExpiredWorkerLease() throws Exception {
        UUID sourceId = createSource("联调中断目录", "文件导入，断点接手", "仅测试");
        var csv =
                new StringBuilder(
                        "source_name,file_version,source_record_id,source_url,title,authors,year,doi\n");
        for (int i = 1; i <= 105; i++) {
            csv.append(
                    "联调中断目录,v1,id-%d,https://data.invalid/p/%d,联调成果%d,林甲,2024,10.1000/interrupt-%d\n"
                            .formatted(i, i, i, i));
        }
        UUID importId = saveImport(sourceId, "csv", csv.toString().getBytes(UTF_8));
        UUID taskId =
                enqueueTask(
                        sourceId,
                        "issue101-lease-recovery",
                        "file",
                        "{\"import_id\":\"" + importId + "\"}",
                        importId,
                        null);
        Lease first = leases.claim().orElseThrow();
        assertThat(first.taskId()).isEqualTo(taskId);
        var committed = new AtomicInteger();
        var interruptedRunner =
                new ScheduledCollectionRunner(
                        db,
                        (l, u, h) -> ok("{}"),
                        new BatchCommits() {
                            @Override
                            public ObjectReference saveOriginal(Lease l, byte[] payload)
                                    throws java.io.IOException {
                                return commits.saveOriginal(l, payload);
                            }

                            @Override
                            public Committed commit(Batch batch) throws java.io.IOException {
                                Committed result = commits.commit(batch);
                                committed.incrementAndGet();
                                return result;
                            }

                            @Override
                            public Optional<Committed> find(Lease l, int number, String start) {
                                return commits.find(l, number, start);
                            }

                            @Override
                            public Optional<Committed> latest(Lease l) {
                                return commits.latest(l);
                            }
                        },
                        storage,
                        cleaner,
                        openAlex,
                        crossref,
                        TaskIndexSync.noop(),
                        "",
                        Clock.systemUTC());
        interruptedRunner.run(first, () -> committed.get() == 0 && leases.active(first));
        assertThat(committed).hasValue(1);
        assertThat(queries.getTask(taskId).orElseThrow().summary().counts().processedCount())
                .isEqualTo(100);
        assertThat(
                        db.sql("SELECT checkpoint FROM collection_task WHERE id=?")
                                .param(taskId)
                                .query(String.class)
                                .single())
                .isEqualTo("100");
        db.sql(
                        "UPDATE collection_task SET lease_until=clock_timestamp()+interval '150 milliseconds' WHERE id=?")
                .param(taskId)
                .update();
        await().atMost(Duration.ofSeconds(5))
                .until(
                        () ->
                                db.sql(
                                                "SELECT lease_until<=clock_timestamp() FROM collection_task WHERE id=?")
                                        .param(taskId)
                                        .query(Boolean.class)
                                        .single());
        assertThat(leases.recoverOne()).isTrue();
        assertThat(leases.complete(first)).isFalse();
        db.sql(
                        "UPDATE collection_task SET next_run_at=clock_timestamp()-interval '1 second' WHERE id=?")
                .param(taskId)
                .update();
        Lease second = leases.claim().orElseThrow();
        assertThat(second.taskId()).isEqualTo(taskId);
        assertThat(second.leaseId()).isNotEqualTo(first.leaseId());
        assertThat(second.checkpoint()).isEqualTo("100");
        app.getBean(CollectionRunner.class).run(second, () -> leases.active(second));
        assertThat(leases.complete(second)).isTrue();
        var result = queries.getTask(taskId).orElseThrow();
        assertThat(result.summary().state()).isEqualTo("success");
        assertThat(result.summary().counts().processedCount()).isEqualTo(105);
        assertThat(
                        db.sql("SELECT count(*) FROM processing_batch WHERE task_id=?")
                                .param(taskId)
                                .query(Integer.class)
                                .single())
                .isEqualTo(2);
        assertThat(
                        db.sql(
                                        "SELECT count(*) FROM processing_entry e JOIN processing_batch b ON b.id=e.batch_id WHERE b.task_id=?")
                                .param(taskId)
                                .query(Integer.class)
                                .single())
                .isEqualTo(105);
    }

    @Test
    void t01T02T03TwoSourceImportKeepsErrorsAndAwaitsHumanMerge() throws Exception {
        UUID firstSource = createSource("联调目录甲", "文件导入，目录甲", "仅测试");
        UUID secondSource = createSource("联调目录乙", "文件导入，目录乙", "仅测试");
        String header =
                "source_name,file_version,source_record_id,source_url,title,authors,year,doi\n";
        String title = "双来源计算机论文";
        byte[] firstFile =
                (header
                                + "联调目录甲,v1,001,https://example.invalid/a/1,,林甲|周乙,2024,10.1000/abc\n"
                                + "联调目录甲,v1,002,,无出处论文,林甲|周乙,2024,10.1000/no-url\n"
                                + "联调目录甲,v1,003,https://example.invalid/a/3,"
                                + title
                                + ",林甲|周乙,2024,doi:10.1000/abc\n")
                        .getBytes(UTF_8);
        byte[] secondFile =
                (header
                                + "联调目录乙,v1,004,https://example.invalid/b/4,"
                                + title
                                + ",林甲|周乙,2024, HTTPS://DOI.ORG/10.1000/ABC \n")
                        .getBytes(UTF_8);
        UUID firstImport = saveImport(firstSource, "csv", firstFile);
        UUID secondImport = saveImport(secondSource, "csv", secondFile);
        var runner = app.getBean(CollectionRunner.class);
        UUID firstTask =
                enqueueTask(
                        firstSource,
                        "first-source",
                        "file",
                        "{\"import_id\":\"" + firstImport + "\"}",
                        firstImport,
                        null);
        runOnce(runner, firstTask);
        var firstCounts = queries.getTask(firstTask).orElseThrow().summary().counts();
        assertThat(firstCounts.processedCount()).isEqualTo(3);
        assertThat(firstCounts.rejectedCount()).isEqualTo(2);
        assertThat(firstCounts.acceptedCount()).isEqualTo(1);
        assertThat(
                        db.sql("SELECT result FROM processing_entry ORDER BY row_no")
                                .query(String.class)
                                .list())
                .containsExactly("rejected", "rejected", "accepted");
        assertThat(db.sql("SELECT count(*) FROM achievement").query(Integer.class).single())
                .isOne();
        assertThat(db.sql("SELECT count(*) FROM public_work").query(Integer.class).single())
                .isZero();

        UUID secondTask =
                enqueueTask(
                        secondSource,
                        "second-source",
                        "file",
                        "{\"import_id\":\"" + secondImport + "\"}",
                        secondImport,
                        null);
        runOnce(runner, secondTask);
        assertThat(queries.getTask(secondTask).orElseThrow().summary().counts().acceptedCount())
                .isOne();
        assertThat(db.sql("SELECT count(*) FROM achievement").query(Integer.class).single())
                .isEqualTo(2);
        assertThat(db.sql("SELECT doi FROM paper WHERE doi IS NOT NULL").query(String.class).list())
                .containsExactly("10.1000/abc");
        assertThat(
                        db.sql(
                                        "SELECT count(*) FROM match_candidate WHERE entity_type='achievement' AND decision='pending'")
                                .query(Integer.class)
                                .single())
                .isOne();
        assertThat(db.sql("SELECT count(*) FROM public_work").query(Integer.class).single())
                .isZero();

        UUID candidateId =
                db.sql(
                                "SELECT id FROM match_candidate WHERE entity_type='achievement' AND decision='pending'")
                        .query(UUID.class)
                        .single();
        UUID masterId =
                db.sql(
                                "SELECT a.id FROM achievement a JOIN source_record r ON r.id=a.primary_source_id WHERE r.source_id=?")
                        .param(firstSource)
                        .query(UUID.class)
                        .single();
        var row =
                db.sql("SELECT left_id,right_id,algorithm_version FROM match_candidate WHERE id=?")
                        .param(candidateId)
                        .query(
                                (rs, n) ->
                                        new Object[] {
                                            rs.getObject(1, UUID.class),
                                            rs.getObject(2, UUID.class),
                                            rs.getString(3)
                                        })
                        .single();
        UUID reviewerId =
                web.sql(
                                "INSERT INTO user_account(login_name,credential_ref,roles) VALUES ('e2e101_reviewer','ref','{reviewer}') RETURNING id")
                        .query(UUID.class)
                        .single();
        RequestContext reviewContext =
                new RequestContext(
                        UUID.randomUUID(), "1.0", Optional.of(new Operator.Human(reviewerId)));
        var webDataSource =
                new SingleConnectionDataSource(
                        database.openConnection(RoleDatabase.Role.WEB), true);
        var reviewDb = JdbcClient.create(webDataSource);
        var transaction =
                new TransactionTemplate(
                        new org.springframework.jdbc.datasource.DataSourceTransactionManager(
                                webDataSource));
        var reviewContextBeans = new AnnotationConfigApplicationContext();
        reviewContextBeans.registerBean(JdbcClient.class, () -> reviewDb);
        reviewContextBeans.register(AuditConfiguration.class);
        reviewContextBeans.refresh();
        try (reviewContextBeans) {
            var reviewAudit = reviewContextBeans.getBean(AuditTrail.class);
            var decisions = new JdbcMatchDecisions(reviewDb, reviewAudit);
            var reviews = new JdbcWorkReviews(reviewDb, reviewAudit);
            var snapshot = decisions.prepareMergeSnapshot(candidateId, masterId).orElseThrow();
            var accepted =
                    new MatchDecisions.Request(
                            MatchDecisions.Decision.accepted,
                            1,
                            1,
                            (String) row[2],
                            masterId,
                            List.of());
            assertThatThrownBy(
                            () ->
                                    transaction.executeWithoutResult(
                                            status ->
                                                    decisions.decide(
                                                            reviewContext,
                                                            candidateId,
                                                            new MatchDecisions.Request(
                                                                    MatchDecisions.Decision
                                                                            .accepted,
                                                                    2,
                                                                    1,
                                                                    (String) row[2],
                                                                    masterId,
                                                                    List.of()),
                                                            UUID.randomUUID(),
                                                            "matching/merges/stale.json",
                                                            snapshot.json())))
                    .isInstanceOf(MatchDecisions.Conflict.class);
            assertThat(
                            db.sql("SELECT decision FROM match_candidate WHERE id=?")
                                    .param(candidateId)
                                    .query(String.class)
                                    .single())
                    .isEqualTo("pending");
            var merged =
                    transaction.execute(
                            status ->
                                    decisions.decide(
                                            reviewContext,
                                            candidateId,
                                            accepted,
                                            UUID.randomUUID(),
                                            "matching/merges/e2e101.json",
                                            snapshot.json()));
            assertThat(
                            reviews.queue(null, "", 1, 20).items().stream()
                                    .filter(item -> item.achievementId().equals(masterId))
                                    .findFirst()
                                    .orElseThrow()
                                    .sourceIds())
                    .containsExactlyInAnyOrder(firstSource, secondSource);
            assertThat(db.sql("SELECT count(*) FROM public_work").query(Integer.class).single())
                    .isZero();

            transaction.executeWithoutResult(
                    status ->
                            reviews.decide(
                                    reviewContext,
                                    new WorkReviews.Target(masterId, 2),
                                    new WorkReviews.Decision(WorkReviews.Status.reviewed, false),
                                    UUID.randomUUID()));
            assertThat(db.sql("SELECT count(*) FROM public_work").query(Integer.class).single())
                    .isZero();
            transaction.executeWithoutResult(
                    status ->
                            reviews.decide(
                                    reviewContext,
                                    new WorkReviews.Target(masterId, 3),
                                    new WorkReviews.Decision(WorkReviews.Status.reviewed, true),
                                    UUID.randomUUID()));
            assertThat(db.sql("SELECT count(*) FROM public_work").query(Integer.class).single())
                    .isOne();
            assertThat(
                            db.sql("SELECT record_version FROM public_work WHERE id=?")
                                    .param(masterId)
                                    .query(Long.class)
                                    .single())
                    .isEqualTo(4L);
            PublicDetails publicDetails =
                    new PublicDetailsConfiguration()
                            .publicDetails(
                                    reviewDb,
                                    new SearchReader() {
                                        @Override
                                        public boolean available() {
                                            return false;
                                        }

                                        @Override
                                        public org.scholarflow.search.api.SearchCandidates
                                                candidates(
                                                        org.scholarflow.search.api.SearchRequest
                                                                request) {
                                            throw new UnsupportedOperationException();
                                        }

                                        @Override
                                        public tools.jackson.databind.JsonNode search(
                                                org.scholarflow.search.api.IndexKind kind,
                                                tools.jackson.databind.JsonNode query) {
                                            throw new UnsupportedOperationException();
                                        }
                                    });
            assertThat(
                            publicDetails
                                    .getWorkDetail(masterId)
                                    .orElseThrow()
                                    .work()
                                    .publication()
                                    .sources())
                    .extracting(source -> source.sourceName())
                    .containsExactlyInAnyOrder("联调目录甲", "联调目录乙");
            assertThatThrownBy(
                            () ->
                                    transaction.execute(
                                            status ->
                                                    decisions.undoMerge(
                                                            reviewContext,
                                                            merged.mergeId(),
                                                            2,
                                                            UUID.randomUUID(),
                                                            snapshot.json())))
                    .isInstanceOf(MatchDecisions.Conflict.class);
        }

        UUID repeatTask =
                enqueueTask(
                        firstSource,
                        "repeat-first-source",
                        "file",
                        "{\"import_id\":\"" + firstImport + "\"}",
                        firstImport,
                        firstTask);
        runOnce(runner, repeatTask);
        assertThat(queries.getTask(repeatTask).orElseThrow().summary().counts().duplicateCount())
                .isOne();
        assertThat(db.sql("SELECT count(*) FROM achievement").query(Integer.class).single())
                .isEqualTo(2);
        assertThat(db.sql("SELECT count(*) FROM source_record").query(Integer.class).single())
                .isEqualTo(2);
    }

    @Test
    void t26RevisionAdoptRereadAndRestorePreservesEveryVersionProvenance() throws Exception {
        UUID sourceId = createSource("D01 OpenAlex 作品", "https://api.openalex.org/works", "CC0");
        var currentTitle = new AtomicReference<>("版本甲");
        var runner =
                new ScheduledCollectionRunner(
                        db,
                        (lease, uri, headers) ->
                                ok(
                                        """
                                        {"meta":{"next_cursor":null},"results":[
                                          {"id":"https://openalex.org/W-T26","title":"%s","publication_year":2024,"doi":"https://doi.org/10.1000/t26"}
                                        ]}"""
                                                .formatted(currentTitle.get())),
                        commits,
                        storage,
                        cleaner,
                        openAlex,
                        crossref,
                        indexSync,
                        "key",
                        Clock.systemUTC());

        // 1. 首次读取甲 -> 正式成果第 1 版，出处为原件甲
        UUID t1 = enqueueTask(sourceId, "t26-1", "full", "{\"year_from\":2024}", null, null);
        runOnce(runner, t1);
        UUID achievementId =
                db.sql("SELECT id FROM achievement WHERE title = '版本甲'").query(UUID.class).single();
        UUID recordA =
                db.sql("SELECT primary_source_id FROM achievement WHERE id = ?")
                        .param(achievementId)
                        .query(UUID.class)
                        .single();

        // 2. 同源同编号改为乙 -> 暂存为 held（revision_pending），正式成果仍为第 1 版甲
        currentTitle.set("版本乙");
        UUID t2 = enqueueTask(sourceId, "t26-2", "full", "{\"year_from\":2024}", null, null);
        runOnce(runner, t2);
        assertThat(queries.getTask(t2).orElseThrow().summary().counts().heldCount()).isEqualTo(1);
        assertThat(
                        db.sql("SELECT title, record_version FROM achievement WHERE id = ?")
                                .param(achievementId)
                                .query((rs, n) -> rs.getString(1) + ":" + rs.getLong(2))
                                .single())
                .isEqualTo("版本甲:1");
        UUID recordB =
                db.sql("SELECT id FROM source_record WHERE source_id = ? AND id <> ?")
                        .params(sourceId, recordA)
                        .query(UUID.class)
                        .single();

        // 3. 管理员采纳乙 -> 第 2 版
        adoptRevision(achievementId, "版本乙", recordB, true);

        // 4. 重读乙 -> duplicate，仍为第 2 版乙
        UUID t3 = enqueueTask(sourceId, "t26-3", "full", "{\"year_from\":2024}", null, null);
        runOnce(runner, t3);
        assertThat(queries.getTask(t3).orElseThrow().summary().counts().duplicateCount())
                .isEqualTo(1);
        assertThat(
                        db.sql("SELECT title, record_version FROM achievement WHERE id = ?")
                                .param(achievementId)
                                .query((rs, n) -> rs.getString(1) + ":" + rs.getLong(2))
                                .single())
                .isEqualTo("版本乙:2");

        // 5. 管理员恢复甲 -> 第 3 版，且第 1/2/3 版均可追查到对应原件出处
        adoptRevision(achievementId, "版本甲", recordA, false);
        assertThat(
                        db.sql(
                                        """
                                SELECT u.to_version, s.record_id
                                  FROM update_record u
                                  JOIN update_source s ON s.update_id = u.id
                                 WHERE u.entity_id = ?
                                 ORDER BY u.to_version
                                """)
                                .param(achievementId)
                                .query((rs, n) -> rs.getLong(1) + ":" + rs.getObject(2, UUID.class))
                                .list())
                .containsExactly("1:" + recordA, "2:" + recordB, "3:" + recordA);
    }

    @Test
    void scheduledCollectionJobClaimsAndCompletesFileTaskWhenEnabled() throws Exception {
        byte[] csv = Files.readAllBytes(Path.of("../../tests/fixtures/sources/mock/D02.csv"));
        UUID src = createSource("模拟D02", "文件导入，D02", "仅测试");
        UUID imp = saveImport(src, "csv", csv);
        UUID taskId =
                enqueueTask(src, "auto-job", "file", "{\"import_id\":\"" + imp + "\"}", imp, null);
        var runner = app.getBean(CollectionRunner.class);
        try (var job = new CollectionJob(leases, Optional.of(runner))) {
            job.poll();
            await().atMost(Duration.ofSeconds(15))
                    .untilAsserted(
                            () ->
                                    assertThat(
                                                    queries.getTask(taskId)
                                                            .orElseThrow()
                                                            .summary()
                                                            .state())
                                            .isEqualTo("success"));
        }
        assertThat(queries.getTask(taskId).orElseThrow().summary().counts().acceptedCount())
                .isEqualTo(1);
    }

    @Test
    void openAlexWithoutKeyPreservesCheckpointAndStopsInsteadOfAdvancingIncremental() {
        UUID sourceId = createSource("D01 OpenAlex 作品", "https://api.openalex.org/works", "CC0");
        var requested = new ArrayList<URI>();
        var runner =
                new ScheduledCollectionRunner(
                        db,
                        (lease, uri, headers) -> {
                            requested.add(uri);
                            if (requested.size() == 1) {
                                return ok(
                                        """
                                        {"meta":{"next_cursor":"c2"},"results":[
                                          {"id":"https://openalex.org/W10","title":"Page One","publication_year":2024,"authorships":[{"author":{"display_name":"林甲"}}]}
                                        ]}""");
                            }
                            return ok("{\"meta\":{\"next_cursor\":null},\"results\":[]}");
                        },
                        commits,
                        storage,
                        cleaner,
                        openAlex,
                        crossref,
                        indexSync,
                        "",
                        Clock.systemUTC());

        UUID incomplete =
                enqueueTask(
                        sourceId,
                        "inc-no-key",
                        "incremental",
                        "{\"year_from\":2024,\"updated_since\":\"2026-12-20T00:00:00Z\",\"cutoff\":\"2026-12-22T10:00:00Z\"}",
                        null,
                        null);
        runOnce(runner, incomplete);
        var incompleteSummary = queries.getTask(incomplete).orElseThrow();
        assertThat(incompleteSummary.summary().state()).isEqualTo("stopped");
        assertThat(incompleteSummary.summary().counts().acceptedCount()).isEqualTo(1);
        assertThat(incompleteSummary.lastError().code()).isEqualTo("SOURCE_NOT_APPROVED");
        assertThat(
                        db.sql("SELECT checkpoint FROM collection_task WHERE id = ?")
                                .param(incomplete)
                                .query(String.class)
                                .single())
                .isEqualTo("c2");

        // 未完成任务不得作为上次成功截止时间；无下一页时可正常完成
        UUID singlePage =
                enqueueTask(
                        sourceId,
                        "inc-single-page",
                        "incremental",
                        "{\"year_from\":2024,\"updated_since\":\"2026-12-25T00:00:00Z\",\"cutoff\":\"2026-12-26T08:00:00Z\"}",
                        null,
                        null);
        runOnce(runner, singlePage);
        assertThat(requested.getLast().toString())
                .contains("from_updated_date%3A2026-12-25")
                .contains("to_updated_date%3A2026-12-26");
        assertThat(queries.getTask(singlePage).orElseThrow().summary().state())
                .isEqualTo("success");
    }

    private void adoptRevision(
            UUID achievementId, String title, UUID recordId, boolean linkNewSource) {
        if (linkNewSource) {
            web.sql("INSERT INTO achievement_source(achievement_id,record_id) VALUES (?,?)")
                    .params(achievementId, recordId)
                    .update();
        }
        web.sql(
                        """
                WITH ctx AS (
                    SELECT set_config('sf.request_id', gen_random_uuid()::text, true),
                           set_config('sf.actor_id', ?::text, true),
                           set_config('sf.reason', 't26_decision', true)
                )
                UPDATE achievement
                   SET title = ?,
                       title_normalized = lower(?),
                       primary_source_id = ?,
                       record_version = record_version + 1
                  FROM ctx
                 WHERE id = ?
                """)
                .params(collectorId, title, title, recordId, achievementId)
                .update();
    }

    private void runOnce(CollectionRunner runner, UUID expectedTaskId) {
        Lease lease = leases.claim().orElseThrow();
        assertThat(lease.taskId()).isEqualTo(expectedTaskId);
        try {
            runner.run(lease, () -> leases.active(lease));
            assertThat(leases.complete(lease)).isTrue();
        } catch (CollectionFailure failure) {
            leases.fail(lease, failure.failure());
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw new AssertionError(interrupted);
        }
    }

    private UUID createSource(String name, String endpoint, String licenseNote) {
        return web.sql(
                        """
                INSERT INTO data_source(source_name,endpoint,license_note,verified_at,enabled)
                VALUES (?,?,?,now(),true) RETURNING id
                """)
                .params(name, endpoint, licenseNote)
                .query(UUID.class)
                .single();
    }

    private UUID saveImport(UUID sourceId, String kind, byte[] bytes) throws Exception {
        UUID imp = UUID.randomUUID();
        String key = "imports/" + sourceId + "/" + imp + "." + kind;
        storage.put(key, new ByteArrayInputStream(bytes), "application/octet-stream");
        web.sql(
                        "INSERT INTO source_import(id,source_id,uploader_id,raw_ref,size_bytes,file_kind) VALUES (?,?,?,?,?,?)")
                .params(imp, sourceId, collectorId, key, bytes.length, kind)
                .update();
        return imp;
    }

    private UUID enqueueTask(
            UUID sourceId,
            String name,
            String mode,
            String scopeJson,
            UUID importId,
            UUID previousTaskId) {
        return web.sql(
                        """
                INSERT INTO collection_task(
                    source_id, created_by, name, config_version, mode, scope,
                    import_id, previous_task_id, scheduled_at, request_key
                )
                VALUES (?, ?, ?, '1', ?, ?::jsonb, ?, ?, clock_timestamp() - interval '1 second', gen_random_uuid()::text)
                RETURNING id
                """)
                .params(sourceId, collectorId, name, mode, scopeJson, importId, previousTaskId)
                .query(UUID.class)
                .single();
    }

    private static SourceHttpClient.Response ok(String json) {
        byte[] body = json.getBytes(UTF_8);
        return new SourceHttpClient.Response(
                new HttpResponse<>() {
                    @Override
                    public int statusCode() {
                        return 200;
                    }

                    @Override
                    public HttpRequest request() {
                        return null;
                    }

                    @Override
                    public Optional<HttpResponse<byte[]>> previousResponse() {
                        return Optional.empty();
                    }

                    @Override
                    public HttpHeaders headers() {
                        return HttpHeaders.of(Map.of(), (a, b) -> true);
                    }

                    @Override
                    public byte[] body() {
                        return body;
                    }

                    @Override
                    public Optional<SSLSession> sslSession() {
                        return Optional.empty();
                    }

                    @Override
                    public URI uri() {
                        return URI.create("https://api.openalex.org/works");
                    }

                    @Override
                    public java.net.http.HttpClient.Version version() {
                        return java.net.http.HttpClient.Version.HTTP_1_1;
                    }
                });
    }
}
