package org.scholarflow.web.http;

import static org.scholarflow.common.api.ApplicationError.Code.*;

import jakarta.servlet.http.HttpServletRequest;
import java.util.Arrays;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import org.scholarflow.auth.api.AuthenticatedSession;
import org.scholarflow.portal.api.PortalReads;
import org.scholarflow.portal.api.PublicPortals;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import tools.jackson.databind.JsonNode;

@RestController
@RequestMapping("/api/v1/portals/{portal_id}")
final class PortalController {
    private static final Set<String> TYPES = Set.of("paper", "project", "patent", "award");
    private final PortalReads portals;
    private final PublicPortals publicPortals;

    PortalController(PortalReads portals, PublicPortals publicPortals) {
        this.portals = portals;
        this.publicPortals = publicPortals;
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
