package org.scholarflow.worker.jobs;

import static java.nio.charset.StandardCharsets.UTF_8;
import static org.assertj.core.api.Assertions.*;
import static org.awaitility.Awaitility.await;
import static org.mockito.Mockito.*;

import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.URI;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.*;
import javax.sql.DataSource;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.io.TempDir;
import org.scholarflow.collection.api.BatchCommits;
import org.scholarflow.collection.api.BatchCommits.*;
import org.scholarflow.collection.api.TaskLeases;
import org.scholarflow.collection.api.TaskLeases.Lease;
import org.scholarflow.collection.infrastructure.JdbcBatchCommits;
import org.scholarflow.common.api.*;
import org.scholarflow.common.testing.RoleDatabase;
import org.scholarflow.processing.api.*;
import org.scholarflow.processing.api.ProcessingResult.Status;
import org.scholarflow.search.api.IndexSync;
import org.scholarflow.search.infrastructure.IndexSyncConfiguration;
import org.scholarflow.worker.WorkerApplication;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import org.springframework.dao.DataAccessException;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.datasource.SingleConnectionDataSource;
import org.springframework.mock.env.MockEnvironment;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.ObjectMapper;

/** COL-09，使用受限的采集账号、独立网站连接和本地来源桶。 */
@Timeout(90)
class BatchCommitsIT {
    private static final Instant NOW = Instant.parse("2026-01-01T00:00:00Z");
    private static final String ORIGINAL = "{\"title\":\"Test\",\"info\":{\"a\":1,\"b\":null}}";
    private final RoleDatabase database = new RoleDatabase();
    private ConfigurableApplicationContext app;
    private SingleConnectionDataSource webConnection;
    private JdbcClient web, db;
    private TaskLeases leases;
    private BatchCommits commits;
    private ObjectStorage storage;
    private AuditTrail audit;
    private WorkWriter writer;
    private PlatformTransactionManager manager;
    private Lease lease;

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
        audit = app.getBean(AuditTrail.class);
        writer = app.getBean(WorkWriter.class);
        manager = app.getBean(PlatformTransactionManager.class);
        web.sql(
                        """
                INSERT INTO data_source(source_name,endpoint,license_note,verified_at,enabled)
                VALUES ('fixture','https://source.invalid','sample',now(),true)
                """)
                .update();
        web.sql(
                        """
                INSERT INTO collection_task(source_id,name,mode,scope,config_version,request_key,scheduled_at)
                SELECT id,'test','full','{"year_from":2020}',config_version,gen_random_uuid()::text,
                       clock_timestamp()-interval '1 second' FROM data_source
                """)
                .update();
        lease = leases.claim().orElseThrow();
    }

    @AfterEach
    void stop() {
        if (webConnection != null) webConnection.destroy();
        if (app != null) app.close();
        database.close();
    }

    private BatchCommits using(ObjectStorage store, WorkWriter works, AuditTrail trail) {
        return new JdbcBatchCommits(db, manager, leases, store, works, trail);
    }

    private ObjectReference save(String payload) throws IOException {
        return commits.saveOriginal(lease, payload.getBytes(UTF_8));
    }

    private SourceMetadata metadata(String identifier, Instant collected) {
        return new SourceMetadata(
                "fixture",
                URI.create("https://source.invalid/works"),
                collected,
                "sample",
                Optional.ofNullable(identifier));
    }

    // 模拟读取器按来源编号生成稳定的 recordId，修订稿与初稿得到相同的值。
    private static UUID readerId(String identifier) {
        return identifier == null
                ? UUID.randomUUID()
                : UUID.nameUUIDFromBytes(identifier.getBytes(UTF_8));
    }

    private Row paper(
            UUID batch,
            int no,
            ObjectReference ref,
            String identifier,
            String title,
            Instant time) {
        var record =
                new NormalizedRecord(
                        readerId(identifier),
                        AchievementType.PAPER,
                        title,
                        title.toLowerCase(java.util.Locale.ROOT),
                        2025,
                        List.of(),
                        List.of(
                                new NormalizedRecord.Author(
                                        "Lin", "lin", Optional.empty(), List.of())),
                        List.of(),
                        List.of(),
                        metadata(identifier, time),
                        0);
        return new Row(
                new ProcessingResult(
                        new ProcessingResult.Location(lease.taskId(), batch, no),
                        Status.ACCEPTED,
                        record,
                        List.of(),
                        List.of(),
                        ref,
                        "clean-v1"));
    }

    private Row paper(UUID batch, int no, ObjectReference ref) {
        return paper(batch, no, ref, "001", "Test", NOW);
    }

    private int count(String table) {
        return db.sql("SELECT count(*) FROM " + table).query(Integer.class).single();
    }

    private List<String> outcomes() {
        return db.sql(
                        """
                SELECT result FROM processing_entry e JOIN processing_batch b ON b.id=e.batch_id
                ORDER BY b.batch_no,e.row_no
                """)
                .query(String.class)
                .list();
    }

    private String checkpoint() {
        return db.sql("SELECT coalesce(checkpoint,'unset') FROM collection_task")
                .query(String.class)
                .single();
    }

    @Test
    void t01StableReaderIdReusesIdenticalPayloadButKeepsDistinctRevisions() throws Exception {
        UUID a = UUID.randomUUID(), b = UUID.randomUUID();
        var original = save(ORIGINAL);
        var first = new Batch(lease, a, 1, null, "page-2", List.of(paper(a, 1, original)));
        assertThat(commits.find(lease, 1, null)).isEmpty();
        assertThat(commits.latest(lease)).isEmpty();
        var receipt = commits.commit(first);
        assertThat(commits.find(lease, 1, null)).contains(receipt);
        assertThatThrownBy(() -> commits.find(lease, 1, "wrong")).isInstanceOf(Conflict.class);
        assertThatThrownBy(() -> commits.commit(first)).isInstanceOf(Conflict.class);
        var same = save("{ \"info\":{\"b\":null,\"a\":1},\"title\":\"Test\" }");
        assertThat(same).isNotEqualTo(original);
        var changed = save("{\"title\":\"Revised\"}");
        commits.commit(
                new Batch(
                        lease,
                        b,
                        2,
                        receipt.next(),
                        "page-3",
                        List.of(
                                paper(b, 1, same, "001", "Test", NOW.plusSeconds(60)),
                                paper(b, 2, changed, "001", "Revised", NOW))));
        assertThat(outcomes()).containsExactly("accepted", "duplicate", "held");
        assertThat(count("source_record")).isEqualTo(2);
        UUID firstId =
                db.sql("SELECT id FROM source_record WHERE raw_ref=?")
                        .param(original.key())
                        .query(UUID.class)
                        .single();
        UUID revisionId =
                db.sql("SELECT id FROM source_record WHERE raw_ref=?")
                        .param(changed.key())
                        .query(UUID.class)
                        .single();
        assertThat(revisionId).isNotEqualTo(firstId);
        assertThat(
                        db.sql(
                                        """
                SELECT e.record_id FROM processing_entry e JOIN processing_batch b ON b.id=e.batch_id
                ORDER BY b.batch_no,e.row_no
                """)
                                .query(UUID.class)
                                .list())
                .containsExactly(firstId, firstId, revisionId);
        assertThat(db.sql("SELECT primary_source_id FROM achievement").query(UUID.class).single())
                .isEqualTo(firstId);
        assertThat(db.sql("SELECT record_id FROM update_source").query(UUID.class).single())
                .isEqualTo(firstId);
        assertThat(
                        db.sql("SELECT reason FROM audit_log WHERE action='revision_pending'")
                                .query(String.class)
                                .single())
                .isEqualTo("collection:" + revisionId);
        assertThat(
                        db.sql(
                                        "SELECT last_seen_at>collected_at FROM source_record WHERE raw_ref=?")
                                .param(original.key())
                                .query(Boolean.class)
                                .single())
                .isTrue();
        assertThat(
                        db.sql("SELECT raw_ref FROM processing_entry WHERE result='duplicate'")
                                .query(String.class)
                                .single())
                .isEqualTo(same.key());
        assertThat(
                        db.sql(
                                        "SELECT title FROM achievement WHERE record_version=1 AND visibility='private'")
                                .query(String.class)
                                .single())
                .isEqualTo("Test");
        assertThat(count("contribution")).isOne();
        assertThat(count("update_record")).isOne();
        assertThat(count("index_task")).isZero();
        assertThat(
                        db.sql("SELECT batch_id FROM audit_log WHERE action='revision_pending'")
                                .query(UUID.class)
                                .single())
                .isEqualTo(b);
        assertThat(checkpoint()).isEqualTo("page-3");
    }

    @Test
    void changedPayloadWithinOnePageIsHeldEvenWhenCleanerFlagsTheNumberAsRepeated()
            throws Exception {
        var batch = UUID.randomUUID();
        var inputs =
                List.of(
                        input(1, "001", "First", "https://source.invalid/1"),
                        input(2, "001", "Revised", "https://source.invalid/1"),
                        input(3, "001", "Revised", "https://source.invalid/1"),
                        input(4, null, "Unnumbered", "https://source.invalid/2"),
                        input(5, null, "Unnumbered", "https://source.invalid/3"));
        var cleaned =
                app.getBean(RecordCleaner.class)
                        .clean(new CleaningBatch(lease.taskId(), batch, "clean-v1", inputs));
        assertThat(cleaned)
                .extracting(ProcessingResult::status)
                .containsExactly(
                        Status.ACCEPTED,
                        Status.DUPLICATE,
                        Status.DUPLICATE,
                        Status.ACCEPTED,
                        Status.DUPLICATE);
        commits.commit(
                new Batch(lease, batch, 1, null, "end", cleaned.stream().map(Row::new).toList()));
        assertThat(outcomes())
                .containsExactly("accepted", "held", "duplicate", "accepted", "duplicate");
        assertThat(db.sql("SELECT title FROM achievement").query(String.class).list())
                .containsExactlyInAnyOrder("First", "Unnumbered");
        assertThat(
                        db.sql("SELECT count(*) FROM audit_log WHERE action='revision_pending'")
                                .query(Integer.class)
                                .single())
                .isOne();
        assertThat(
                        db.sql("SELECT match_input->>'title' FROM source_record WHERE raw_ref=?")
                                .param(inputs.get(1).rawRecordRef().key())
                                .query(String.class)
                                .single())
                .isEqualTo("Revised");
    }

    private CleaningRow input(int no, String identifier, String title, String url)
            throws IOException {
        var source = new RawRecord.Source("fixture", url, NOW, "sample", identifier);
        var raw =
                new RawRecord(
                        readerId(identifier),
                        source,
                        "paper",
                        title,
                        "2025",
                        List.of(),
                        List.of(new RawRecord.Author("Lin", null, List.of())),
                        List.of(),
                        List.of(),
                        0);
        return new CleaningRow(
                no, save("{\"title\":\"" + title + "\",\"url\":\"" + url + "\"}"), raw);
    }

    @Test
    void invalidSourceOnlyRejectsItsOwnRowAndValidMixedCaseSchemeIsPreserved() throws Exception {
        var batch = UUID.randomUUID();
        var inputs =
                List.of(
                        input(1, "001", "Bad", "https://user@source.invalid/1"),
                        input(2, "002", "Valid", "HTTPS://source.invalid/CaseSensitive"));
        var cleaned =
                app.getBean(RecordCleaner.class)
                        .clean(new CleaningBatch(lease.taskId(), batch, "clean-v1", inputs));
        commits.commit(
                new Batch(lease, batch, 1, null, "end", cleaned.stream().map(Row::new).toList()));
        assertThat(outcomes()).containsExactly("rejected", "accepted");
        assertThat(db.sql("SELECT source_url FROM source_record").query(String.class).single())
                .isEqualTo("https://source.invalid/CaseSensitive");
    }

    @Test
    void t03KeepsBadRowsTraceableAndCanConfirmAnEmptyPage() throws Exception {
        UUID id = UUID.randomUUID();
        var rows = new ArrayList<Row>();
        for (String bad : List.of("empty title", "missing link")) {
            var rejected =
                    new ProcessingResult(
                            new ProcessingResult.Location(lease.taskId(), id, rows.size() + 1),
                            Status.REJECTED,
                            null,
                            List.of(),
                            List.of(new ProcessingResult.Issue("SCHEMA_INVALID", bad)),
                            save(bad),
                            "clean-v1");
            rows.add(new Row(rejected));
        }
        rows.add(paper(id, 3, save(ORIGINAL), null, "Test", NOW));
        rows.add(
                new Row(
                        new ProcessingResult(
                                new ProcessingResult.Location(lease.taskId(), id, 4),
                                Status.HELD,
                                null,
                                List.of(new ProcessingResult.Issue("UNKNOWN_TYPE", "unknown")),
                                List.of(),
                                save("{\"type\":\"other\"}"),
                                "clean-v1"),
                        metadata("held", NOW)));
        rows.add(paper(id, 5, save(ORIGINAL), null, "Test", NOW));
        commits.commit(new Batch(lease, id, 1, null, "end", rows));
        assertThat(outcomes())
                .containsExactly("rejected", "rejected", "accepted", "held", "duplicate");
        assertThat(
                        db.sql(
                                        """
                SELECT count(*) FROM processing_entry WHERE row_no IN (1,2) AND record_id IS NULL
                    AND errors=ARRAY['SCHEMA_INVALID']
                """)
                                .query(Integer.class)
                                .single())
                .isEqualTo(2);
        String key =
                db.sql("SELECT raw_ref FROM processing_entry WHERE row_no=2")
                        .query(String.class)
                        .single();
        try (var raw = storage.open(new ObjectReference(ObjectReference.Area.SOURCE, key))) {
            assertThat(new String(raw.readAllBytes(), UTF_8)).isEqualTo("missing link");
        }
        assertThat(db.sql("SELECT warning_count FROM task_progress").query(Integer.class).single())
                .isOne();
        var empty = new Batch(lease, UUID.randomUUID(), 2, "end", "end", List.of());
        var confirmed = commits.commit(empty);
        assertThat(commits.latest(lease)).contains(confirmed);
        assertThatThrownBy(() -> commits.commit(empty)).isInstanceOf(Conflict.class);
        assertThat(count("processing_batch")).isEqualTo(2);
        assertThat(leases.complete(lease)).isTrue();
    }

    private WorkWriter afterSave(java.util.function.Consumer<WorkWriter.Saved> action) {
        var wrapper = mock(WorkWriter.class, org.mockito.AdditionalAnswers.delegatesTo(writer));
        doAnswer(
                        invocation -> {
                            var result =
                                    writer.save(
                                            invocation.getArgument(0), invocation.getArgument(1));
                            action.accept(result);
                            return result;
                        })
                .when(wrapper)
                .save(any(), any());
        return wrapper;
    }

    // 只有获准公开的变更才有同步事项。测试替身在同一事务内模拟已批准的公开变更。
    private WorkWriter publishing() {
        return afterSave(
                result -> {
                    db.sql(
                                    """
                    UPDATE achievement SET review_status='reviewed',visibility='public',
                        record_version=record_version+1 WHERE id=?
                    """)
                            .param(result.achievementId())
                            .update();
                });
    }

    // 只让第二次 CSS 写入失败，记录每次收到的正式成果编号。
    private static HttpServer indexServer(List<String> writes) throws IOException {
        var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        var json = new ObjectMapper();
        server.createContext(
                "/sf-achievement/_doc/",
                exchange -> {
                    try (exchange) {
                        var doc = json.readTree(exchange.getRequestBody());
                        String id = doc.path("achievement_id").asString();
                        writes.add(id);
                        if (writes.size() == 2) {
                            exchange.sendResponseHeaders(503, -1);
                            return;
                        }
                        byte[] body =
                                """
                                {"_id":"%s","_version":%d,"result":"created",
                                 "_shards":{"total":1,"successful":1,"failed":0}}
                                """
                                        .formatted(id, doc.path("record_version").asLong())
                                        .getBytes(UTF_8);
                        exchange.getResponseHeaders().set("Content-Type", "application/json");
                        exchange.sendResponseHeaders(201, body.length);
                        exchange.getResponseBody().write(body);
                    }
                });
        server.start();
        return server;
    }

    @Test
    void t11IndexFailureDoesNotRewindTwoCommittedPages() throws Exception {
        var reads = mock(ObjectStorage.class, org.mockito.AdditionalAnswers.delegatesTo(storage));
        var published = using(reads, publishing(), audit);
        var ref = save(ORIGINAL);
        var other = save("{\"title\":\"Another\"}");
        for (int number = 1; number <= 2; number++) {
            UUID batch = UUID.randomUUID();
            var rows = new ArrayList<Row>();
            for (int i = 1; i <= (number == 1 ? 100 : 80); i++) {
                rows.add(
                        number == 2 && i == 80
                                ? paper(batch, i, other, "002", "Another", NOW)
                                : paper(batch, i, ref));
            }
            published.commit(
                    new Batch(
                            lease,
                            batch,
                            number,
                            number == 1 ? null : "p2",
                            number == 1 ? "p2" : "end",
                            rows));
        }
        verify(reads, times(2)).open(ref);
        verify(reads).open(other);
        assertThat(count("index_task")).isEqualTo(2);
        var writes = new CopyOnWriteArrayList<String>();
        var server = indexServer(writes);
        try (var clients = new AnnotationConfigApplicationContext()) {
            String url = "http://127.0.0.1:" + server.getAddress().getPort();
            clients.setEnvironment(
                    new MockEnvironment().withProperty("scholarflow.search.url", url));
            clients.getBeanFactory().registerSingleton("dataSource", app.getBean(DataSource.class));
            clients.register(IndexSyncConfiguration.class);
            clients.refresh();
            var sync = clients.getBean(IndexSync.class);
            assertThat(sync.processNext()).isEqualTo(IndexSync.Result.DONE);
            assertThat(sync.processNext()).isEqualTo(IndexSync.Result.FAILED);
            assertThat(
                            db.sql("SELECT processed_count FROM task_progress WHERE sync_pending=1")
                                    .query(Integer.class)
                                    .single())
                    .isEqualTo(180);
            assertThat(leases.complete(lease)).isFalse();
            assertThat(checkpoint()).isEqualTo("end");

            assertThat(db.sql("UPDATE index_task SET ready_at=now() WHERE state='failed'").update())
                    .isOne();
            assertThat(sync.processNext()).isEqualTo(IndexSync.Result.DONE);
            assertThat(sync.processNext()).isEqualTo(IndexSync.Result.IDLE);
        } finally {
            server.stop(0);
        }
        assertThat(writes).hasSize(3);
        assertThat(writes.getLast()).isEqualTo(writes.get(1)).isNotEqualTo(writes.getFirst());
        assertThat(
                        db.sql("SELECT processed_count FROM task_progress WHERE sync_pending=0")
                                .query(Integer.class)
                                .single())
                .isEqualTo(180);
        assertThat(leases.complete(lease)).isTrue();
        assertThat(count("processing_entry")).isEqualTo(180);
        assertThat(count("achievement")).isEqualTo(2);
        assertThat(
                        db.sql("SELECT attempts FROM index_task ORDER BY attempts")
                                .query(Integer.class)
                                .list())
                .containsExactly(1, 2);
    }

    @Test
    void laterRowFailureRollsBackLastSeenTimeAndNewRecordsTogether() throws Exception {
        var ref = save(ORIGINAL);
        var first = UUID.randomUUID();
        commits.commit(new Batch(lease, first, 1, null, "p2", List.of(paper(first, 1, ref))));
        var batch = UUID.randomUUID();
        var wrong =
                new Row(
                        new ProcessingResult(
                                new ProcessingResult.Location(lease.taskId(), batch, 3),
                                Status.HELD,
                                null,
                                List.of(),
                                List.of(),
                                save("{\"type\":\"other\"}"),
                                "clean-v1"),
                        new SourceMetadata(
                                "different",
                                URI.create("https://other.invalid"),
                                NOW,
                                "sample",
                                Optional.empty()));
        var rows =
                List.of(
                        paper(batch, 1, ref, "001", "Test", NOW.plusSeconds(60)),
                        paper(batch, 2, save("{\"title\":\"New\"}"), "002", "New", NOW),
                        wrong);
        assertThatThrownBy(() -> commits.commit(new Batch(lease, batch, 2, "p2", "p3", rows)))
                .isInstanceOf(IllegalArgumentException.class);
        assertThat(checkpoint()).isEqualTo("p2");
        assertThat(outcomes()).containsExactly("accepted");
        assertThat(count("achievement")).isOne();
        assertThat(
                        db.sql("SELECT last_seen_at=collected_at FROM source_record")
                                .query(Boolean.class)
                                .single())
                .isTrue();
    }

    @Test
    void t20AuditFailureRollsBackWorksIndexAndProgressThenRetriesSameOriginal() throws Exception {
        var ref = save(ORIGINAL);
        var id = UUID.randomUUID();
        var batch = new Batch(lease, id, 1, null, "after", List.of(paper(id, 1, ref)));
        var failed = mock(AuditTrail.class);
        when(failed.record(any(), any())).thenThrow(new AuditWriteException());
        var broken = using(storage, publishing(), failed);
        assertThatThrownBy(() -> broken.commit(batch)).isInstanceOf(AuditWriteException.class);
        assertThat(checkpoint()).isEqualTo("unset");
        for (String table :
                List.of(
                        "processing_batch",
                        "processing_entry",
                        "source_record",
                        "achievement",
                        "contribution",
                        "update_record",
                        "index_task")) assertThat(count(table)).as(table).isZero();
        assertThat(
                        db.sql("SELECT count(*) FROM audit_log WHERE batch_id=?")
                                .param(id)
                                .query(Integer.class)
                                .single())
                .isZero();
        assertThat(save(ORIGINAL)).isEqualTo(ref);
        commits.commit(batch);
        assertThat(outcomes()).containsExactly("accepted");
        web.sql(
                        """
                WITH actor AS (INSERT INTO user_account(login_name,credential_ref,roles)
                VALUES ('fixture','test','{collector}') RETURNING id)
                SELECT control_task(t.id,t.version,a.id,'stop',gen_random_uuid())
                FROM collection_task t CROSS JOIN actor a
                """)
                .query(Long.class)
                .single();
        assertThatThrownBy(
                        () ->
                                commits.commit(
                                        new Batch(
                                                lease,
                                                UUID.randomUUID(),
                                                2,
                                                "after",
                                                "later",
                                                List.of())))
                .isInstanceOf(Conflict.class);
        assertThat(checkpoint()).isEqualTo("after");
    }

    @Test
    void t25MissingOriginalOrRevokedPermissionCannotAdvance() throws Exception {
        commits.commit(new Batch(lease, UUID.randomUUID(), 1, null, "saved", List.of()));
        var ref = save(ORIGINAL);
        var id = UUID.randomUUID();
        var batch = new Batch(lease, id, 2, "saved", "next", List.of(paper(id, 1, ref)));
        storage.delete(ref);
        assertThatThrownBy(() -> commits.commit(batch)).isInstanceOf(IOException.class);
        var failed = mock(ObjectStorage.class);
        when(failed.put(anyString(), any(), anyString())).thenThrow(new IOException("offline"));
        assertThatThrownBy(
                        () ->
                                using(failed, writer, audit)
                                        .saveOriginal(lease, ORIGINAL.getBytes(UTF_8)))
                .isInstanceOf(IOException.class);
        assertThat(checkpoint()).isEqualTo("saved");
        assertThat(commits.find(lease, 2, "saved")).isEmpty();
        save(ORIGINAL);
        web.sql("UPDATE data_source SET enabled=false,config_version='2'").update();
        assertThatThrownBy(() -> using(failed, writer, audit).commit(batch))
                .isInstanceOf(Conflict.class);
        verify(failed, never()).open(any());
        assertThat(count("processing_batch")).isOne();
        assertThat(checkpoint()).isEqualTo("saved");
    }

    @Test
    void t25LeaseExpiringAfterWriteRollsBackAtConfirmation() throws Exception {
        var id = UUID.randomUUID();
        var batch = new Batch(lease, id, 1, null, "next", List.of(paper(id, 1, save(ORIGINAL))));
        WorkWriter expired =
                afterSave(
                        result -> {
                            db.sql(
                                            "UPDATE collection_task SET lease_until=clock_timestamp()+interval '100 milliseconds'")
                                    .update();
                            // 过期时间刚在当前事务中调整，换连接只能读到提交前的旧值。
                            await().pollInSameThread()
                                    .atMost(Duration.ofSeconds(4))
                                    .until(
                                            () ->
                                                    db.sql(
                                                                    "SELECT lease_until<=clock_timestamp() FROM collection_task")
                                                            .query(Boolean.class)
                                                            .single());
                        });
        assertThatThrownBy(() -> using(storage, expired, audit).commit(batch))
                .isInstanceOf(DataAccessException.class)
                .rootCause()
                .isInstanceOfSatisfying(
                        java.sql.SQLException.class,
                        e -> assertThat(e.getSQLState()).isEqualTo("P0001"));
        assertThat(count("processing_batch")).isZero();
        assertThat(count("achievement")).isZero();
        assertThat(checkpoint()).isEqualTo("unset");
    }

    @Test
    void t25SuccessorResumesFromCommittedPageAndOldWorkerCannotWrite() throws Exception {
        var a = UUID.randomUUID();
        var first =
                commits.commit(
                        new Batch(lease, a, 1, null, "p2", List.of(paper(a, 1, save(ORIGINAL)))));
        var b = UUID.randomUUID();
        var rows = List.of(paper(b, 1, save(ORIGINAL)));
        var stale = new Batch(lease, b, 2, first.next(), "p3", rows);
        db.sql(
                        "UPDATE collection_task SET lease_until=clock_timestamp()+interval '150 milliseconds'")
                .update();
        await().atMost(Duration.ofSeconds(4))
                .until(
                        () ->
                                db.sql("SELECT lease_until<=clock_timestamp() FROM collection_task")
                                        .query(Boolean.class)
                                        .single());
        assertThat(leases.recoverOne()).isTrue();
        db.sql("UPDATE collection_task SET next_run_at=clock_timestamp() WHERE state='retry'")
                .update();
        var successor = leases.claim().orElseThrow();
        assertThat(successor.checkpoint()).isEqualTo("p2");
        assertThatThrownBy(() -> commits.latest(lease)).isInstanceOf(Conflict.class);
        assertThatThrownBy(() -> commits.find(lease, 1, null)).isInstanceOf(Conflict.class);
        var previous = commits.latest(successor).orElseThrow();
        assertThat(previous).isEqualTo(first);
        assertThat(commits.find(successor, 1, null)).contains(first);
        assertThatThrownBy(() -> commits.commit(stale)).isInstanceOf(Conflict.class);
        assertThat(commits.find(successor, 2, "p2")).isEmpty();
        commits.commit(new Batch(successor, b, previous.number() + 1, previous.next(), "p3", rows));
        assertThat(checkpoint()).isEqualTo("p3");
        assertThat(outcomes()).containsExactly("accepted", "duplicate");
        assertThat(count("update_record")).isOne();
    }

    @Test
    void competingWorkersCannotBothConfirmTheSamePosition() throws Exception {
        var gate = new CyclicBarrier(2);
        Callable<Boolean> submit =
                () -> {
                    gate.await(10, TimeUnit.SECONDS);
                    try {
                        commits.commit(
                                new Batch(lease, UUID.randomUUID(), 1, null, "p2", List.of()));
                        return true;
                    } catch (Conflict conflict) {
                        return false;
                    }
                };
        try (var pool = Executors.newVirtualThreadPerTaskExecutor()) {
            var a = pool.submit(submit);
            var b = pool.submit(submit);
            assertThat(List.of(a.get(10, TimeUnit.SECONDS), b.get(10, TimeUnit.SECONDS)))
                    .containsExactlyInAnyOrder(true, false);
        }
        assertThat(count("processing_batch")).isOne();
        assertThat(checkpoint()).isEqualTo("p2");
        var bad = new Batch(lease, UUID.randomUUID(), 2, "old", "end", List.of());
        assertThatThrownBy(() -> commits.commit(bad)).isInstanceOf(Conflict.class);
        assertThatThrownBy(
                        () ->
                                new TransactionTemplate(manager)
                                        .executeWithoutResult(
                                                s -> {
                                                    try {
                                                        commits.commit(bad);
                                                    } catch (IOException e) {
                                                        throw new AssertionError(e);
                                                    }
                                                }))
                .isInstanceOf(IllegalStateException.class);
    }
}
