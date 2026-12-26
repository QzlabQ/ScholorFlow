package org.scholarflow.collection.infrastructure;

import java.io.IOException;
import java.util.List;
import java.util.Optional;
import org.scholarflow.common.api.ObjectReference;
import org.scholarflow.processing.api.ProcessingBatch;
import org.scholarflow.processing.api.ProcessingResult;
import tools.jackson.databind.JsonNode;

/** 全部行均有错误时，无须调用处理模块。最后一条位置须随批次提交后才能用于恢复。 */
public record FileBatch(
        Position last, Optional<ProcessingBatch> input, List<ProcessingResult> rejected) {
    public FileBatch {
        rejected = List.copyOf(rejected);
    }

    public record Position(FileSource source, long ordinal) {}

    /** 原文件按位置保留。fields 保留导入值，人员和单位各自按原顺序排列。 */
    public record Record(
            Position position, JsonNode fields, List<String> people, List<String> units) {
        public Record {
            people = List.copyOf(people);
            units = List.copyOf(units);
        }
    }

    @FunctionalInterface
    public interface Store {
        ObjectReference save(Record record) throws IOException;
    }

    public static final class StructureException extends IOException {
        private final Position position;

        StructureException(Position position) {
            super("Incompatible file structure at record " + position.ordinal());
            this.position = position;
        }

        public Position position() {
            return position;
        }
    }
}
