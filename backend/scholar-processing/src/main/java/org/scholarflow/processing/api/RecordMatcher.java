package org.scholarflow.processing.api;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.Collection;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import org.scholarflow.processing.api.MatchCandidate.Feature;
import org.scholarflow.processing.api.NormalizedRecord.Author;

/** 仅生成待核实建议。调用方按 evidenceRef 保存两端快照和判断依据。 */
public interface RecordMatcher {
    Result<Work> compareWorks(Work left, Work right);

    Result<Person> compareScholars(Person left, Person right);

    Result<Person> compareContribution(Person contribution, Person scholar);

    List<Result<Work>> findWorks(Work input, Collection<Work> pool);

    List<Result<Person>> findScholars(Person input, Collection<Person> pool);

    List<Result<Person>> findContributors(Person contribution, Collection<Person> scholars);

    /** id 为成果编号，区别于原件 recordId。期刊缺失时使用成果机构。 */
    record Work(UUID id, NormalizedRecord record, Optional<Venue> venue) {
        public Work {
            Objects.requireNonNull(id);
            Objects.requireNonNull(record);
            Objects.requireNonNull(venue);
        }
    }

    record Venue(String normalizedName, Optional<UUID> verifiedId) {
        public Venue {
            Text.requireNonBlank(normalizedName, "normalizedName");
            Objects.requireNonNull(verifiedId);
        }
    }

    /** 只传已核实的机构编号。起止日期未知时留空。 */
    record Affiliation(UUID institutionId, Optional<LocalDate> start, Optional<LocalDate> end) {
        public Affiliation {
            Objects.requireNonNull(institutionId);
            Objects.requireNonNull(start);
            Objects.requireNonNull(end);
            if (start.isPresent() && end.isPresent() && start.get().isAfter(end.get())) {
                throw new IllegalArgumentException("invalid affiliation dates");
            }
        }
    }

    /** 署名或学者的当前版本。共同作者和领域均使用已核实编号。 */
    record Person(
            UUID id,
            long version,
            Author author,
            List<Affiliation> affiliations,
            Set<UUID> coauthors,
            Set<UUID> domains) {
        public Person {
            Objects.requireNonNull(id);
            if (version < 0) throw new IllegalArgumentException("negative version");
            Objects.requireNonNull(author);
            affiliations = List.copyOf(affiliations);
            coauthors = Set.copyOf(coauthors);
            domains = Set.copyOf(domains);
        }
    }

    enum Conflict {
        DOI,
        PATENT_APPLICATION,
        PROJECT_APPROVAL,
        AWARD,
        ISSUING_SCOPE,
        ORCID
    }

    enum StrongEvidence {
        DOI,
        SOURCE_RECORD,
        PATENT_APPLICATION,
        PROJECT_APPROVAL,
        AWARD,
        ORCID
    }

    record Result<T>(
            MatchCandidate candidate,
            T left,
            T right,
            BigDecimal rawScore,
            Set<Feature> missingLeft,
            Set<Feature> missingRight,
            Set<StrongEvidence> strongEvidence,
            Set<Conflict> conflicts) {
        public Result {
            Objects.requireNonNull(candidate);
            Objects.requireNonNull(left);
            Objects.requireNonNull(right);
            Objects.requireNonNull(rawScore);
            missingLeft = Set.copyOf(missingLeft);
            missingRight = Set.copyOf(missingRight);
            strongEvidence = Set.copyOf(strongEvidence);
            conflicts = Set.copyOf(conflicts);
        }
    }
}
