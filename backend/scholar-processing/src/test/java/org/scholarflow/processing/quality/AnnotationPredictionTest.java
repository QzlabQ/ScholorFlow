package org.scholarflow.processing.quality;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Collectors;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;
import org.scholarflow.common.api.ObjectReference;
import org.scholarflow.processing.api.CleaningBatch;
import org.scholarflow.processing.api.CleaningRow;
import org.scholarflow.processing.api.MatchCandidate.EvidenceLevel;
import org.scholarflow.processing.api.NormalizedRecord;
import org.scholarflow.processing.api.ProcessingResult;
import org.scholarflow.processing.api.RawRecord;
import org.scholarflow.processing.api.RecordMatcher;
import org.scholarflow.processing.cleaning.CleaningService;
import org.scholarflow.processing.cleaning.Normalization;
import org.scholarflow.processing.matching.MatchingService;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

/** 离线运行实际清洗及匹配实现；仅读取标注中的原件，不读取人工判断。 */
class AnnotationPredictionTest {
    private record Prediction(boolean candidate, boolean needsReview) {}

    private static final ObjectMapper JSON = new ObjectMapper();
    private static final Instant COLLECTED = Instant.parse("2026-12-31T00:00:00Z");
    private static final String VERSION = "match-v1";
    private final RecordMatcher matcher = new MatchingService();
    private final CleaningService cleaner = new CleaningService();

    @Test
    void conflictRequiresReviewWithoutRecommendingSameObject() {
        assertThat(classify(EvidenceLevel.CONFLICT)).isEqualTo(new Prediction(false, true));
        assertThat(classify(EvidenceLevel.HIGH)).isEqualTo(new Prediction(true, true));
        assertThat(classify(EvidenceLevel.INDEPENDENT)).isEqualTo(new Prediction(false, false));
    }

    @Test
    void exportPredictionsForRequestedSplit() throws IOException {
        String input = System.getProperty("quality.input");
        String output = System.getProperty("quality.output");
        Assumptions.assumeTrue(input != null && output != null, "manual quality export only");
        Path target = Path.of(output);
        assertThat(target).doesNotExist();
        List<String> predictions = new ArrayList<>();
        for (String line : Files.readAllLines(Path.of(input), StandardCharsets.UTF_8)) {
            JsonNode row = JSON.readTree(line);
            String pairId = row.path("pair_id").asText();
            assertThat(pairId).matches("P-[a-f0-9]{16}");
            String kind = row.path("kind").asText();
            Prediction prediction;
            if ("achievement".equals(kind)) {
                var left = work(row.path("left"));
                var right = work(row.path("right"));
                var found = matcher.findWorks(left, List.of(right));
                prediction =
                        found.isEmpty()
                                ? new Prediction(false, false)
                                : classify(found.getFirst().candidate().evidenceLevel());
            } else if ("scholar".equals(kind)) {
                var left = person(row.path("left"));
                var right = person(row.path("right"));
                var found = matcher.findScholars(left, List.of(right));
                prediction =
                        found.isEmpty()
                                ? new Prediction(false, false)
                                : classify(found.getFirst().candidate().evidenceLevel());
            } else {
                throw new IllegalArgumentException("unsupported sample kind: " + kind);
            }
            predictions.add(
                    "{\"pair_id\":\""
                            + pairId
                            + "\",\"kind\":\""
                            + kind
                            + "\",\"candidate\":"
                            + prediction.candidate()
                            + ",\"needs_review\":"
                            + prediction.needsReview()
                            + ",\"algorithm_version\":\""
                            + VERSION
                            + "\"}");
        }
        assertThat(predictions).isNotEmpty();
        Files.createDirectories(target.getParent());
        Files.writeString(target, String.join("\n", predictions) + "\n", StandardCharsets.UTF_8);
    }

    private static Prediction classify(EvidenceLevel level) {
        boolean candidate = level == EvidenceLevel.HIGH || level == EvidenceLevel.REVIEW;
        return new Prediction(candidate, candidate || level == EvidenceLevel.CONFLICT);
    }

    private RecordMatcher.Work work(JsonNode node) {
        String recordId = node.path("record_id").asText();
        List<RawRecord.Identifier> identifiers = new ArrayList<>();
        if (!node.path("doi").isNull()) {
            identifiers.add(
                    new RawRecord.Identifier(
                            NormalizedRecord.IdentifierKind.DOI, "doi", node.path("doi").asText()));
        }
        List<RawRecord.Author> authors = new ArrayList<>();
        node.path("authors")
                .forEach(
                        author ->
                                authors.add(
                                        new RawRecord.Author(author.asText(), null, List.of())));
        RawRecord raw =
                new RawRecord(
                        id(recordId),
                        new RawRecord.Source(
                                node.path("source").asText(),
                                node.path("source_url").asText(),
                                COLLECTED,
                                "模拟评测",
                                recordId),
                        node.path("type").asText(),
                        node.path("title").asText(),
                        node.path("year").isNull() ? null : node.path("year").asText(),
                        identifiers,
                        authors,
                        List.of(),
                        List.of(),
                        1);
        var batch =
                new CleaningBatch(
                        UUID.randomUUID(),
                        UUID.randomUUID(),
                        "clean-v1",
                        List.of(
                                new CleaningRow(
                                        1,
                                        new ObjectReference(ObjectReference.Area.SOURCE, "batch/1"),
                                        raw)));
        ProcessingResult cleaned = cleaner.clean(batch).getFirst();
        assertThat(cleaned.status()).isEqualTo(ProcessingResult.Status.ACCEPTED);
        String venue = node.path("venue").asText();
        return new RecordMatcher.Work(
                id(recordId),
                cleaned.normalizedRecord(),
                venue.isBlank()
                        ? Optional.empty()
                        : Optional.of(
                                new RecordMatcher.Venue(
                                        Normalization.comparison(venue), Optional.empty())));
    }

    private static RecordMatcher.Person person(JsonNode node) {
        String recordId = node.path("record_id").asText();
        String institution = node.path("institution").asText();
        String orcid = node.path("orcid").isNull() ? null : node.path("orcid").asText();
        var author =
                new NormalizedRecord.Author(
                        node.path("raw_name").asText(),
                        Normalization.comparison(node.path("raw_name").asText()),
                        Optional.ofNullable(orcid),
                        List.of(institution));
        var affiliation =
                new RecordMatcher.Affiliation(
                        id("institution/" + Normalization.comparison(institution)),
                        Optional.of(LocalDate.parse(node.path("start_on").asText())),
                        node.path("end_on").isNull()
                                ? Optional.empty()
                                : Optional.of(LocalDate.parse(node.path("end_on").asText())));
        Set<UUID> coauthors = values(node.path("coauthors"), "coauthor/");
        Set<UUID> domains = values(node.path("domains"), "domain/");
        return new RecordMatcher.Person(
                id(recordId), 1, author, List.of(affiliation), coauthors, domains);
    }

    private static Set<UUID> values(JsonNode values, String prefix) {
        List<String> names = new ArrayList<>();
        values.forEach(value -> names.add(value.asText()));
        return names.stream()
                .map(name -> id(prefix + Normalization.comparison(name)))
                .collect(Collectors.toSet());
    }

    private static UUID id(String value) {
        return UUID.nameUUIDFromBytes(value.getBytes(StandardCharsets.UTF_8));
    }
}
