package org.scholarflow.processing.matching;

import java.math.BigDecimal;
import java.util.EnumMap;
import java.util.EnumSet;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import org.scholarflow.processing.api.MatchCandidate;
import org.scholarflow.processing.api.MatchCandidate.Decision;
import org.scholarflow.processing.api.MatchCandidate.EntityType;
import org.scholarflow.processing.api.MatchCandidate.EvidenceLevel;
import org.scholarflow.processing.api.MatchCandidate.Feature;
import org.scholarflow.processing.api.RecordMatcher.Conflict;
import org.scholarflow.processing.api.RecordMatcher.Result;
import org.scholarflow.processing.api.RecordMatcher.StrongEvidence;

final class ScoreCard {
    private final Map<Feature, BigDecimal> features = new EnumMap<>(Feature.class);
    private final Set<Feature> missingLeft = EnumSet.noneOf(Feature.class);
    private final Set<Feature> missingRight = EnumSet.noneOf(Feature.class);
    private Similarity score = Similarity.ZERO;

    void add(
            Feature feature,
            int weight,
            Similarity value,
            boolean absentLeft,
            boolean absentRight) {
        if (absentLeft) missingLeft.add(feature);
        if (absentRight) missingRight.add(feature);
        Similarity actual = absentLeft || absentRight ? Similarity.ZERO : value;
        features.put(feature, actual.decimal());
        score = score.plus(actual.times(weight, 100));
    }

    <T> Result<T> result(
            EntityType type,
            UUID leftId,
            UUID rightId,
            T left,
            T right,
            Set<StrongEvidence> strong,
            Set<Conflict> conflicts) {
        boolean work = type == EntityType.ACHIEVEMENT;
        EvidenceLevel level;
        if (!conflicts.isEmpty()) level = EvidenceLevel.CONFLICT;
        else if (score.compareTo(Similarity.ratio(work ? 90 : 92, 100)) >= 0)
            level = EvidenceLevel.HIGH;
        else if (!strong.isEmpty() || score.compareTo(Similarity.ratio(work ? 75 : 70, 100)) >= 0)
            level = EvidenceLevel.REVIEW;
        else level = EvidenceLevel.INDEPENDENT;
        UUID id = UUID.randomUUID();
        MatchCandidate candidate =
                new MatchCandidate(
                        id,
                        type,
                        leftId,
                        rightId,
                        features,
                        Optional.of(score.stored()),
                        level,
                        "matching/" + id,
                        "match-v1",
                        Decision.PENDING);
        return new Result<>(
                candidate,
                left,
                right,
                score.decimal(),
                missingLeft,
                missingRight,
                strong,
                conflicts);
    }
}
