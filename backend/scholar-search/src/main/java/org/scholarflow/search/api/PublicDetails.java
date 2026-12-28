package org.scholarflow.search.api;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.annotation.JsonProperty;
import com.fasterxml.jackson.annotation.JsonUnwrapped;
import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

/** 提示与详情只包含本次查询已核实的公开字段。 */
public interface PublicDetails {
    record Suggestion(String entityType, UUID id, String label) {}

    record Domain(UUID domainId, String name, String code, UUID parentId) {}

    record DomainTree(List<Domain> items, long treeVersion) {}

    record NamedItem(UUID id, String name) {}

    @JsonInclude(JsonInclude.Include.NON_NULL)
    record PublicSource(
            String sourceName,
            String sourceUrl,
            Instant collectedAt,
            String licenseNote,
            LocalDate publishedOn,
            Instant verifiedAt) {}

    record Publication(
            String entityType,
            List<PublicSource> sources,
            long recordVersion,
            Instant updatedAt,
            List<String> qualityFlags) {
        @JsonProperty("review_status")
        public String reviewStatus() {
            return "reviewed";
        }

        @JsonProperty("visibility")
        public String visibility() {
            return "public";
        }
    }

    record Byline(
            String rawName,
            Integer positionNo,
            List<String> roles,
            @JsonInclude(JsonInclude.Include.NON_NULL) UUID scholarId,
            @JsonInclude(JsonInclude.Include.NON_NULL) UUID portalId,
            List<NamedItem> institutions) {}

    record Work(
            @JsonUnwrapped Publication publication,
            UUID achievementId,
            String type,
            String title,
            Integer year,
            List<Byline> authors,
            List<NamedItem> institutions,
            List<NamedItem> domains,
            List<String> identifiers,
            @JsonProperty("abstract") @JsonInclude(JsonInclude.Include.NON_NULL)
                    String abstractText,
            List<String> keywords) {}

    sealed interface WorkInfo permits PaperInfo, PatentInfo, ProjectInfo, AwardInfo {
        String type();
    }

    @JsonInclude(JsonInclude.Include.NON_NULL)
    record PaperInfo(String type, String doi, String venue) implements WorkInfo {}

    record PatentDocument(String kindCode, String publicationNo, LocalDate publishedOn) {}

    @JsonInclude(JsonInclude.Include.NON_NULL)
    record PatentInfo(
            String type, String countryCode, String applicationNo, List<PatentDocument> documents)
            implements WorkInfo {}

    @JsonInclude(JsonInclude.Include.NON_NULL)
    record ProjectInfo(
            String type,
            String funder,
            String approvalNo,
            LocalDate startOn,
            LocalDate endOn,
            Integer startYear,
            Integer endYear)
            implements WorkInfo {}

    @JsonInclude(JsonInclude.Include.NON_NULL)
    record AwardInfo(String type, String issuer, Integer awardYear, String awardNo, String grade)
            implements WorkInfo {}

    record WorkDetail(Work work, WorkInfo detail, String citation) {}

    @JsonInclude(JsonInclude.Include.NON_NULL)
    record Scholar(
            @JsonUnwrapped Publication publication,
            UUID scholarId,
            String name,
            String orcid,
            UUID portalId,
            List<NamedItem> institutions,
            String researchArea) {}

    @JsonInclude(JsonInclude.Include.NON_NULL)
    record Institution(
            @JsonUnwrapped Publication publication,
            UUID institutionId,
            String name,
            String authorityKey,
            List<String> aliases,
            UUID parentId) {}

    List<Suggestion> suggest(String q, IndexKind kind, int limit);

    DomainTree getDomains();

    Optional<WorkDetail> getWorkDetail(UUID id);

    Optional<Scholar> getScholarDetail(UUID id);

    Optional<Institution> getInstitutionDetail(UUID id);
}
