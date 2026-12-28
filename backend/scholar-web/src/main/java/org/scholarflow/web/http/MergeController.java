package org.scholarflow.web.http;

import static org.scholarflow.common.api.ApplicationError.Code.*;

import jakarta.servlet.http.HttpServletRequest;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.UUID;
import org.scholarflow.auth.api.Account.Role;
import org.scholarflow.auth.api.AuthenticatedSession;
import org.scholarflow.common.api.RequestContext;
import org.scholarflow.processing.api.MatchDecisions.UndoResult;
import org.scholarflow.web.application.CandidateDecisions;
import org.scholarflow.web.application.RequestFingerprint;
import org.scholarflow.web.application.ReviewDecisions.Reviewer;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import tools.jackson.databind.JsonNode;

@RestController
@RequestMapping("/api/v1/merges")
final class MergeController {
    private final CandidateDecisions decisions;
    private final RequestFingerprint fingerprints;

    MergeController(CandidateDecisions decisions, RequestFingerprint fingerprints) {
        this.decisions = decisions;
        this.fingerprints = fingerprints;
    }

    @PostMapping("/{merge_id}/reversals")
    UndoResult undo(
            @PathVariable("merge_id") String mergeId,
            @RequestBody JsonNode body,
            HttpServletRequest request) {
        if (!(request.getAttribute(AuthenticatedSession.class.getName())
                instanceof AuthenticatedSession session))
            throw new ApiFailure(UNAUTHENTICATED, "需要登录");
        if (!session.account().roles().contains(Role.admin))
            throw new ApiFailure(FORBIDDEN, "仅管理员可撤销合并");
        if (!ApiFilter.uuid(mergeId)) throw invalid();
        if (!body.isObject()
                || body.size() != 2
                || !body.propertyNames().containsAll(List.of("expected_version", "reason")))
            throw invalid();
        JsonNode versionNode = body.get("expected_version");
        if (!versionNode.isIntegralNumber()
                || !versionNode.canConvertToLong()
                || versionNode.asLong() < 1) throw invalid();
        JsonNode reasonNode = body.get("reason");
        if (!reasonNode.isString()) throw invalid();
        String reason = reasonNode.asString();
        if (reason.codePoints().allMatch(c -> Character.isWhitespace(c) || Character.isSpaceChar(c))
                || reason.codePointCount(0, reason.length()) > 2000
                || reason.indexOf(0) >= 0
                || !StandardCharsets.UTF_8.newEncoder().canEncode(reason)) throw invalid();
        String key = request.getHeader("Idempotency-Key");
        if (!ApiFilter.uuid(key)) throw invalid();
        var reviewer =
                new Reviewer(
                        (RequestContext) request.getAttribute(RequestContext.class.getName()),
                        session.id());
        return decisions.undoMerge(
                reviewer,
                UUID.fromString(key),
                fingerprints.json(body),
                UUID.fromString(mergeId),
                versionNode.asLong(),
                reason);
    }

    private static ApiFailure invalid() {
        return new ApiFailure(INVALID_INPUT, "撤销合并参数无效");
    }
}
