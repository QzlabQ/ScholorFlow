package org.scholarflow.web.http;

import static org.scholarflow.common.api.ApplicationError.Code.*;

import jakarta.servlet.http.HttpServletRequest;
import java.util.Set;
import java.util.UUID;
import org.scholarflow.auth.api.Account;
import org.scholarflow.auth.api.AuthenticatedSession;
import org.scholarflow.processing.api.CandidateEvidenceUnavailableException;
import org.scholarflow.processing.api.CandidateQueries;
import org.scholarflow.processing.api.CandidateQueries.Detail;
import org.scholarflow.processing.api.CandidateQueries.Page;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/v1/match-candidates")
final class CandidateController {
    private final CandidateQueries candidates;

    CandidateController(CandidateQueries candidates) {
        this.candidates = candidates;
    }

    @GetMapping
    Page list(HttpServletRequest request) {
        check(request, Set.of("decision", "page", "page_size"));
        String decision = request.getParameter("decision");
        if (decision != null && !Set.of("pending", "accepted", "rejected").contains(decision))
            throw invalid();
        return candidates.list(
                decision,
                number(request.getParameter("page"), 1, Integer.MAX_VALUE),
                number(request.getParameter("page_size"), 20, 100));
    }

    @GetMapping("/{candidate_id}")
    Detail detail(@PathVariable("candidate_id") String candidateId, HttpServletRequest request) {
        check(request, Set.of());
        if (!ApiFilter.uuid(candidateId)) throw invalid();
        try {
            return candidates
                    .detail(UUID.fromString(candidateId))
                    .orElseThrow(() -> new ApiFailure(NOT_FOUND, "候选不存在"));
        } catch (CandidateEvidenceUnavailableException unavailable) {
            throw new ApiFailure(SERVICE_UNAVAILABLE, "候选证据或当前版本不可用");
        }
    }

    private static void check(HttpServletRequest request, Set<String> allowed) {
        if (!(request.getAttribute(AuthenticatedSession.class.getName())
                instanceof AuthenticatedSession session))
            throw new ApiFailure(UNAUTHENTICATED, "需要登录");
        var roles = session.account().roles();
        if (!roles.contains(Account.Role.reviewer) && !roles.contains(Account.Role.admin))
            throw new ApiFailure(FORBIDDEN, "无权查看匹配候选");
        request.getParameterMap()
                .forEach(
                        (key, values) -> {
                            if (!allowed.contains(key) || values.length != 1) throw invalid();
                        });
    }

    private static int number(String raw, int fallback, int max) {
        if (raw == null) return fallback;
        if (!raw.matches("[0-9]{1,10}")) throw invalid();
        long value = Long.parseLong(raw);
        if (value < 1 || value > max) throw invalid();
        return (int) value;
    }

    private static ApiFailure invalid() {
        return new ApiFailure(INVALID_INPUT, "查询参数无效");
    }
}
