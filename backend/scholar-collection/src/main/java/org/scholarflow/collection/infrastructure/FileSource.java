package org.scholarflow.collection.infrastructure;

import java.time.Instant;
import java.util.Objects;
import org.scholarflow.common.api.ObjectReference;
import org.scholarflow.processing.api.AchievementType;

/** 调用方核准的导入文件与采集时的来源登记信息。 */
public record FileSource(
        ObjectReference file,
        String version,
        String name,
        Instant collectedAt,
        String licenseNote,
        AchievementType type,
        Format format) {
    public enum Format {
        CSV,
        JSONL
    }

    public FileSource {
        if (file.area() != ObjectReference.Area.SOURCE
                || version.isBlank()
                || name.isBlank()
                || name.codePointCount(0, name.length()) > 200
                || licenseNote.isBlank()
                || licenseNote.codePointCount(0, licenseNote.length()) > 2_000) {
            throw new IllegalArgumentException("Invalid registered file source");
        }
        Objects.requireNonNull(collectedAt);
        Objects.requireNonNull(type);
        Objects.requireNonNull(format);
    }

    String peopleField() {
        return switch (type) {
            case PAPER -> "authors";
            case PROJECT -> "principal";
            case PATENT -> "inventors";
            case AWARD -> "recipients";
        };
    }

    String unitsField() {
        return type == AchievementType.PATENT ? "applicants" : "institutions";
    }
}
