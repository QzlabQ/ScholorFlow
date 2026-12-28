package org.scholarflow.processing.api;

import com.fasterxml.jackson.annotation.JsonInclude;
import java.math.BigDecimal;
import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

/** 人工复核查询；证据摘要来自候选生成时保存的快照。 */
public interface CandidateQueries {
    Page list(String decision, int page, int pageSize);

    Optional<Detail> detail(UUID candidateId);

    record Candidate(
            UUID candidateId,
            String entityType,
            UUID leftId,
            UUID rightId,
            BigDecimal score,
            String algorithmVersion,
            String decision,
            String evidenceLevel) {}

    record Page(List<Candidate> items, long total, int page, int pageSize, boolean hasNext) {}

    record Identifier(String type, String value) {}

    record Affiliation(UUID institutionId, LocalDate start, LocalDate end) {}

    @JsonInclude(JsonInclude.Include.NON_NULL)
    record Original(
            UUID objectId,
            UUID recordId,
            String kind,
            String label,
            long version,
            Integer year,
            List<Identifier> identifiers,
            List<String> authors,
            List<String> institutions,
            String venue,
            List<Affiliation> affiliations,
            String sourceName,
            String sourceRecordId,
            String sourceUrl,
            Instant collectedAt) {}

    record FeatureScore(String feature, BigDecimal score) {}

    record Detail(
            Candidate candidate,
            String leftLabel,
            String rightLabel,
            Original leftOriginal,
            Original rightOriginal,
            List<String> missingLeft,
            List<String> missingRight,
            String evidenceSummary,
            List<FeatureScore> featureScores,
            long leftVersion,
            long rightVersion,
            List<String> conflicts) {}
}
