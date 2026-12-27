package org.scholarflow.processing.api;

import java.util.List;
import java.util.Objects;
import java.util.UUID;
import org.scholarflow.common.api.ObjectReference;

/** 单行清洗结果；即使拒绝也保留批次位置、原件引用和规则版本。 */
public record ProcessingResult(
        Location location,
        Status status,
        NormalizedRecord normalizedRecord,
        List<Issue> warnings,
        List<Issue> errors,
        ObjectReference rawRecordRef,
        String ruleVersion) {
    public ProcessingResult {
        Objects.requireNonNull(location, "location");
        Objects.requireNonNull(status, "status");
        warnings = List.copyOf(Objects.requireNonNull(warnings, "warnings"));
        errors = List.copyOf(Objects.requireNonNull(errors, "errors"));
        if (status == Status.REJECTED) {
            if (errors.isEmpty()) {
                throw new IllegalArgumentException("rejected results require at least one error");
            }
        } else if (!errors.isEmpty()) {
            throw new IllegalArgumentException("non-rejected results cannot contain errors");
        } else if (status != Status.HELD && normalizedRecord == null) {
            throw new IllegalArgumentException(
                    "accepted and duplicate results require a normalizedRecord");
        }
        Objects.requireNonNull(rawRecordRef, "rawRecordRef");
        if (rawRecordRef.area() != ObjectReference.Area.SOURCE) {
            throw new IllegalArgumentException("rawRecordRef must use the SOURCE area");
        }
        Text.require(ruleVersion, "ruleVersion", 200);
    }

    /** 交给成果写入程序前，用数据库分配的原件版本编号替换读取器提供的编号。 */
    public ProcessingResult withOriginalId(UUID id) {
        if (normalizedRecord == null) return this;
        return new ProcessingResult(
                location,
                status,
                normalizedRecord.withOriginalId(id),
                warnings,
                errors,
                rawRecordRef,
                ruleVersion);
    }

    public enum Status {
        ACCEPTED,
        REJECTED,
        DUPLICATE,
        HELD
    }

    public record Location(UUID taskId, UUID batchId, int rowNo) {
        public Location {
            Objects.requireNonNull(taskId, "taskId");
            Objects.requireNonNull(batchId, "batchId");
            if (rowNo <= 0) {
                throw new IllegalArgumentException("rowNo must be positive");
            }
        }
    }

    public record Issue(String code, String message) {
        public Issue {
            if (code == null || !code.matches("[A-Z][A-Z0-9_]{0,63}")) {
                throw new IllegalArgumentException("code must use uppercase result codes");
            }
            Text.require(message, "message", 1_000);
        }
    }
}
