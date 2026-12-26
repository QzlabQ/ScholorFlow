package org.scholarflow.processing.matching;

import static org.assertj.core.api.Assertions.assertThat;
import static org.scholarflow.processing.api.MatchCandidate.EvidenceLevel.CONFLICT;
import static org.scholarflow.processing.api.MatchCandidate.EvidenceLevel.HIGH;
import static org.scholarflow.processing.api.MatchCandidate.EvidenceLevel.INDEPENDENT;
import static org.scholarflow.processing.api.MatchCandidate.EvidenceLevel.REVIEW;

import java.time.LocalDate;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.scholarflow.processing.api.MatchCandidate.Decision;
import org.scholarflow.processing.api.MatchCandidate.EntityType;
import org.scholarflow.processing.api.MatchCandidate.Feature;
import org.scholarflow.processing.api.NormalizedRecord.Author;
import org.scholarflow.processing.api.RecordMatcher;
import org.scholarflow.processing.api.RecordMatcher.Affiliation;
import org.scholarflow.processing.api.RecordMatcher.Conflict;
import org.scholarflow.processing.api.RecordMatcher.Person;
import org.scholarflow.processing.api.RecordMatcher.StrongEvidence;

class ScholarMatchingTest {
    private static final String ORCID = "0000-0002-1825-0097";
    private static final UUID A = new UUID(0, 10),
            B = new UUID(0, 11),
            C = new UUID(0, 12),
            D = new UUID(0, 13),
            E = new UUID(0, 14),
            F = new UUID(0, 15);
    private static final Affiliation FIRST =
            new Affiliation(
                    A,
                    Optional.of(LocalDate.of(2019, 1, 1)),
                    Optional.of(LocalDate.of(2023, 12, 31)));
    private static final Affiliation SECOND =
            new Affiliation(B, Optional.of(LocalDate.of(2024, 1, 1)), Optional.empty());
    private final RecordMatcher matcher = new MatchingService();

    @Test
    void t04MutuallyExclusiveOrcidsOverrideSimilarProfiles() {
        var left = person(1, "王宁", ORCID, Set.of(A), FIRST);
        var right = person(2, "王宁", "0000-0001-5109-3700", Set.of(A), FIRST);
        var result = matcher.findScholars(left, List.of(left, right)).getFirst();
        assertThat(result.rawScore()).isEqualByComparingTo("0.80");
        assertThat(result.conflicts()).containsExactly(Conflict.ORCID);
        assertThat(result.missingRight()).isEmpty();
        assertThat(result.candidate().evidenceLevel()).isEqualTo(CONFLICT);
        assertThat(result.candidate().decision()).isEqualTo(Decision.PENDING);
        assertThat(result.left().author().orcid()).contains(ORCID);
        assertThat(result.right().author().orcid()).contains("0000-0001-5109-3700");
        assertThat(result.right().version()).isEqualTo(2);
    }

    @Test
    void t14MissingAndInvalidOrcidsAreZeroWithNoRedistribution() {
        var left = person(1, "王宁", null, Set.of(A), FIRST);
        var invalid = person(2, "王宁", "0000-0002-1825-0098", Set.of(A, B), FIRST);
        var sample = matcher.compareScholars(left, invalid);
        assertThat(sample.rawScore()).isEqualByComparingTo("0.75");
        assertThat(sample.missingRight()).containsExactly(Feature.ORCID);
        assertThat(sample.conflicts()).isEmpty();
        assertThat(sample.candidate().featureScores().get(Feature.COAUTHOR))
                .isEqualByComparingTo("0.5");
        var threshold = matcher.compareScholars(left, person(2, "王宁", null, Set.of(), FIRST));
        assertThat(threshold.rawScore()).isEqualByComparingTo("0.70");
        assertThat(threshold.candidate().evidenceLevel()).isEqualTo(REVIEW);
        assertThat(threshold.missingRight())
                .containsExactlyInAnyOrder(Feature.ORCID, Feature.COAUTHOR);
        var below = matcher.compareScholars(left, person(2, "王宁", null, Set.of(), SECOND));
        assertThat(below.candidate().evidenceLevel()).isEqualTo(INDEPENDENT);
    }

    @Test
    void t14HighThresholdHasBothSidesAndKeepsStrongEvidenceSeparate() {
        var left = person(1, "王宁", ORCID, Set.of(A), FIRST);
        var lower =
                matcher.compareScholars(
                        left, person(2, "王宁", ORCID, Set.of(A, B, C, D, E, F), FIRST));
        var equal =
                matcher.compareScholars(left, person(2, "王宁", ORCID, Set.of(A, B, C, D, E), FIRST));
        var higher =
                matcher.compareScholars(left, person(2, "王宁", ORCID, Set.of(A, B, C, D), FIRST));
        assertThat(lower.candidate().evidenceLevel()).isEqualTo(REVIEW);
        assertThat(equal.rawScore()).isEqualByComparingTo("0.92");
        assertThat(equal.candidate().evidenceLevel()).isEqualTo(HIGH);
        assertThat(higher.candidate().evidenceLevel()).isEqualTo(HIGH);
        assertThat(higher.candidate().decision()).isEqualTo(Decision.PENDING);
        var alias = person(3, "其他译名", "https://orcid.org/" + ORCID, Set.of());
        var strong =
                matcher.findScholars(left, List.of(alias, person(4, "王甲", null, Set.of())))
                        .getFirst();
        assertThat(strong.strongEvidence()).containsExactly(StrongEvidence.ORCID);
        assertThat(strong.candidate().evidenceLevel()).isEqualTo(REVIEW);
    }

    @Test
    void t14DoNotPromoteRoundedScores() {
        var card = new ScoreCard();
        card.add(Feature.NAME, 35, Similarity.ONE, false, false);
        card.add(Feature.INSTITUTION, 25, Similarity.ONE, false, false);
        card.add(Feature.ORCID, 20, Similarity.ONE, false, false);
        card.add(Feature.COAUTHOR, 10, Similarity.ratio(19999, 100000), false, false);
        card.add(Feature.DOMAIN, 10, Similarity.ONE, false, false);
        var result = card.result(EntityType.SCHOLAR, A, B, A, B, Set.of(), Set.of());
        assertThat(result.rawScore()).isEqualByComparingTo("0.919999");
        assertThat(result.candidate().score().orElseThrow().toPlainString()).isEqualTo("0.92000");
        assertThat(result.candidate().evidenceLevel()).isEqualTo(REVIEW);
    }

    @Test
    void t28KeepNamesakesAndDatedAppointmentsForHumanReview() {
        var signature = person(1, "王宁", null, Set.of(A), FIRST);
        var namesake = person(2, "王宁", null, Set.of(B), SECOND);
        var mobile = person(3, "王宁", null, Set.of(A), FIRST, SECOND);
        var results = matcher.findContributors(signature, List.of(namesake, mobile));
        assertThat(results).hasSize(2);
        assertThat(results.getFirst().candidate().featureScores().get(Feature.INSTITUTION))
                .isZero();
        var candidate = results.getLast();
        assertThat(candidate.candidate().featureScores().get(Feature.INSTITUTION))
                .isEqualByComparingTo("0.5");
        assertThat(candidate.right().affiliations()).containsExactly(FIRST, SECOND);
        assertThat(candidate.left().author().rawName()).isEqualTo(" 王宁 ");
        for (var result : results) {
            assertThat(result.candidate().entityType()).isEqualTo(EntityType.CONTRIBUTION_SCHOLAR);
            assertThat(result.candidate().leftId()).isEqualTo(signature.id());
            assertThat(result.candidate().decision()).isEqualTo(Decision.PENDING);
        }
        assertThat(matcher.compareContribution(signature, mobile).candidate().rightId())
                .isEqualTo(mobile.id());
    }

    @Test
    void t28SameOrcidAcrossSchoolsNeedsReviewDespiteLowScore() {
        var signature = person(1, "王宁", ORCID, Set.of(), FIRST);
        var transferred = person(2, "王宁", ORCID, Set.of(), SECOND);
        var namesake = person(3, "王宁", "0000-0001-5109-3700", Set.of(), SECOND);
        var results = matcher.findContributors(signature, List.of(transferred, namesake));
        assertThat(results).hasSize(2);
        var change = results.getFirst();
        assertThat(change.rawScore()).isEqualByComparingTo("0.65");
        assertThat(change.candidate().evidenceLevel()).isEqualTo(REVIEW);
        assertThat(change.strongEvidence()).containsExactly(StrongEvidence.ORCID);
        assertThat(change.left().affiliations()).containsExactly(FIRST);
        assertThat(change.right().affiliations()).containsExactly(SECOND);
        var conflict = results.getLast();
        assertThat(conflict.rawScore()).isEqualByComparingTo("0.45");
        assertThat(conflict.candidate().evidenceLevel()).isEqualTo(CONFLICT);
        assertThat(conflict.conflicts()).containsExactly(Conflict.ORCID);
        assertThat(results)
                .allSatisfy(
                        result ->
                                assertThat(result.candidate().decision())
                                        .isEqualTo(Decision.PENDING));
    }

    private static Person person(
            int id, String name, String orcid, Set<UUID> coauthors, Affiliation... positions) {
        var author = new Author(" " + name + " ", name, Optional.ofNullable(orcid), List.of());
        return new Person(new UUID(1, id), id, author, List.of(positions), coauthors, Set.of(F));
    }
}
