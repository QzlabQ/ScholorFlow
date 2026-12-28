package org.scholarflow.web.http;

import static org.scholarflow.common.api.ApplicationError.Code.FORBIDDEN;
import static org.scholarflow.common.api.ApplicationError.Code.INVALID_INPUT;
import static org.scholarflow.common.api.ApplicationError.Code.NOT_FOUND;
import static org.scholarflow.common.api.ApplicationError.Code.UNAUTHENTICATED;

import jakarta.servlet.http.HttpServletRequest;
import java.net.URI;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import org.scholarflow.auth.api.Account;
import org.scholarflow.auth.api.AuthenticatedSession;
import org.scholarflow.common.api.RequestContext;
import org.scholarflow.web.application.CorrectionDecisions;
import org.scholarflow.web.application.CorrectionDecisions.Call;
import org.scholarflow.web.application.CorrectionDecisions.Decision;
import org.scholarflow.web.application.CorrectionService;
import org.scholarflow.web.application.CorrectionStore;
import org.scholarflow.web.application.RequestFingerprint;
import org.scholarflow.web.application.RevisionStore.Revision;
import org.scholarflow.web.application.WriteReceipts;
import org.scholarflow.web.security.CsrfTokens;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RestController;
import tools.jackson.databind.JsonNode;

@RestController
final class CorrectionsController {
    private static final Set<String> BODY_KEYS =
            Set.of(
                    "target_type",
                    "target_id",
                    "expected_version",
                    "issue_type",
                    "reason",
                    "evidence_url");
    private static final Set<String> TARGET_TYPES =
            Set.of("achievement", "scholar", "institution", "portal", "contribution");
    private static final Set<String> ISSUE_TYPES =
            Set.of("metadata", "authorship", "affiliation", "privacy", "ownership", "other");
    private static final Set<String> STATES =
            Set.of("submitted", "processing", "accepted", "rejected");
    private static final Set<String> LIST_PARAMS =
            Set.of("reporter_only", "state", "page", "page_size");

    private final CorrectionService corrections;
    private final CorrectionDecisions decisions;
    private final RequestFingerprint fingerprints;
    private final CsrfTokens csrfTokens;

    CorrectionsController(
            CorrectionService corrections,
            RequestFingerprint fingerprints,
            CsrfTokens csrfTokens,
            CorrectionDecisions decisions) {
        this.decisions = decisions;
        this.corrections = corrections;
        this.fingerprints = fingerprints;
        this.csrfTokens = csrfTokens;
    }

    @PostMapping("/api/v1/corrections")
    ResponseEntity<Map<String, Object>> reportIssue(
            @RequestBody JsonNode body,
            @RequestHeader("Idempotency-Key") String rawKey,
            HttpServletRequest request) {
        requireExactObject(body, BODY_KEYS);
        String targetType = requireEnum(body, "target_type", TARGET_TYPES);
        UUID targetId = parseUuid(requireString(body, "target_id"));
        long expectedVersion = requirePositiveLong(body, "expected_version");
        String issueType = requireEnum(body, "issue_type", ISSUE_TYPES);
        String reason = requireString(body, "reason");
        if (reason.isBlank()
                || reason.indexOf('\0') >= 0
                || reason.codePointCount(0, reason.length()) > 2000) {
            throw invalid("reason 参数无效");
        }
        String evidenceUrl = requireEvidenceUrl(body);
        AuthenticatedSession session = optionalSession(request);
        if ("ownership".equals(issueType) && session == null) {
            throw new ApiFailure(UNAUTHENTICATED, "门户归属申诉需要登录");
        }
        var principal = principal(request, session);
        var context = requestContext(request);
        var write =
                new WriteReceipts.Request(
                        context.requestId(),
                        parseUuid(rawKey),
                        "reportIssue",
                        "POST",
                        "/api/v1/corrections",
                        expectedVersion);
        var submitted =
                corrections.submit(
                        write,
                        principal,
                        fingerprints.json(body),
                        new CorrectionService.Draft(
                                targetType,
                                targetId,
                                expectedVersion,
                                issueType,
                                reason,
                                evidenceUrl));
        String location = "/api/v1/receipts/" + submitted.receiptNo();
        return ResponseEntity.status(201)
                .header("Location", location)
                .header("Receipt-Token", submitted.receiptToken())
                .body(
                        Map.of(
                                "request_id", context.requestId(),
                                "schema_version", "1.0",
                                "receipt_no", submitted.receiptNo(),
                                "state", submitted.state()));
    }

    @PostMapping("/api/v1/corrections/{correction_id}/revisions")
    ResponseEntity<Map<String, Object>> prepareResolution(
            @PathVariable("correction_id") String rawId,
            @RequestBody JsonNode body,
            HttpServletRequest request) {
        var call = adminCall(rawId, body, request);
        requireExactObject(body, Set.of("expected_version", "changes", "reason"));
        var changes = body.get("changes");
        if (!changes.isArray() || changes.isEmpty() || changes.size() > 20)
            throw invalid("请提交 1 至 20 项修订");
        for (var change : changes) {
            requireExactObject(change, Set.of("property", "new_value", "evidence_url"));
            requireString(change, "property");
            if (!change.get("new_value").isNull()) checkedText(change, "new_value", 500);
            requireEvidenceUrl(change);
        }
        Revision revision = decisions.prepare(call, changes, checkedText(body, "reason", 2000));
        return ResponseEntity.created(
                        URI.create(
                                "/api/v1/corrections/"
                                        + call.id()
                                        + "/revisions/"
                                        + revision.ref()))
                .body(summary(revision));
    }

    @GetMapping("/api/v1/corrections/{correction_id}/revisions/{resolution_ref}")
    Map<String, Object> getRevision(
            @PathVariable("correction_id") String rawId,
            @PathVariable("resolution_ref") String rawRef,
            HttpServletRequest request) {
        administrator(request);
        Revision revision = decisions.get(parseUuid(rawId), parseUuid(rawRef));
        return Map.of(
                "revision",
                summary(revision),
                "proposed",
                Map.of(
                        "expected_version",
                        revision.version(),
                        "changes",
                        revision.changes(),
                        "reason",
                        revision.reason()));
    }

    private static Map<String, Object> summary(Revision revision) {
        return Map.of(
                "resolution_ref",
                revision.ref(),
                "correction_id",
                revision.correction(),
                "expected_version",
                revision.version(),
                "created_at",
                revision.created());
    }

    @PostMapping("/api/v1/corrections/{correction_id}/decisions")
    Map<String, Object> handleIssue(
            @PathVariable("correction_id") String rawId,
            @RequestBody JsonNode body,
            HttpServletRequest request) {
        var call = adminCall(rawId, body, request);
        String state = requireEnum(body, "expected_state", Set.of("submitted", "processing"));
        String decision =
                requireEnum(
                        body,
                        "decision",
                        state.equals("submitted")
                                ? Set.of("processing")
                                : Set.of("accepted", "rejected"));
        boolean accepted = decision.equals("accepted");
        requireExactObject(
                body,
                accepted
                        ? Set.of(
                                "expected_state",
                                "expected_version",
                                "decision",
                                "reason",
                                "resolution_ref")
                        : Set.of("expected_state", "expected_version", "decision", "reason"));
        var command =
                new Decision(
                        state,
                        decision,
                        checkedText(body, "reason", 2000),
                        accepted ? parseUuid(requireString(body, "resolution_ref")) : null);
        var result = decisions.handle(call, command);
        return detailBody(call.context().requestId(), result);
    }

    private static AuthenticatedSession administrator(HttpServletRequest request) {
        var session = requireSession(request);
        if (!isAdministrator(session)) throw new ApiFailure(FORBIDDEN, "需要管理员权限");
        if (!request.getParameterMap().isEmpty()) throw invalid("查询参数无效");
        return session;
    }

    private Call adminCall(String rawId, JsonNode body, HttpServletRequest request) {
        var session = administrator(request);
        return new Call(
                parseUuid(rawId),
                requestContext(request),
                session.account().id(),
                session.id(),
                parseUuid(request.getHeader("Idempotency-Key")),
                requirePositiveLong(body, "expected_version"),
                fingerprints.json(body));
    }

    private static String checkedText(JsonNode body, String field, int limit) {
        String value = requireString(body, field);
        if (value.isBlank()
                || value.indexOf('\0') >= 0
                || value.codePointCount(0, value.length()) > limit) throw invalid(field + " 参数无效");
        return value;
    }

    @GetMapping("/api/v1/receipts/{receipt_no}")
    Map<String, Object> receipt(
            @PathVariable("receipt_no") String rawReceiptNo,
            @RequestHeader("Receipt-Token") String token,
            HttpServletRequest request) {
        UUID receiptNo = parseUuid(rawReceiptNo);
        if (token.length() < 16 || token.length() > 512) throw invalid("回执凭据无效");
        var receipt =
                corrections
                        .receipt(receiptNo, token)
                        .orElseThrow(() -> new ApiFailure(NOT_FOUND, "回执不存在或凭据无效"));
        return receiptBody(requestContext(request).requestId(), receipt);
    }

    @GetMapping("/api/v1/corrections")
    Map<String, Object> corrections(HttpServletRequest request) {
        AuthenticatedSession session = requireSession(request);
        if (!LIST_PARAMS.containsAll(request.getParameterMap().keySet())) {
            throw invalid("查询参数无效");
        }
        boolean reporterOnly = parseBoolean(single(request, "reporter_only"), true);
        boolean administrator = isAdministrator(session);
        if (!reporterOnly && !administrator) throw new ApiFailure(FORBIDDEN, "需要管理员权限");
        String state = single(request, "state");
        if (state != null && !STATES.contains(state)) throw invalid("state 参数无效");
        int page = parseInt(single(request, "page"), 1, 1, Integer.MAX_VALUE);
        int pageSize = parseInt(single(request, "page_size"), 20, 1, 100);
        CorrectionStore.Page result =
                corrections.list(session.account().id(), reporterOnly, state, page, pageSize);
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("request_id", requestContext(request).requestId());
        body.put("schema_version", "1.0");
        body.put("items", result.items().stream().map(CorrectionsController::summaryBody).toList());
        body.put("total", result.total());
        body.put("page", result.page());
        body.put("page_size", result.pageSize());
        body.put("has_next", result.hasNext());
        return body;
    }

    @GetMapping("/api/v1/corrections/{correction_id}")
    Map<String, Object> getCorrection(
            @PathVariable("correction_id") String rawId, HttpServletRequest request) {
        AuthenticatedSession session = requireSession(request);
        UUID correctionId = parseUuid(rawId);
        var detail =
                corrections
                        .detail(correctionId, session.account().id(), isAdministrator(session))
                        .orElseThrow(() -> new ApiFailure(NOT_FOUND, "纠错记录不存在"));
        return detailBody(requestContext(request).requestId(), detail);
    }

    private WriteReceipts.Principal principal(
            HttpServletRequest request, AuthenticatedSession session) {
        if (session != null) return new WriteReceipts.Account(session.account().id());
        String guest = cookie(request, CsrfTokens.GUEST_COOKIE);
        try {
            return new WriteReceipts.Guest(csrfTokens.guestContextId(guest));
        } catch (IllegalArgumentException invalid) {
            throw new ApiFailure(FORBIDDEN, "请求来源或防伪校验失败");
        }
    }

    private static AuthenticatedSession optionalSession(HttpServletRequest request) {
        Object value = request.getAttribute(AuthenticatedSession.class.getName());
        return value instanceof AuthenticatedSession session ? session : null;
    }

    private static AuthenticatedSession requireSession(HttpServletRequest request) {
        AuthenticatedSession session = optionalSession(request);
        if (session == null) throw new ApiFailure(UNAUTHENTICATED, "需要登录");
        return session;
    }

    private static boolean isAdministrator(AuthenticatedSession session) {
        return session.account().roles().contains(Account.Role.admin);
    }

    private static Map<String, Object> receiptBody(
            UUID requestId, CorrectionStore.Receipt receipt) {
        return Map.of(
                "request_id",
                requestId,
                "schema_version",
                "1.0",
                "receipt_no",
                receipt.receiptNo(),
                "state",
                receipt.state());
    }

    private static Map<String, Object> summaryBody(CorrectionStore.Summary summary) {
        return Map.of(
                "correction_id", summary.correctionId(),
                "state", summary.state(),
                "target_id", summary.targetId(),
                "target_type", summary.targetType(),
                "expected_version", summary.expectedVersion(),
                "created_at", summary.createdAt(),
                "issue_type", summary.issueType(),
                "receipt_no", summary.receiptNo());
    }

    private static Map<String, Object> detailBody(UUID requestId, CorrectionStore.Detail detail) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("request_id", requestId);
        body.put("schema_version", "1.0");
        body.put("correction_id", detail.correctionId());
        body.put("state", detail.state());
        body.put("target_id", detail.targetId());
        body.put("target_type", detail.targetType());
        body.put("expected_version", detail.expectedVersion());
        body.put("created_at", detail.createdAt());
        body.put("issue_type", detail.issueType());
        body.put("reason", detail.reason());
        body.put("evidence_url", detail.evidenceUrl());
        if (detail.decisionReason() != null) body.put("decision_reason", detail.decisionReason());
        return body;
    }

    private static void requireExactObject(JsonNode body, Set<String> allowedKeys) {
        if (body == null || !body.isObject()) throw invalid("请求正文必须为对象");
        for (String key : body.propertyNames()) {
            if (!allowedKeys.contains(key)) throw invalid("请求包含未定义的参数");
        }
        if (!body.propertyNames().containsAll(allowedKeys)) throw invalid("请求参数不完整");
    }

    private static String requireString(JsonNode body, String field) {
        JsonNode value = body.get(field);
        if (value == null || !value.isString()) throw invalid("请求参数无效");
        return value.asString();
    }

    private static String requireEnum(JsonNode body, String field, Set<String> allowed) {
        String value = requireString(body, field);
        if (!allowed.contains(value)) throw invalid(field + " 参数无效");
        return value;
    }

    private static long requirePositiveLong(JsonNode body, String field) {
        JsonNode value = body.get(field);
        if (value == null || !value.isIntegralNumber() || !value.canConvertToLong()) {
            throw invalid(field + " 参数无效");
        }
        long number = value.asLong();
        if (number < 1) throw invalid(field + " 必须大于零");
        return number;
    }

    private static String requireEvidenceUrl(JsonNode body) {
        String value = requireString(body, "evidence_url");
        if (value.isBlank() || value.codePointCount(0, value.length()) > 2048) {
            throw invalid("evidence_url 参数无效");
        }
        try {
            if (!value.startsWith("https://") && !value.startsWith("http://")) {
                throw invalid("evidence_url 参数无效");
            }
            URI uri = URI.create(value);
            if (uri.getHost() == null
                    || !("https".equalsIgnoreCase(uri.getScheme())
                            || "http".equalsIgnoreCase(uri.getScheme()))) {
                throw invalid("evidence_url 参数无效");
            }
        } catch (IllegalArgumentException malformed) {
            throw invalid("evidence_url 参数无效");
        }
        return value;
    }

    private static UUID parseUuid(String raw) {
        if (!ApiFilter.uuid(raw)) throw invalid("编号格式无效");
        return UUID.fromString(raw);
    }

    private static int parseInt(String raw, int defaultValue, int min, int max) {
        if (raw == null) return defaultValue;
        try {
            int value = Integer.parseInt(raw);
            if (value < min || value > max) throw invalid("分页参数超出范围");
            return value;
        } catch (NumberFormatException malformed) {
            throw invalid("分页参数无效");
        }
    }

    private static boolean parseBoolean(String raw, boolean defaultValue) {
        if (raw == null) return defaultValue;
        if ("true".equals(raw)) return true;
        if ("false".equals(raw)) return false;
        throw invalid("reporter_only 参数无效");
    }

    private static String single(HttpServletRequest request, String name) {
        String[] values = request.getParameterValues(name);
        if (values == null) return null;
        if (values.length != 1) throw invalid("查询参数重复");
        return values[0];
    }

    private static RequestContext requestContext(HttpServletRequest request) {
        return (RequestContext) request.getAttribute(RequestContext.class.getName());
    }

    private static String cookie(HttpServletRequest request, String name) {
        if (request.getCookies() == null) return null;
        for (var cookie : request.getCookies()) {
            if (name.equals(cookie.getName())) return cookie.getValue();
        }
        return null;
    }

    private static ApiFailure invalid(String message) {
        return new ApiFailure(INVALID_INPUT, message);
    }
}
