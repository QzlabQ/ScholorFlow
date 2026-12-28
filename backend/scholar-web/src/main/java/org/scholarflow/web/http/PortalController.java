package org.scholarflow.web.http;

import static org.scholarflow.common.api.ApplicationError.Code.*;

import jakarta.servlet.http.HttpServletRequest;
import java.util.Arrays;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import org.scholarflow.auth.api.AuthenticatedSession;
import org.scholarflow.common.api.RequestContext;
import org.scholarflow.portal.api.PortalManagement;
import org.scholarflow.portal.api.PortalReads;
import org.scholarflow.portal.api.PublicPortals;
import org.scholarflow.web.application.PortalResults;
import org.scholarflow.web.application.RequestFingerprint;
import org.scholarflow.web.application.WriteReceipts;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PatchMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import tools.jackson.databind.JsonNode;

@RestController
@RequestMapping("/api/v1/portals/{portal_id}")
final class PortalController {
    private static final Set<String> TYPES = Set.of("paper", "project", "patent", "award");
    private final PortalReads portals;
    private final PublicPortals publicPortals;
    private final PortalManagement management;
    private final WriteReceipts receipts;
    private final RequestFingerprint fingerprints;
    private final PortalResults results;

    PortalController(
            PortalReads portals,
            PublicPortals publicPortals,
            PortalManagement management,
            WriteReceipts receipts,
            RequestFingerprint fingerprints,
            PortalResults results) {
        this.portals = portals;
        this.publicPortals = publicPortals;
        this.management = management;
        this.receipts = receipts;
        this.fingerprints = fingerprints;
        this.results = results;
    }

    @GetMapping
    PublicPortals.Portal portal(
            @PathVariable("portal_id") String text, HttpServletRequest request) {
        parameters(request, Set.of());
        UUID id = id(text);
        var result = publicPortals.getPortal(id);
        if (result.isPresent()) return result.get();
        if (portals.publicExists(id)) {
            if (portals.hasProfileSourceRows(id)) throw missing();
            throw incomplete();
        }
        throw missing();
    }

    @GetMapping("/achievements")
    PublicPortals.Works works(@PathVariable("portal_id") String text, HttpServletRequest request) {
        parameters(request, Set.of("type", "page", "page_size"), Set.of("type"));
        UUID id = id(text);
        String[] typeValues = request.getParameterValues("type");
        List<String> requestedTypes = typeValues == null ? List.of() : Arrays.asList(typeValues);
        if (!TYPES.containsAll(requestedTypes)
                || new HashSet<>(requestedTypes).size() != requestedTypes.size()) throw invalid();
        var result =
                publicPortals.getPortalWorks(
                        id,
                        Set.copyOf(requestedTypes),
                        number(request.getParameter("page"), 1, Integer.MAX_VALUE),
                        number(request.getParameter("page_size"), 20, 100));
        if (result.isPresent()) return result.get();
        if (portals.publicExists(id) && !portals.hasProfileSourceRows(id))
            return new PublicPortals.Works(
                    id,
                    List.of(),
                    0,
                    number(request.getParameter("page"), 1, Integer.MAX_VALUE),
                    number(request.getParameter("page_size"), 20, 100),
                    false);
        throw missing();
    }

    @GetMapping("/settings")
    JsonNode settings(@PathVariable("portal_id") String text, HttpServletRequest request) {
        parameters(request, Set.of());
        if (!(request.getAttribute(AuthenticatedSession.class.getName())
                instanceof AuthenticatedSession session))
            throw new ApiFailure(UNAUTHENTICATED, "需要登录");
        UUID id = id(text);
        if (!portals.exists(id)) throw missing();
        return portals.settings(id, session.account().id())
                .orElseThrow(() -> new ApiFailure(FORBIDDEN, "仅门户管理者可查看设置"));
    }

    @PatchMapping("/settings")
    PortalManagement.Settings editSettings(
            @PathVariable("portal_id") String rawPortal,
            @RequestBody JsonNode body,
            @RequestHeader("Idempotency-Key") UUID key,
            HttpServletRequest request) {
        parameters(request, Set.of());
        UUID portal = id(rawPortal);
        UUID owner = owner(request);
        exact(body, Set.of("expected_version", "field_policy", "display_text"));
        long version = version(body, false);
        PortalManagement.Policy policy = null;
        if (body.has("field_policy")) {
            JsonNode value = body.path("field_policy");
            exact(value, Set.of("show_orcid", "show_research_area"));
            if (value.size() != 2
                    || !value.path("show_orcid").isBoolean()
                    || !value.path("show_research_area").isBoolean()) throw invalid();
            policy =
                    new PortalManagement.Policy(
                            value.path("show_orcid").asBoolean(),
                            value.path("show_research_area").asBoolean());
        }
        String display = body.has("display_text") ? display(body, 2000) : null;
        if (policy == null && display == null) throw invalid();
        var checkedPolicy = policy;
        var write =
                new WriteReceipts.Request(
                        context(request).requestId(),
                        key,
                        "editSettings",
                        "PATCH",
                        "/api/v1/portals/" + portal + "/settings",
                        version);
        var result =
                receipts.execute(
                        write,
                        fingerprints.json(body),
                        () -> principal(portal, owner),
                        () -> management.lockPortalVersion(portal, owner),
                        ignored ->
                                new WriteReceipts.Result(
                                        200,
                                        results.saveSettings(
                                                owner,
                                                key,
                                                management.editSettings(
                                                        portal, owner, checkedPolicy, display))));
        return results.settings(owner, key, result.result().reference());
    }

    @GetMapping("/items")
    PortalManagement.Page items(
            @PathVariable("portal_id") String rawPortal, HttpServletRequest request) {
        parameters(request, Set.of("page", "page_size"));
        UUID portal = id(rawPortal);
        UUID owner = owner(request);
        if (!management.owned(portal, owner)) {
            if (!portals.exists(portal)) throw missing();
            throw forbidden();
        }
        return management.items(
                portal,
                owner,
                number(request.getParameter("page"), 1, Integer.MAX_VALUE),
                number(request.getParameter("page_size"), 20, 100));
    }

    @PutMapping("/items/{achievement_id}")
    Map<String, PortalManagement.Item> saveItem(
            @PathVariable("portal_id") String rawPortal,
            @PathVariable("achievement_id") String rawWork,
            @RequestBody JsonNode body,
            @RequestHeader("Idempotency-Key") UUID key,
            HttpServletRequest request) {
        parameters(request, Set.of());
        UUID portal = id(rawPortal);
        UUID work = id(rawWork);
        UUID owner = owner(request);
        exact(body, Set.of("expected_version", "visibility", "display_text"));
        if (body.size() != 3) throw invalid();
        long version = version(body, true);
        String visibility = body.path("visibility").asString();
        if (!Set.of("public", "private").contains(visibility)) throw invalid();
        String display = display(body, 500);
        var write =
                new WriteReceipts.Request(
                        context(request).requestId(),
                        key,
                        "saveItem",
                        "PUT",
                        "/api/v1/portals/" + portal + "/items/" + work,
                        version);
        var result =
                receipts.execute(
                        write,
                        fingerprints.json(body),
                        () -> principal(portal, owner),
                        () -> management.lockItemVersion(portal, work, owner),
                        ignored ->
                                new WriteReceipts.Result(
                                        200,
                                        results.saveItem(
                                                owner,
                                                key,
                                                management.saveItem(
                                                        portal,
                                                        work,
                                                        owner,
                                                        visibility,
                                                        display))));
        return Map.of("item", results.item(owner, key, result.result().reference()));
    }

    private WriteReceipts.Principal principal(UUID portal, UUID owner) {
        if (!management.owned(portal, owner)) {
            if (!portals.exists(portal)) throw missing();
            throw forbidden();
        }
        return new WriteReceipts.Account(owner);
    }

    private static UUID owner(HttpServletRequest request) {
        if (request.getAttribute(AuthenticatedSession.class.getName())
                instanceof AuthenticatedSession session) return session.account().id();
        throw new ApiFailure(UNAUTHENTICATED, "需要登录");
    }

    private static RequestContext context(HttpServletRequest request) {
        return (RequestContext) request.getAttribute(RequestContext.class.getName());
    }

    private static void exact(JsonNode value, Set<String> allowed) {
        if (!value.isObject()) throw invalid();
        for (String name : value.propertyNames()) if (!allowed.contains(name)) throw invalid();
    }

    private static long version(JsonNode body, boolean zeroAllowed) {
        JsonNode value = body.path("expected_version");
        if (!value.isIntegralNumber() || !value.canConvertToLong()) throw invalid();
        long version = value.longValue();
        if (version < (zeroAllowed ? 0 : 1)) throw invalid();
        return version;
    }

    private static String display(JsonNode body, int limit) {
        JsonNode value = body.path("display_text");
        if (!value.isTextual()
                || value.asString().length() > limit
                || value.asString().indexOf('\0') >= 0) throw invalid();
        return value.asString();
    }

    private static ApiFailure forbidden() {
        return new ApiFailure(FORBIDDEN, "仅门户管理者可操作");
    }

    private static void parameters(HttpServletRequest request, Set<String> allowed) {
        parameters(request, allowed, Set.of());
    }

    private static void parameters(
            HttpServletRequest request, Set<String> allowed, Set<String> repeatable) {
        request.getParameterMap()
                .forEach(
                        (name, values) -> {
                            if (!allowed.contains(name)
                                    || values.length == 0
                                    || (values.length != 1 && !repeatable.contains(name)))
                                throw invalid();
                        });
    }

    private static UUID id(String text) {
        if (!ApiFilter.uuid(text)) throw invalid();
        return UUID.fromString(text);
    }

    private static int number(String text, int fallback, int maximum) {
        if (text == null) return fallback;
        if (!text.matches("[0-9]{1,10}")) throw invalid();
        long value = Long.parseLong(text);
        if (value < 1 || value > maximum) throw invalid();
        return (int) value;
    }

    private static ApiFailure invalid() {
        return new ApiFailure(INVALID_INPUT, "门户编号或查询参数无效");
    }

    private static ApiFailure missing() {
        return new ApiFailure(NOT_FOUND, "门户不存在或不可见");
    }

    private static ApiFailure incomplete() {
        return new ApiFailure(SERVICE_UNAVAILABLE, "公开资料暂不可用");
    }
}
