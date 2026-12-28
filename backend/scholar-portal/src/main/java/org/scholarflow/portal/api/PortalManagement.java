package org.scholarflow.portal.api;

import com.fasterxml.jackson.annotation.JsonProperty;
import java.util.List;
import java.util.UUID;

/**
 * Owner-only portal settings and item commands. Callers enforce authentication and request
 * receipts.
 */
public interface PortalManagement {
    boolean owned(UUID portalId, UUID accountId);

    long lockPortalVersion(UUID portalId, UUID accountId);

    long lockItemVersion(UUID portalId, UUID achievementId, UUID accountId);

    Settings editSettings(UUID portalId, UUID accountId, Policy policy, String displayText);

    Item saveItem(
            UUID portalId,
            UUID achievementId,
            UUID accountId,
            String visibility,
            String displayText);

    Page items(UUID portalId, UUID accountId, int page, int size);

    record Policy(
            @JsonProperty("show_orcid") boolean showOrcid,
            @JsonProperty("show_research_area") boolean showResearchArea) {}

    record Settings(
            @JsonProperty("portal_id") UUID portalId,
            long version,
            @JsonProperty("field_policy") Policy fieldPolicy,
            @JsonProperty("display_text") String displayText) {}

    record Item(
            @JsonProperty("achievement_id") UUID achievementId,
            String visibility,
            long version,
            @JsonProperty("display_text") String displayText) {}

    record Page(
            List<Item> items,
            long total,
            int page,
            @JsonProperty("page_size") int pageSize,
            @JsonProperty("has_next") boolean hasNext) {}

    final class Missing extends RuntimeException {}

    final class Forbidden extends RuntimeException {}

    final class Ineligible extends RuntimeException {}
}
