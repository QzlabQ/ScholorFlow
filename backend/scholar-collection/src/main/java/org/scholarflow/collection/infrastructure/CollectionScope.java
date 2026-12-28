package org.scholarflow.collection.infrastructure;

import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.UUID;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/** 解析 collection_task.scope，并计算增量任务的重叠更新区间与筛选签名。 */
record CollectionScope(
        Integer yearFrom,
        Integer yearTo,
        List<UUID> institutionIds,
        List<String> recordIds,
        UUID importId,
        Instant updatedSince,
        Instant cutoff) {
    private static final JsonMapper JSON = JsonMapper.builder().build();

    static CollectionScope parse(String jsonText) {
        JsonNode root = JSON.readTree(jsonText == null || jsonText.isBlank() ? "{}" : jsonText);
        Integer yearFrom = root.hasNonNull("year_from") ? root.get("year_from").asInt() : null;
        Integer yearTo = root.hasNonNull("year_to") ? root.get("year_to").asInt() : null;
        var institutions = new ArrayList<UUID>();
        for (JsonNode item : root.path("institution_ids")) {
            if (item.isString() && !item.asString().isBlank()) {
                institutions.add(UUID.fromString(item.asString()));
            }
        }
        var records = new ArrayList<String>();
        for (JsonNode item : root.path("record_ids")) {
            if (item.isString() && !item.asString().isBlank()) {
                records.add(item.asString().strip());
            }
        }
        UUID importId =
                root.hasNonNull("import_id")
                        ? UUID.fromString(root.get("import_id").asString())
                        : null;
        Instant updatedSince = parseInstant(root.get("updated_since"));
        Instant cutoff = parseInstant(root.get("cutoff"));
        return new CollectionScope(
                yearFrom,
                yearTo,
                List.copyOf(institutions),
                List.copyOf(records),
                importId,
                updatedSince,
                cutoff);
    }

    /** 用于比较同源增量任务的筛选范围是否一致。不含 updated_since 与 cutoff。 */
    boolean sameFilter(CollectionScope other) {
        return Objects.equals(yearFrom, other.yearFrom)
                && Objects.equals(yearTo, other.yearTo)
                && institutionIds.equals(other.institutionIds)
                && recordIds.equals(other.recordIds);
    }

    record Window(Instant since, Instant before) {}

    /** 按 UTC 日期边界计算增量区间；若存在同范围的成功前序截止时间，向前重叠一天。 */
    Window incrementalWindow(Instant previousSuccessCutoff, Instant fallbackCutoff) {
        Instant requested = toUtcMidnight(updatedSince);
        Instant effectiveCutoff = cutoff != null ? cutoff : fallbackCutoff;
        Instant before = toUtcExclusiveEnd(effectiveCutoff, requested);
        Instant since = requested;
        if (previousSuccessCutoff != null) {
            Instant overlapStart = toUtcMidnight(previousSuccessCutoff).minus(1, ChronoUnit.DAYS);
            if (overlapStart.isBefore(since)) {
                since = overlapStart;
            }
        }
        if (!since.isBefore(before)) {
            before = since.plus(1, ChronoUnit.DAYS);
        }
        return new Window(since, before);
    }

    private static Instant parseInstant(JsonNode node) {
        if (node == null || node.isNull() || !node.isString() || node.asString().isBlank()) {
            return null;
        }
        return OffsetDateTime.parse(node.asString()).toInstant();
    }

    private static Instant toUtcMidnight(Instant value) {
        return value.atOffset(ZoneOffset.UTC)
                .toLocalDate()
                .atStartOfDay()
                .toInstant(ZoneOffset.UTC);
    }

    private static Instant toUtcExclusiveEnd(Instant cutoff, Instant minStart) {
        Instant midnight = toUtcMidnight(cutoff);
        Instant end =
                cutoff.equals(midnight) && midnight.isAfter(minStart)
                        ? midnight
                        : midnight.plus(1, ChronoUnit.DAYS);
        return end.isAfter(minStart) ? end : minStart.plus(1, ChronoUnit.DAYS);
    }
}
