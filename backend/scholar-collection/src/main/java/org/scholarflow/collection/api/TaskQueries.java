package org.scholarflow.collection.api;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.annotation.JsonUnwrapped;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

/** 采集进度的只读投影。执行权、原始位置及存储引用仅留在后台。 */
public interface TaskQueries {
    record Filter(String query, UUID sourceId, String state) {}

    record Window(int page, int size) {
        public long offset() {
            return (page - 1L) * size;
        }
    }

    record Page<T>(List<T> items, long total, int page, int pageSize, boolean hasNext) {
        public Page(List<T> items, long total, Window window) {
            this(
                    List.copyOf(items),
                    total,
                    window.page(),
                    window.size(),
                    window.offset() + items.size() < total);
        }
    }

    record Stats(long today, long running, long pending, long failed, Instant updatedAt) {}

    record Counts(
            long processedCount,
            long acceptedCount,
            long rejectedCount,
            long duplicateCount,
            long heldCount,
            long warningCount,
            long errorCount,
            long reviewPending,
            long syncPending) {}

    record Summary(
            UUID taskId,
            String state,
            long version,
            boolean stopRequested,
            int retryCount,
            Instant updatedAt,
            String name,
            UUID sourceId,
            Counts counts,
            Instant scheduledAt) {}

    @JsonInclude(JsonInclude.Include.NON_NULL)
    record Scope(
            Integer yearFrom,
            Integer yearTo,
            List<UUID> institutionIds,
            List<String> recordIds,
            Instant updatedSince,
            UUID importId) {}

    @JsonInclude(JsonInclude.Include.NON_NULL)
    record Failure(
            String stage,
            String code,
            String message,
            boolean retryable,
            Instant occurredAt,
            UUID batchId) {}

    @JsonInclude(JsonInclude.Include.NON_NULL)
    record Detail(
            @JsonUnwrapped Summary summary,
            String configVersion,
            String mode,
            Scope scope,
            Instant createdAt,
            Instant startedAt,
            Instant finishedAt,
            Failure lastError,
            Instant nextRunAt,
            UUID lastBatchId,
            String checkpointLabel,
            UUID previousTaskId) {}

    record Batch(
            UUID taskId,
            UUID batchId,
            int batchNo,
            Counts counts,
            Instant committedAt,
            String checkpointLabel) {}

    @JsonInclude(JsonInclude.Include.NON_NULL)
    record Entry(
            int rowNo,
            String result,
            String ruleVersion,
            UUID recordId,
            List<String> warnings,
            List<String> errors) {}

    record Entries(UUID taskId, UUID batchId, @JsonUnwrapped Page<Entry> pageData) {}

    Page<Summary> listTasks(Filter filter, Window window);

    Stats taskStats(UUID sourceId);

    Optional<Detail> getTask(UUID taskId);

    Optional<Page<Batch>> listBatches(UUID taskId, Window window);

    Optional<Entries> listEntries(UUID taskId, UUID batchId, Window window);
}
