package org.scholarflow.collection.infrastructure;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.UncheckedIOException;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpResponse;
import java.nio.charset.MalformedInputException;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import java.util.function.BooleanSupplier;
import java.util.regex.Pattern;
import org.apache.commons.csv.CSVException;
import org.apache.commons.csv.CSVFormat;
import org.apache.commons.csv.CSVParser;
import org.scholarflow.collection.api.BatchCommits;
import org.scholarflow.collection.api.BatchCommits.Batch;
import org.scholarflow.collection.api.BatchCommits.Committed;
import org.scholarflow.collection.api.BatchCommits.Row;
import org.scholarflow.collection.api.BibliographicQuery;
import org.scholarflow.collection.api.CollectionFailure;
import org.scholarflow.collection.api.CollectionRunner;
import org.scholarflow.collection.api.SourceHttpClient;
import org.scholarflow.collection.api.TaskIndexSync;
import org.scholarflow.collection.api.TaskLeases.Failure;
import org.scholarflow.collection.api.TaskLeases.FailureKind;
import org.scholarflow.collection.api.TaskLeases.Lease;
import org.scholarflow.collection.infrastructure.FileBatch.StructureException;
import org.scholarflow.collection.infrastructure.FileSource.Format;
import org.scholarflow.common.api.ObjectReference;
import org.scholarflow.common.api.ObjectReference.Area;
import org.scholarflow.common.api.ObjectStorage;
import org.scholarflow.processing.api.AchievementType;
import org.scholarflow.processing.api.CleaningBatch;
import org.scholarflow.processing.api.CleaningRow;
import org.scholarflow.processing.api.ProcessingResult;
import org.scholarflow.processing.api.RawRecord;
import org.scholarflow.processing.api.RecordCleaner;
import org.springframework.jdbc.core.simple.JdbcClient;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/** 将 full、incremental 与 file 三种读取模式接入后台调度，提交批次后触发检索同步。 */
public final class ScheduledCollectionRunner implements CollectionRunner {
    @FunctionalInterface
    public interface SourceTransport {
        SourceHttpClient.Result get(Lease lease, URI uri, Map<String, String> headers)
                throws InterruptedException;
    }

    private static final System.Logger LOG =
            System.getLogger(ScheduledCollectionRunner.class.getName());
    private static final String RULE_VERSION = "clean-v1";
    private static final int RECORD_CHUNK_SIZE = 50;
    private static final long WAIT_SLICE_MILLIS = 2_000L;
    private static final Pattern DOI_PREFIX =
            Pattern.compile("^(?i)(?:https?://(?:dx\\.)?doi\\.org/|doi:)?10\\.[0-9]{4,9}/\\S+$");
    private static final JsonMapper JSON =
            JsonMapper.builder()
                    .enable(DeserializationFeature.USE_BIG_DECIMAL_FOR_FLOATS)
                    .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
                    .enable(DeserializationFeature.FAIL_ON_READING_DUP_TREE_KEY)
                    .build();

    private final JdbcClient jdbc;
    private final SourceTransport transport;
    private final BatchCommits commits;
    private final ObjectStorage storage;
    private final RecordCleaner cleaner;
    private final OpenAlexReader openAlex;
    private final CrossrefReader crossref;
    private final TaskIndexSync indexSync;
    private final String openAlexApiKey;
    private final Clock clock;

    public ScheduledCollectionRunner(
            JdbcClient jdbc,
            SourceHttpClient httpClient,
            BatchCommits commits,
            ObjectStorage storage,
            RecordCleaner cleaner,
            OpenAlexReader openAlex,
            CrossrefReader crossref,
            TaskIndexSync indexSync,
            String openAlexApiKey) {
        this(
                jdbc,
                httpClient::get,
                commits,
                storage,
                cleaner,
                openAlex,
                crossref,
                indexSync,
                openAlexApiKey,
                Clock.systemUTC());
    }

    public ScheduledCollectionRunner(
            JdbcClient jdbc,
            SourceTransport transport,
            BatchCommits commits,
            ObjectStorage storage,
            RecordCleaner cleaner,
            OpenAlexReader openAlex,
            CrossrefReader crossref,
            TaskIndexSync indexSync,
            String openAlexApiKey,
            Clock clock) {
        this.jdbc = Objects.requireNonNull(jdbc);
        this.transport = Objects.requireNonNull(transport);
        this.commits = Objects.requireNonNull(commits);
        this.storage = Objects.requireNonNull(storage);
        this.cleaner = Objects.requireNonNull(cleaner);
        this.openAlex = Objects.requireNonNull(openAlex);
        this.crossref = Objects.requireNonNull(crossref);
        this.indexSync = indexSync == null ? TaskIndexSync.noop() : indexSync;
        this.openAlexApiKey = openAlexApiKey == null ? "" : openAlexApiKey.strip();
        this.clock = Objects.requireNonNull(clock);
    }

    private record TaskMetadata(
            String mode,
            String scopeJson,
            String configVersion,
            UUID importId,
            Instant createdAt,
            String sourceName,
            String endpoint,
            String licenseNote,
            boolean approved) {}

    private record ImportedSource(String rawRef, String fileKind, Instant uploadedAt) {}

    private enum HttpSourceKind {
        OPENALEX,
        CROSSREF
    }

    @Override
    public void run(Lease lease, BooleanSupplier active) throws InterruptedException {
        if (!active.getAsBoolean()) return;
        Optional<TaskMetadata> loaded = loadTask(lease);
        if (loaded.isEmpty() || !loaded.get().approved()) {
            return;
        }
        TaskMetadata task = loaded.get();
        Optional<Committed> latest = commits.latest(lease);
        int nextBatchNo = latest.map(c -> c.number() + 1).orElse(1);
        boolean pagesCompleted = latest.isPresent() && latest.get().next() == null;
        String startPosition = latest.map(Committed::next).orElse(lease.checkpoint());

        if (!pagesCompleted) {
            switch (task.mode()) {
                case "file" -> runFile(lease, active, task, nextBatchNo, startPosition);
                case "full", "incremental" ->
                        runHttp(lease, active, task, nextBatchNo, startPosition);
                default ->
                        throw new CollectionFailure(new Failure(FailureKind.SCHEMA_INVALID, null));
            }
        }
        if (!active.getAsBoolean()) return;
        indexSync.syncPending(lease, active);
    }

    private Optional<TaskMetadata> loadTask(Lease lease) {
        return jdbc.sql(
                        """
                SELECT t.mode, t.scope::text AS scope_json, t.config_version, t.import_id,
                       t.created_at, s.source_name, s.endpoint, s.license_note,
                       s.enabled AND s.config_version = t.config_version AS approved
                  FROM collection_task t
                  JOIN data_source s ON s.id = t.source_id
                 WHERE t.id = ? AND t.source_id = ?
                """)
                .params(lease.taskId(), lease.sourceId())
                .query(
                        (rs, n) ->
                                new TaskMetadata(
                                        rs.getString("mode"),
                                        rs.getString("scope_json"),
                                        rs.getString("config_version"),
                                        rs.getObject("import_id", UUID.class),
                                        rs.getTimestamp("created_at").toInstant(),
                                        rs.getString("source_name"),
                                        rs.getString("endpoint"),
                                        rs.getString("license_note"),
                                        rs.getBoolean("approved")))
                .optional();
    }

    private void runFile(
            Lease lease,
            BooleanSupplier active,
            TaskMetadata task,
            int batchNo,
            String startPosition) {
        if (task.importId() == null) {
            throw new CollectionFailure(new Failure(FailureKind.SCHEMA_INVALID, null));
        }
        ImportedSource imported =
                jdbc.sql(
                                "SELECT raw_ref, file_kind, uploaded_at FROM source_import WHERE id = ? AND source_id = ?")
                        .params(task.importId(), lease.sourceId())
                        .query(
                                (rs, n) ->
                                        new ImportedSource(
                                                rs.getString("raw_ref"),
                                                rs.getString("file_kind"),
                                                rs.getTimestamp("uploaded_at").toInstant()))
                        .optional()
                        .orElseThrow(
                                () ->
                                        new CollectionFailure(
                                                new Failure(
                                                        FailureKind.SOURCE_NOT_APPROVED, null)));
        ObjectReference fileRef = new ObjectReference(Area.SOURCE, imported.rawRef());
        Format format = "csv".equals(imported.fileKind()) ? Format.CSV : Format.JSONL;
        FileSource fileSource = inspectFileSource(task, fileRef, format, imported.uploadedAt());

        long resumeOrdinal = startPosition == null ? 0L : parseLongOrFail(startPosition);
        try (InputStream input = storage.open(fileRef);
                SourceFileReader reader = new SourceFileReader(fileSource, input)) {
            skipCommittedFileBatches(reader, lease.taskId(), resumeOrdinal);
            while (active.getAsBoolean()) {
                UUID batchId = UUID.randomUUID();
                List<FileBatch.Record> savedRecords = new ArrayList<>();
                FileBatch.Store store =
                        record -> {
                            savedRecords.add(record);
                            return commits.saveOriginal(lease, serializeRecord(record));
                        };
                Optional<FileBatch> maybeBatch =
                        reader.nextBatch(lease.taskId(), batchId, RULE_VERSION, store);
                if (maybeBatch.isEmpty()) {
                    if (batchNo == 1) {
                        commitBatch(
                                new Batch(lease, batchId, batchNo, startPosition, null, List.of()));
                    }
                    break;
                }
                FileBatch fileBatch = maybeBatch.get();
                List<Row> rows =
                        cleanFileBatch(lease, batchId, fileSource.type(), fileBatch, savedRecords);
                String nextPos = String.valueOf(fileBatch.last().ordinal());
                Committed committed =
                        commitBatch(
                                new Batch(lease, batchId, batchNo, startPosition, nextPos, rows));
                startPosition = committed.next();
                batchNo = committed.number() + 1;
            }
        } catch (StructureException | MalformedInputException invalid) {
            throw new CollectionFailure(new Failure(FailureKind.SCHEMA_INVALID, null));
        } catch (IOException error) {
            throw new CollectionFailure(new Failure(FailureKind.NETWORK, null));
        }
    }

    private void skipCommittedFileBatches(SourceFileReader reader, UUID taskId, long resumeOrdinal)
            throws IOException {
        if (resumeOrdinal <= 0) return;
        long ordinal = 0L;
        FileBatch.Store noop =
                record ->
                        new ObjectReference(
                                Area.SOURCE, "records/skip/" + record.position().ordinal());
        while (ordinal < resumeOrdinal) {
            Optional<FileBatch> skipped =
                    reader.nextBatch(taskId, UUID.randomUUID(), RULE_VERSION, noop);
            if (skipped.isEmpty()) break;
            ordinal = skipped.get().last().ordinal();
        }
    }

    private List<Row> cleanFileBatch(
            Lease lease,
            UUID batchId,
            AchievementType type,
            FileBatch fileBatch,
            List<FileBatch.Record> savedRecords) {
        var results = new ArrayList<ProcessingResult>(fileBatch.rejected());
        if (fileBatch.input().isPresent()) {
            var cleaningRows = new ArrayList<CleaningRow>();
            for (var inputRow : fileBatch.input().get().rows()) {
                FileBatch.Record rawRecord = savedRecords.get(inputRow.rowNo() - 1);
                RawRecord raw =
                        FileBatchRecordMapper.toRawRecord(rawRecord, type, inputRow.source());
                cleaningRows.add(new CleaningRow(inputRow.rowNo(), inputRow.rawRecordRef(), raw));
            }
            results.addAll(
                    cleaner.clean(
                            new CleaningBatch(
                                    lease.taskId(), batchId, RULE_VERSION, cleaningRows)));
        }
        results.sort(Comparator.comparingInt(r -> r.location().rowNo()));
        return results.stream().map(Row::new).toList();
    }

    private FileSource inspectFileSource(
            TaskMetadata task, ObjectReference fileRef, Format format, Instant uploadedAt) {
        AchievementType inferredType =
                inferTypeFromMetadata(task.sourceName(), task.endpoint(), task.licenseNote());
        String version = null;
        AchievementType peekedType = null;
        try (InputStream stream = storage.open(fileRef);
                var reader =
                        new BufferedReader(
                                new InputStreamReader(
                                        stream, StandardCharsets.UTF_8.newDecoder()))) {
            reader.mark(1);
            if (reader.read() != 0xfeff) reader.reset();
            if (format == Format.CSV) {
                try (CSVParser parser = CSVFormat.RFC4180.parse(reader)) {
                    var iterator = parser.iterator();
                    if (iterator.hasNext()) {
                        List<String> header = iterator.next().toList();
                        peekedType = inferTypeFromFields(header);
                        int versionIdx = header.indexOf("file_version");
                        if (versionIdx >= 0 && iterator.hasNext()) {
                            var row = iterator.next();
                            if (versionIdx < row.size()) {
                                String v = row.get(versionIdx).strip();
                                if (!v.isBlank()) version = v;
                            }
                        }
                    }
                }
            } else {
                String firstLine = reader.readLine();
                if (firstLine != null && !firstLine.isBlank()) {
                    try {
                        JsonNode node = JSON.readTree(firstLine);
                        if (node.isObject()) {
                            peekedType = inferTypeFromFields(node.propertyNames());
                            JsonNode v = node.get("file_version");
                            if (v != null && v.isString() && !v.asString().isBlank()) {
                                version = v.asString().strip();
                            }
                        }
                    } catch (JacksonException ignored) {
                        // Let SourceFileReader reject malformed rows.
                    }
                }
            }
        } catch (UncheckedIOException wrapped) {
            if (wrapped.getCause() instanceof CSVException) {
                throw new CollectionFailure(new Failure(FailureKind.SCHEMA_INVALID, null));
            }
            throw new CollectionFailure(new Failure(FailureKind.NETWORK, null));
        } catch (MalformedInputException invalid) {
            throw new CollectionFailure(new Failure(FailureKind.SCHEMA_INVALID, null));
        } catch (IOException error) {
            throw new CollectionFailure(new Failure(FailureKind.NETWORK, null));
        }
        AchievementType type =
                inferredType != null
                        ? inferredType
                        : (peekedType != null ? peekedType : AchievementType.PAPER);
        String effectiveVersion = version != null ? version : task.configVersion();
        return new FileSource(
                fileRef,
                effectiveVersion,
                task.sourceName(),
                uploadedAt,
                task.licenseNote(),
                type,
                format);
    }

    private static AchievementType inferTypeFromMetadata(
            String sourceName, String endpoint, String licenseNote) {
        String combined =
                (sourceName + " " + endpoint + " " + licenseNote).toLowerCase(Locale.ROOT);
        if (combined.contains("d05")
                || combined.contains("项目")
                || combined.contains("批准号")
                || combined.contains("资助机构")
                || combined.contains("project")) {
            return AchievementType.PROJECT;
        }
        if (combined.contains("d06")
                || combined.contains("专利")
                || combined.contains("申请号")
                || combined.contains("patent")) {
            return AchievementType.PATENT;
        }
        if (combined.contains("d07")
                || combined.contains("奖励")
                || combined.contains("颁奖")
                || combined.contains("award")) {
            return AchievementType.AWARD;
        }
        if (combined.contains("d02")
                || combined.contains("dblp")
                || combined.contains("书目")
                || combined.contains("论文")
                || combined.contains("paper")) {
            return AchievementType.PAPER;
        }
        return null;
    }

    private static AchievementType inferTypeFromFields(Collection<String> fields) {
        if (fields.contains("principal")) return AchievementType.PROJECT;
        if (fields.contains("inventors")) return AchievementType.PATENT;
        if (fields.contains("recipients")) return AchievementType.AWARD;
        if (fields.contains("authors")) return AchievementType.PAPER;
        return null;
    }

    private void runHttp(
            Lease lease,
            BooleanSupplier active,
            TaskMetadata task,
            int batchNo,
            String startPosition)
            throws InterruptedException {
        URI endpoint = parseHttpsEndpoint(task.endpoint());
        HttpSourceKind kind = resolveHttpKind(endpoint);
        CollectionScope scope;
        CollectionScope.Window window = null;
        try {
            scope = CollectionScope.parse(task.scopeJson());
            if ("incremental".equals(task.mode())) {
                if (scope.updatedSince() == null) {
                    throw new CollectionFailure(new Failure(FailureKind.SCHEMA_INVALID, null));
                }
                Instant previousCutoff =
                        findPreviousSuccessCutoff(lease, task.configVersion(), scope);
                window = scope.incrementalWindow(previousCutoff, task.createdAt());
            }
        } catch (IllegalArgumentException | DateTimeParseException invalid) {
            throw new CollectionFailure(new Failure(FailureKind.SCHEMA_INVALID, null));
        }
        if (kind == HttpSourceKind.CROSSREF) {
            runCrossref(lease, active, task, endpoint, scope, batchNo, startPosition);
        } else {
            runOpenAlex(lease, active, task, endpoint, scope, window, batchNo, startPosition);
        }
    }

    private void runCrossref(
            Lease lease,
            BooleanSupplier active,
            TaskMetadata task,
            URI endpoint,
            CollectionScope scope,
            int batchNo,
            String startPosition)
            throws InterruptedException {
        List<String> dois =
                scope.recordIds().isEmpty()
                        ? loadExistingRecordIds(lease.sourceId())
                        : scope.recordIds();
        if (dois.isEmpty()) {
            commitBatch(
                    new Batch(lease, UUID.randomUUID(), batchNo, startPosition, null, List.of()));
            return;
        }
        int index = startPosition == null ? 0 : parseIndexOrFail(startPosition);
        while (index < dois.size() && active.getAsBoolean()) {
            String doi = dois.get(index);
            URI requestUri;
            try {
                requestUri =
                        crossref.request(
                                new BibliographicQuery(
                                        endpoint, null, null, List.of(), null, null, doi));
            } catch (IllegalArgumentException invalid) {
                throw new CollectionFailure(new Failure(FailureKind.SCHEMA_INVALID, null));
            }
            Optional<JsonNode> payload =
                    fetchJson(lease, active, requestUri, headersFor(HttpSourceKind.CROSSREF));
            if (payload.isEmpty()) return;
            CrossrefReader.Item parsed;
            try {
                parsed = crossref.parseItem(payload.get(), requestUri, Instant.now(clock));
            } catch (IllegalArgumentException invalid) {
                throw new CollectionFailure(new Failure(FailureKind.SCHEMA_INVALID, null));
            }
            String nextPos = (index + 1 < dois.size()) ? String.valueOf(index + 1) : null;
            RawRecord record = rebindSource(parsed.record(), task);
            UUID batchId = UUID.randomUUID();
            List<Row> rows =
                    saveAndClean(
                            lease, batchId, List.of(new OpenAlexReader.Item(record, parsed.raw())));
            Committed committed =
                    commitBatch(new Batch(lease, batchId, batchNo, startPosition, nextPos, rows));
            startPosition = committed.next();
            batchNo = committed.number() + 1;
            index++;
        }
    }

    private void runOpenAlex(
            Lease lease,
            BooleanSupplier active,
            TaskMetadata task,
            URI endpoint,
            CollectionScope scope,
            CollectionScope.Window window,
            int batchNo,
            String startPosition)
            throws InterruptedException {
        List<String> institutionExternalIds = resolveInstitutionIds(scope.institutionIds());
        List<List<String>> chunks =
                scope.recordIds().isEmpty()
                        ? List.of(List.of())
                        : partitionRecordIds(scope.recordIds());
        boolean multiChunk = chunks.size() > 1;
        int chunkIndex = 0;
        String cursor = null;
        if (startPosition != null) {
            if (multiChunk) {
                int colon = startPosition.indexOf(':');
                chunkIndex =
                        colon >= 0
                                ? parseIndexOrFail(startPosition.substring(0, colon))
                                : parseIndexOrFail(startPosition);
                cursor = colon >= 0 ? startPosition.substring(colon + 1) : null;
            } else {
                cursor = startPosition;
            }
        }
        while (chunkIndex < chunks.size() && active.getAsBoolean()) {
            List<String> chunk = chunks.get(chunkIndex);
            String nextChunkPos =
                    multiChunk && chunkIndex + 1 < chunks.size()
                            ? String.valueOf(chunkIndex + 1)
                            : null;
            while (active.getAsBoolean()) {
                if (cursor != null && openAlexApiKey.isBlank()) {
                    LOG.log(
                            System.Logger.Level.WARNING,
                            "Stopping OpenAlex cursor pagination for task {0} because API key is absent",
                            lease.taskId());
                    throw new CollectionFailure(new Failure(FailureKind.AUTHENTICATION, null));
                }
                URI requestUri;
                try {
                    BibliographicQuery query =
                            new BibliographicQuery(
                                    endpoint,
                                    scope.yearFrom(),
                                    scope.yearTo(),
                                    institutionExternalIds,
                                    window == null ? null : window.since(),
                                    window == null ? null : window.before(),
                                    cursor);
                    requestUri = openAlex.request(query, chunk);
                } catch (IllegalArgumentException invalid) {
                    throw new CollectionFailure(new Failure(FailureKind.SCHEMA_INVALID, null));
                }
                URI transportUri = withOpenAlexKey(requestUri, cursor, window != null);
                Optional<JsonNode> payload =
                        fetchJson(lease, active, transportUri, headersFor(HttpSourceKind.OPENALEX));
                if (payload.isEmpty()) return;
                OpenAlexReader.ItemPage page;
                try {
                    page = openAlex.parseItems(payload.get(), requestUri, Instant.now(clock));
                } catch (IllegalArgumentException invalid) {
                    throw new CollectionFailure(new Failure(FailureKind.SCHEMA_INVALID, null));
                }
                String nextCursor = page.nextCursor().orElse(null);
                String nextPos =
                        nextCursor != null
                                ? (multiChunk ? chunkIndex + ":" + nextCursor : nextCursor)
                                : nextChunkPos;
                UUID batchId = UUID.randomUUID();
                List<OpenAlexReader.Item> rebound =
                        page.items().stream()
                                .map(
                                        item ->
                                                new OpenAlexReader.Item(
                                                        rebindSource(item.record(), task),
                                                        item.raw()))
                                .toList();
                List<Row> rows = saveAndClean(lease, batchId, rebound);
                Committed committed =
                        commitBatch(
                                new Batch(lease, batchId, batchNo, startPosition, nextPos, rows));
                startPosition = committed.next();
                batchNo = committed.number() + 1;
                if (nextCursor != null && openAlexApiKey.isBlank()) {
                    LOG.log(
                            System.Logger.Level.WARNING,
                            "Stopping OpenAlex pagination after first page for task {0} because API key is absent",
                            lease.taskId());
                    throw new CollectionFailure(new Failure(FailureKind.AUTHENTICATION, null));
                }
                if (nextCursor == null) break;
                cursor = nextCursor;
            }
            startPosition = nextChunkPos;
            cursor = null;
            chunkIndex++;
        }
    }

    private Committed commitBatch(Batch batch) {
        try {
            return commits.commit(batch);
        } catch (IOException error) {
            throw new CollectionFailure(new Failure(FailureKind.NETWORK, null));
        }
    }

    private List<Row> saveAndClean(Lease lease, UUID batchId, List<OpenAlexReader.Item> items) {
        if (items.isEmpty()) return List.of();
        try {
            var cleaningRows = new ArrayList<CleaningRow>(items.size());
            for (int i = 0; i < items.size(); i++) {
                OpenAlexReader.Item item = items.get(i);
                ObjectReference ref =
                        commits.saveOriginal(lease, JSON.writeValueAsBytes(item.raw()));
                cleaningRows.add(new CleaningRow(i + 1, ref, item.record()));
            }
            List<ProcessingResult> cleaned =
                    cleaner.clean(
                            new CleaningBatch(lease.taskId(), batchId, RULE_VERSION, cleaningRows));
            return cleaned.stream().map(Row::new).toList();
        } catch (IOException error) {
            throw new CollectionFailure(new Failure(FailureKind.NETWORK, null));
        }
    }

    private Optional<JsonNode> fetchJson(
            Lease lease, BooleanSupplier active, URI transportUri, Map<String, String> headers)
            throws InterruptedException {
        while (true) {
            if (!active.getAsBoolean()) return Optional.empty();
            SourceHttpClient.Result result = transport.get(lease, transportUri, headers);
            if (result instanceof SourceHttpClient.Stopped) {
                return Optional.empty();
            }
            if (result instanceof SourceHttpClient.Wait(Instant until)) {
                if (!waitUntil(until, active)) return Optional.empty();
                continue;
            }
            HttpResponse<byte[]> response = ((SourceHttpClient.Response) result).value();
            if (response.statusCode() < 200 || response.statusCode() >= 300) {
                throw new CollectionFailure(new Failure(FailureKind.SCHEMA_INVALID, null));
            }
            try {
                JsonNode tree = JSON.readTree(response.body());
                if (tree == null || tree.isMissingNode()) {
                    throw new CollectionFailure(new Failure(FailureKind.SCHEMA_INVALID, null));
                }
                return Optional.of(tree);
            } catch (JacksonException invalid) {
                throw new CollectionFailure(new Failure(FailureKind.SCHEMA_INVALID, null));
            }
        }
    }

    private boolean waitUntil(Instant until, BooleanSupplier active) throws InterruptedException {
        while (active.getAsBoolean()) {
            long remaining = Duration.between(Instant.now(clock), until).toMillis();
            if (remaining <= 0) return true;
            Thread.sleep(Math.min(remaining, WAIT_SLICE_MILLIS));
        }
        return false;
    }

    private Instant findPreviousSuccessCutoff(
            Lease lease, String configVersion, CollectionScope current) {
        List<String> scopes =
                jdbc.sql(
                                """
                        SELECT scope::text
                          FROM collection_task
                         WHERE source_id = ? AND config_version = ? AND mode = 'incremental'
                           AND state = 'success' AND id <> ?
                         ORDER BY finished_at DESC NULLS LAST, created_at DESC
                        """)
                        .params(lease.sourceId(), configVersion, lease.taskId())
                        .query(String.class)
                        .list();
        for (String raw : scopes) {
            CollectionScope previous = CollectionScope.parse(raw);
            if (previous.cutoff() != null && current.sameFilter(previous)) {
                return previous.cutoff();
            }
        }
        return null;
    }

    private List<String> loadExistingRecordIds(UUID sourceId) {
        return jdbc.sql(
                        """
                        SELECT DISTINCT source_record_id
                          FROM source_record
                         WHERE source_id = ? AND source_record_id IS NOT NULL
                         ORDER BY source_record_id
                        """)
                .param(sourceId)
                .query(String.class)
                .list();
    }

    private List<String> resolveInstitutionIds(List<UUID> institutionIds) {
        if (institutionIds.isEmpty()) return List.of();
        var keys = new HashMap<UUID, String>();
        jdbc.sql("SELECT id, authority_key FROM institution WHERE id = ANY(?)")
                .param(institutionIds.toArray(UUID[]::new))
                .query(
                        rs -> {
                            UUID id = rs.getObject("id", UUID.class);
                            String key = rs.getString("authority_key");
                            if (key != null && !key.isBlank()) {
                                keys.put(id, normalizeInstitutionKey(key));
                            }
                        });
        return institutionIds.stream().map(id -> keys.getOrDefault(id, id.toString())).toList();
    }

    private static String normalizeInstitutionKey(String key) {
        String trimmed = key.strip();
        if (trimmed.startsWith("openalex:")) return trimmed.substring("openalex:".length());
        if (trimmed.startsWith("https://openalex.org/")) {
            return trimmed.substring("https://openalex.org/".length());
        }
        return trimmed;
    }

    private URI withOpenAlexKey(URI requestUri, String cursor, boolean incremental) {
        if (openAlexApiKey.isBlank() || (cursor == null && !incremental)) {
            return requestUri;
        }
        String sep = requestUri.getRawQuery() == null ? "?" : "&";
        return URI.create(
                requestUri
                        + sep
                        + "api_key="
                        + URLEncoder.encode(openAlexApiKey, StandardCharsets.UTF_8));
    }

    private static Map<String, String> headersFor(HttpSourceKind kind) {
        if (kind == HttpSourceKind.CROSSREF) {
            return Map.of("Accept", "application/json", "User-Agent", "ScholarFlow/1.0");
        }
        return Map.of("Accept", "application/json");
    }

    private static URI parseHttpsEndpoint(String raw) {
        try {
            URI uri = URI.create(raw.strip());
            if (!"https".equalsIgnoreCase(uri.getScheme()) || uri.getHost() == null) {
                throw new CollectionFailure(new Failure(FailureKind.SOURCE_NOT_APPROVED, null));
            }
            return uri;
        } catch (IllegalArgumentException invalid) {
            throw new CollectionFailure(new Failure(FailureKind.SOURCE_NOT_APPROVED, null));
        }
    }

    private static HttpSourceKind resolveHttpKind(URI endpoint) {
        String host = endpoint.getHost().toLowerCase(Locale.ROOT);
        String path = endpoint.getPath() == null ? "" : endpoint.getPath().replaceAll("/+$", "");
        if ("api.openalex.org".equals(host) && "/works".equals(path)) {
            return HttpSourceKind.OPENALEX;
        }
        if ("api.crossref.org".equals(host) && "/works".equals(path)) {
            return HttpSourceKind.CROSSREF;
        }
        throw new CollectionFailure(new Failure(FailureKind.SOURCE_NOT_APPROVED, null));
    }

    private static RawRecord rebindSource(RawRecord raw, TaskMetadata task) {
        RawRecord.Source source = raw.source();
        return new RawRecord(
                raw.recordId(),
                new RawRecord.Source(
                        task.sourceName(),
                        source.sourceUrl(),
                        source.collectedAt(),
                        task.licenseNote(),
                        source.sourceRecordId()),
                raw.type(),
                raw.title(),
                raw.year(),
                raw.identifiers(),
                raw.authors(),
                raw.institutions(),
                raw.domains(),
                raw.recordVersion());
    }

    private static List<List<String>> partitionRecordIds(List<String> recordIds) {
        var dois = new ArrayList<String>();
        var others = new ArrayList<String>();
        for (String id : recordIds) {
            if (DOI_PREFIX.matcher(id).matches()) dois.add(id);
            else others.add(id);
        }
        var chunks = new ArrayList<List<String>>();
        addChunks(chunks, others);
        addChunks(chunks, dois);
        return chunks;
    }

    private static void addChunks(List<List<String>> target, List<String> items) {
        for (int i = 0; i < items.size(); i += RECORD_CHUNK_SIZE) {
            target.add(items.subList(i, Math.min(i + RECORD_CHUNK_SIZE, items.size())));
        }
    }

    private static byte[] serializeRecord(FileBatch.Record record) throws IOException {
        JsonNode fields = record.fields();
        if (fields.isString()) {
            return fields.asString().getBytes(StandardCharsets.UTF_8);
        }
        return JSON.writeValueAsBytes(fields);
    }

    private static long parseLongOrFail(String raw) {
        try {
            return Long.parseLong(raw);
        } catch (NumberFormatException invalid) {
            throw new CollectionFailure(new Failure(FailureKind.SCHEMA_INVALID, null));
        }
    }

    private static int parseIndexOrFail(String raw) {
        try {
            int value = Integer.parseInt(raw);
            if (value < 0) throw new NumberFormatException();
            return value;
        } catch (NumberFormatException invalid) {
            throw new CollectionFailure(new Failure(FailureKind.SCHEMA_INVALID, null));
        }
    }
}
