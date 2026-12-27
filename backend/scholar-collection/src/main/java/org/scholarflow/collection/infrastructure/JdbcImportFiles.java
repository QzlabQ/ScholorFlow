package org.scholarflow.collection.infrastructure;

import java.io.IOException;
import java.io.InputStream;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import org.scholarflow.collection.api.ImportFile;
import org.scholarflow.collection.api.ImportFiles;
import org.scholarflow.collection.api.SourceException;
import org.scholarflow.collection.api.SourceException.Kind;
import org.scholarflow.common.api.AuditTrail;
import org.scholarflow.common.api.ObjectReference.Area;
import org.scholarflow.common.api.ObjectStorage;
import org.scholarflow.common.api.RequestContext;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

/** 保存上传原件并登记其来源、上传人和文件版本。调用方负责事务和上传权限。 */
public final class JdbcImportFiles implements ImportFiles {
    private final JdbcClient jdbc;
    private final ObjectStorage storage;
    private final AuditTrail audit;

    public JdbcImportFiles(JdbcClient jdbc, ObjectStorage storage, AuditTrail audit) {
        this.jdbc = jdbc;
        this.storage = storage;
        this.audit = audit;
    }

    @Override
    public ImportFile save(
            RequestContext context,
            UUID sourceId,
            UUID uploaderId,
            String kind,
            long sizeBytes,
            InputStream content)
            throws IOException {
        if (!Set.of("csv", "jsonl").contains(kind) || sizeBytes < 1 || sizeBytes > 52_428_800) {
            throw new SourceException(Kind.INVALID_INPUT, "导入文件信息无效");
        }
        Boolean enabled =
                jdbc.sql("SELECT enabled FROM data_source WHERE id = ? FOR UPDATE")
                        .param(sourceId)
                        .query(Boolean.class)
                        .optional()
                        .orElseThrow(() -> new SourceException(Kind.NOT_FOUND, "来源不存在"));
        if (!enabled) throw new SourceException(Kind.CONFLICT, "来源未获准导入");
        UUID importId = UUID.randomUUID();
        String key = "imports/" + sourceId + "/" + importId + "." + kind;
        String contentType = kind.equals("csv") ? "text/csv" : "application/x-ndjson";
        var reference = storage.put(key, content, contentType);
        if (reference.area() != Area.SOURCE || !reference.key().equals(key)) {
            throw new IOException("Invalid source storage reference");
        }
        if (!TransactionSynchronizationManager.isSynchronizationActive()) {
            storage.delete(reference);
            throw new IllegalStateException("Import requires an active transaction");
        }
        TransactionSynchronizationManager.registerSynchronization(
                new TransactionSynchronization() {
                    @Override
                    public void afterCompletion(int status) {
                        if (status != STATUS_COMMITTED) {
                            try {
                                storage.delete(reference);
                            } catch (IOException ignored) {
                                // A failed cleanup must not replace the original transaction
                                // failure.
                            }
                        }
                    }
                });
        jdbc.sql(
                        "INSERT INTO source_import(id, source_id, uploader_id, raw_ref, size_bytes, file_kind) VALUES (?, ?, ?, ?, ?, ?)")
                .params(importId, sourceId, uploaderId, reference.key(), sizeBytes, kind)
                .update();
        audit.record(
                new AuditTrail.Context(context, "source_file_imported", null, null, null),
                new AuditTrail.Action("source_import", importId, "import_created"));
        return new ImportFile(importId, sourceId, uploaderId, sizeBytes, kind);
    }

    @Override
    public Optional<ImportFile> get(UUID sourceId, UUID importId) {
        return jdbc.sql(
                        "SELECT id, source_id, uploader_id, size_bytes, file_kind FROM source_import WHERE source_id = ? AND id = ?")
                .params(sourceId, importId)
                .query(
                        (row, index) ->
                                new ImportFile(
                                        row.getObject("id", UUID.class),
                                        row.getObject("source_id", UUID.class),
                                        row.getObject("uploader_id", UUID.class),
                                        row.getLong("size_bytes"),
                                        row.getString("file_kind")))
                .optional();
    }
}
