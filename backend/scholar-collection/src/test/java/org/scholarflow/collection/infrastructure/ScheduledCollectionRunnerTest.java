package org.scholarflow.collection.infrastructure;

import static java.nio.charset.StandardCharsets.UTF_8;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.net.http.HttpHeaders;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import javax.net.ssl.SSLSession;
import org.junit.jupiter.api.Test;
import org.scholarflow.collection.api.BatchCommits;
import org.scholarflow.collection.api.BatchCommits.Batch;
import org.scholarflow.collection.api.BatchCommits.Committed;
import org.scholarflow.collection.api.CollectionFailure;
import org.scholarflow.collection.api.SourceHttpClient;
import org.scholarflow.collection.api.TaskIndexSync;
import org.scholarflow.collection.api.TaskLeases.FailureKind;
import org.scholarflow.collection.api.TaskLeases.Lease;
import org.scholarflow.common.api.ObjectReference;
import org.scholarflow.common.api.ObjectReference.Area;
import org.scholarflow.common.api.ObjectStorage;
import org.scholarflow.processing.api.AchievementType;
import org.scholarflow.processing.cleaning.CleaningService;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.jdbc.core.simple.JdbcClient;

/** COL-10 调度执行器单元测试：覆盖 full/incremental/file 模式、重叠区间、复查编号、空批次、等待/停止与索引重同步。 */
class ScheduledCollectionRunnerTest {
    private static final Instant FIXED_NOW = Instant.parse("2026-12-28T12:00:00Z");
    private static final Clock CLOCK = Clock.fixed(FIXED_NOW, ZoneOffset.UTC);

    private final UUID taskId = UUID.randomUUID();
    private final UUID sourceId = UUID.randomUUID();
    private final Lease lease = new Lease(taskId, sourceId, UUID.randomUUID(), null);
    private final InMemoryStorage storage = new InMemoryStorage();
    private final CleaningService cleaner = new CleaningService();
    private final OpenAlexReader openAlex = new OpenAlexReader();
    private final CrossrefReader crossref = new CrossrefReader();

    @Test
    void fullModeOpenAlexPaginatesWithHiddenApiKey() throws Exception {
        var requests = new ArrayList<URI>();
        var batches = new ArrayList<Batch>();
        var jdbc =
                mockTaskJdbc(
                        "full",
                        "{\"year_from\":2020,\"year_to\":2025}",
                        null,
                        "D01 OpenAlex 作品",
                        "https://api.openalex.org/works",
                        "CC0",
                        true);
        var commits = recordingCommits(batches, Optional.empty());
        var sync = mock(TaskIndexSync.class);

        ScheduledCollectionRunner.SourceTransport transport =
                (l, uri, headers) -> {
                    requests.add(uri);
                    if (requests.size() == 1) {
                        return ok(
                                """
                                {"meta":{"next_cursor":"cursor-2"},"results":[
                                  {"id":"https://openalex.org/W1","title":"Paper One","publication_year":2024,"doi":"https://doi.org/10.1000/a"}
                                ]}""");
                    }
                    return ok(
                            """
                            {"meta":{"next_cursor":null},"results":[
                              {"id":"https://openalex.org/W2","title":"Paper Two","publication_year":2025}
                            ]}""");
                };

        var runner =
                new ScheduledCollectionRunner(
                        jdbc,
                        transport,
                        commits,
                        storage,
                        cleaner,
                        openAlex,
                        crossref,
                        sync,
                        "secret-key",
                        CLOCK);
        runner.run(lease, () -> true);

        assertThat(requests).hasSize(2);
        assertThat(requests.get(0).toString()).doesNotContain("api_key").contains("cursor=*");
        assertThat(requests.get(1).toString())
                .contains("api_key=secret-key")
                .contains("cursor=cursor-2");
        assertThat(batches).hasSize(2);
        assertThat(batches.get(0).next()).isEqualTo("cursor-2");
        assertThat(batches.get(1).start()).isEqualTo("cursor-2");
        assertThat(batches.get(1).next()).isNull();
        // API Key 绝不能进入 source_url
        assertThat(batches.get(1).rows().getFirst().source().sourceUrl().toString())
                .doesNotContain("secret-key");
        assertThat(batches.get(1).rows().getFirst().source().sourceName())
                .isEqualTo("D01 OpenAlex 作品");
        verify(sync).syncPending(any(), any());
    }

    @Test
    void openAlexPreservesNextCursorAndFailsAuthenticationWhenApiKeyIsAbsent() throws Exception {
        var requests = new ArrayList<URI>();
        var batches = new ArrayList<Batch>();
        var jdbc =
                mockTaskJdbc(
                        "full",
                        "{\"year_from\":2024}",
                        null,
                        "D01 OpenAlex 作品",
                        "https://api.openalex.org/works",
                        "CC0",
                        true);
        var commits = recordingCommits(batches, Optional.empty());

        ScheduledCollectionRunner.SourceTransport transport =
                (l, uri, headers) -> {
                    requests.add(uri);
                    return ok(
                            """
                            {"meta":{"next_cursor":"cursor-2"},"results":[
                              {"id":"W1","title":"Paper One","publication_year":2024}
                            ]}""");
                };

        var runner =
                new ScheduledCollectionRunner(
                        jdbc,
                        transport,
                        commits,
                        storage,
                        cleaner,
                        openAlex,
                        crossref,
                        TaskIndexSync.noop(),
                        "",
                        CLOCK);
        assertThatThrownBy(() -> runner.run(lease, () -> true))
                .isInstanceOfSatisfying(
                        CollectionFailure.class,
                        err ->
                                assertThat(err.failure().kind())
                                        .isEqualTo(FailureKind.AUTHENTICATION));

        assertThat(requests).hasSize(1);
        assertThat(batches).hasSize(1);
        assertThat(batches.getFirst().next()).isEqualTo("cursor-2");

        // 已保存游标进度续跑但仍缺少密钥时，同样应报 AUTHENTICATION，不直接记为成功
        var resumedRequests = new ArrayList<URI>();
        var resumedRunner =
                new ScheduledCollectionRunner(
                        jdbc,
                        (l, uri, headers) -> {
                            resumedRequests.add(uri);
                            return ok("{}");
                        },
                        recordingCommits(
                                new ArrayList<>(),
                                Optional.of(new Committed(UUID.randomUUID(), 1, "cursor-2"))),
                        storage,
                        cleaner,
                        openAlex,
                        crossref,
                        TaskIndexSync.noop(),
                        "",
                        CLOCK);
        assertThatThrownBy(() -> resumedRunner.run(lease, () -> true))
                .isInstanceOfSatisfying(
                        CollectionFailure.class,
                        err ->
                                assertThat(err.failure().kind())
                                        .isEqualTo(FailureKind.AUTHENTICATION));
        assertThat(resumedRequests).isEmpty();
    }

    @Test
    void openAlexCompletesNormallyWithoutApiKeyWhenNoNextPage() throws Exception {
        var requests = new ArrayList<URI>();
        var batches = new ArrayList<Batch>();
        var jdbc =
                mockTaskJdbc(
                        "full",
                        "{\"year_from\":2024}",
                        null,
                        "D01 OpenAlex 作品",
                        "https://api.openalex.org/works",
                        "CC0",
                        true);
        var commits = recordingCommits(batches, Optional.empty());
        var sync = mock(TaskIndexSync.class);

        ScheduledCollectionRunner.SourceTransport transport =
                (l, uri, headers) -> {
                    requests.add(uri);
                    return ok(
                            """
                            {"meta":{"next_cursor":null},"results":[
                              {"id":"W1","title":"Paper One","publication_year":2024}
                            ]}""");
                };

        var runner =
                new ScheduledCollectionRunner(
                        jdbc, transport, commits, storage, cleaner, openAlex, crossref, sync, "",
                        CLOCK);
        runner.run(lease, () -> true);

        assertThat(requests).hasSize(1);
        assertThat(requests.getFirst().toString()).doesNotContain("api_key");
        assertThat(batches).hasSize(1);
        assertThat(batches.getFirst().next()).isNull();
        verify(sync).syncPending(any(), any());
    }

    @Test
    void incrementalModeOverlapsPreviousSuccessCutoffByOneDay() throws Exception {
        var requests = new ArrayList<URI>();
        var batches = new ArrayList<Batch>();
        var jdbc =
                mockTaskJdbc(
                        "incremental",
                        "{\"year_from\":2024,\"updated_since\":\"2026-12-20T00:00:00Z\",\"cutoff\":\"2026-12-22T09:15:00Z\"}",
                        null,
                        "D01 OpenAlex 作品",
                        "https://api.openalex.org/works",
                        "CC0",
                        true,
                        List.of(
                                // 不同范围的成功任务应忽略
                                "{\"year_from\":2023,\"updated_since\":\"2026-12-10T00:00:00Z\",\"cutoff\":\"2026-12-15T00:00:00Z\"}",
                                // 同范围最近一次成功任务：cutoff=2026-12-20T14:30:00Z -> 重叠回退到 2026-12-19
                                "{\"year_from\":2024,\"updated_since\":\"2026-12-18T00:00:00Z\",\"cutoff\":\"2026-12-20T14:30:00Z\"}"),
                        List.of());
        var commits = recordingCommits(batches, Optional.empty());

        ScheduledCollectionRunner.SourceTransport transport =
                (l, uri, headers) -> {
                    requests.add(uri);
                    return ok("{\"meta\":{\"next_cursor\":null},\"results\":[]}");
                };

        var runner =
                new ScheduledCollectionRunner(
                        jdbc,
                        transport,
                        commits,
                        storage,
                        cleaner,
                        openAlex,
                        crossref,
                        TaskIndexSync.noop(),
                        "key",
                        CLOCK);
        runner.run(lease, () -> true);

        assertThat(requests).hasSize(1);
        assertThat(requests.getFirst().toString())
                .contains("from_updated_date%3A2026-12-19")
                .contains("to_updated_date%3A2026-12-22")
                .contains("api_key=key");
        assertThat(batches).hasSize(1);
        assertThat(batches.getFirst().rows()).isEmpty();
    }

    @Test
    void incrementalModeUsesApiKeyOnFirstRequestWithoutExposingSourceUrl() throws Exception {
        var requests = new ArrayList<URI>();
        var batches = new ArrayList<Batch>();
        var jdbc =
                mockTaskJdbc(
                        "incremental",
                        "{\"year_from\":2024,\"updated_since\":\"2026-12-20T00:00:00Z\",\"cutoff\":\"2026-12-22T09:15:00Z\"}",
                        null,
                        "D01 OpenAlex 作品",
                        "https://api.openalex.org/works",
                        "CC0",
                        true);
        var commits = recordingCommits(batches, Optional.empty());

        ScheduledCollectionRunner.SourceTransport transport =
                (l, uri, headers) -> {
                    requests.add(uri);
                    return ok(
                            """
                            {"meta":{"next_cursor":null},"results":[
                              {"id":"https://openalex.org/W1","title":"Paper One","publication_year":2024}
                            ]}""");
                };

        var runner =
                new ScheduledCollectionRunner(
                        jdbc,
                        transport,
                        commits,
                        storage,
                        cleaner,
                        openAlex,
                        crossref,
                        TaskIndexSync.noop(),
                        "secret-key",
                        CLOCK);
        runner.run(lease, () -> true);

        assertThat(requests).hasSize(1);
        assertThat(requests.getFirst().toString())
                .contains("from_updated_date%3A2026-12-20")
                .contains("to_updated_date%3A2026-12-22")
                .contains("cursor=*")
                .contains("api_key=secret-key");
        assertThat(batches).hasSize(1);
        assertThat(batches.getFirst().rows()).hasSize(1);
        assertThat(batches.getFirst().rows().getFirst().source().sourceUrl().toString())
                .doesNotContain("api_key")
                .doesNotContain("secret-key");
    }

    @Test
    void rechecksRecordIdsForOpenAlexAndCrossrefAndExistingDbRecords() throws Exception {
        var openAlexUrls = new ArrayList<URI>();
        var openAlexBatches = new ArrayList<Batch>();
        var jdbcOa =
                mockTaskJdbc(
                        "full",
                        "{\"record_ids\":[\"W1\",\"10.1000/doi1\"]}",
                        null,
                        "D01 OpenAlex 作品",
                        "https://api.openalex.org/works",
                        "CC0",
                        true);
        var runnerOa =
                new ScheduledCollectionRunner(
                        jdbcOa,
                        (l, uri, headers) -> {
                            openAlexUrls.add(uri);
                            return ok("{\"meta\":{\"next_cursor\":null},\"results\":[]}");
                        },
                        recordingCommits(openAlexBatches, Optional.empty()),
                        storage,
                        cleaner,
                        openAlex,
                        crossref,
                        TaskIndexSync.noop(),
                        "key",
                        CLOCK);
        runnerOa.run(lease, () -> true);
        assertThat(openAlexUrls).hasSize(2);
        assertThat(openAlexUrls.get(0).toString()).contains("openalex%3AW1");
        assertThat(openAlexUrls.get(1).toString()).contains("doi%3A10.1000%2Fdoi1");
        assertThat(openAlexBatches).hasSize(2);

        var crossrefUrls = new ArrayList<URI>();
        var crossrefBatches = new ArrayList<Batch>();
        var jdbcCr =
                mockTaskJdbc(
                        "incremental",
                        "{\"updated_since\":\"2026-12-20T00:00:00Z\",\"cutoff\":\"2026-12-21T00:00:00Z\"}",
                        null,
                        "D03 Crossref 出版登记",
                        "https://api.crossref.org/works",
                        "Crossref 公开书目事实",
                        true,
                        List.of(),
                        List.of("10.1000/sf-01", "10.1000/sf-02"));
        var runnerCr =
                new ScheduledCollectionRunner(
                        jdbcCr,
                        (l, uri, headers) -> {
                            crossrefUrls.add(uri);
                            assertThat(headers).containsKey("User-Agent");
                            String doi =
                                    uri.getPath().endsWith("sf-01")
                                            ? "10.1000/sf-01"
                                            : "10.1000/sf-02";
                            return ok(
                                    """
                                    {"status":"ok","message":{"DOI":"%s","title":["Title %s"],"published":{"date-parts":[[2024,5]]}}}"""
                                            .formatted(doi, doi));
                        },
                        recordingCommits(crossrefBatches, Optional.empty()),
                        storage,
                        cleaner,
                        openAlex,
                        crossref,
                        TaskIndexSync.noop(),
                        "",
                        CLOCK);
        runnerCr.run(lease, () -> true);
        assertThat(crossrefUrls).hasSize(2);
        assertThat(crossrefBatches).hasSize(2);
        assertThat(crossrefBatches.get(0).next()).isEqualTo("1");
        assertThat(crossrefBatches.get(1).start()).isEqualTo("1");
        assertThat(crossrefBatches.get(1).next()).isNull();
    }

    @Test
    void fileModeSupportsAllFourTypesAndResumesFromCheckpoint() throws Exception {
        Map<String, List<Object>> fixtures =
                Map.of(
                        "D02",
                        List.of("D02.csv", "csv", "模拟D02", AchievementType.PAPER),
                        "D05",
                        List.of("D05.jsonl", "jsonl", "模拟D05", AchievementType.PROJECT),
                        "D06",
                        List.of("D06.jsonl", "jsonl", "模拟D06", AchievementType.PATENT),
                        "D07",
                        List.of("D07.jsonl", "jsonl", "模拟D07", AchievementType.AWARD));

        for (var entry : fixtures.entrySet()) {
            String fileName = (String) entry.getValue().get(0);
            String kind = (String) entry.getValue().get(1);
            String sourceName = (String) entry.getValue().get(2);
            AchievementType expectedType = (AchievementType) entry.getValue().get(3);
            byte[] content =
                    Files.readAllBytes(Path.of("../../tests/fixtures/sources/mock", fileName));
            UUID importId = UUID.randomUUID();
            String rawRef = "imports/" + sourceId + "/" + importId + "." + kind;
            storage.put(rawRef, content);

            var batches = new ArrayList<Batch>();
            var jdbc = mockFileJdbc(importId, rawRef, kind, sourceName, "文件导入", "仅测试");
            var runner =
                    new ScheduledCollectionRunner(
                            jdbc,
                            (l, u, h) -> {
                                throw new AssertionError("No HTTP expected");
                            },
                            recordingCommits(batches, Optional.empty()),
                            storage,
                            cleaner,
                            openAlex,
                            crossref,
                            TaskIndexSync.noop(),
                            "",
                            CLOCK);
            runner.run(lease, () -> true);
            assertThat(batches).hasSize(1);
            assertThat(batches.getFirst().rows()).isNotEmpty();
            assertThat(batches.getFirst().rows().getFirst().result().normalizedRecord().type())
                    .isEqualTo(expectedType);
        }

        // 超过 100 行的文件断点续传（第二批从第 101 行开始）
        String header = "source_name,file_version,source_url,title,authors\n";
        String rowTemplate = "模拟D02,sim-v1,https://data.invalid/p/%d,Title %d,A|B\n";
        var sb = new StringBuilder(header);
        for (int i = 1; i <= 105; i++) {
            sb.append(rowTemplate.formatted(i, i));
        }
        UUID importId = UUID.randomUUID();
        String rawRef = "imports/" + sourceId + "/" + importId + ".csv";
        storage.put(rawRef, sb.toString().getBytes(UTF_8));
        var jdbcResume = mockFileJdbc(importId, rawRef, "csv", "模拟D02", "文件导入", "仅测试");
        var resumedBatches = new ArrayList<Batch>();
        var prior = Optional.of(new Committed(UUID.randomUUID(), 1, "100"));
        var runner =
                new ScheduledCollectionRunner(
                        jdbcResume,
                        (l, u, h) -> {
                            throw new AssertionError("No HTTP expected");
                        },
                        recordingCommits(resumedBatches, prior),
                        storage,
                        cleaner,
                        openAlex,
                        crossref,
                        TaskIndexSync.noop(),
                        "",
                        CLOCK);
        runner.run(lease, () -> true);

        assertThat(resumedBatches).hasSize(1);
        assertThat(resumedBatches.getFirst().number()).isEqualTo(2);
        assertThat(resumedBatches.getFirst().start()).isEqualTo("100");
        assertThat(resumedBatches.getFirst().next()).isEqualTo("105");
        assertThat(resumedBatches.getFirst().rows()).hasSize(5);
        assertThat(resumedBatches.getFirst().rows().getFirst().result().normalizedRecord().title())
                .isEqualTo("Title 101");
    }

    @Test
    void fileStructureMismatchFailsWithSchemaInvalid() throws Exception {
        UUID importId = UUID.randomUUID();
        String rawRef = "imports/" + sourceId + "/" + importId + ".csv";
        storage.put(
                rawRef,
                ("source_name,file_version,source_url,title,authors\n"
                                + "其他来源,sim-v1,https://data.invalid/p,Title,A\n")
                        .getBytes(UTF_8));
        var jdbc = mockFileJdbc(importId, rawRef, "csv", "模拟D02", "文件导入", "仅测试");
        var runner =
                new ScheduledCollectionRunner(
                        jdbc,
                        (l, u, h) -> ok("{}"),
                        recordingCommits(new ArrayList<>(), Optional.empty()),
                        storage,
                        cleaner,
                        openAlex,
                        crossref,
                        TaskIndexSync.noop(),
                        "",
                        CLOCK);

        assertThatThrownBy(() -> runner.run(lease, () -> true))
                .isInstanceOfSatisfying(
                        CollectionFailure.class,
                        err ->
                                assertThat(err.failure().kind())
                                        .isEqualTo(FailureKind.SCHEMA_INVALID));
    }

    @Test
    void waitsThenRetriesAndSkipsFetchWhenOnlyIndexSyncRemains() throws Exception {
        var attempts = new AtomicInteger();
        var batches = new ArrayList<Batch>();
        var jdbc =
                mockTaskJdbc(
                        "full",
                        "{\"year_from\":2024}",
                        null,
                        "D01 OpenAlex 作品",
                        "https://api.openalex.org/works",
                        "CC0",
                        true);
        var runner =
                new ScheduledCollectionRunner(
                        jdbc,
                        (l, uri, headers) -> {
                            if (attempts.incrementAndGet() == 1) {
                                return new SourceHttpClient.Wait(FIXED_NOW);
                            }
                            return new SourceHttpClient.Stopped();
                        },
                        recordingCommits(batches, Optional.empty()),
                        storage,
                        cleaner,
                        openAlex,
                        crossref,
                        TaskIndexSync.noop(),
                        "",
                        CLOCK);
        runner.run(lease, () -> true);
        assertThat(attempts).hasValue(2);
        assertThat(batches).isEmpty();

        // 若所有批次已提交（latest.next == null），重跑时只恢复索引同步
        var syncCalled = new AtomicBoolean();
        var runnerIndexOnly =
                new ScheduledCollectionRunner(
                        jdbc,
                        (l, uri, headers) -> {
                            throw new AssertionError("Should not fetch pages again");
                        },
                        recordingCommits(
                                new ArrayList<>(),
                                Optional.of(new Committed(UUID.randomUUID(), 2, null))),
                        storage,
                        cleaner,
                        openAlex,
                        crossref,
                        (l, active) -> syncCalled.set(true),
                        "",
                        CLOCK);
        runnerIndexOnly.run(lease, () -> true);
        assertThat(syncCalled).isTrue();
    }

    private BatchCommits recordingCommits(List<Batch> batches, Optional<Committed> latest) {
        return new BatchCommits() {
            @Override
            public ObjectReference saveOriginal(Lease l, byte[] payload) {
                var ref =
                        new ObjectReference(
                                Area.SOURCE, "records/" + sourceId + "/" + UUID.randomUUID());
                storage.put(ref.key(), payload);
                return ref;
            }

            @Override
            public Committed commit(Batch batch) {
                batches.add(batch);
                return new Committed(batch.batchId(), batch.number(), batch.next());
            }

            @Override
            public Optional<Committed> find(Lease l, int number, String start) {
                return Optional.empty();
            }

            @Override
            public Optional<Committed> latest(Lease l) {
                return latest;
            }
        };
    }

    private JdbcClient mockFileJdbc(
            UUID importId,
            String rawRef,
            String fileKind,
            String sourceName,
            String endpoint,
            String licenseNote) {
        return mockTaskJdbc(
                "file",
                "{\"import_id\":\"" + importId + "\"}",
                importId,
                sourceName,
                endpoint,
                licenseNote,
                true,
                List.of(),
                List.of(),
                rawRef,
                fileKind);
    }

    private JdbcClient mockTaskJdbc(
            String mode,
            String scopeJson,
            UUID importId,
            String sourceName,
            String endpoint,
            String licenseNote,
            boolean approved) {
        return mockTaskJdbc(
                mode,
                scopeJson,
                importId,
                sourceName,
                endpoint,
                licenseNote,
                approved,
                List.of(),
                List.of());
    }

    private JdbcClient mockTaskJdbc(
            String mode,
            String scopeJson,
            UUID importId,
            String sourceName,
            String endpoint,
            String licenseNote,
            boolean approved,
            List<String> previousScopes,
            List<String> existingRecordIds) {
        return mockTaskJdbc(
                mode,
                scopeJson,
                importId,
                sourceName,
                endpoint,
                licenseNote,
                approved,
                previousScopes,
                existingRecordIds,
                null,
                null);
    }

    @SuppressWarnings({"unchecked", "rawtypes"})
    private JdbcClient mockTaskJdbc(
            String mode,
            String scopeJson,
            UUID importId,
            String sourceName,
            String endpoint,
            String licenseNote,
            boolean approved,
            List<String> previousScopes,
            List<String> existingRecordIds,
            String rawRef,
            String fileKind) {
        JdbcClient jdbc = mock(JdbcClient.class);
        when(jdbc.sql(any()))
                .thenAnswer(
                        invocation -> {
                            String sql = invocation.getArgument(0, String.class);
                            var spec = mock(JdbcClient.StatementSpec.class);
                            when(spec.param(any())).thenReturn(spec);
                            when(spec.params(any(Object[].class))).thenReturn(spec);
                            when(spec.params(any(), any())).thenReturn(spec);
                            when(spec.params(any(), any(), any())).thenReturn(spec);
                            var mapped = mock(JdbcClient.MappedQuerySpec.class);
                            when(spec.query(any(RowMapper.class)))
                                    .thenAnswer(
                                            q -> {
                                                RowMapper<?> mapper = q.getArgument(0);
                                                var rs = mock(java.sql.ResultSet.class);
                                                if (sql.contains("FROM collection_task t")) {
                                                    when(rs.getString("mode")).thenReturn(mode);
                                                    when(rs.getString("scope_json"))
                                                            .thenReturn(scopeJson);
                                                    when(rs.getString("config_version"))
                                                            .thenReturn("1");
                                                    when(rs.getObject("import_id", UUID.class))
                                                            .thenReturn(importId);
                                                    when(rs.getTimestamp("created_at"))
                                                            .thenReturn(
                                                                    java.sql.Timestamp.from(
                                                                            FIXED_NOW));
                                                    when(rs.getString("source_name"))
                                                            .thenReturn(sourceName);
                                                    when(rs.getString("endpoint"))
                                                            .thenReturn(endpoint);
                                                    when(rs.getString("license_note"))
                                                            .thenReturn(licenseNote);
                                                    when(rs.getBoolean("approved"))
                                                            .thenReturn(approved);
                                                    Object row = mapper.mapRow(rs, 1);
                                                    when(mapped.optional())
                                                            .thenReturn(Optional.of(row));
                                                } else if (sql.contains("FROM source_import")) {
                                                    when(rs.getString("raw_ref"))
                                                            .thenReturn(rawRef);
                                                    when(rs.getString("file_kind"))
                                                            .thenReturn(fileKind);
                                                    when(rs.getTimestamp("uploaded_at"))
                                                            .thenReturn(
                                                                    java.sql.Timestamp.from(
                                                                            FIXED_NOW));
                                                    Object row = mapper.mapRow(rs, 1);
                                                    when(mapped.optional())
                                                            .thenReturn(Optional.of(row));
                                                }
                                                return mapped;
                                            });
                            when(spec.query(String.class))
                                    .thenAnswer(
                                            q -> {
                                                var stringMapped =
                                                        mock(JdbcClient.MappedQuerySpec.class);
                                                if (sql.contains("state = 'success'")) {
                                                    when(stringMapped.list())
                                                            .thenReturn(previousScopes);
                                                } else if (sql.contains("FROM source_record")) {
                                                    when(stringMapped.list())
                                                            .thenReturn(existingRecordIds);
                                                }
                                                return stringMapped;
                                            });
                            return spec;
                        });
        return jdbc;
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

    private static final class InMemoryStorage implements ObjectStorage {
        private final Map<String, byte[]> files = new ConcurrentHashMap<>();

        void put(String key, byte[] content) {
            files.put(key, content);
        }

        @Override
        public ObjectReference put(String key, InputStream content, String contentType)
                throws IOException {
            files.put(key, content.readAllBytes());
            return new ObjectReference(Area.SOURCE, key);
        }

        @Override
        public InputStream open(ObjectReference reference) throws IOException {
            byte[] bytes = files.get(reference.key());
            if (bytes == null) throw new IOException("Missing " + reference.key());
            return new ByteArrayInputStream(bytes);
        }

        @Override
        public boolean exists(ObjectReference reference) {
            return files.containsKey(reference.key());
        }

        @Override
        public void delete(ObjectReference reference) {
            files.remove(reference.key());
        }
    }
}
