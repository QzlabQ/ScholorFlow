package org.scholarflow.processing.matching;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.scholarflow.processing.api.MatchCandidate.EvidenceLevel.CONFLICT;
import static org.scholarflow.processing.api.MatchCandidate.EvidenceLevel.HIGH;
import static org.scholarflow.processing.api.MatchCandidate.EvidenceLevel.INDEPENDENT;
import static org.scholarflow.processing.api.MatchCandidate.EvidenceLevel.REVIEW;
import static org.scholarflow.processing.api.NormalizedRecord.IdentifierKind.AWARD;
import static org.scholarflow.processing.api.NormalizedRecord.IdentifierKind.DOI;
import static org.scholarflow.processing.api.NormalizedRecord.IdentifierKind.PATENT_APPLICATION;
import static org.scholarflow.processing.api.NormalizedRecord.IdentifierKind.PROJECT_APPROVAL;
import static org.scholarflow.processing.api.NormalizedRecord.IdentifierKind.SOURCE_RECORD;

import java.net.URI;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.stream.IntStream;
import org.junit.jupiter.api.Test;
import org.scholarflow.common.api.ObjectReference;
import org.scholarflow.processing.api.AchievementType;
import org.scholarflow.processing.api.CleaningBatch;
import org.scholarflow.processing.api.CleaningRow;
import org.scholarflow.processing.api.MatchCandidate;
import org.scholarflow.processing.api.MatchCandidate.Feature;
import org.scholarflow.processing.api.NormalizedRecord;
import org.scholarflow.processing.api.NormalizedRecord.Author;
import org.scholarflow.processing.api.NormalizedRecord.Identifier;
import org.scholarflow.processing.api.NormalizedRecord.IdentifierKind;
import org.scholarflow.processing.api.NormalizedRecord.Institution;
import org.scholarflow.processing.api.ProcessingResult;
import org.scholarflow.processing.api.RawRecord;
import org.scholarflow.processing.api.RecordMatcher;
import org.scholarflow.processing.api.RecordMatcher.Conflict;
import org.scholarflow.processing.api.RecordMatcher.StrongEvidence;
import org.scholarflow.processing.api.RecordMatcher.Venue;
import org.scholarflow.processing.api.RecordMatcher.Work;
import org.scholarflow.processing.api.SourceMetadata;
import org.scholarflow.processing.cleaning.CleaningService;

class WorkMatchingTest {
    private final RecordMatcher matcher = new MatchingService();
    private static final Author AUTHOR = new Author("甲", "甲", Optional.empty(), List.of());
    private static final List<Author> AUTHORS = List.of(AUTHOR);
    private static final Work BASE = paper(1, "成果检索", 2025, AUTHORS, "abcdefghij");

    @Test
    void t05AndT06ReviewAndHighArePending() {
        var review = matcher.compareWorks(BASE, paper(2, "成果检索", 2024, AUTHORS, "abcde"));
        assertThat(review.rawScore()).isEqualByComparingTo("0.80");
        assertThat(review.candidate().evidenceLevel()).isEqualTo(REVIEW);
        assertThat(review.candidate().featureScores())
                .containsEntry(Feature.YEAR, new java.math.BigDecimal("0.5"));
        var high = matcher.compareWorks(BASE, paper(2, "成果检索", 2025, AUTHORS, "abcdefghi"));
        assertThat(high.candidate().score().orElseThrow()).isEqualByComparingTo("0.94");
        assertThat(high.candidate().evidenceLevel()).isEqualTo(HIGH);
        for (var result : List.of(review, high)) {
            var c = result.candidate();
            assertThat(c.decision()).isEqualTo(MatchCandidate.Decision.PENDING);
            assertThat(c.algorithmVersion()).isEqualTo("match-v1");
            assertThat(c.evidenceRef()).endsWith(c.candidateId().toString());
            assertThat(c.leftId()).isEqualTo(BASE.id()).isNotEqualTo(BASE.record().recordId());
            assertThat(result.left()).isEqualTo(BASE);
        }
    }

    @Test
    void t14ThresholdsAndMissingEvidence() {
        var review = matcher.compareWorks(BASE, paper(2, "成果检索", 2025, List.of(), "abcdefghij"));
        assertThat(review.rawScore()).isEqualByComparingTo("0.75");
        assertThat(review.candidate().evidenceLevel()).isEqualTo(REVIEW);
        assertThat(review.missingLeft()).isEmpty();
        assertThat(review.missingRight())
                .containsExactlyInAnyOrder(Feature.AUTHORS, Feature.SOURCE_CONSISTENCY);
        assertThat(
                        matcher.compareWorks(BASE, paper(2, "成果检索", 2025, List.of(), "abcdefghi"))
                                .candidate()
                                .evidenceLevel())
                .isEqualTo(INDEPENDENT);
        assertThat(
                        matcher.compareWorks(BASE, paper(2, "成果检索", 2025, AUTHORS, "abcd"))
                                .candidate()
                                .evidenceLevel())
                .isEqualTo(REVIEW);
        var high = matcher.compareWorks(BASE, paper(2, "成果检索", 2025, AUTHORS, "abcde"));
        assertThat(high.rawScore()).isEqualByComparingTo("0.90");
        assertThat(high.candidate().evidenceLevel()).isEqualTo(HIGH);
        var design = matcher.compareWorks(BASE, paper(2, "成果搜索", 2025, AUTHORS, "abcdefghij"));
        assertThat(design.rawScore()).isEqualByComparingTo("0.71375");
        assertThat(design.candidate().featureScores().get(Feature.TITLE))
                .isEqualByComparingTo("0.475");
    }

    @Test
    void t02ValidDoiBypassesTitleAndYearButConflictsOverrideHighScore() {
        var first = identified(BASE, AchievementType.PAPER, DOI, "doi", "10.1000/abc");
        var different =
                identified(
                        paper(2, "别名", 2017, List.of(), null),
                        AchievementType.PAPER,
                        DOI,
                        "doi",
                        "10.1000/ABC");
        var result = matcher.findWorks(first, List.of(different)).getFirst();
        assertThat(result.strongEvidence()).containsExactly(StrongEvidence.DOI);
        assertThat(result.candidate().evidenceLevel()).isEqualTo(REVIEW);
        var another =
                identified(
                        paper(3, "成果检索", 2025, AUTHORS, "abcdefghij"),
                        AchievementType.PAPER,
                        DOI,
                        "doi",
                        "10.1000/def");
        var conflict = matcher.compareWorks(first, another);
        assertThat(conflict.candidate().evidenceLevel()).isEqualTo(CONFLICT);
        assertThat(conflict.rawScore()).isEqualByComparingTo("1");
        assertThat(conflict.conflicts()).containsExactly(Conflict.DOI);
        assertThat(conflict.candidate().decision()).isEqualTo(MatchCandidate.Decision.PENDING);
        var invalid = identified(different, AchievementType.PAPER, DOI, "doi", "10.1000/a b");
        assertThat(matcher.findWorks(first, List.of(invalid))).isEmpty();
    }

    @Test
    void t13OnlyCompareScopedIdentifiersOfTheSameType() {
        var second = paper(2, "成果检索", 2025, AUTHORS, null);
        var project = identified(BASE, AchievementType.PROJECT, PROJECT_APPROVAL, "基金甲", "123");
        var other = identified(second, AchievementType.PROJECT, PROJECT_APPROVAL, "基金乙", "123");
        var conflict = matcher.compareWorks(project, other);
        assertThat(conflict.conflicts()).containsExactly(Conflict.ISSUING_SCOPE);
        assertThat(conflict.strongEvidence()).isEmpty();
        var patent = identified(second, AchievementType.PATENT, PATENT_APPLICATION, "CN", "123");
        assertThat(matcher.findWorks(project, List.of(project, patent))).isEmpty();
        assertThatThrownBy(() -> matcher.compareWorks(project, patent))
                .isInstanceOf(IllegalArgumentException.class);
        assertThat(
                        matcher.compareWorks(
                                        patent,
                                        identified(
                                                BASE,
                                                AchievementType.PATENT,
                                                PATENT_APPLICATION,
                                                "cn",
                                                "123"))
                                .strongEvidence())
                .containsExactly(StrongEvidence.PATENT_APPLICATION);
        var award = identified(BASE, AchievementType.AWARD, AWARD, "学会", "1");
        var previous =
                identified(
                        paper(2, "成果检索", 2024, AUTHORS, null),
                        AchievementType.AWARD,
                        AWARD,
                        "学会",
                        "1");
        assertThat(matcher.compareWorks(award, previous).strongEvidence()).isEmpty();
    }

    @Test
    void sameSourceAndInstitutionEvidence() {
        var a = identified(BASE, AchievementType.PAPER, SOURCE_RECORD, "source", "w1");
        var b =
                identified(
                        paper(2, "成果检索", 2025, List.of(AUTHOR, AUTHOR), "abcdefghij"),
                        AchievementType.PAPER,
                        SOURCE_RECORD,
                        "source",
                        "w1");
        var result = matcher.compareWorks(a, b);
        assertThat(result.strongEvidence()).containsExactly(StrongEvidence.SOURCE_RECORD);
        assertThat(result.rawScore()).isEqualByComparingTo("0.95");
        assertThat(result.candidate().featureScores().get(Feature.SOURCE_CONSISTENCY)).isZero();
        var x = paper(3, "甲", null, List.of(), null);
        var y = paper(4, "甲", null, List.of(), null);
        var missing = matcher.compareWorks(x, y);
        assertThat(missing.rawScore()).isEqualByComparingTo("0.45");
        assertThat(missing.missingLeft()).contains(Feature.YEAR, Feature.VENUE_OR_INSTITUTION);
        assertThat(
                        matcher.compareWorks(withInstitution(x, "旧名"), withInstitution(y, "新名"))
                                .rawScore())
                .isEqualByComparingTo("0.55");
    }

    @Test
    void fallbackFiltersByYearAndBigramsThenRanksFiftyBySimilarityAndId() {
        List<Work> pool = new ArrayList<>();
        pool.add(BASE);
        pool.add(paper(2, "成果检索", 2023, AUTHORS, null));
        pool.add(paper(3, "无关", 2025, AUTHORS, null));
        IntStream.rangeClosed(4, 55).forEach(i -> pool.add(paper(i, "成果搜索", 2025, AUTHORS, null)));
        pool.add(paper(60, "成果检索", null, AUTHORS, null));
        var ids =
                matcher.findWorks(BASE, pool.reversed()).stream()
                        .map(r -> r.right().id().getLeastSignificantBits())
                        .toList();
        assertThat(ids).hasSize(50).startsWith(60L, 4L, 5L).endsWith(52L);
        assertThat(Similarity.edit("🦜甲", "🦜乙").decimal()).isEqualByComparingTo("0.5");
        assertThat(Similarity.title("甲", "甲").decimal()).isOne();
    }

    @Test
    void awardScopeMayAlreadyIncludeYearAndUnknownIssuersNeverMatchByNumber() {
        var other = paper(2, "成果检索", 2025, AUTHORS, null);
        var a = identified(BASE, AchievementType.AWARD, AWARD, "学会/2025", "01");
        var b = identified(other, AchievementType.AWARD, AWARD, "学会", "01");
        assertThat(matcher.compareWorks(a, b).strongEvidence())
                .containsExactly(StrongEvidence.AWARD);
        var unknown = identified(BASE, AchievementType.PROJECT, PROJECT_APPROVAL, "unknown", "01");
        var another = identified(other, AchievementType.PROJECT, PROJECT_APPROVAL, "unknown", "01");
        assertThat(matcher.compareWorks(unknown, another).strongEvidence()).isEmpty();
    }

    @Test
    void conflictingIdentifiersOverrideStrongEvidenceAndRemainPending() {
        var left = identified(BASE, AchievementType.PAPER, DOI, "doi", "10.1000/abc");
        var right =
                identified(
                        paper(2, "无关", 2010, List.of(), null),
                        AchievementType.PAPER,
                        DOI,
                        "doi",
                        "10.1000/def");
        var result =
                matcher.findWorks(withSourceId(left, "X1"), List.of(withSourceId(right, "X1")))
                        .getFirst();
        assertThat(result.strongEvidence()).containsExactly(StrongEvidence.SOURCE_RECORD);
        assertThat(result.conflicts()).containsExactly(Conflict.DOI);
        assertThat(result.candidate().evidenceLevel()).isEqualTo(CONFLICT);
        assertThat(result.candidate().decision()).isEqualTo(MatchCandidate.Decision.PENDING);
    }

    @Test
    void t14VerifiedJournalAliasesSupportReviewButMissingAuthorsGiveNoSourceBonus() {
        var original = paper(1, "成果检索", 2025, List.of(), null);
        var reprint = paper(3, "成果检索", 2025, List.of(), null);
        var journal = Optional.of(new UUID(0, 23));
        var left =
                new Work(original.id(), original.record(), Optional.of(new Venue("旧刊名", journal)));
        var right =
                new Work(reprint.id(), reprint.record(), Optional.of(new Venue("新名称", journal)));

        var match = matcher.compareWorks(left, right);
        assertThat(match.rawScore()).isEqualByComparingTo("0.75");
        assertThat(match.candidate().evidenceLevel()).isEqualTo(REVIEW);
        assertThat(match.candidate().featureScores().get(Feature.VENUE_OR_INSTITUTION)).isOne();
        assertThat(match.candidate().featureScores().get(Feature.SOURCE_CONSISTENCY)).isZero();
        assertThat(match.missingLeft())
                .containsExactlyInAnyOrder(Feature.AUTHORS, Feature.SOURCE_CONSISTENCY);
        assertThat(match.missingRight()).isEqualTo(match.missingLeft());
    }

    @Test
    void t13SourceRecordNeedsBothSourceAndIssuingScope() {
        var other = paper(2, "材料制备", 2011, List.of(), null);
        var journal = identified(BASE, AchievementType.PAPER, SOURCE_RECORD, "Journal", "42");
        var conference =
                identified(other, AchievementType.PAPER, SOURCE_RECORD, "conference", "42");
        var sameScope = identified(other, AchievementType.PAPER, SOURCE_RECORD, "ＪＯＵＲＮＡＬ", "42");
        var match = matcher.compareWorks(journal, conference);
        assertThat(match.strongEvidence()).isEmpty();
        assertThat(match.candidate().evidenceLevel()).isEqualTo(INDEPENDENT);
        assertThat(matcher.findWorks(journal, List.of(conference))).isEmpty();
        assertThat(matcher.compareWorks(journal, sameScope).strongEvidence())
                .containsExactly(StrongEvidence.SOURCE_RECORD);
        assertThat(
                        matcher.compareWorks(journal, withSource(sameScope, "other", "42"))
                                .strongEvidence())
                .isEmpty();

        // 元数据重复同一编号时，不能绕开发号范围。
        var left = withSourceId(journal, "４２");
        assertThat(matcher.findWorks(left, List.of(withSourceId(conference, "42")))).isEmpty();
        assertThat(matcher.findWorks(left, List.of(withSourceId(other, "42")))).isEmpty();
        assertThat(
                        matcher.compareWorks(
                                        withSourceId(journal, "shared"),
                                        withSourceId(conference, "shared"))
                                .strongEvidence())
                .containsExactly(StrongEvidence.SOURCE_RECORD);
    }

    @Test
    void invalidYearFromCleaningCannotReturnThroughAwardScope() {
        var source =
                new RawRecord.Source(
                        "目录",
                        "https://example.invalid/award",
                        Instant.parse("2024-12-31T23:59:59Z"),
                        "模拟",
                        null);
        var raw =
                new RawRecord(
                        UUID.randomUUID(),
                        source,
                        "award",
                        "材料制备",
                        "2026",
                        List.of(new RawRecord.Identifier(AWARD, "学会/2026", "01")),
                        List.of(),
                        List.of(),
                        List.of(),
                        1);
        var row =
                new CleaningRow(
                        1, new ObjectReference(ObjectReference.Area.SOURCE, "batch/1"), raw);
        var batch =
                new CleaningBatch(UUID.randomUUID(), UUID.randomUUID(), "clean-v1", List.of(row));
        var result = new CleaningService().clean(batch).getFirst();
        assertThat(result.warnings())
                .extracting(ProcessingResult.Issue::code)
                .contains("INVALID_YEAR");
        assertThat(result.normalizedRecord().year()).isNull();

        var invalid = new Work(UUID.randomUUID(), result.normalizedRecord(), Optional.empty());
        var valid =
                identified(
                        paper(2, "成果检索", 2026, AUTHORS, null),
                        AchievementType.AWARD,
                        AWARD,
                        "学会",
                        "01");
        assertThat(matcher.compareWorks(invalid, valid).strongEvidence()).isEmpty();
        assertThat(matcher.findWorks(valid, List.of(invalid))).isEmpty();
    }

    @Test
    void awardYearUsesCollectionTimeEvenWhenOnlyPresentInScope() {
        var other = paper(2, "材料制备", null, List.of(), null);
        var missing = paper(1, "成果检索", null, List.of(), null);
        for (int year : List.of(1799, 1800, 2027, 2028)) {
            String scope = "学会/" + year;
            var left = identified(missing, AchievementType.AWARD, AWARD, scope, "01");
            var right = identified(other, AchievementType.AWARD, AWARD, scope, "01");
            if (year == 1800 || year == 2027) {
                assertThat(matcher.compareWorks(left, right).strongEvidence())
                        .containsExactly(StrongEvidence.AWARD);
            } else {
                assertThat(matcher.compareWorks(left, right).strongEvidence()).isEmpty();
                assertThat(matcher.findWorks(left, List.of(right))).isEmpty();
            }
        }
    }

    @Test
    void sourceRecordIdsUseTheSameComparisonAsCleaning() {
        var original = withSource(BASE, "Ｄ０１", "Ｗ123");
        var revised = withSource(paper(2, "新标题", 2019, AUTHORS, null), "d01", "w123");
        var anotherSource = withSource(paper(3, "新标题", 2019, AUTHORS, null), "d02", "w123");
        var results = matcher.findWorks(original, List.of(revised, anotherSource));
        assertThat(results).hasSize(1);
        var match = results.getFirst();
        assertThat(match.strongEvidence()).containsExactly(StrongEvidence.SOURCE_RECORD);
        assertThat(match.left().record().source().sourceRecordId()).contains("Ｗ123");
        assertThat(match.candidate().decision()).isEqualTo(MatchCandidate.Decision.PENDING);

        var same = withSource(paper(4, "成果检索", 2025, AUTHORS, null), "d01", "w123");
        assertThat(
                        matcher.compareWorks(original, same)
                                .candidate()
                                .featureScores()
                                .get(Feature.SOURCE_CONSISTENCY))
                .isZero();
    }

    @Test
    void t14InconsistentAwardYearOverridesHighScoreOnEitherSide() {
        var left = identified(BASE, AchievementType.AWARD, AWARD, "学会/2024", "01");
        var right =
                identified(
                        paper(2, "成果检索", 2025, AUTHORS, "abcdefghij"),
                        AchievementType.AWARD,
                        AWARD,
                        "学会",
                        "01");
        for (var result :
                List.of(matcher.compareWorks(left, right), matcher.compareWorks(right, left))) {
            assertThat(result.rawScore()).isEqualByComparingTo("0.95");
            assertThat(result.candidate().evidenceLevel()).isEqualTo(CONFLICT);
            assertThat(result.conflicts()).containsExactly(Conflict.ISSUING_SCOPE);
            assertThat(result.strongEvidence()).isEmpty();
            assertThat(result.candidate().decision()).isEqualTo(MatchCandidate.Decision.PENDING);
        }
    }

    @Test
    void unknownAwardIssuerWithYearIsNotStrongEvidence() {
        var left = identified(BASE, AchievementType.AWARD, AWARD, "unknown/2025", "01");
        var right =
                identified(
                        paper(2, "另一项", 2025, AUTHORS, null),
                        AchievementType.AWARD,
                        AWARD,
                        "unknown/2025",
                        "01");
        assertThat(matcher.compareWorks(left, right).strongEvidence()).isEmpty();
        assertThat(matcher.findWorks(left, List.of(right))).isEmpty();
    }

    private static Work withSourceId(Work work, String id) {
        return withSource(work, work.record().source().sourceName(), id);
    }

    private static Work withSource(Work work, String sourceName, String id) {
        var r = work.record();
        var s = r.source();
        var metadata =
                new SourceMetadata(
                        sourceName,
                        s.sourceUrl(),
                        s.collectedAt(),
                        s.licenseNote(),
                        Optional.of(id));
        return new Work(
                work.id(),
                new NormalizedRecord(
                        r.recordId(),
                        r.type(),
                        r.title(),
                        r.titleNormalized(),
                        r.year(),
                        r.identifiers(),
                        r.authors(),
                        r.institutions(),
                        r.domains(),
                        metadata,
                        1),
                work.venue());
    }

    private static Work paper(
            int id, String title, Integer year, List<Author> authors, String venue) {
        var source =
                new SourceMetadata(
                        id == 3 ? "other" : "source",
                        URI.create("https://example.invalid/" + id),
                        Instant.parse("2026-12-31T23:59:59Z"),
                        "模拟",
                        Optional.empty());
        var record =
                new NormalizedRecord(
                        new UUID(1, id),
                        AchievementType.PAPER,
                        title,
                        title,
                        year,
                        List.of(),
                        authors,
                        List.of(),
                        List.of(),
                        source,
                        1);
        return new Work(
                new UUID(0, id),
                record,
                Optional.ofNullable(venue).map(name -> new Venue(name, Optional.empty())));
    }

    private static Work withInstitution(Work w, String name) {
        var r = w.record();
        var org = new Institution(name, name, Optional.of("verified"), Optional.empty());
        return new Work(
                w.id(),
                new NormalizedRecord(
                        r.recordId(),
                        r.type(),
                        r.title(),
                        r.titleNormalized(),
                        r.year(),
                        r.identifiers(),
                        r.authors(),
                        List.of(org),
                        r.domains(),
                        r.source(),
                        1),
                w.venue());
    }

    private static Work identified(
            Work w, AchievementType type, IdentifierKind kind, String scope, String number) {
        var r = w.record();
        var id = new Identifier(kind, scope, number, Optional.of(number));
        return new Work(
                w.id(),
                new NormalizedRecord(
                        r.recordId(),
                        type,
                        r.title(),
                        r.titleNormalized(),
                        r.year(),
                        List.of(id),
                        r.authors(),
                        r.institutions(),
                        r.domains(),
                        r.source(),
                        1),
                w.venue());
    }
}
