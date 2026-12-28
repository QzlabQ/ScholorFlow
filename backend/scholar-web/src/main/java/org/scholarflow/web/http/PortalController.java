package org.scholarflow.web.http;

import static org.scholarflow.common.api.ApplicationError.Code.*;

import jakarta.servlet.http.HttpServletRequest;
import java.util.Set;
import java.util.UUID;
import org.scholarflow.auth.api.AuthenticatedSession;
import org.scholarflow.portal.api.PortalReads;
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

    PortalController(PortalReads portals) {
        this.portals = portals;
    }

    @GetMapping
    JsonNode portal(@PathVariable("portal_id") String text, HttpServletRequest request) {
        parameters(request, Set.of());
        return portals.portal(id(text)).orElseThrow(PortalController::missing);
    }

    @GetMapping("/achievements")
    PortalReads.Page works(@PathVariable("portal_id") String text, HttpServletRequest request) {
        parameters(request, Set.of("type", "page", "page_size"));
        UUID id = id(text);
        if (!portals.publicExists(id)) throw missing();
        String type = request.getParameter("type");
        if (type != null && !TYPES.contains(type)) throw invalid();
        return portals.works(
                id,
                type,
                number(request.getParameter("page"), 1, Integer.MAX_VALUE),
                number(request.getParameter("page_size"), 20, 100));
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
        request.getParameterMap()
                .forEach(
                        (name, values) -> {
                            if (!allowed.contains(name) || values.length != 1) throw invalid();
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
}
