package org.scholarflow.web.http;

import static org.scholarflow.common.api.ApplicationError.Code.*;

import jakarta.servlet.http.HttpServletRequest;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import org.scholarflow.auth.api.Account;
import org.scholarflow.auth.api.AuthenticatedSession;
import org.scholarflow.common.api.RequestContext;
import org.scholarflow.processing.api.CandidateEvidenceUnavailableException;
import org.scholarflow.processing.api.CandidateQueries;
import org.scholarflow.processing.api.CandidateQueries.Detail;
import org.scholarflow.processing.api.CandidateQueries.Page;
import org.scholarflow.processing.api.MatchDecisions;
import org.scholarflow.web.application.CandidateDecisions;
import org.scholarflow.web.application.RequestFingerprint;
import org.scholarflow.web.application.ReviewDecisions.Reviewer;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import tools.jackson.databind.JsonNode;

@RestController
@RequestMapping("/api/v1/match-candidates")
final class CandidateController {
    private static final Set<String> REQUIRED_DECISION =
            Set.of("decision", "left_version", "right_version", "algorithm_version", "reason");
    private static final Set<String> ALLOWED_DECISION =
            Set.of(
                    "decision",
                    "left_version",
                    "right_version",
                    "algorithm_version",
                    "reason",
                    "master_id",
                    "choices");

    private final CandidateQueries candidates;
    private final CandidateDecisions decisions;
    private final RequestFingerprint fingerprints;

    CandidateController(
            CandidateQueries candidates,
            CandidateDecisions decisions,
            RequestFingerprint fingerprints) {
        this.candidates = candidates;
        this.decisions = decisions;
        this.fingerprints = fingerprints;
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

    @PostMapping("/{candidate_id}/decisions")
    MatchDecisions.Result decide(
            @PathVariable("candidate_id") String candidateId,
            @RequestBody JsonNode body,
            HttpServletRequest request) {
        AuthenticatedSession session = authorize(request);
        if (!ApiFilter.uuid(candidateId)) throw invalid();
        if (!body.isObject()
                || !body.propertyNames().containsAll(REQUIRED_DECISION)
                || !ALLOWED_DECISION.containsAll(body.propertyNames())) throw invalid();
        MatchDecisions.Decision decision = parseDecision(text(body, "decision"));
        long leftVersion = positiveLong(body.get("left_version"));
        long rightVersion = positiveLong(body.get("right_version"));
        String algorithm = nonBlankText(body.get("algorithm_version"), 200);
        String reason = reasonText(body.get("reason"));
        UUID masterId = body.has("master_id") ? uuidNode(body.get("master_id")) : null;
        List<MatchDecisions.Choice> choices =
                body.has("choices") ? parseChoices(body.get("choices")) : List.of();
        String key = request.getHeader("Idempotency-Key");
        if (!ApiFilter.uuid(key)) throw invalid();
        var reviewer =
                new Reviewer(
                        (RequestContext) request.getAttribute(RequestContext.class.getName()),
                        session.id());
        return decisions.decide(
                reviewer,
                UUID.fromString(key),
                fingerprints.json(body),
                UUID.fromString(candidateId),
                new MatchDecisions.Request(
                        decision, leftVersion, rightVersion, algorithm, masterId, choices),
                reason);
    }

    private static AuthenticatedSession authorize(HttpServletRequest request) {
        if (!(request.getAttribute(AuthenticatedSession.class.getName())
                instanceof AuthenticatedSession session))
            throw new ApiFailure(UNAUTHENTICATED, "需要登录");
        var roles = session.account().roles();
        if (!roles.contains(Account.Role.reviewer) && !roles.contains(Account.Role.admin))
            throw new ApiFailure(FORBIDDEN, "无权查看或处理匹配候选");
        return session;
    }

    private static void check(HttpServletRequest request, Set<String> allowed) {
        authorize(request);
        request.getParameterMap()
                .forEach(
                        (key, values) -> {
                            if (!allowed.contains(key) || values.length != 1) throw invalid();
                        });
    }

    private static MatchDecisions.Decision parseDecision(String value) {
        try {
            return MatchDecisions.Decision.valueOf(value);
        } catch (IllegalArgumentException malformed) {
            throw invalid();
        }
    }

    private static String text(JsonNode node, String key) {
        JsonNode child = node.get(key);
        if (child == null || !child.isString()) throw invalid();
        return child.asString();
    }

    private static String nonBlankText(JsonNode node, int maxCodePoints) {
        if (node == null || !node.isString()) throw invalid();
        String value = node.asString();
        if (value.isBlank()
                || value.codePointCount(0, value.length()) > maxCodePoints
                || value.indexOf(0) >= 0) throw invalid();
        return value;
    }

    private static String reasonText(JsonNode node) {
        if (node == null || !node.isString()) throw invalid();
        String reason = node.asString();
        if (reason.codePoints().allMatch(c -> Character.isWhitespace(c) || Character.isSpaceChar(c))
                || reason.codePointCount(0, reason.length()) > 2000
                || reason.indexOf(0) >= 0
                || !StandardCharsets.UTF_8.newEncoder().canEncode(reason)) throw invalid();
        return reason;
    }

    private static long positiveLong(JsonNode node) {
        if (node == null
                || !node.isIntegralNumber()
                || !node.canConvertToLong()
                || node.asLong() < 1) throw invalid();
        return node.asLong();
    }

    private static UUID uuidNode(JsonNode node) {
        if (node == null || !node.isString() || !ApiFilter.uuid(node.asString())) throw invalid();
        return UUID.fromString(node.asString());
    }

    private static List<MatchDecisions.Choice> parseChoices(JsonNode node) {
        if (node == null || !node.isArray()) throw invalid();
        var list = new ArrayList<MatchDecisions.Choice>();
        for (JsonNode item : node) {
            if (!item.isObject()
                    || item.size() != 2
                    || !item.propertyNames().containsAll(List.of("property", "source_id")))
                throw invalid();
            String prop = nonBlankText(item.get("property"), 200);
            UUID sourceId = uuidNode(item.get("source_id"));
            list.add(new MatchDecisions.Choice(prop, sourceId));
        }
        return list;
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
