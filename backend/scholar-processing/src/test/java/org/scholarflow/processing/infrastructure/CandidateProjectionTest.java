package org.scholarflow.processing.infrastructure;

import static org.assertj.core.api.Assertions.assertThat;

import java.net.URI;
import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.scholarflow.processing.api.AchievementType;
import org.scholarflow.processing.api.NormalizedRecord;
import org.scholarflow.processing.api.NormalizedRecord.Author;
import org.scholarflow.processing.api.NormalizedRecord.Identifier;
import org.scholarflow.processing.api.NormalizedRecord.IdentifierKind;
import org.scholarflow.processing.api.NormalizedRecord.Institution;
import org.scholarflow.processing.api.RecordMatcher.Affiliation;
import org.scholarflow.processing.api.RecordMatcher.Person;
import org.scholarflow.processing.api.RecordMatcher.Venue;
import org.scholarflow.processing.api.RecordMatcher.Work;
import org.scholarflow.processing.api.SourceMetadata;
import org.scholarflow.processing.matching.MatchingService;
import tools.jackson.databind.json.JsonMapper;

class CandidateProjectionTest {
    @Test
    void projectsWriterSnapshotWithoutReturningUnapprovedFields() {
        UUID leftId = UUID.randomUUID();
        UUID rightId = UUID.randomUUID();
        UUID institution = UUID.randomUUID();
        var left =
                new Person(
                        leftId,
                        2,
                        new Author("张明", "张明", Optional.of("0000-0002-1825-0097"), List.of("甲大学")),
                        List.of(
                                new Affiliation(
                                        institution,
                                        Optional.of(LocalDate.of(2020, 1, 1)),
                                        Optional.empty())),
                        Set.of(),
                        Set.of());
        var right =
                new Person(
                        rightId,
                        3,
                        new Author("张明", "张明", Optional.of("0000-0001-5109-3700"), List.of("乙大学")),
                        List.of(),
                        Set.of(),
                        Set.of());
        var result = new MatchingService().compareScholars(left, right);
        var json = JsonMapper.builder().build();
        var snapshot = json.readTree(json.writeValueAsString(result));
        var projectedLeft =
                JdbcCandidateQueries.original(snapshot.path("left"), "scholar", leftId, true);
        var projectedRight =
                JdbcCandidateQueries.original(snapshot.path("right"), "scholar", rightId, false);

        assertThat(projectedLeft.identifiers())
                .extracting("value")
                .containsExactly("0000-0002-1825-0097");
        assertThat(projectedRight.identifiers())
                .extracting("value")
                .containsExactly("0000-0001-5109-3700");
        assertThat(projectedLeft.affiliations().getFirst().institutionId()).isEqualTo(institution);
        assertThat(projectedLeft.affiliations().getFirst().start())
                .isEqualTo(LocalDate.of(2020, 1, 1));
        assertThat(projectedLeft.version()).isEqualTo(2);
        assertThat(projectedLeft.institutions()).containsExactly("甲大学");
        assertThat(json.writeValueAsString(projectedLeft))
                .doesNotContain("normalizedName", "coauthors", "domains");
    }

    @Test
    void projectsWorkSourceAndOmitsUrlsWithQueryParameters() {
        UUID leftId = UUID.randomUUID();
        UUID rightId = UUID.randomUUID();
        UUID sourceRecord = UUID.randomUUID();
        var source =
                new SourceMetadata(
                        "公开目录",
                        URI.create("https://example.org/item?token=private-marker"),
                        Instant.parse("2026-01-01T00:00:00Z"),
                        "许可摘要",
                        Optional.of("catalog-1"));
        var record =
                new NormalizedRecord(
                        sourceRecord,
                        AchievementType.PAPER,
                        "示例论文",
                        "示例论文",
                        2025,
                        List.of(
                                new Identifier(
                                        IdentifierKind.DOI,
                                        "doi",
                                        "10.1000/example",
                                        Optional.of("10.1000/example"))),
                        List.of(new Author("张明", "张明", Optional.empty(), List.of("甲大学"))),
                        List.of(new Institution("甲大学", "甲大学", Optional.empty(), Optional.empty())),
                        List.of(),
                        source,
                        1);
        var venue = Optional.of(new Venue("示例期刊", Optional.empty()));
        var left = new Work(leftId, record, venue);
        var right = new Work(rightId, record, venue);
        var json = JsonMapper.builder().build();
        var snapshot =
                json.readTree(
                        json.writeValueAsString(new MatchingService().compareWorks(left, right)));
        var projected =
                JdbcCandidateQueries.original(snapshot.path("left"), "achievement", leftId, true);

        assertThat(projected.recordId()).isEqualTo(sourceRecord);
        assertThat(projected.label()).isEqualTo("示例论文");
        assertThat(projected.authors()).containsExactly("张明");
        assertThat(projected.institutions()).containsExactly("甲大学");
        assertThat(projected.venue()).isEqualTo("示例期刊");
        assertThat(projected.sourceName()).isEqualTo("公开目录");
        assertThat(projected.sourceRecordId()).isEqualTo("catalog-1");
        assertThat(projected.sourceUrl()).isNull();
        assertThat(json.writeValueAsString(projected))
                .doesNotContain("private-marker", "licenseNote");
    }
}
