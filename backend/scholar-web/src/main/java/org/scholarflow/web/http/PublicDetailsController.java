package org.scholarflow.web.http;

import static org.scholarflow.common.api.ApplicationError.Code.INVALID_INPUT;
import static org.scholarflow.common.api.ApplicationError.Code.NOT_FOUND;

import jakarta.servlet.http.HttpServletRequest;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import org.scholarflow.search.api.IndexKind;
import org.scholarflow.search.api.PublicDetails;
import org.scholarflow.search.api.PublicDetails.*;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/v1")
final class PublicDetailsController {
    private final PublicDetails search;

    PublicDetailsController(PublicDetails search) {
        this.search = search;
    }

    @GetMapping("/suggestions")
    Map<String, List<Suggestion>> suggest(HttpServletRequest request) {
        // ApiFilter 已通过 SearchParameters 核对参数和检索服务可用性。
        String q = request.getParameter("q");
        if (q == null || q.isBlank() || q.indexOf(0) >= 0) throw invalid();
        String type = request.getParameter("entity_type");
        IndexKind kind =
                type == null
                        ? IndexKind.ACHIEVEMENT
                        : IndexKind.valueOf(type.toUpperCase(Locale.ROOT));
        String limit = request.getParameter("limit");
        return Map.of(
                "items", search.suggest(q, kind, limit == null ? 10 : Integer.parseInt(limit)));
    }

    @GetMapping("/domains")
    DomainTree getDomains(HttpServletRequest request) {
        if (!request.getParameterMap().isEmpty()) throw invalid();
        return search.getDomains();
    }

    @GetMapping("/achievements/{achievement_id}")
    WorkDetail getWorkDetail(
            @PathVariable("achievement_id") String id, HttpServletRequest request) {
        return search.getWorkDetail(identifier(id, request))
                .orElseThrow(PublicDetailsController::missing);
    }

    @GetMapping("/scholars/{scholar_id}")
    Map<String, Scholar> getScholarDetail(
            @PathVariable("scholar_id") String id, HttpServletRequest request) {
        return Map.of(
                "scholar",
                search.getScholarDetail(identifier(id, request))
                        .orElseThrow(PublicDetailsController::missing));
    }

    @GetMapping("/institutions/{institution_id}")
    Map<String, Institution> getInstitutionDetail(
            @PathVariable("institution_id") String id, HttpServletRequest request) {
        return Map.of(
                "institution",
                search.getInstitutionDetail(identifier(id, request))
                        .orElseThrow(PublicDetailsController::missing));
    }

    private static UUID identifier(String id, HttpServletRequest request) {
        if (!request.getParameterMap().isEmpty() || !ApiFilter.uuid(id)) throw invalid();
        return UUID.fromString(id);
    }

    private static ApiFailure invalid() {
        return new ApiFailure(INVALID_INPUT, "查询参数或对象编号无效");
    }

    private static ApiFailure missing() {
        return new ApiFailure(NOT_FOUND, "资料不存在或不可见");
    }
}
