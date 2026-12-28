package org.scholarflow.collection.infrastructure;

import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import org.scholarflow.processing.api.AchievementType;
import org.scholarflow.processing.api.NormalizedRecord.IdentifierKind;
import org.scholarflow.processing.api.RawRecord;
import org.scholarflow.processing.api.SourceMetadata;
import tools.jackson.databind.JsonNode;

/** 将文件解析记录转换为清洗模块接收的 RawRecord。 */
final class FileBatchRecordMapper {
    private FileBatchRecordMapper() {}

    static RawRecord toRawRecord(
            FileBatch.Record record, AchievementType type, SourceMetadata metadata) {
        JsonNode fields = record.fields();
        UUID recordId =
                metadata.sourceRecordId()
                        .map(id -> ReaderSupport.id(metadata.sourceName(), id))
                        .orElseGet(UUID::randomUUID);
        String title = text(fields, "title");
        String year = resolveYear(fields, type);
        List<RawRecord.Identifier> identifiers = resolveIdentifiers(fields, type, metadata);
        List<RawRecord.Author> authors =
                record.people().stream()
                        .map(name -> new RawRecord.Author(name, null, List.of()))
                        .toList();
        List<RawRecord.Institution> institutions =
                record.units().stream().map(name -> new RawRecord.Institution(name, null)).toList();
        return new RawRecord(
                recordId,
                new RawRecord.Source(
                        metadata.sourceName(),
                        metadata.sourceUrl().toString(),
                        metadata.collectedAt(),
                        metadata.licenseNote(),
                        metadata.sourceRecordId().orElse(null)),
                type.value(),
                title,
                year,
                identifiers,
                authors,
                institutions,
                List.of(),
                1L);
    }

    private static String resolveYear(JsonNode fields, AchievementType type) {
        return switch (type) {
            case PAPER ->
                    firstNonBlank(
                            yearText(fields, "year"),
                            yearText(fields, "publication_year"),
                            yearText(fields, "publication_date"));
            case PROJECT ->
                    firstNonBlank(
                            yearText(fields, "year"),
                            yearText(fields, "completion_year"),
                            yearText(fields, "start_year"));
            case PATENT ->
                    firstNonBlank(yearText(fields, "year"), yearText(fields, "publication_date"));
            case AWARD ->
                    firstNonBlank(
                            yearText(fields, "award_year"),
                            yearText(fields, "year"),
                            yearText(fields, "publication_date"));
        };
    }

    private static List<RawRecord.Identifier> resolveIdentifiers(
            JsonNode fields, AchievementType type, SourceMetadata metadata) {
        var identifiers = new ArrayList<RawRecord.Identifier>();
        metadata.sourceRecordId()
                .ifPresent(id -> identifiers.add(ReaderSupport.sourceIdentifier(id)));
        switch (type) {
            case PAPER -> {
                String doi = text(fields, "doi");
                if (!doi.isBlank()) {
                    identifiers.add(ReaderSupport.doi(doi));
                }
            }
            case PROJECT -> {
                String approvalNo = text(fields, "approval_no");
                if (!approvalNo.isBlank()) {
                    String funder = text(fields, "funder");
                    identifiers.add(
                            new RawRecord.Identifier(
                                    IdentifierKind.PROJECT_APPROVAL,
                                    funder.isBlank() ? null : funder,
                                    approvalNo));
                }
            }
            case PATENT -> {
                String applicationNo = text(fields, "application_no");
                if (!applicationNo.isBlank()) {
                    String region =
                            firstNonBlank(text(fields, "region"), text(fields, "country_code"));
                    identifiers.add(
                            new RawRecord.Identifier(
                                    IdentifierKind.PATENT_APPLICATION,
                                    region.isBlank() ? null : region,
                                    applicationNo));
                }
            }
            case AWARD -> {
                String awardNo = text(fields, "award_no");
                if (!awardNo.isBlank()) {
                    String body = text(fields, "awarding_body");
                    String awardYear = yearText(fields, "award_year");
                    String scope = null;
                    if (!body.isBlank()) {
                        scope = awardYear.matches("[0-9]{4}") ? body + "/" + awardYear : body;
                    }
                    identifiers.add(new RawRecord.Identifier(IdentifierKind.AWARD, scope, awardNo));
                }
            }
        }
        return List.copyOf(identifiers);
    }

    private static String yearText(JsonNode fields, String key) {
        JsonNode value = fields.path(key);
        if (value.isMissingNode() || value.isNull()) return "";
        if (value.isInt() || value.isLong()) return String.valueOf(value.asLong());
        if (value.isString()) return value.asString().strip();
        return "";
    }

    private static String text(JsonNode fields, String key) {
        JsonNode value = fields.path(key);
        return value.isString() ? value.asString().strip() : "";
    }

    private static String firstNonBlank(String... candidates) {
        for (String candidate : candidates) {
            if (candidate != null && !candidate.isBlank()) {
                return candidate;
            }
        }
        return "";
    }
}
