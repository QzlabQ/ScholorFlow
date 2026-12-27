package org.scholarflow.collection.api;

import java.io.IOException;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import org.scholarflow.collection.api.TaskLeases.Lease;
import org.scholarflow.common.api.ObjectReference;
import org.scholarflow.processing.api.ProcessingResult;
import org.scholarflow.processing.api.SourceMetadata;

/** 读取程序先保存每行原件，清洗完成后按输入顺序提交整批结果。 */
public interface BatchCommits {
    /** 未知类型暂存时没有规范记录，仍须提供来自读取程序的出处。坏行可以只有原件引用。 */
    record Row(ProcessingResult result, SourceMetadata source) {
        public Row(ProcessingResult result) {
            this(
                    result,
                    result.normalizedRecord() == null ? null : result.normalizedRecord().source());
        }

        public Row {
            Objects.requireNonNull(result);
            if (result.status() != ProcessingResult.Status.REJECTED) Objects.requireNonNull(source);
            if (result.normalizedRecord() != null
                    && !result.normalizedRecord().source().equals(source))
                throw new IllegalArgumentException("Mismatched row source");
        }
    }

    record Batch(Lease lease, UUID batchId, int number, String start, String next, List<Row> rows) {
        public Batch {
            Objects.requireNonNull(lease);
            Objects.requireNonNull(batchId);
            rows = List.copyOf(rows);
            if (number < 1 || rows.size() > 100)
                throw new IllegalArgumentException("Invalid batch");
            for (int i = 0; i < rows.size(); i++) {
                var location = rows.get(i).result().location();
                if (!location.taskId().equals(lease.taskId())
                        || !location.batchId().equals(batchId)
                        || location.rowNo() != i + 1)
                    throw new IllegalArgumentException("Invalid batch location");
            }
        }

        @Override
        public String toString() {
            return "Batch[" + batchId + ", number=" + number + "]";
        }
    }

    record Committed(UUID batchId, int number, String next) {
        @Override
        public String toString() {
            return "Committed[" + batchId + ", number=" + number + "]";
        }
    }

    final class Conflict extends IllegalStateException {
        public Conflict() {
            super("采集执行权或批次位置已变化，请重新核对任务进度");
        }
    }

    ObjectReference saveOriginal(Lease lease, byte[] payload) throws IOException;

    /** 返回时事务已经提交。提交结果不明时先用 find 核对原任务、批次序号和起点。 */
    Committed commit(Batch batch) throws IOException;

    Optional<Committed> find(Lease lease, int number, String start);

    /** 重新领取时查询最后一次提交，同时取得已确认的位置和批次序号。 */
    Optional<Committed> latest(Lease lease);
}
