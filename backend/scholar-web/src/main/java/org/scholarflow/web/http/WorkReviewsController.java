package org.scholarflow.web.http;

import static org.scholarflow.common.api.ApplicationError.Code.*;

import jakarta.servlet.http.HttpServletRequest;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import org.scholarflow.auth.api.Account.Role;
import org.scholarflow.auth.api.AuthenticatedSession;
import org.scholarflow.common.api.RequestContext;
import org.scholarflow.processing.api.WorkReviews;
import org.scholarflow.processing.api.WorkReviews.*;
import org.scholarflow.web.application.RequestFingerprint;
import org.scholarflow.web.application.ReviewDecisions;
import org.springframework.web.bind.annotation.*;
import tools.jackson.databind.JsonNode;

@RestController
@RequestMapping("/api/v1")
final class WorkReviewsController {
    private static final Set<String> QUERY = Set.of("review_status", "q", "page", "page_size");
    private final WorkReviews reviews;
    private final ReviewDecisions decisions;
    private final RequestFingerprint fingerprints;

    WorkReviewsController(
            WorkReviews reviews, ReviewDecisions decisions, RequestFingerprint fingerprints) {
        this.reviews = reviews;
        this.decisions = decisions;
        this.fingerprints = fingerprints;
    }

    @GetMapping("/achievement-reviews")
    Page workReview(HttpServletRequest request) {
        authorize(request, false);
        request.getParameterMap()
                .forEach(
                        (key, values) -> {
                            if (!QUERY.contains(key) || values.length != 1) throw invalid();
                        });
        String q = request.getParameter("q");
        if (q == null) q = "";
        if (q.codePointCount(0, q.length()) > 200 || q.indexOf(0) >= 0) throw invalid();
        String status = request.getParameter("review_status");
        return reviews.queue(
                status == null ? null : status(status),
                q.replaceAll("(?U)\\s+", " ").strip(),
                number(request.getParameter("page"), 1, Integer.MAX_VALUE),
                number(request.getParameter("page_size"), 20, 100));
    }

    record PublicationResult(Item work) {}

    record BatchReview(List<Item> items) {}

    @PostMapping("/achievements/{achievement_id}/decisions")
    PublicationResult publish(
            @PathVariable("achievement_id") String rawId,
            @RequestBody JsonNode body,
            HttpServletRequest request) {
        var context = authorize(request, false);
        exact(body, "expected_version", "review_status", "visibility", "reason");
        var target = new Target(id(rawId), version(body));
        Status status = status(text(body, "review_status"));
        boolean visible =
                switch (text(body, "visibility")) {
                    case "public" -> true;
                    case "private" -> false;
                    default -> throw invalid();
                };
        if (status == Status.pending || visible && status != Status.reviewed) throw invalid();
        return new PublicationResult(
                decisions.publish(
                        context,
                        key(request),
                        fingerprints.json(body),
                        target,
                        new Decision(status, visible),
                        reason(body)));
    }

    @PostMapping("/achievement-approvals")
    BatchReview bulkApprove(@RequestBody JsonNode body, HttpServletRequest request) {
        var context = authorize(request, true);
        exact(body, "works", "reason");
        var works = body.get("works");
        if (!works.isArray() || works.isEmpty() || works.size() > 100) throw invalid();
        var ids = new HashSet<UUID>();
        var targets = new ArrayList<Target>();
        for (JsonNode row : works) {
            exact(row, "achievement_id", "expected_version");
            UUID id = id(text(row, "achievement_id"));
            if (!ids.add(id)) throw invalid();
            targets.add(new Target(id, version(row)));
        }
        return new BatchReview(
                decisions.approve(
                        context, key(request), fingerprints.json(body), targets, reason(body)));
    }

    private static ReviewDecisions.Reviewer authorize(HttpServletRequest request, boolean bulk) {
        if (!(request.getAttribute(AuthenticatedSession.class.getName())
                instanceof AuthenticatedSession session))
            throw new ApiFailure(UNAUTHENTICATED, "需要登录");
        var roles = session.account().roles();
        if (!roles.contains(Role.admin) && (bulk || !roles.contains(Role.reviewer)))
            throw new ApiFailure(FORBIDDEN, "没有相应的成果审核权限");
        return new ReviewDecisions.Reviewer(
                (RequestContext) request.getAttribute(RequestContext.class.getName()),
                session.id());
    }

    private static int number(String value, int fallback, int max) {
        if (value == null) return fallback;
        if (!value.matches("[0-9]{1,10}")) throw invalid();
        long number = Long.parseLong(value);
        if (number < 1 || number > max) throw invalid();
        return (int) number;
    }

    private static Status status(String value) {
        try {
            return Status.valueOf(value);
        } catch (IllegalArgumentException malformed) {
            throw invalid();
        }
    }

    private static void exact(JsonNode node, String... keys) {
        if (!node.isObject()
                || node.size() != keys.length
                || !node.propertyNames().containsAll(List.of(keys))) throw invalid();
    }

    private static String text(JsonNode node, String key) {
        if (!node.get(key).isString()) throw invalid();
        return node.get(key).asString();
    }

    private static String reason(JsonNode body) {
        String reason = text(body, "reason");
        if (reason.codePoints().allMatch(c -> Character.isWhitespace(c) || Character.isSpaceChar(c))
                || reason.codePointCount(0, reason.length()) > 2000
                || reason.indexOf(0) >= 0
                || !java.nio.charset.StandardCharsets.UTF_8.newEncoder().canEncode(reason))
            throw invalid();
        return reason;
    }

    private static long version(JsonNode row) {
        JsonNode value = row.get("expected_version");
        if (!value.isIntegralNumber() || !value.canConvertToLong() || value.asLong() < 1)
            throw invalid();
        return value.asLong();
    }

    private static UUID key(HttpServletRequest request) {
        return id(request.getHeader("Idempotency-Key"));
    }

    private static UUID id(String value) {
        if (!ApiFilter.uuid(value)) throw invalid();
        return UUID.fromString(value);
    }

    private static ApiFailure invalid() {
        return new ApiFailure(INVALID_INPUT, "请核对成果编号、版本和审核参数");
    }
}
