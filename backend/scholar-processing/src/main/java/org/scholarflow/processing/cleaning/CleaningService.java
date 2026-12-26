package org.scholarflow.processing.cleaning;

import java.math.BigDecimal;
import java.net.URI;
import java.time.DateTimeException;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import org.scholarflow.processing.api.AchievementType;
import org.scholarflow.processing.api.CleaningBatch;
import org.scholarflow.processing.api.CleaningRow;
import org.scholarflow.processing.api.InstitutionResolver;
import org.scholarflow.processing.api.NormalizedRecord;
import org.scholarflow.processing.api.ProcessingResult;
import org.scholarflow.processing.api.RawRecord;
import org.scholarflow.processing.api.RecordCleaner;
import org.scholarflow.processing.api.SourceMetadata;

/** 逐行清洗原始书目资料；同批内按来源编号或同源规范化内容识别重复，并把可继续比对的记录交给匹配模块。 */
public final class CleaningService implements RecordCleaner {
    private static final int MAX_TITLE_CODE_POINTS = 500;
    private static final int MAX_SOURCE_CODE_POINTS = 200;
    private static final int MAX_SOURCE_LICENSE_CODE_POINTS = 2_000;
    private static final int MAX_AUTHOR_CODE_POINTS = 200;
    private static final int MAX_INSTITUTION_CODE_POINTS = 300;
    private static final int MAX_IDENTIFIER_CODE_POINTS = 500;
    private static final int MAX_DOMAIN_CODE_POINTS = 200;

    private final InstitutionResolver institutions;

    public CleaningService() {
        this(InstitutionResolver.none());
    }

    public CleaningService(InstitutionResolver institutions) {
        this.institutions = Objects.requireNonNull(institutions, "institutions");
    }

    @Override
    public List<ProcessingResult> clean(CleaningBatch batch) {
        Objects.requireNonNull(batch, "batch");
        Set<DuplicateKey> seen = new HashSet<>();
        List<ProcessingResult> results = new ArrayList<>(batch.rows().size());
        for (CleaningRow row : batch.rows()) {
            Cleaned cleaned = cleanRow(row);
            ProcessingResult.Status status = cleaned.status();
            if (status == ProcessingResult.Status.ACCEPTED) {
                if (!seen.add(duplicateKey(cleaned.record()))) {
                    status = ProcessingResult.Status.DUPLICATE;
                }
            }
            results.add(
                    new ProcessingResult(
                            new ProcessingResult.Location(
                                    batch.taskId(), batch.batchId(), row.rowNo()),
                            status,
                            cleaned.record(),
                            cleaned.warnings(),
                            cleaned.errors(),
                            row.rawRecordRef(),
                            batch.ruleVersion()));
        }
        return List.copyOf(results);
    }

    private Cleaned cleanRow(CleaningRow row) {
        RawRecord raw = row.record();
        AchievementType type = type(raw.type());
        if (type == null) {
            return new Cleaned(
                    ProcessingResult.Status.HELD,
                    null,
                    List.of(new ProcessingResult.Issue("UNKNOWN_TYPE", "成果类型未知")),
                    List.of());
        }

        List<String> schemaReasons = new ArrayList<>();
        if (raw.recordId() == null) {
            schemaReasons.add("缺少原件编号");
        }
        if (raw.recordVersion() < 0) {
            schemaReasons.add("原件版本无效");
        }
        String title = Normalization.display(raw.title());
        String titleNormalized = "";
        if (title == null || title.isBlank() || codePoints(title) > MAX_TITLE_CODE_POINTS) {
            schemaReasons.add("标题缺失或无效");
        } else {
            titleNormalized = Normalization.comparison(title);
            if (titleNormalized.isBlank()) {
                schemaReasons.add("标题无效");
            }
        }
        SourceMetadata source = source(raw.source(), schemaReasons);
        if (!schemaReasons.isEmpty()) {
            return new Cleaned(
                    ProcessingResult.Status.REJECTED,
                    null,
                    List.of(),
                    List.of(
                            new ProcessingResult.Issue(
                                    "SCHEMA_INVALID", String.join("；", schemaReasons))));
        }

        Warnings warnings = new Warnings();
        Integer year = year(raw.year(), source, warnings);
        List<NormalizedRecord.Identifier> identifiers = identifiers(raw.identifiers(), warnings);
        List<NormalizedRecord.Author> authors = authors(raw.authors(), warnings);
        List<NormalizedRecord.Institution> normalizedInstitutions =
                institutions(raw.institutions(), authors, warnings);
        List<NormalizedRecord.Domain> domains = domains(raw.domains(), warnings);
        NormalizedRecord record =
                new NormalizedRecord(
                        raw.recordId(),
                        type,
                        title,
                        titleNormalized,
                        year,
                        identifiers,
                        authors,
                        normalizedInstitutions,
                        domains,
                        source,
                        raw.recordVersion());
        return new Cleaned(ProcessingResult.Status.ACCEPTED, record, warnings.list(), List.of());
    }

    private static AchievementType type(String raw) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        String value = Normalization.display(raw).toLowerCase(Locale.ROOT);
        for (AchievementType type : AchievementType.values()) {
            if (type.value().equals(value)) {
                return type;
            }
        }
        return null;
    }

    private static SourceMetadata source(RawRecord.Source raw, List<String> reasons) {
        if (raw == null) {
            reasons.add("出处缺失");
            return null;
        }
        String sourceName = Normalization.display(raw.sourceName());
        if (sourceName == null
                || sourceName.isBlank()
                || codePoints(sourceName) > MAX_SOURCE_CODE_POINTS) {
            reasons.add("来源名称无效");
        }
        URI sourceUrl = null;
        if (raw.sourceUrl() == null || raw.sourceUrl().isBlank()) {
            reasons.add("出处缺失");
        } else {
            try {
                sourceUrl = URI.create(raw.sourceUrl().strip());
            } catch (IllegalArgumentException invalid) {
                reasons.add("出处网址无效");
            }
            if (sourceUrl != null
                    && (sourceUrl.getHost() == null
                            || !("http".equalsIgnoreCase(sourceUrl.getScheme()))
                                    && !"https".equalsIgnoreCase(sourceUrl.getScheme()))) {
                reasons.add("出处网址无效");
                sourceUrl = null;
            }
        }
        if (raw.collectedAt() == null) {
            reasons.add("采集时间缺失");
        }
        String licenseNote = Normalization.display(raw.licenseNote());
        if (licenseNote == null
                || licenseNote.isBlank()
                || codePoints(licenseNote) > MAX_SOURCE_LICENSE_CODE_POINTS) {
            reasons.add("许可说明无效");
        }
        Optional<String> sourceRecordId = Optional.empty();
        if (raw.sourceRecordId() != null && !raw.sourceRecordId().isBlank()) {
            String cleaned = Normalization.display(raw.sourceRecordId());
            if (cleaned == null
                    || cleaned.isBlank()
                    || codePoints(cleaned) > MAX_SOURCE_CODE_POINTS) {
                reasons.add("来源编号无效");
            } else {
                sourceRecordId = Optional.of(cleaned);
            }
        }
        if (!reasons.isEmpty()) {
            return null;
        }
        try {
            return new SourceMetadata(
                    sourceName, sourceUrl, raw.collectedAt(), licenseNote, sourceRecordId);
        } catch (IllegalArgumentException invalid) {
            reasons.add("出处无效");
            return null;
        }
    }

    private static Integer year(String raw, SourceMetadata source, Warnings warnings) {
        if (raw == null || raw.isBlank()) {
            warnings.add("MISSING_YEAR", "年份缺失");
            return null;
        }
        Integer value = parseYear(raw);
        if (!Normalization.validYear(value, source.collectedAt())) {
            warnings.add("INVALID_YEAR", "年份无效");
            return null;
        }
        return value;
    }

    private static Integer parseYear(String raw) {
        String value = raw.strip();
        try {
            if (value.matches("[0-9]{4}")) {
                return Integer.valueOf(value);
            }
            if (value.matches("[0-9]{4}-[0-9]{2}-[0-9]{2}")) {
                return LocalDate.parse(value).getYear();
            }
        } catch (DateTimeException invalid) {
            return null;
        }
        return null;
    }

    private static List<NormalizedRecord.Identifier> identifiers(
            List<RawRecord.Identifier> rawIdentifiers, Warnings warnings) {
        List<NormalizedRecord.Identifier> result = new ArrayList<>();
        Set<String> seen = new HashSet<>();
        for (RawRecord.Identifier raw : rawIdentifiers) {
            if (raw == null || raw.kind() == null) {
                continue;
            }
            String value = raw.value();
            if (value == null || value.isBlank()) {
                continue;
            }
            if (codePoints(value) > MAX_IDENTIFIER_CODE_POINTS) {
                if (raw.kind() == NormalizedRecord.IdentifierKind.DOI) {
                    warnings.add("INVALID_DOI", "DOI 格式无效");
                }
                continue;
            }
            String scope;
            if (raw.kind() == NormalizedRecord.IdentifierKind.DOI) {
                scope = "doi";
            } else {
                String cleanedScope = Normalization.display(raw.issuingScope());
                if (cleanedScope == null || cleanedScope.isBlank()) {
                    scope = defaultScope(raw.kind());
                } else if (codePoints(cleanedScope) > MAX_SOURCE_CODE_POINTS) {
                    continue;
                } else {
                    scope = cleanedScope;
                }
            }
            Optional<String> normalized;
            if (raw.kind() == NormalizedRecord.IdentifierKind.DOI) {
                normalized = Normalization.doi(value);
                if (normalized.isEmpty()) {
                    warnings.add("INVALID_DOI", "DOI 格式无效");
                }
            } else {
                String compared = Normalization.comparison(value);
                if (compared.isBlank()) {
                    continue;
                }
                normalized = Optional.of(compared);
            }
            String key =
                    raw.kind().value()
                            + "\0"
                            + Normalization.comparison(scope)
                            + "\0"
                            + normalized.orElse(value);
            if (!seen.add(key)) {
                continue;
            }
            result.add(new NormalizedRecord.Identifier(raw.kind(), scope, value, normalized));
        }
        return List.copyOf(result);
    }

    private static String defaultScope(NormalizedRecord.IdentifierKind kind) {
        return switch (kind) {
            case SOURCE_RECORD -> "source";
            case DOI -> "doi";
            case PATENT_APPLICATION, PROJECT_APPROVAL, AWARD -> "unknown";
        };
    }

    private static List<NormalizedRecord.Author> authors(
            List<RawRecord.Author> rawAuthors, Warnings warnings) {
        List<NormalizedRecord.Author> result = new ArrayList<>();
        for (RawRecord.Author raw : rawAuthors) {
            if (raw == null) {
                continue;
            }
            String name = Normalization.display(raw.name());
            if (name == null || name.isBlank() || codePoints(name) > MAX_AUTHOR_CODE_POINTS) {
                continue;
            }
            String normalized = Normalization.comparison(name);
            if (normalized.isBlank()) {
                continue;
            }
            List<String> institutionNames = new ArrayList<>();
            for (String rawInstitution : raw.institutions()) {
                String institution = Normalization.display(rawInstitution);
                if (institution != null
                        && !institution.isBlank()
                        && codePoints(institution) <= MAX_INSTITUTION_CODE_POINTS) {
                    institutionNames.add(institution);
                }
            }
            result.add(
                    new NormalizedRecord.Author(
                            name, normalized, Normalization.orcid(raw.orcid()), institutionNames));
        }
        if (result.isEmpty()) {
            warnings.add("MISSING_AUTHOR", "缺少作者");
        }
        return List.copyOf(result);
    }

    private List<NormalizedRecord.Institution> institutions(
            List<RawRecord.Institution> rawInstitutions,
            List<NormalizedRecord.Author> authors,
            Warnings warnings) {
        LinkedHashMap<String, RawRecord.Institution> candidates = new LinkedHashMap<>();
        for (RawRecord.Institution raw : rawInstitutions) {
            if (raw == null) {
                continue;
            }
            String name = Normalization.display(raw.name());
            if (name != null
                    && !name.isBlank()
                    && codePoints(name) <= MAX_INSTITUTION_CODE_POINTS) {
                candidates.putIfAbsent(Normalization.comparison(name), raw);
            }
        }
        for (NormalizedRecord.Author author : authors) {
            for (String name : author.institutionNames()) {
                String key = Normalization.comparison(name);
                if (!key.isBlank()) {
                    candidates.putIfAbsent(key, new RawRecord.Institution(name, null));
                }
            }
        }

        LinkedHashMap<String, NormalizedRecord.Institution> result = new LinkedHashMap<>();
        for (RawRecord.Institution raw : candidates.values()) {
            String rawName = Normalization.display(raw.name());
            if (rawName == null
                    || rawName.isBlank()
                    || codePoints(rawName) > MAX_INSTITUTION_CODE_POINTS) {
                continue;
            }
            String normalized = Normalization.comparison(rawName);
            if (normalized.isBlank()) {
                continue;
            }
            Optional<InstitutionResolver.Identity> identity = institutions.resolve(normalized);
            if (identity == null) {
                identity = Optional.empty();
            }
            if (identity.isPresent()) {
                InstitutionResolver.Identity resolved = identity.orElseThrow();
                String canonical = Normalization.comparison(resolved.name());
                result.putIfAbsent(
                        "id:" + resolved.id(),
                        new NormalizedRecord.Institution(
                                rawName,
                                canonical.isBlank() ? normalized : canonical,
                                Optional.of(resolved.id()),
                                resolved.countryCode()));
            } else {
                warnings.add("UNMAPPED_INSTITUTION", "存在未映射机构");
                result.putIfAbsent(
                        "name:" + normalized,
                        new NormalizedRecord.Institution(
                                rawName,
                                normalized,
                                Optional.empty(),
                                countryCode(raw.countryCode())));
            }
        }
        return List.copyOf(result.values());
    }

    private static Optional<String> countryCode(String raw) {
        String value = Normalization.display(raw);
        if (value == null || value.isBlank() || codePoints(value) > 32) {
            return Optional.empty();
        }
        return Optional.of(value.toUpperCase(Locale.ROOT));
    }

    private static List<NormalizedRecord.Domain> domains(
            List<RawRecord.Domain> rawDomains, Warnings warnings) {
        List<NormalizedRecord.Domain> result = new ArrayList<>();
        Set<String> seen = new HashSet<>();
        Set<String> primaries = new HashSet<>();
        for (RawRecord.Domain raw : rawDomains) {
            if (raw == null) {
                continue;
            }
            String primary = Normalization.display(raw.primary());
            String source = Normalization.display(raw.source());
            if (primary == null
                    || primary.isBlank()
                    || codePoints(primary) > MAX_DOMAIN_CODE_POINTS
                    || source == null
                    || source.isBlank()
                    || codePoints(source) > MAX_DOMAIN_CODE_POINTS) {
                continue;
            }
            Optional<String> secondary = Optional.empty();
            if (raw.secondary() != null && !raw.secondary().isBlank()) {
                String cleaned = Normalization.display(raw.secondary());
                if (cleaned != null
                        && !cleaned.isBlank()
                        && codePoints(cleaned) <= MAX_DOMAIN_CODE_POINTS) {
                    secondary = Optional.of(cleaned);
                }
            }
            Optional<BigDecimal> confidence = Optional.empty();
            if (raw.confidence() != null
                    && raw.confidence().compareTo(BigDecimal.ZERO) >= 0
                    && raw.confidence().compareTo(BigDecimal.ONE) <= 0) {
                confidence = Optional.of(raw.confidence());
            }
            String key =
                    Normalization.comparison(primary)
                            + "\0"
                            + secondary.map(Normalization::comparison).orElse("")
                            + "\0"
                            + Normalization.comparison(source)
                            + "\0"
                            + confidence
                                    .map(BigDecimal::stripTrailingZeros)
                                    .map(BigDecimal::toPlainString)
                                    .orElse("");
            if (!seen.add(key)) {
                continue;
            }
            result.add(new NormalizedRecord.Domain(primary, secondary, source, confidence));
            primaries.add(Normalization.comparison(primary));
        }
        if (primaries.size() > 1) {
            warnings.add("DOMAIN_CONFLICT", "领域归类冲突");
        }
        return List.copyOf(result);
    }

    private record DuplicateKey(
            String source, AchievementType type, Set<SourceKey> identifiers, String content) {}

    private static DuplicateKey duplicateKey(NormalizedRecord record) {
        String source = Normalization.comparison(record.source().sourceName());
        var identifiers = SourceKey.of(record);
        if (!identifiers.isEmpty()) {
            return new DuplicateKey(source, record.type(), identifiers, "");
        }
        StringBuilder key =
                new StringBuilder(record.titleNormalized())
                        .append('\0')
                        .append(record.year() == null ? "" : record.year())
                        .append('\0');
        for (NormalizedRecord.Identifier identifier : record.identifiers()) {
            key.append(identifier.kind().value())
                    .append(':')
                    .append(Normalization.comparison(identifier.issuingScope()))
                    .append(':')
                    .append(identifier.normalizedValue().orElse(identifier.value()))
                    .append('\0');
        }
        for (NormalizedRecord.Author author : record.authors()) {
            key.append(author.normalizedName()).append('\0');
        }
        for (NormalizedRecord.Institution institution : record.institutions()) {
            key.append(institution.normalizedId().orElse(institution.normalizedName()))
                    .append('\0');
        }
        return new DuplicateKey(source, record.type(), identifiers, key.toString());
    }

    private static int codePoints(String value) {
        return value.codePointCount(0, value.length());
    }

    private record Cleaned(
            ProcessingResult.Status status,
            NormalizedRecord record,
            List<ProcessingResult.Issue> warnings,
            List<ProcessingResult.Issue> errors) {}

    private static final class Warnings {
        private final LinkedHashMap<String, ProcessingResult.Issue> issues = new LinkedHashMap<>();

        void add(String code, String message) {
            issues.putIfAbsent(code, new ProcessingResult.Issue(code, message));
        }

        List<ProcessingResult.Issue> list() {
            return List.copyOf(issues.values());
        }
    }
}
