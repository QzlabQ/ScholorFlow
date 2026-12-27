package org.scholarflow.processing.api;

import java.math.BigDecimal;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;

/** 可交给匹配模块比较的规范记录，同时保留展示文字和比较副本。 */
public record NormalizedRecord(
        UUID recordId,
        AchievementType type,
        String title,
        String titleNormalized,
        Integer year,
        List<Identifier> identifiers,
        List<Author> authors,
        List<Institution> institutions,
        List<Domain> domains,
        SourceMetadata source,
        long recordVersion) {
    public NormalizedRecord {
        Objects.requireNonNull(recordId, "recordId");
        Objects.requireNonNull(type, "type");
        Text.require(title, "title", 500);
        Text.requireNonBlank(titleNormalized, "titleNormalized");
        if (year != null && (year < 1800 || year > 9999)) {
            throw new IllegalArgumentException("year must be between 1800 and 9999");
        }
        identifiers = List.copyOf(Objects.requireNonNull(identifiers, "identifiers"));
        authors = List.copyOf(Objects.requireNonNull(authors, "authors"));
        institutions = List.copyOf(Objects.requireNonNull(institutions, "institutions"));
        domains = List.copyOf(Objects.requireNonNull(domains, "domains"));
        Objects.requireNonNull(source, "source");
        if (recordVersion < 0) {
            throw new IllegalArgumentException("recordVersion cannot be negative");
        }
    }

    public NormalizedRecord withVersion(long version) {
        return copy(recordId, version);
    }

    NormalizedRecord withOriginalId(UUID id) {
        return copy(id, recordVersion);
    }

    private NormalizedRecord copy(UUID id, long version) {
        return new NormalizedRecord(
                id,
                type,
                title,
                titleNormalized,
                year,
                identifiers,
                authors,
                institutions,
                domains,
                source,
                version);
    }

    public enum IdentifierKind {
        DOI("doi"),
        SOURCE_RECORD("source_record"),
        PATENT_APPLICATION("patent_application"),
        PROJECT_APPROVAL("project_approval"),
        AWARD("award");

        private final String value;

        IdentifierKind(String value) {
            this.value = value;
        }

        public String value() {
            return value;
        }
    }

    /** 发号范围与原始值分开保存，规范值为空表示格式错误或尚无可用标识。 */
    public record Identifier(
            IdentifierKind kind,
            String issuingScope,
            String value,
            Optional<String> normalizedValue) {
        public Identifier {
            Objects.requireNonNull(kind, "kind");
            Text.require(issuingScope, "issuingScope", 200);
            Text.require(value, "value", 500);
            Objects.requireNonNull(normalizedValue, "normalizedValue");
            normalizedValue.ifPresent(item -> Text.require(item, "normalizedValue", 500));
        }
    }

    /** 保存原始署名和每个署名对应的有序单位名称。 */
    public record Author(
            String rawName,
            String normalizedName,
            Optional<String> orcid,
            List<String> institutionNames) {
        public Author {
            Text.require(rawName, "rawName", 200);
            Text.require(normalizedName, "normalizedName", 200);
            Objects.requireNonNull(orcid, "orcid");
            orcid.ifPresent(value -> Text.require(value, "orcid", 64));
            institutionNames =
                    List.copyOf(Objects.requireNonNull(institutionNames, "institutionNames"));
            institutionNames.forEach(value -> Text.require(value, "institutionNames item", 300));
        }
    }

    public record Institution(
            String rawName,
            String normalizedName,
            Optional<String> normalizedId,
            Optional<String> countryCode) {
        public Institution {
            Text.require(rawName, "rawName", 300);
            Text.require(normalizedName, "normalizedName", 300);
            Objects.requireNonNull(normalizedId, "normalizedId");
            normalizedId.ifPresent(value -> Text.require(value, "normalizedId", 200));
            Objects.requireNonNull(countryCode, "countryCode");
            countryCode.ifPresent(value -> Text.require(value, "countryCode", 32));
        }
    }

    public record Domain(
            String primary,
            Optional<String> secondary,
            String source,
            Optional<BigDecimal> confidence) {
        public Domain {
            Text.require(primary, "primary", 200);
            Objects.requireNonNull(secondary, "secondary");
            secondary.ifPresent(value -> Text.require(value, "secondary", 200));
            Text.require(source, "source", 200);
            Objects.requireNonNull(confidence, "confidence");
            confidence.ifPresent(
                    value -> Decimal.range(value, "confidence", BigDecimal.ZERO, BigDecimal.ONE));
        }
    }
}
