package org.scholarflow.processing.matching;

import static org.scholarflow.processing.matching.Similarity.ONE;
import static org.scholarflow.processing.matching.Similarity.ZERO;
import static org.scholarflow.processing.matching.Similarity.edit;
import static org.scholarflow.processing.matching.Similarity.jaccard;

import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.Comparator;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Collectors;
import java.util.stream.Stream;
import org.scholarflow.processing.api.MatchCandidate.EntityType;
import org.scholarflow.processing.api.MatchCandidate.Feature;
import org.scholarflow.processing.api.NormalizedRecord;
import org.scholarflow.processing.api.NormalizedRecord.Author;
import org.scholarflow.processing.api.RecordMatcher;
import org.scholarflow.processing.cleaning.Normalization;

public final class MatchingService implements RecordMatcher {
    public static Set<String> titlePairs(String normalizedTitle) {
        return Similarity.pairs(normalizedTitle);
    }

    private record Ranked(Work work, Similarity title, WorkIdentifiers identifiers) {}

    @Override
    public List<Result<Work>> findWorks(Work input, Collection<Work> pool) {
        var record = input.record();
        var pairs = Similarity.pairs(record.titleNormalized());
        List<Ranked> exact = new ArrayList<>();
        List<Ranked> nearby = new ArrayList<>();
        for (Work target : pool) {
            var other = target.record();
            if (input.id().equals(target.id()) || record.type() != other.type()) continue;
            var ids = WorkIdentifiers.compare(record, other);
            boolean strong = !ids.strong().isEmpty();
            if (!strong
                    && (farApart(record.year(), other.year())
                            || Collections.disjoint(
                                    pairs, Similarity.pairs(other.titleNormalized())))) continue;
            var title = Similarity.title(record.titleNormalized(), other.titleNormalized());
            (strong ? exact : nearby).add(new Ranked(target, title, ids));
        }
        var order =
                Comparator.comparing(Ranked::title)
                        .reversed()
                        .thenComparing(item -> item.work().id().toString());
        return Stream.concat(exact.stream().sorted(order), nearby.stream().sorted(order).limit(50))
                .map(item -> scoreWork(input, item.work(), item.title(), item.identifiers()))
                .toList();
    }

    private static boolean farApart(Integer a, Integer b) {
        return a != null && b != null && Math.abs(a - b) > 1;
    }

    @Override
    public Result<Work> compareWorks(Work left, Work right) {
        var a = left.record();
        var b = right.record();
        if (a.type() != b.type()) throw new IllegalArgumentException("different work types");
        return scoreWork(
                left,
                right,
                Similarity.title(a.titleNormalized(), b.titleNormalized()),
                WorkIdentifiers.compare(a, b));
    }

    private static Result<Work> scoreWork(
            Work left, Work right, Similarity title, WorkIdentifiers ids) {
        var a = left.record();
        var b = right.record();
        var authorsA = names(a);
        var authorsB = names(b);
        var card = new ScoreCard();
        card.add(Feature.TITLE, 45, title, false, false);
        boolean sameYear = a.year() != null && a.year().equals(b.year());
        Similarity year =
                sameYear ? ONE : farApart(a.year(), b.year()) ? ZERO : Similarity.ratio(1, 2);
        card.add(Feature.YEAR, 20, year, a.year() == null, b.year() == null);
        card.add(
                Feature.AUTHORS,
                20,
                jaccard(authorsA, authorsB),
                authorsA.isEmpty(),
                authorsB.isEmpty());
        addVenue(card, left, right);
        boolean consistent =
                !Normalization.comparison(a.source().sourceName())
                                .equals(Normalization.comparison(b.source().sourceName()))
                        && a.titleNormalized().equals(b.titleNormalized())
                        && sameYear
                        && authorsA.equals(authorsB);
        card.add(
                Feature.SOURCE_CONSISTENCY,
                5,
                consistent ? ONE : ZERO,
                a.year() == null || authorsA.isEmpty(),
                b.year() == null || authorsB.isEmpty());
        return card.result(
                EntityType.ACHIEVEMENT,
                left.id(),
                right.id(),
                left,
                right,
                ids.strong(),
                ids.conflicts());
    }

    private static Set<String> names(NormalizedRecord record) {
        return record.authors().stream().map(Author::normalizedName).collect(Collectors.toSet());
    }

    private static void addVenue(ScoreCard card, Work left, Work right) {
        if (left.venue().isPresent() || right.venue().isPresent()) {
            var a = left.venue();
            var b = right.venue();
            Similarity score = a.flatMap(x -> b.map(y -> venueScore(x, y))).orElse(ZERO);
            card.add(Feature.VENUE_OR_INSTITUTION, 10, score, a.isEmpty(), b.isEmpty());
            return;
        }
        var a = left.record().institutions();
        var b = right.record().institutions();
        Similarity best = ZERO;
        for (var x : a) {
            for (var y : b) {
                var value =
                        sameId(x.normalizedId(), y.normalizedId())
                                ? ONE
                                : edit(x.normalizedName(), y.normalizedName());
                if (value.compareTo(best) > 0) best = value;
            }
        }
        card.add(Feature.VENUE_OR_INSTITUTION, 10, best, a.isEmpty(), b.isEmpty());
    }

    private static Similarity venueScore(Venue a, Venue b) {
        return sameId(a.verifiedId(), b.verifiedId())
                ? ONE
                : edit(a.normalizedName(), b.normalizedName());
    }

    private static boolean sameId(Optional<?> a, Optional<?> b) {
        return a.isPresent() && a.equals(b);
    }

    @Override
    public List<Result<Person>> findScholars(Person input, Collection<Person> pool) {
        return findPeople(EntityType.SCHOLAR, input, pool);
    }

    @Override
    public List<Result<Person>> findContributors(Person contribution, Collection<Person> scholars) {
        return findPeople(EntityType.CONTRIBUTION_SCHOLAR, contribution, scholars);
    }

    private static List<Result<Person>> findPeople(
            EntityType type, Person input, Collection<Person> pool) {
        var id = orcid(input);
        return pool.stream()
                .filter(p -> !input.id().equals(p.id()))
                .filter(
                        p ->
                                input.author().normalizedName().equals(p.author().normalizedName())
                                        || sameId(id, orcid(p)))
                .map(p -> scorePerson(type, input, p))
                .toList();
    }

    @Override
    public Result<Person> compareScholars(Person left, Person right) {
        return scorePerson(EntityType.SCHOLAR, left, right);
    }

    @Override
    public Result<Person> compareContribution(Person contribution, Person scholar) {
        return scorePerson(EntityType.CONTRIBUTION_SCHOLAR, contribution, scholar);
    }

    private static Optional<String> orcid(Person person) {
        return person.author().orcid().flatMap(Normalization::orcid);
    }

    private static Set<UUID> institutions(Person person) {
        return person.affiliations().stream()
                .map(Affiliation::institutionId)
                .collect(Collectors.toSet());
    }

    private static Result<Person> scorePerson(EntityType type, Person left, Person right) {
        ScoreCard card = new ScoreCard();
        card.add(
                Feature.NAME,
                35,
                edit(left.author().normalizedName(), right.author().normalizedName()),
                false,
                false);
        var a = institutions(left);
        var b = institutions(right);
        card.add(Feature.INSTITUTION, 25, jaccard(a, b), a.isEmpty(), b.isEmpty());
        var x = orcid(left);
        var y = orcid(right);
        boolean same = sameId(x, y);
        boolean conflict = x.isPresent() && y.isPresent() && !same;
        card.add(Feature.ORCID, 20, same ? ONE : ZERO, x.isEmpty(), y.isEmpty());
        card.add(
                Feature.COAUTHOR,
                10,
                jaccard(left.coauthors(), right.coauthors()),
                left.coauthors().isEmpty(),
                right.coauthors().isEmpty());
        card.add(
                Feature.DOMAIN,
                10,
                jaccard(left.domains(), right.domains()),
                left.domains().isEmpty(),
                right.domains().isEmpty());
        return card.result(
                type,
                left.id(),
                right.id(),
                left,
                right,
                same ? Set.of(StrongEvidence.ORCID) : Set.of(),
                conflict ? Set.of(Conflict.ORCID) : Set.of());
    }
}
