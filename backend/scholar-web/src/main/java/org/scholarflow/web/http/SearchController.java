package org.scholarflow.web.http;

import static org.scholarflow.common.api.ApplicationError.Code.*;

import jakarta.servlet.http.HttpServletRequest;
import org.scholarflow.search.api.*;
import org.springframework.web.bind.annotation.*;
import tools.jackson.databind.node.ObjectNode;

@RestController
final class SearchController {
    private final PublicSearch search;

    SearchController(PublicSearch search) {
        this.search = search;
    }

    @GetMapping("/api/v1/search")
    ObjectNode search(HttpServletRequest http) {
        var request = (SearchRequest) http.getAttribute(SearchRequest.class.getName());
        try {
            return search.page(request)
                    .orElseThrow(() -> new ApiFailure(CONFLICT, "查询凭据已失效或条件已变化，请重新检索"));
        } catch (ApiFailure expected) {
            throw expected;
        } catch (RuntimeException unavailable) {
            throw new ApiFailure(SERVICE_UNAVAILABLE, "暂时无法核实公开检索结果");
        }
    }
}
