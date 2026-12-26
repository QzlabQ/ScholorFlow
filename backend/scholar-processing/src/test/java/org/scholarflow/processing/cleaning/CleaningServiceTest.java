package org.scholarflow.processing.cleaning;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatIllegalArgumentException;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.scholarflow.common.api.ObjectReference;
import org.scholarflow.common.api.ObjectReference.Area;
import org.scholarflow.processing.api.AchievementType;
import org.scholarflow.processing.api.CleaningBatch;
import org.scholarflow.processing.api.CleaningRow;
import org.scholarflow.processing.api.InstitutionResolver;
import org.scholarflow.processing.api.NormalizedRecord;
import org.scholarflow.processing.api.NormalizedRecord.IdentifierKind;
import org.scholarflow.processing.api.ProcessingResult;
import org.scholarflow.processing.api.ProcessingResult.Status;
import org.scholarflow.processing.api.RawRecord;

class CleaningServiceTest {
    private static final UUID TASK_ID = UUID.fromString("00000000-0000-4000-8000-000000000101");
    private static final UUID BATCH_ID = UUID.fromString("00000000-0000-4000-8000-000000000202");
    private static final Instant COLLECTED_AT = Instant.parse("2026-12-31T00:00:00Z");
    private static final String RULE_VERSION = "clean-v1";

    private final CleaningService service = new CleaningService();

    @Test
    void normalizesDoiVariantsAndFlagsMalformedDoi() {
        RawRecord first =
                paper(
                        "Source A",
                        "A-1",
                        "First",
                        "2024",
                        "doi:10.1000/abc",
                        List.of(author("Author A")));
        RawRecord second =
                paper(
                        "Source B",
                        "B-1",
                        "Second",
                        "2024",
                        " HTTPS://DOI.ORG/10.1000/ABC ",
                        List.of(author("Author B")));
        RawRecord third =
                paper(
                        "Source C",
                        "C-1",
                        "Third",
                        "2024",
                        "http://dx.doi.org/10.1000/XYZ",
                        List.of(author("Author C")));
        RawRecord invalid =
                paper(
                        "Source D",
                        "D-1",
                        "Invalid",
                        "2024",
                        "10.1000/a b",
                        List.of(author("Author D")));

        List<ProcessingResult> results =
                service.clean(batch(row(1, first), row(2, second), row(3, third), row(4, invalid)));

        assertThat(results).extracting(ProcessingResult::status).containsOnly(Status.ACCEPTED);
        assertThat(results.get(0).normalizedRecord().identifiers().getFirst())
                .satisfies(
                        identifier -> {
                            assertThat(identifier.value()).isEqualTo("doi:10.1000/abc");
                            assertThat(identifier.issuingScope()).isEqualTo("doi");
                            assertThat(identifier.normalizedValue()).contains("10.1000/abc");
                        });
        assertThat(results.get(1).normalizedRecord().identifiers().getFirst())
                .satisfies(
                        identifier -> {
                            assertThat(identifier.value())
                                    .isEqualTo(" HTTPS://DOI.ORG/10.1000/ABC ");
                            assertThat(identifier.normalizedValue()).contains("10.1000/abc");
                        });
        assertThat(results.get(2).normalizedRecord().identifiers().getFirst().normalizedValue())
                .contains("10.1000/xyz");
        assertThat(results.get(3).normalizedRecord().identifiers().getFirst().normalizedValue())
                .isEmpty();
        assertThat(results.get(3).warnings())
                .extracting(ProcessingResult.Issue::code)
                .containsExactly("INVALID_DOI");
    }

    @Test
    void rejectsMissingTitleAndInvalidSourceWhileAcceptingCompleteRow() {
        RawRecord.Source validSource = source("Source A", "A-1");
        RawRecord missingTitle =
                new RawRecord(
                        UUID.randomUUID(),
                        validSource,
                        "paper",
                        " ",
                        "2024",
                        List.of(),
                        List.of(author("Author A")),
                        List.of(),
                        List.of(),
                        0);
        RawRecord missingSource =
                new RawRecord(
                        UUID.randomUUID(),
                        new RawRecord.Source("Source B", "", COLLECTED_AT, "许可", "B-1"),
                        "paper",
                        "Valid title",
                        "2024",
                        List.of(),
                        List.of(author("Author B")),
                        List.of(),
                        List.of(),
                        0);
        RawRecord nonHttpSource =
                new RawRecord(
                        UUID.randomUUID(),
                        new RawRecord.Source(
                                "Source C",
                                "ftp://example.invalid/file",
                                COLLECTED_AT,
                                "许可",
                                "C-1"),
                        "paper",
                        "Valid title",
                        "2024",
                        List.of(),
                        List.of(author("Author C")),
                        List.of(),
                        List.of(),
                        0);
        RawRecord longTitle =
                new RawRecord(
                        UUID.randomUUID(),
                        source("Source D", "D-1"),
                        "paper",
                        "长".repeat(501),
                        "2024",
                        List.of(),
                        List.of(author("Author D")),
                        List.of(),
                        List.of(),
                        0);
        RawRecord complete =
                paper("Source E", "E-1", "Complete", "2024", "10.1000/complete", List.of());

        List<ProcessingResult> results =
                service.clean(
                        batch(
                                row(1, missingTitle),
                                row(2, missingSource),
                                row(3, nonHttpSource),
                                row(4, longTitle),
                                row(5, complete)));

        assertThat(results)
                .extracting(ProcessingResult::status)
                .containsExactly(
                        Status.REJECTED,
                        Status.REJECTED,
                        Status.REJECTED,
                        Status.REJECTED,
                        Status.ACCEPTED);
        for (int index = 0; index < 4; index++) {
            ProcessingResult rejected = results.get(index);
            assertThat(rejected.normalizedRecord()).isNull();
            assertThat(rejected.location().rowNo()).isEqualTo(index + 1);
            assertThat(rejected.rawRecordRef().key()).isEqualTo("batch/row-" + (index + 1));
            assertThat(rejected.errors())
                    .extracting(ProcessingResult.Issue::code)
                    .containsExactly("SCHEMA_INVALID");
        }
        assertThat(results.get(4).normalizedRecord()).isNotNull();
        assertThat(results.get(4).normalizedRecord().title()).isEqualTo("Complete");
        assertThat(results.get(4).warnings())
                .extracting(ProcessingResult.Issue::code)
                .containsExactly("MISSING_AUTHOR");
    }

    @Test
    void keepsIdentifiersDistinctAcrossTypesAndIssuingScopes() {
        RawRecord patentChina =
                new RawRecord(
                        UUID.randomUUID(),
                        source("Source A", "A-1"),
                        "patent",
                        "Patent CN",
                        "2024",
                        List.of(
                                new RawRecord.Identifier(
                                        IdentifierKind.PATENT_APPLICATION, "CN", "CN-2024-001")),
                        List.of(author("Inventor A")),
                        List.of(),
                        List.of(),
                        0);
        RawRecord project =
                new RawRecord(
                        UUID.randomUUID(),
                        source("Source B", "B-1"),
                        "project",
                        "Project",
                        "2024",
                        List.of(
                                new RawRecord.Identifier(
                                        IdentifierKind.PROJECT_APPROVAL,
                                        "Funder A",
                                        "CN-2024-001")),
                        List.of(author("Author B")),
                        List.of(),
                        List.of(),
                        0);
        RawRecord patentUnitedStates =
                new RawRecord(
                        UUID.randomUUID(),
                        source("Source C", "C-1"),
                        "patent",
                        "Patent US",
                        "2024",
                        List.of(
                                new RawRecord.Identifier(
                                        IdentifierKind.PATENT_APPLICATION, "US", "CN-2024-001")),
                        List.of(author("Inventor C")),
                        List.of(),
                        List.of(),
                        0);

        List<ProcessingResult> results =
                service.clean(
                        batch(row(1, patentChina), row(2, project), row(3, patentUnitedStates)));

        assertThat(results).extracting(ProcessingResult::status).containsOnly(Status.ACCEPTED);
        assertThat(results)
                .extracting(result -> result.normalizedRecord().type())
                .containsExactly(
                        AchievementType.PATENT, AchievementType.PROJECT, AchievementType.PATENT);
        assertThat(results.get(0).normalizedRecord().identifiers())
                .singleElement()
                .satisfies(
                        identifier -> {
                            assertThat(identifier.kind())
                                    .isEqualTo(IdentifierKind.PATENT_APPLICATION);
                            assertThat(identifier.issuingScope()).isEqualTo("CN");
                            assertThat(identifier.normalizedValue()).contains("cn-2024-001");
                        });
        assertThat(results.get(1).normalizedRecord().identifiers())
                .singleElement()
                .satisfies(
                        identifier -> {
                            assertThat(identifier.kind())
                                    .isEqualTo(IdentifierKind.PROJECT_APPROVAL);
                            assertThat(identifier.issuingScope()).isEqualTo("Funder A");
                            assertThat(identifier.normalizedValue()).contains("cn-2024-001");
                        });
        assertThat(results.get(2).normalizedRecord().identifiers())
                .singleElement()
                .satisfies(
                        identifier -> {
                            assertThat(identifier.kind())
                                    .isEqualTo(IdentifierKind.PATENT_APPLICATION);
                            assertThat(identifier.issuingScope()).isEqualTo("US");
                            assertThat(identifier.normalizedValue()).contains("cn-2024-001");
                        });
    }

    @Test
    void distinguishesAcceptedDuplicateHeldAndRejectedRows() {
        RawRecord.Source firstSource = source("Source A", "A-1");
        RawRecord accepted =
                new RawRecord(
                        UUID.randomUUID(),
                        firstSource,
                        "paper",
                        "Accepted",
                        "2024",
                        List.of(new RawRecord.Identifier(IdentifierKind.DOI, "doi", "10.1000/dup")),
                        List.of(author("Author A")),
                        List.of(),
                        List.of(),
                        0);
        RawRecord duplicate =
                new RawRecord(
                        UUID.randomUUID(),
                        firstSource,
                        "paper",
                        "Different title",
                        "2024",
                        List.of(new RawRecord.Identifier(IdentifierKind.DOI, "doi", "10.1000/dup")),
                        List.of(author("Author A")),
                        List.of(),
                        List.of(),
                        0);
        RawRecord held =
                new RawRecord(
                        UUID.randomUUID(),
                        source("Source B", "B-1"),
                        "dataset",
                        "Unknown type",
                        "2024",
                        List.of(),
                        List.of(author("Author B")),
                        List.of(),
                        List.of(),
                        0);
        RawRecord rejected =
                new RawRecord(
                        UUID.randomUUID(),
                        source("Source C", "C-1"),
                        "paper",
                        "",
                        "2024",
                        List.of(),
                        List.of(author("Author C")),
                        List.of(),
                        List.of(),
                        0);
        RawRecord.Source noIdSource = source("Source D", null);
        RawRecord firstWithoutId =
                new RawRecord(
                        UUID.randomUUID(),
                        noIdSource,
                        "paper",
                        "No source id",
                        "2024",
                        List.of(
                                new RawRecord.Identifier(
                                        IdentifierKind.DOI, "doi", "10.1000/same")),
                        List.of(author("Author D")),
                        List.of(),
                        List.of(),
                        0);
        RawRecord duplicateWithoutId =
                new RawRecord(
                        UUID.randomUUID(),
                        noIdSource,
                        "paper",
                        "No source id",
                        "2024",
                        List.of(
                                new RawRecord.Identifier(
                                        IdentifierKind.DOI, "doi", "10.1000/same")),
                        List.of(author("Author D")),
                        List.of(),
                        List.of(),
                        0);

        List<ProcessingResult> results =
                service.clean(
                        batch(
                                row(1, accepted),
                                row(2, duplicate),
                                row(3, held),
                                row(4, rejected),
                                row(5, firstWithoutId),
                                row(6, duplicateWithoutId)));

        assertThat(results)
                .extracting(ProcessingResult::status)
                .containsExactly(
                        Status.ACCEPTED,
                        Status.DUPLICATE,
                        Status.HELD,
                        Status.REJECTED,
                        Status.ACCEPTED,
                        Status.DUPLICATE);
        assertThat(results.get(1).normalizedRecord()).isNotNull();
        assertThat(results.get(1).location().rowNo()).isEqualTo(2);
        assertThat(results.get(2).normalizedRecord()).isNull();
        assertThat(results.get(2).warnings())
                .extracting(ProcessingResult.Issue::code)
                .containsExactly("UNKNOWN_TYPE");
        assertThat(results.get(3).normalizedRecord()).isNull();
        assertThat(results.get(3).errors())
                .extracting(ProcessingResult.Issue::code)
                .containsExactly("SCHEMA_INVALID");
        assertThat(results).hasSize(6);
    }

    @Test
    void normalizesTextAuthorsInstitutionsDomainsAndDates() {
        Map<String, InstitutionResolver.Identity> known =
                Map.of(
                        "example university",
                        new InstitutionResolver.Identity(
                                "org-1", "Example University", Optional.of("US")));
        InstitutionResolver resolver = name -> Optional.ofNullable(known.get(name));
        CleaningService aliases = new CleaningService(resolver);
        RawRecord record =
                new RawRecord(
                        UUID.randomUUID(),
                        new RawRecord.Source(
                                "  Source A  ",
                                " https://source.example/records/1?view=full ",
                                COLLECTED_AT,
                                " 允许用于测试 ",
                                " record-1 "),
                        " PAPER ",
                        "  Ｆｉｎａｌ\tStraße  ",
                        "2024-05-17",
                        List.of(
                                new RawRecord.Identifier(
                                        IdentifierKind.DOI, null, "https://doi.org/10.1000/ABC")),
                        List.of(
                                new RawRecord.Author(
                                        "  Ａlice   Müller  ",
                                        "https://orcid.org/0000-0002-1825-0097",
                                        List.of("  Example University  ", "Unknown Lab")),
                                new RawRecord.Author("Bob", "0000-0002-1825-0098", List.of())),
                        List.of(
                                new RawRecord.Institution("example university", "us"),
                                new RawRecord.Institution("Other Institute", "gb")),
                        List.of(
                                new RawRecord.Domain(
                                        "Computer Science", "AI", "source", new BigDecimal("0.9")),
                                new RawRecord.Domain(
                                        "Mathematics", null, "source", new BigDecimal("1.2"))),
                        2);

        ProcessingResult result = aliases.clean(batch(row(1, record))).getFirst();

        assertThat(result.status()).isEqualTo(Status.ACCEPTED);
        NormalizedRecord normalized = result.normalizedRecord();
        assertThat(normalized.type()).isEqualTo(AchievementType.PAPER);
        assertThat(normalized.title()).isEqualTo("Ｆｉｎａｌ\tStraße");
        assertThat(normalized.titleNormalized()).isEqualTo("final strasse");
        assertThat(normalized.year()).isEqualTo(2024);
        assertThat(normalized.recordVersion()).isEqualTo(2);
        assertThat(normalized.source().sourceName()).isEqualTo("Source A");
        assertThat(normalized.source().sourceUrl().toString())
                .isEqualTo("https://source.example/records/1?view=full");
        assertThat(normalized.source().sourceRecordId()).contains("record-1");
        assertThat(normalized.identifiers())
                .singleElement()
                .satisfies(
                        identifier -> {
                            assertThat(identifier.issuingScope()).isEqualTo("doi");
                            assertThat(identifier.normalizedValue()).contains("10.1000/abc");
                        });
        assertThat(normalized.authors()).hasSize(2);
        assertThat(normalized.authors().getFirst())
                .satisfies(
                        author -> {
                            assertThat(author.rawName()).isEqualTo("Ａlice   Müller");
                            assertThat(author.normalizedName()).isEqualTo("alice müller");
                            assertThat(author.orcid()).contains("0000-0002-1825-0097");
                            assertThat(author.institutionNames())
                                    .containsExactly("Example University", "Unknown Lab");
                        });
        assertThat(normalized.authors().get(1).orcid()).isEmpty();
        assertThat(normalized.institutions()).hasSize(3);
        assertThat(normalized.institutions())
                .anySatisfy(
                        institution -> {
                            assertThat(institution.rawName()).isEqualTo("example university");
                            assertThat(institution.normalizedName())
                                    .isEqualTo("example university");
                            assertThat(institution.normalizedId()).contains("org-1");
                            assertThat(institution.countryCode()).contains("US");
                        });
        assertThat(normalized.institutions())
                .anySatisfy(
                        institution -> {
                            assertThat(institution.rawName()).isEqualTo("Other Institute");
                            assertThat(institution.normalizedId()).isEmpty();
                            assertThat(institution.countryCode()).contains("GB");
                        });
        assertThat(normalized.domains()).hasSize(2);
        assertThat(normalized.domains().getFirst().confidence()).contains(new BigDecimal("0.9"));
        assertThat(normalized.domains().get(1).confidence()).isEmpty();
        assertThat(result.warnings())
                .extracting(ProcessingResult.Issue::code)
                .containsExactly("UNMAPPED_INSTITUTION", "DOMAIN_CONFLICT");
    }

    @Test
    void reportsYearAuthorWarningsAndFoldsUnicodeText() {
        RawRecord missingYearAndAuthors =
                new RawRecord(
                        UUID.randomUUID(),
                        source("Source A", "A-1"),
                        "paper",
                        "  ΟΔΟΣ  Σ  İ  ı  Straße  ",
                        null,
                        List.of(),
                        null,
                        null,
                        null,
                        0);
        RawRecord beforeRange =
                new RawRecord(
                        UUID.randomUUID(),
                        source("Source B", "B-1"),
                        "paper",
                        "Before range",
                        "1799",
                        List.of(),
                        List.of(author("Author B")),
                        List.of(),
                        List.of(),
                        0);
        RawRecord afterRange =
                new RawRecord(
                        UUID.randomUUID(),
                        source("Source C", "C-1"),
                        "paper",
                        "After range",
                        "2028",
                        List.of(),
                        List.of(author("Author C")),
                        List.of(),
                        List.of(),
                        0);

        List<ProcessingResult> results =
                service.clean(
                        batch(
                                row(1, missingYearAndAuthors),
                                row(2, beforeRange),
                                row(3, afterRange)));

        assertThat(results).extracting(ProcessingResult::status).containsOnly(Status.ACCEPTED);
        ProcessingResult missing = results.get(0);
        assertThat(missing.normalizedRecord().year()).isNull();
        assertThat(missing.normalizedRecord().titleNormalized())
                .isEqualTo("οδοσ σ i\u0307 ı strasse");
        assertThat(missing.warnings())
                .extracting(ProcessingResult.Issue::code)
                .containsExactly("MISSING_YEAR", "MISSING_AUTHOR");
        assertThat(results.get(1).normalizedRecord().year()).isNull();
        assertThat(results.get(1).warnings())
                .extracting(ProcessingResult.Issue::code)
                .containsExactly("INVALID_YEAR");
        assertThat(results.get(2).normalizedRecord().year()).isNull();
        assertThat(results.get(2).warnings())
                .extracting(ProcessingResult.Issue::code)
                .containsExactly("INVALID_YEAR");
    }

    @Test
    void cleaningBatchRejectsInvalidRowsAndReferences() {
        RawRecord.Source source = source("Source A", "A-1");
        RawRecord record =
                new RawRecord(
                        UUID.randomUUID(),
                        source,
                        "paper",
                        "Title",
                        "2024",
                        List.of(),
                        List.of(author("Author")),
                        List.of(),
                        List.of(),
                        0);
        CleaningRow valid = new CleaningRow(1, sourceRef("batch/1"), record);

        assertThatIllegalArgumentException()
                .isThrownBy(
                        () ->
                                new CleaningBatch(
                                        TASK_ID, BATCH_ID, RULE_VERSION, List.of(valid, valid)));
        assertThatIllegalArgumentException()
                .isThrownBy(
                        () ->
                                new CleaningBatch(
                                        TASK_ID,
                                        BATCH_ID,
                                        RULE_VERSION,
                                        List.of(
                                                new CleaningRow(
                                                        1,
                                                        new ObjectReference(Area.PROOF, "proof/1"),
                                                        record))));
    }

    @Test
    void t13WithinBatchSourceNumbersRespectTypeAndIssuingScope() {
        var rows =
                service.clean(
                        batch(
                                row(1, scoped("paper", "Journal")),
                                row(2, scoped("paper", "Conference")),
                                row(3, scoped("project", "Journal")),
                                row(4, scoped("paper", "ＪＯＵＲＮＡＬ"))));
        assertThat(rows)
                .extracting(ProcessingResult::status)
                .containsExactly(
                        Status.ACCEPTED, Status.ACCEPTED, Status.ACCEPTED, Status.DUPLICATE);
    }

    private static RawRecord scoped(String type, String scope) {
        return new RawRecord(
                UUID.randomUUID(),
                source("目录", "42"),
                type,
                "题名",
                "2024",
                List.of(new RawRecord.Identifier(IdentifierKind.SOURCE_RECORD, scope, "４２")),
                List.of(),
                List.of(),
                List.of(),
                0);
    }

    private static RawRecord paper(
            String sourceName,
            String sourceRecordId,
            String title,
            String year,
            String doi,
            List<RawRecord.Author> authors) {
        return new RawRecord(
                UUID.randomUUID(),
                source(sourceName, sourceRecordId),
                "paper",
                title,
                year,
                List.of(new RawRecord.Identifier(IdentifierKind.DOI, "doi", doi)),
                authors,
                List.of(),
                List.of(),
                0);
    }

    private static RawRecord.Author author(String name) {
        return new RawRecord.Author(name, null, List.of());
    }

    private static RawRecord.Source source(String name, String recordId) {
        return new RawRecord.Source(
                name,
                "https://source.example/records/" + UUID.randomUUID(),
                COLLECTED_AT,
                "测试许可",
                recordId);
    }

    private static CleaningRow row(int rowNo, RawRecord record) {
        return new CleaningRow(rowNo, sourceRef("batch/row-" + rowNo), record);
    }

    private static ObjectReference sourceRef(String key) {
        return new ObjectReference(Area.SOURCE, key);
    }

    private static CleaningBatch batch(CleaningRow... rows) {
        return new CleaningBatch(TASK_ID, BATCH_ID, RULE_VERSION, List.of(rows));
    }
}
