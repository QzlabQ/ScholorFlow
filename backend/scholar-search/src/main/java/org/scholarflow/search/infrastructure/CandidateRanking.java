package org.scholarflow.search.infrastructure;

import java.util.Comparator;
import java.util.UUID;
import org.scholarflow.search.api.SearchCandidates.Hit;
import org.scholarflow.search.api.SearchRequest.Sort;

/** 排序前保留原始文本分。名称和编号只用于打破平分，不改变相关性。 */
final class CandidateRanking {
    private CandidateRanking() {}

    record Ranked(Hit hit, String name) {}

    static Hit score(
            UUID id,
            long version,
            Integer year,
            double bm25,
            boolean exact,
            boolean entity,
            boolean flagged,
            int currentYear) {
        int recent = year == null ? 0 : Math.max(0, 10 - Math.max(0, currentYear - year - 1));
        double rank =
                (50 * bm25 / (1 + bm25)
                                + (exact ? 20 : 0)
                                + (entity ? 15 : 0)
                                + recent
                                + (flagged ? 3 : 5))
                        / 100;
        return new Hit(id, version, year, bm25, exact, rank);
    }

    static Comparator<Ranked> order(Sort sort) {
        Comparator<Hit> rank = Comparator.comparingDouble(Hit::rank).reversed();
        Comparator<Hit> year =
                Comparator.comparing(Hit::year, Comparator.nullsLast(Comparator.reverseOrder()));
        var secondary =
                sort == Sort.year_desc ? year.thenComparing(rank) : rank.thenComparing(year);
        var byScore = Comparator.comparing(Hit::exact).reversed().thenComparing(secondary);
        return Comparator.comparing(Ranked::hit, byScore)
                .thenComparing(Ranked::name)
                .thenComparing(row -> row.hit().id().toString());
    }
}
