package org.scholarflow.collection.infrastructure;

import static java.nio.charset.StandardCharsets.UTF_8;
import static org.junit.jupiter.api.Assertions.*;
import static org.scholarflow.collection.infrastructure.FileSource.Format.*;
import static org.scholarflow.processing.api.AchievementType.*;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.math.BigDecimal;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.scholarflow.collection.infrastructure.FileBatch.StructureException;
import org.scholarflow.common.api.ObjectReference;
import org.scholarflow.processing.api.AchievementType;
import org.scholarflow.processing.api.ProcessingBatch;

/** COL-08 文件解析，覆盖 T-03 和 T-01、T-26 的输入保留环节。 */
class SourceFileReaderTest {
    private static final String HEADER = "source_name,file_version,source_url,title,authors\n";
    private static final String ROW = "模拟D02,sim-v1,https://data.invalid/p,test,A|B\n";
    private final UUID task = UUID.randomUUID();
    private final List<FileBatch.Record> saved = new ArrayList<>();

    private FileSource source(AchievementType type, FileSource.Format format) {
        String id =
                switch (type) {
                    case PAPER -> "D02";
                    case PROJECT -> "D05";
                    case PATENT -> "D06";
                    case AWARD -> "D07";
                };
        return new FileSource(
                new ObjectReference(ObjectReference.Area.SOURCE, id),
                "sim-v1",
                "模拟" + id,
                Instant.EPOCH,
                "仅测试",
                type,
                format);
    }

    private SourceFileReader open(FileSource source, String text) throws IOException {
        return new SourceFileReader(source, new ByteArrayInputStream(text.getBytes(UTF_8)));
    }

    private Optional<FileBatch> next(SourceFileReader reader) throws IOException {
        return reader.nextBatch(
                task,
                UUID.randomUUID(),
                "test-v1",
                record -> {
                    saved.add(record);
                    return new ObjectReference(
                            ObjectReference.Area.SOURCE, "rows/" + record.position().ordinal());
                });
    }

    private FileBatch read(FileSource source, String text) throws IOException {
        try (var reader = open(source, text)) {
            FileBatch batch = next(reader).orElseThrow();
            assertTrue(next(reader).isEmpty());
            return batch;
        }
    }

    private String sample(String name) throws IOException {
        return Files.readString(Path.of("../../tests/fixtures/sources/mock", name));
    }

    @Test
    void t03RejectsBlankTitleAndInvalidSourceBeforeValidRecord() throws IOException {
        var batch =
                read(
                        source(PAPER, CSV),
                        HEADER
                                + ROW.replace("test", " ")
                                + ROW.replace("https://data.invalid/p", "local/path")
                                + ROW);
        assertEquals(
                List.of(1, 2), batch.rejected().stream().map(r -> r.location().rowNo()).toList());
        assertEquals("rows/1", batch.rejected().getFirst().rawRecordRef().key());
        assertEquals("rows/2", batch.rejected().getLast().rawRecordRef().key());
        assertEquals(3, batch.input().orElseThrow().rows().getFirst().rowNo());
    }

    @Test
    void repeatedAndRevisedInputsKeepSourceIdAndFileLocation() throws IOException {
        var source = source(PAPER, CSV);
        String paper = sample("D02.csv");
        var first = read(source, paper);
        var again = read(source, paper);
        var revision = read(source, paper.replace("增量查询", "并行查询"));
        assertEquals(first.last(), again.last());
        assertEquals(saved.get(0), saved.get(1));
        assertNotEquals(saved.get(0).fields(), saved.get(2).fields());
        assertEquals(
                first.input().orElseThrow().rows().getFirst().source(),
                revision.input().orElseThrow().rows().getFirst().source());
    }

    @Test
    void singleShortRowIsTraceable() throws IOException {
        var batch =
                read(
                        source(PAPER, CSV),
                        "title,source_name,file_version,source_url,authors\nshort\n");
        assertEquals(1, batch.rejected().size());
        assertEquals("short", saved.getFirst().fields().get(0).asString());
    }

    @Test
    void rejectsInvalidUtf8AndRequiresReopen() throws IOException {
        try (var reader =
                new SourceFileReader(
                        source(PAPER, CSV), new ByteArrayInputStream(new byte[] {(byte) 0xff}))) {
            assertThrows(java.nio.charset.MalformedInputException.class, () -> next(reader));
            assertThrows(IllegalStateException.class, () -> next(reader));
        }
    }

    @Test
    void csvAwardKeepsUnequalListsAndOriginalCells() throws IOException {
        String header = HEADER.replace("authors", "recipients,institutions");
        String row = ROW.replace("D02", "D07").replace("A|B", "A|B|C,U|V");
        read(source(AWARD, CSV), header + row);
        var record = saved.getFirst();
        assertEquals(List.of("A", "B", "C"), record.people());
        assertEquals(List.of("U", "V"), record.units());
        assertEquals("A|B|C", record.fields().get("recipients").asString());
    }

    @Test
    void paperKeepsQuotedVenueAndAuthorOrder() throws IOException {
        FileBatch batch = read(source(PAPER, CSV), sample("D02.csv"));
        assertEquals("模拟会议, 第一期", saved.getFirst().fields().get("venue").asString());
        assertEquals(List.of("模拟林甲", "模拟周乙"), saved.getFirst().people());
        var metadata = batch.input().orElseThrow().rows().getFirst().source();
        assertEquals("仅测试", metadata.licenseNote());
        assertEquals("conf/sim/p1", metadata.sourceRecordId().orElseThrow());
        assertEquals(Instant.EPOCH, metadata.collectedAt());
    }

    @Test
    void projectAmountsOneCentApartRemainDistinct() throws IOException {
        String project = sample("D05.jsonl").strip().replaceFirst("\\{", "{\"amount\":%s,");
        String first = "123456789012345.68";
        String second = "123456789012345.69";
        read(source(PROJECT, JSONL), project.formatted(first) + "\n" + project.formatted(second));
        var original = saved.getFirst().fields();
        var revision = saved.getLast().fields();
        assertNotEquals(original, revision);
        assertEquals(new BigDecimal(first), original.get("amount").decimalValue());
        assertEquals(new BigDecimal(second), revision.get("amount").decimalValue());
    }

    @Test
    void onlyCsvSplitsPrincipalOnPipes() throws IOException {
        String project = sample("D05.jsonl").strip().replace("模拟林甲", "甲|乙");
        read(source(PROJECT, JSONL), project + "\n" + project.replace("\"甲|乙\"", "[\"甲|乙\"]"));
        assertEquals(List.of("甲|乙"), saved.getFirst().people());
        assertEquals(List.of("甲|乙"), saved.getLast().people());
        read(
                source(PROJECT, CSV),
                HEADER.replace("authors", "principal,institutions")
                        + ROW.replace("D02", "D05").replace("A|B", "甲|乙,单位"));
        assertEquals(List.of("甲", "乙"), saved.getLast().people());
    }

    @Test
    void sourceLimitsCountUnicodeCodePointsThroughMetadata() throws IOException {
        String name = "甲".repeat(199) + "𠮷";
        String note = "乙".repeat(1999) + "𠮷";
        var file = source(PAPER, CSV).file();
        var registered = new FileSource(file, "sim-v1", name, Instant.EPOCH, note, PAPER, CSV);
        var batch = read(registered, HEADER + ROW.replace("模拟D02", name));
        var metadata = batch.input().orElseThrow().rows().getFirst().source();
        assertEquals(name, metadata.sourceName());
        assertEquals(note, metadata.licenseNote());
        assertThrows(
                IllegalArgumentException.class,
                () -> new FileSource(file, "sim-v1", name + "甲", Instant.EPOCH, note, PAPER, CSV));
        assertThrows(
                IllegalArgumentException.class,
                () -> new FileSource(file, "sim-v1", name, Instant.EPOCH, note + "乙", PAPER, CSV));
    }

    @Test
    void projectKeepsNullAndNumericYear() throws IOException {
        read(source(PROJECT, JSONL), sample("D05.jsonl"));
        var record = saved.getFirst();
        assertTrue(record.fields().get("start_year").isNull());
        assertEquals(2025, record.fields().get("completion_year").intValue());
        assertEquals(List.of("模拟林甲"), record.people());
        assertEquals(List.of("模拟青岚大学", "模拟云川研究院"), record.units());
    }

    @Test
    void patentPublicationsHaveIndependentReferences() throws IOException {
        var rows = read(source(PATENT, JSONL), sample("D06.jsonl")).input().orElseThrow().rows();
        assertEquals(2, rows.size());
        assertNotEquals(rows.getFirst().rawRecordRef(), rows.getLast().rawRecordRef());
        assertEquals(
                List.of("SIM-01A", "SIM-01B"),
                rows.stream().map(r -> r.source().sourceRecordId().orElseThrow()).toList());
        for (var record : saved) {
            assertEquals("SIM-CN-01", record.fields().get("application_no").asString());
            assertEquals(List.of("模拟林甲", "模拟周乙"), record.people());
            assertEquals(List.of("模拟青岚大学", "模拟云川研究院"), record.units());
        }
        assertEquals(
                List.of("A", "B"),
                saved.stream().map(r -> r.fields().get("document_kind").asString()).toList());
        assertEquals(
                List.of("2024-03-05", "2025-06-10"),
                saved.stream().map(r -> r.fields().get("publication_date").asString()).toList());
    }

    @Test
    void awardKeepsIndependentListsAndBothDates() throws IOException {
        read(source(AWARD, JSONL), sample("D07.jsonl"));
        var record = saved.getFirst();
        assertEquals(List.of("模拟林甲", "模拟周乙"), record.people());
        assertEquals(List.of("模拟云川研究院", "模拟青岚大学"), record.units());
        assertEquals(2023, record.fields().get("award_year").intValue());
        assertEquals("2024-06-24", record.fields().get("publication_date").asString());
    }

    @Test
    void countsLogicalRowsIncludingErrorsAcrossBatches() throws IOException {
        FileSource source = source(PAPER, CSV);
        String contents =
                "\ufeff"
                        + HEADER
                        + ROW.replace("test", "\"line1\nline2\"")
                        + "模拟D02\n"
                        + ROW.repeat(99);
        try (var reader = open(source, contents)) {
            var first = next(reader).orElseThrow();
            assertEquals(100, first.last().ordinal());
            assertEquals("line1\nline2", saved.getFirst().fields().get("title").asString());
            assertEquals(2, first.rejected().getFirst().location().rowNo());
            assertEquals(3, first.input().orElseThrow().rows().get(1).rowNo());
            var second = next(reader).orElseThrow();
            assertEquals(new FileBatch.Position(source, 101), second.last());
            assertEquals(1, second.input().orElseThrow().rows().getFirst().rowNo());
            assertTrue(next(reader).isEmpty());
        }
    }

    @Test
    void invalidLinesDoNotHideLaterRows() throws IOException {
        String valid = sample("D07.jsonl").strip();
        var batch =
                read(
                        source(AWARD, JSONL),
                        String.join(
                                "\n",
                                valid,
                                "{bad",
                                "\t",
                                valid + " {}",
                                "{}",
                                valid.replace("\"模拟周乙\"", "1"),
                                valid.replace("https://", "file://"),
                                valid));
        assertEquals(
                List.of(1, 8),
                batch.input().orElseThrow().rows().stream()
                        .map(ProcessingBatch.Row::rowNo)
                        .toList());
        assertEquals(6, batch.rejected().size());
        var error = batch.rejected().getFirst();
        assertEquals(task, error.location().taskId());
        assertEquals("rows/2", error.rawRecordRef().key());
        assertEquals("SCHEMA_INVALID", error.errors().getFirst().code());
        assertEquals("{bad", saved.get(1).fields().asString());
    }

    @Test
    void noEmptyProcessingBatchForInvalidValues() throws IOException {
        var batch =
                read(
                        source(PAPER, CSV),
                        HEADER
                                + ROW.replace("test", " ")
                                + ROW.replace("https://", "https://user@")
                                + ROW.replace("sim-v1", ""));
        assertTrue(batch.input().isEmpty());
        assertEquals(3, batch.rejected().size());
    }

    @Test
    void incompatibleHeadersAndUnclosedQuotesStopReading() {
        for (String text :
                List.of(
                        "",
                        HEADER.replace("title", "name"),
                        HEADER.replace("title", "title,title"),
                        HEADER.replace("title", "title,"),
                        HEADER + ROW.replace("test", "\"unclosed"))) {
            assertThrows(StructureException.class, () -> read(source(PAPER, CSV), text));
        }
        assertTrue(saved.isEmpty());
    }

    @Test
    void incompatibleJsonBatchReportsSampleBeforeSaving() throws IOException {
        var source = source(AWARD, JSONL);
        String sample = sample("D07.jsonl").strip();
        for (String changed :
                List.of(
                        sample.replace("recipients", "participants"),
                        sample.replace("\"模拟青岚大学\"", "false"))) {
            var failure =
                    assertThrows(
                            StructureException.class, () -> read(source, changed + "\n" + changed));
            assertEquals(new FileBatch.Position(source, 1), failure.position());
        }
        assertTrue(saved.isEmpty());
    }

    @Test
    void changedJsonTypesStopBeforeSavingOrReturningProgress() throws IOException {
        var source = source(AWARD, JSONL);
        String valid = sample("D07.jsonl").strip();
        for (String changed :
                List.of(
                        valid.replace("\"title\":", "\"title\":{},\"original_title\":"),
                        valid.replace("\"source_url\":", "\"source_url\":[],\"original_url\":"),
                        valid.replace("\"模拟D07\"", "42"),
                        valid.replace("\"sim-v1\"", "true"),
                        valid.replace(
                                "\"source_record_id\":\"SIM-J01\"", "\"source_record_id\":{}"))) {
            try (var reader = open(source, changed + "\n" + changed)) {
                var failure = assertThrows(StructureException.class, () -> next(reader));
                assertEquals(new FileBatch.Position(source, 1), failure.position());
                assertThrows(IllegalStateException.class, () -> next(reader));
                assertTrue(saved.isEmpty());
            }
        }
    }

    @Test
    void nonTextIdsAreRejectedAndOriginalValuesRemainTraceable() throws IOException {
        String valid = sample("D07.jsonl").strip();
        String id = "\"source_record_id\":\"SIM-J01\"";
        var batch =
                read(
                        source(AWARD, JSONL),
                        String.join(
                                "\n",
                                valid.replace(id, "\"source_record_id\":123"),
                                valid.replace(id, "\"source_record_id\":{}"),
                                valid.replace(id, "\"source_record_id\":\"00123\""),
                                valid.replace(id, "\"source_record_id\":null"),
                                valid.replace(id + ",", "")));
        assertEquals(
                List.of(1, 2), batch.rejected().stream().map(r -> r.location().rowNo()).toList());
        for (var row : batch.rejected()) {
            assertEquals("SCHEMA_INVALID", row.errors().getFirst().code());
            assertEquals("rows/" + row.location().rowNo(), row.rawRecordRef().key());
        }
        assertEquals(123, saved.getFirst().fields().get("source_record_id").intValue());
        assertTrue(saved.get(1).fields().get("source_record_id").isObject());
        var rows = batch.input().orElseThrow().rows();
        assertEquals(
                List.of(Optional.of("00123"), Optional.empty(), Optional.empty()),
                rows.stream().map(row -> row.source().sourceRecordId()).toList());
    }

    @Test
    void invalidTextValuesRemainRowErrorsEvenWhenEveryRowFails() throws IOException {
        String valid = sample("D07.jsonl").strip();
        var batch =
                read(
                        source(AWARD, JSONL),
                        valid.replace("模拟项目：分布式查询优化", " ")
                                + "\n"
                                + valid.replace("https://", "file://"));
        assertEquals(2, batch.rejected().size());
        assertEquals(2, batch.last().ordinal());
    }

    @Test
    void inconsistentSourceOrVersionStopsBeforeSaving() {
        for (String bad : List.of(ROW.replace("sim-v1", "v2"), ROW.replace("D02", "D05"))) {
            var failure =
                    assertThrows(
                            StructureException.class,
                            () -> read(source(PAPER, CSV), HEADER + ROW + bad));
            assertEquals(2, failure.position().ordinal());
        }
        assertTrue(saved.isEmpty());
    }

    @Test
    void malformedCsvRowsStillStopOnIdentityConflict() throws IOException {
        for (String bad :
                List.of(
                        "模拟D02,v2,https://data.invalid/p,test\n",
                        "模拟D05,sim-v1,https://data.invalid/p,test\n",
                        ",v2,https://data.invalid/p,test\n",
                        "模拟D02,v2,https://data.invalid/p,test,A|B,extra\n",
                        "模拟D05\n")) {
            try (var reader = open(source(PAPER, CSV), HEADER + ROW + bad + ROW)) {
                var failure = assertThrows(StructureException.class, () -> next(reader));
                assertEquals(2, failure.position().ordinal());
                assertThrows(IllegalStateException.class, () -> next(reader));
                assertTrue(saved.isEmpty());
            }
        }
        String versionFirst = "file_version,source_name,source_url,title,authors\n";
        try (var reader =
                open(
                        source(PAPER, CSV),
                        versionFirst
                                + "sim-v1,模拟D02,https://data.invalid/p,test,A|B\n"
                                + "sim-v2\n")) {
            var failure = assertThrows(StructureException.class, () -> next(reader));
            assertEquals(2, failure.position().ordinal());
            assertThrows(IllegalStateException.class, () -> next(reader));
            assertTrue(saved.isEmpty());
        }
        String reordered = "source_name,source_url,title,authors,file_version\n";
        try (var reader =
                open(
                        source(PAPER, CSV),
                        reordered
                                + "模拟D02,https://data.invalid/p,test,A|B,sim-v1\n"
                                + "模拟D05,https://data.invalid/p,test,A|B\n")) {
            var failure = assertThrows(StructureException.class, () -> next(reader));
            assertEquals(2, failure.position().ordinal());
            assertTrue(saved.isEmpty());
        }
        var batch =
                read(
                        source(PAPER, CSV),
                        HEADER + "模拟D02,sim-v1,https://data.invalid/p,test\n" + "模拟D02\n" + ROW);
        assertEquals(
                List.of(1, 2), batch.rejected().stream().map(r -> r.location().rowNo()).toList());
        assertEquals(
                List.of(3),
                batch.input().orElseThrow().rows().stream()
                        .map(ProcessingBatch.Row::rowNo)
                        .toList());
    }

    @Test
    void storageFailureDoesNotReturnProgress() throws IOException {
        try (var reader = open(source(PAPER, CSV), HEADER + ROW)) {
            assertThrows(
                    IOException.class,
                    () ->
                            reader.nextBatch(
                                    task,
                                    UUID.randomUUID(),
                                    "v1",
                                    r -> {
                                        throw new IOException();
                                    }));
        }
    }
}
