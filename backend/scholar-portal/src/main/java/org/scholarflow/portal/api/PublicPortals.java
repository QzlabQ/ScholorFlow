package org.scholarflow.portal.api;

import com.fasterxml.jackson.annotation.JsonInclude;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

public interface PublicPortals {
    record NamedItem(UUID id, String name) {}

    record Source(String sourceName, String sourceUrl, Instant collectedAt) {}

    @JsonInclude(JsonInclude.Include.NON_NULL)
    record Scholar(
            String entityType,
            UUID scholarId,
            UUID portalId,
            String name,
            String orcid,
            String researchArea,
            List<NamedItem> institutions,
            List<Source> sources,
            long recordVersion,
            Instant updatedAt,
            String reviewStatus,
            String visibility,
            List<String> qualityFlags) {}

    @JsonInclude(JsonInclude.Include.NON_NULL)
    record Portal(
            UUID portalId,
            Scholar scholar,
            boolean claimed,
            long version,
            String displayText,
            long visibleCount,
            Instant updatedAt,
            String orcidDisplayStatus,
            String researchAreaDisplayStatus) {}

    record Byline(
            String rawName,
            Integer positionNo,
            List<String> roles,
            @JsonInclude(JsonInclude.Include.NON_NULL) UUID scholarId,
            @JsonInclude(JsonInclude.Include.NON_NULL) UUID portalId,
            List<NamedItem> institutions) {}

    record Work(
            String entityType,
            UUID achievementId,
            String type,
            String title,
            Integer year,
            List<Byline> authors,
            List<NamedItem> institutions,
            List<NamedItem> domains,
            List<String> identifiers,
            List<Source> sources,
            long recordVersion,
            Instant updatedAt,
            String reviewStatus,
            String visibility,
            List<String> qualityFlags) {}

    record Works(
            UUID portalId, List<Work> items, long total, int page, int pageSize, boolean hasNext) {}

    Optional<Portal> getPortal(UUID portalId);

    Optional<Works> getPortalWorks(UUID portalId, Set<String> types, int page, int pageSize);
}
