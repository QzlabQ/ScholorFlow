package org.scholarflow.collection.infrastructure;

import java.io.BufferedReader;
import java.io.Closeable;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.UncheckedIOException;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.Iterator;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.function.Predicate;
import org.apache.commons.csv.CSVException;
import org.apache.commons.csv.CSVFormat;
import org.apache.commons.csv.CSVRecord;
import org.scholarflow.collection.infrastructure.FileBatch.Position;
import org.scholarflow.collection.infrastructure.FileBatch.Record;
import org.scholarflow.collection.infrastructure.FileBatch.StructureException;
import org.scholarflow.common.api.ObjectReference;
import org.scholarflow.processing.api.AchievementType;
import org.scholarflow.processing.api.ProcessingBatch;
import org.scholarflow.processing.api.ProcessingResult;
import org.scholarflow.processing.api.SourceMetadata;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/** 在已核准的原件流上逐批读取。读取或保存失败后，由调用方从最后提交的位置重新打开。 */
public final class SourceFileReader implements Closeable {
    private static final JsonMapper JSON =
            JsonMapper.builder()
                    .enable(DeserializationFeature.USE_BIG_DECIMAL_FOR_FLOATS)
                    .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
                    .enable(DeserializationFeature.FAIL_ON_READING_DUP_TREE_KEY)
                    .build();
    private static final int LIMIT = 100;
    private static final List<String> TEXT_FIELDS =
            List.of("source_name", "file_version", "title", "source_url", "source_record_id");
    private final FileSource source;
    private final BufferedReader reader;
    private Iterator<CSVRecord> csv;
    private List<String> header;
    private long ordinal;
    private boolean initialized;
    private boolean failed;

    public SourceFileReader(FileSource source, InputStream input) {
        this.source = source;
        reader =
                new BufferedReader(
                        new InputStreamReader(input, StandardCharsets.UTF_8.newDecoder()));
    }

    private void initialize() throws IOException {
        reader.mark(1);
        if (reader.read() != 0xfeff) reader.reset();
        if (source.format() == FileSource.Format.CSV) {
            csv = CSVFormat.RFC4180.parse(reader).iterator();
            CSVRecord first = nextCsv();
            if (first == null) throw incompatible(0);
            header = first.toList();
            if (new HashSet<>(header).size() != header.size()
                    || header.stream().anyMatch(String::isBlank)
                    || !matchesSchema(header::contains)) {
                throw incompatible(0);
            }
        }
    }

    private boolean matchesSchema(Predicate<String> present) {
        return present.test("source_name")
                && present.test("file_version")
                && present.test("source_url")
                && present.test("title")
                && present.test(source.peopleField())
                && (source.type() == AchievementType.PAPER || present.test(source.unitsField()));
    }

    private StructureException incompatible(long number) {
        return new StructureException(new Position(source, number));
    }

    private CSVRecord nextCsv() throws IOException {
        try {
            return csv.hasNext() ? csv.next() : null;
        } catch (UncheckedIOException ex) {
            if (ex.getCause() instanceof CSVException)
                throw incompatible(header == null ? 0 : ordinal + 1);
            throw ex.getCause();
        }
    }

    private JsonNode readFields() throws IOException {
        if (csv != null) {
            CSVRecord row = nextCsv();
            if (row == null) return null;
            if (row.size() != header.size()) {
                if (row.size() > 1) {
                    checkIdentity(
                            column(row, "source_name"),
                            column(row, "file_version"),
                            new Position(source, ordinal + 1));
                }
                return JSON.valueToTree(row.toList());
            }
            var fields = JSON.createObjectNode();
            for (int i = 0; i < header.size(); i++) fields.put(header.get(i), row.get(i));
            return fields;
        }
        String line = reader.readLine();
        if (line == null) return null;
        try {
            if (!line.isBlank()) return JSON.readTree(line);
        } catch (JacksonException ignored) {
            // 保留该行原文，错误消息不带输入内容。
        }
        return JSON.valueToTree(line);
    }

    public Optional<FileBatch> nextBatch(
            UUID taskId, UUID batchId, String ruleVersion, FileBatch.Store store)
            throws IOException {
        if (failed) throw new IllegalStateException("Reopen file after failure");
        try {
            if (!initialized) {
                initialize();
                initialized = true;
            }
            return readBatch(taskId, batchId, ruleVersion, store);
        } catch (IOException | RuntimeException ex) {
            failed = true;
            throw ex;
        }
    }

    private Optional<FileBatch> readBatch(
            UUID taskId, UUID batchId, String ruleVersion, FileBatch.Store store)
            throws IOException {
        List<Parsed> rows = new ArrayList<>();
        while (rows.size() < LIMIT) {
            JsonNode fields = readFields();
            if (fields == null) break;
            rows.add(parse(new Position(source, ++ordinal), fields));
        }
        if (rows.isEmpty()) return Optional.empty();
        if (rows.size() > 1 && rows.stream().allMatch(Parsed::incompatible)) {
            throw new StructureException(rows.getFirst().record().position());
        }
        List<ProcessingBatch.Row> accepted = new ArrayList<>();
        List<ProcessingResult> rejected = new ArrayList<>();
        int rowNo = 0;
        for (Parsed row : rows) {
            rowNo++;
            ObjectReference ref = store.save(row.record());
            if (row.error() == null) {
                accepted.add(new ProcessingBatch.Row(rowNo, ref, row.metadata()));
            } else {
                rejected.add(
                        new ProcessingResult(
                                new ProcessingResult.Location(taskId, batchId, rowNo),
                                ProcessingResult.Status.REJECTED,
                                null,
                                List.of(),
                                List.of(new ProcessingResult.Issue("SCHEMA_INVALID", row.error())),
                                ref,
                                ruleVersion));
            }
        }
        Optional<ProcessingBatch> input =
                accepted.isEmpty()
                        ? Optional.empty()
                        : Optional.of(new ProcessingBatch(taskId, batchId, ruleVersion, accepted));
        return Optional.of(new FileBatch(rows.getLast().record().position(), input, rejected));
    }

    private record Parsed(
            Record record, SourceMetadata metadata, String error, boolean incompatible) {}

    private Parsed parse(Position position, JsonNode fields) throws IOException {
        Record raw = new Record(position, fields, List.of(), List.of());
        if (!fields.isObject()) return new Parsed(raw, null, "记录格式错误", true);
        String version = text(fields, "file_version");
        String name = text(fields, "source_name");
        checkIdentity(name, version, position);
        if (!matchesSchema(fields::has)) {
            return new Parsed(raw, null, "记录缺少约定字段", true);
        }
        for (String key : TEXT_FIELDS) {
            JsonNode value = fields.get(key);
            if (value != null && !value.isNull() && !value.isString()) {
                return new Parsed(raw, null, key + " 应为字符串", true);
            }
        }
        try {
            raw =
                    new Record(
                            position,
                            fields,
                            values(fields, source.peopleField()),
                            values(fields, source.unitsField()));
        } catch (IllegalArgumentException ex) {
            return new Parsed(raw, null, "人员或单位格式错误", true);
        }
        if (text(fields, "title").isBlank()) return new Parsed(raw, null, "标题为空", false);
        if (name.isBlank() || version.isBlank()) return new Parsed(raw, null, "来源或文件版本为空", false);
        try {
            URI url = URI.create(text(fields, "source_url"));
            if (url.getRawUserInfo() != null) return new Parsed(raw, null, "出处含用户信息", false);
            SourceMetadata metadata =
                    new SourceMetadata(
                            name,
                            url,
                            source.collectedAt(),
                            source.licenseNote(),
                            Optional.of(text(fields, "source_record_id"))
                                    .filter(id -> !id.isBlank()));
            return new Parsed(raw, metadata, null, false);
        } catch (IllegalArgumentException ex) {
            return new Parsed(raw, null, "出处或来源编号无效", false);
        }
    }

    private String column(CSVRecord row, String key) {
        int index = header.indexOf(key);
        return index < row.size() ? row.get(index) : "";
    }

    private void checkIdentity(String name, String version, Position position)
            throws StructureException {
        if ((!version.isBlank() && !version.equals(source.version()))
                || (!name.isBlank() && !name.equals(source.name()))) {
            throw new StructureException(position);
        }
    }

    private static String text(JsonNode fields, String key) {
        JsonNode value = fields.path(key);
        return value.isString() ? value.asString() : "";
    }

    private List<String> values(JsonNode fields, String key) {
        JsonNode node = fields.get(key);
        if (node == null || node.isNull()) return List.of();
        boolean csvFormat = source.format() == FileSource.Format.CSV;
        if (node.isString() && (csvFormat || key.equals("principal"))) {
            String value = node.asString();
            if (value.isBlank()) return List.of();
            return csvFormat ? List.of(value.split("[|]", -1)) : List.of(value);
        }
        if (!node.isArray()) throw new IllegalArgumentException();
        List<String> names = new ArrayList<>();
        for (JsonNode item : node) {
            if (!item.isString()) throw new IllegalArgumentException();
            names.add(item.asString());
        }
        return names;
    }

    @Override
    public void close() throws IOException {
        reader.close();
    }
}
