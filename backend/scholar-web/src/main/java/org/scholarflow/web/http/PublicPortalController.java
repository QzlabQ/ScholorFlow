package org.scholarflow.web.http;

import static org.scholarflow.common.api.ApplicationError.Code.*;

import java.util.List;
import java.util.Set;
import java.util.UUID;
import org.scholarflow.portal.api.PublicPortals;
import org.springframework.util.MultiValueMap;
import org.springframework.web.bind.annotation.*;

@RestController
@RequestMapping("/api/v1/portals/{portalId}")
class PublicPortalController {
    private final PublicPortals portals;

    PublicPortalController(PublicPortals portals) {
        this.portals = portals;
    }

    @GetMapping
    PublicPortals.Portal getPortal(@PathVariable String portalId) {
        return portals.getPortal(id(portalId)).orElseThrow(PublicPortalController::missing);
    }

    @GetMapping("/achievements")
    PublicPortals.Works getPortalWorks(
            @PathVariable String portalId, @RequestParam MultiValueMap<String, String> params) {
        if (!Set.of("type", "page", "page_size").containsAll(params.keySet())) throw invalid();
        List<String> values = params.getOrDefault("type", List.of());
        Set<String> types = Set.copyOf(values);
        if (types.size() != values.size()
                || !Set.of("paper", "project", "patent", "award").containsAll(types))
            throw invalid();
        int page = number(params, "page", 1);
        int size = number(params, "page_size", 20);
        if (size > 100) throw invalid();
        return portals.getPortalWorks(id(portalId), types, page, size)
                .orElseThrow(PublicPortalController::missing);
    }

    private static int number(MultiValueMap<String, String> params, String name, int fallback) {
        if (!params.containsKey(name)) return fallback;
        if (params.get(name).size() != 1) throw invalid();
        try {
            int value = Integer.parseInt(params.getFirst(name));
            if (value > 0) return value;
        } catch (NumberFormatException ignored) {
            // 不回显输入。
        }
        throw invalid();
    }

    private static UUID id(String value) {
        if (!ApiFilter.uuid(value)) throw invalid();
        return UUID.fromString(value);
    }

    private static ApiFailure invalid() {
        return new ApiFailure(INVALID_INPUT, "门户编号或查询参数无效");
    }

    private static ApiFailure missing() {
        return new ApiFailure(NOT_FOUND, "门户不存在或不可见");
    }
}
