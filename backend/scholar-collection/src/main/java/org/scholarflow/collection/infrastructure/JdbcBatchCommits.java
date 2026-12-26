package org.scholarflow.collection.infrastructure;

import java.io.IOException;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import org.scholarflow.collection.api.BatchCommits;
import org.scholarflow.collection.api.TaskLeases;
import org.scholarflow.collection.api.TaskLeases.Lease;
import org.scholarflow.common.api.AuditTrail;
import org.scholarflow.common.api.ObjectReference;
import org.scholarflow.common.api.ObjectStorage;
import org.scholarflow.common.api.Operator;
import org.scholarflow.common.api.RequestContext;
import org.scholarflow.processing.api.ProcessingResult;
import org.scholarflow.processing.api.ProcessingResult.Status;
import org.scholarflow.processing.api.WorkWriter;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;

/** 对象存储访问在事务外完成。任务锁一直持有到最后确认读取位置。 */
public final class JdbcBatchCommits implements BatchCommits {
    private final JdbcClient jdbc;
    private final TransactionTemplate transaction;
    private final TaskLeases leases;
    private final BatchOriginals originals;
    private final WorkWriter writer;
    private final AuditTrail audit;

    public JdbcBatchCommits(
            JdbcClient jdbc,
            PlatformTransactionManager manager,
            TaskLeases leases,
            ObjectStorage storage,
            WorkWriter writer,
            AuditTrail audit) {
        this.jdbc = jdbc;
        this.transaction = new TransactionTemplate(manager);
        this.leases = leases;
        this.originals = new BatchOriginals(storage);
        this.writer = writer;
        this.audit = audit;
    }

    private void checkActive(Lease lease) {
        if (TransactionSynchronizationManager.isActualTransactionActive())
            throw new IllegalStateException("请在批次事务外调用采集接口");
        if (Thread.currentThread().isInterrupted() || !leases.active(lease)) throw new Conflict();
    }

    @Override
    public ObjectReference saveOriginal(Lease lease, byte[] payload) throws IOException {
        checkActive(lease);
        return originals.save(lease.sourceId(), payload);
    }

    @Override
    public Optional<Committed> find(Lease lease, int number, String start) {
        checkActive(lease);
        return jdbc.sql(
                        """
                SELECT id,start_position,next_position FROM processing_batch
                WHERE task_id=? AND source_id=? AND batch_no=?
                """)
                .params(lease.taskId(), lease.sourceId(), number)
                .query(
                        (rs, n) -> {
                            if (!Objects.equals(start, rs.getString("start_position")))
                                throw new Conflict();
                            return new Committed(
                                    rs.getObject("id", UUID.class),
                                    number,
                                    rs.getString("next_position"));
                        })
                .optional();
    }

    @Override
    public Optional<Committed> latest(Lease lease) {
        checkActive(lease);
        return lastBatch(lease);
    }

    private Optional<Committed> lastBatch(Lease lease) {
        return jdbc.sql(
                        """
                SELECT id,batch_no,next_position FROM processing_batch
                WHERE task_id=? AND source_id=? ORDER BY batch_no DESC LIMIT 1
                """)
                .params(lease.taskId(), lease.sourceId())
                .query(
                        (rs, n) ->
                                new Committed(
                                        rs.getObject("id", UUID.class),
                                        rs.getInt("batch_no"),
                                        rs.getString("next_position")))
                .optional();
    }

    @Override
    public Committed commit(Batch batch) throws IOException {
        checkActive(batch.lease());
        var digests = new HashMap<ObjectReference, String>();
        for (Row row : batch.rows()) {
            if (Thread.currentThread().isInterrupted()) throw new Conflict();
            var ref = row.result().rawRecordRef();
            if (digests.containsKey(ref)) continue;
            String digest = originals.verify(batch.lease().sourceId(), row);
            // 拒绝行可能未经 JSON 解析，不能用它替代正常行的内容检查。
            if (digest != null) digests.put(ref, digest);
        }
        return transaction.execute(status -> persist(batch, digests));
    }

    private Committed persist(Batch batch, Map<ObjectReference, String> digests) {
        Lease lease = batch.lease();
        if (!leases.lockForBatch(lease, batch.start())) throw new Conflict();
        // 起点可能为空或重复，例如读到空页。仍须检查批次序号，避免重放已提交的页。
        int previous = lastBatch(lease).map(Committed::number).orElse(0);
        if (batch.number() != previous + 1) throw new Conflict();
        String name =
                jdbc.sql("SELECT source_name FROM data_source WHERE id=?")
                        .param(lease.sourceId())
                        .query(String.class)
                        .single();
        jdbc.sql(
                        """
                INSERT INTO processing_batch(id,task_id,source_id,batch_no,start_position,next_position)
                VALUES (?,?,?,?,?,?)
                """)
                .params(
                        batch.batchId(),
                        lease.taskId(),
                        lease.sourceId(),
                        batch.number(),
                        batch.start(),
                        batch.next())
                .update();

        var request =
                new RequestContext(
                        UUID.randomUUID(),
                        "1.0",
                        Optional.of(new Operator.SystemActor("collection")));
        for (Row row : batch.rows()) {
            if (row.source() != null && !name.equals(row.source().sourceName()))
                throw new IllegalArgumentException("原件所属来源与任务不符");
            writeEntry(request, lease.sourceId(), row, digests.get(row.result().rawRecordRef()));
        }
        audit.record(
                new AuditTrail.Context(request, "batch_committed", null, batch.batchId(), null),
                new AuditTrail.Action("processing_batch", batch.batchId(), "commit_batch"));
        if (Thread.currentThread().isInterrupted()) throw new Conflict();
        jdbc.sql("SELECT confirm_batch(?,?,?,?)")
                .params(lease.taskId(), lease.leaseId(), batch.batchId(), batch.start())
                .query((rs, n) -> true)
                .single();
        return new Committed(batch.batchId(), batch.number(), batch.next());
    }

    private void writeEntry(RequestContext request, UUID sourceId, Row row, String digest) {
        var result = row.result();
        var location = result.location();
        Status status = result.status();
        UUID recordId = null;
        if (status != Status.REJECTED) {
            var existing = touch(sourceId, row, digest);
            if (existing.isPresent()) {
                recordId = existing.get();
                status = Status.DUPLICATE;
            } else {
                recordId = insertOriginal(sourceId, row, digest);
                if (status == Status.ACCEPTED) {
                    // WorkWriter 登记正式变更，数据库按公开状态决定是否生成索引待办。
                    status =
                            switch (writer.save(request, result).status()) {
                                case CREATED -> Status.ACCEPTED;
                                case DUPLICATE -> Status.DUPLICATE;
                                case REVISION_PENDING -> Status.HELD;
                            };
                } else if (status == Status.DUPLICATE && writer.holdRevision(request, result)) {
                    status = Status.HELD;
                }
            }
        }
        jdbc.sql(
                        """
                INSERT INTO processing_entry(batch_id,row_no,source_id,record_id,raw_ref,result,rule_version,warnings,errors)
                VALUES (?,?,?,?,?,?,?,?,?)
                """)
                .params(
                        location.batchId(),
                        location.rowNo(),
                        sourceId,
                        recordId,
                        result.rawRecordRef().key(),
                        status.name().toLowerCase(Locale.ROOT),
                        result.ruleVersion(),
                        codes(result.warnings()),
                        codes(result.errors()))
                .update();
    }

    private static String[] codes(List<ProcessingResult.Issue> issues) {
        return issues.stream().map(ProcessingResult.Issue::code).distinct().toArray(String[]::new);
    }

    // 来源行锁已排除同源并发写入。重读只更新最近出现时间，保留首次取得的原件和许可。
    private Optional<UUID> touch(UUID sourceId, Row row, String digest) {
        var source = row.source();
        return jdbc.sql(
                        """
                UPDATE source_record SET last_seen_at=greatest(last_seen_at,?::timestamptz)
                WHERE source_id=? AND source_record_id IS NOT DISTINCT FROM ? AND digest=?
                RETURNING id
                """)
                .params(
                        source.collectedAt().toString(),
                        sourceId,
                        source.sourceRecordId().orElse(null),
                        digest)
                .query(UUID.class)
                .optional();
    }

    private UUID insertOriginal(UUID sourceId, Row row, String digest) {
        var source = row.source();
        var normalized = row.result().normalizedRecord();
        UUID id = normalized == null ? UUID.randomUUID() : normalized.recordId();
        jdbc.sql(
                        """
                INSERT INTO source_record(id,source_id,source_record_id,source_url,collected_at,last_seen_at,
                                          license_note,raw_ref,digest)
                VALUES (?,?,?,?,?::timestamptz,?::timestamptz,?,?,?)
                """)
                .params(
                        id,
                        sourceId,
                        source.sourceRecordId().orElse(null),
                        source.sourceUrl().toString(),
                        source.collectedAt().toString(),
                        source.collectedAt().toString(),
                        source.licenseNote(),
                        row.result().rawRecordRef().key(),
                        digest)
                .update();
        return id;
    }
}
