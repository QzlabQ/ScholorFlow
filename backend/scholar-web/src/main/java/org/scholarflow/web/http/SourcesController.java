package org.scholarflow.web.http;

import static org.scholarflow.common.api.ApplicationError.Code.CONFLICT;
import static org.scholarflow.common.api.ApplicationError.Code.FORBIDDEN;
import static org.scholarflow.common.api.ApplicationError.Code.INVALID_INPUT;
import static org.scholarflow.common.api.ApplicationError.Code.NOT_FOUND;
import static org.scholarflow.common.api.ApplicationError.Code.PAYLOAD_TOO_LARGE;
import static org.scholarflow.common.api.ApplicationError.Code.UNAUTHENTICATED;
import static org.scholarflow.common.api.ApplicationError.Code.UNSUPPORTED_MEDIA_TYPE;

import jakarta.servlet.http.HttpServletRequest;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeParseException;
import java.time.format.ResolverStyle;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.regex.Pattern;
import org.scholarflow.auth.api.Account;
import org.scholarflow.auth.api.AuthenticatedSession;
import org.scholarflow.collection.api.SourceConfig;
import org.scholarflow.collection.api.SourceDraft;
import org.scholarflow.collection.api.SourceException;
import org.scholarflow.collection.api.SourcePage;
import org.scholarflow.collection.api.Sources;
import org.scholarflow.common.api.RequestContext;
import org.scholarflow.web.application.RequestFingerprint;
import org.scholarflow.web.application.WriteReceipts;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;
import tools.jackson.databind.JsonNode;

@RestController
final class SourcesController {
    private static final Pattern RFC3339_DATE_TIME =
            Pattern.compile(
                    "^\\d{4}-\\d{2}-\\d{2}T\\d{2}:\\d{2}:\\d{2}(?:\\.\\d{1,9})?(?:Z|[+-]\\d{2}:\\d{2})$");
    private static final DateTimeFormatter STRICT_DATE_TIME =
            DateTimeFormatter.ofPattern(
                            "uuuu-MM-dd'T'HH:mm:ss[.[SSSSSSSSS][SSSSSSSS][SSSSSSS][SSSSSS][SSSSS][SSSS][SSS][SS][S]]XXX")
                    .withResolverStyle(ResolverStyle.STRICT);
    private static final Set<String> LIST_PARAMS = Set.of("enabled", "page", "page_size");
    private static final Set<String> NEW_SOURCE_KEYS =
            Set.of(
                    "source_name",
                    "endpoint",
                    "license_note",
                    "enabled",
                    "min_interval_ms",
                    "verified_at");
    private static final Set<String> EDIT_SOURCE_KEYS =
            Set.of(
                    "expected_config_version",
                    "source_name",
                    "endpoint",
                    "license_note",
                    "enabled",
                    "min_interval_ms",
                    "verified_at");

    private final Sources sources;
    private final WriteReceipts receipts;
    private final RequestFingerprint fingerprints;

    SourcesController(Sources sources, WriteReceipts receipts, RequestFingerprint fingerprints) {
        this.sources = sources;
        this.receipts = receipts;
        this.fingerprints = fingerprints;
    }

    @GetMapping("/api/v1/sources")
    Map<String, Object> sources(HttpServletRequest request) {
        requireReader(request);
        if (!LIST_PARAMS.containsAll(request.getParameterMap().keySet())) {
            throw invalid("查询参数无效");
        }
        Boolean enabled = parseBoolean(single(request, "enabled"));
        int page = parseInt(single(request, "page"), 1, 1, Integer.MAX_VALUE);
        int pageSize = parseInt(single(request, "page_size"), 20, 1, 100);
        SourcePage result = sources.list(enabled, page, pageSize);
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("items", result.items().stream().map(SourcesController::sourceBody).toList());
        body.put("total", result.total());
        body.put("page", result.page());
        body.put("page_size", result.pageSize());
        body.put("has_next", result.hasNext());
        return body;
    }

    @GetMapping("/api/v1/sources/{source_id}")
    Map<String, Object> getSource(
            @PathVariable("source_id") String rawId, HttpServletRequest request) {
        requireReader(request);
        UUID sourceId = parseUuid(rawId);
        SourceConfig source =
                sources.get(sourceId).orElseThrow(() -> new ApiFailure(NOT_FOUND, "来源不存在"));
        return Map.of("source", sourceBody(source));
    }

    @PostMapping("/api/v1/sources")
    ResponseEntity<Map<String, Object>> addSource(
            @RequestBody JsonNode body, HttpServletRequest request) {
        requireAdmin(request);
        requireExactObject(body, NEW_SOURCE_KEYS);
        SourceDraft draft = parseDraft(body);
        RequestContext context = requestContext(request);
        var writeRequest =
                new WriteReceipts.Request(
                        context.requestId(),
                        idempotencyKey(request),
                        "addSource",
                        "POST",
                        "/api/v1/sources",
                        null);
        var outcome =
                receipts.execute(
                        writeRequest,
                        fingerprints.json(body),
                        () -> new WriteReceipts.Account(requireAdmin(request).account().id()),
                        () -> {
                            throw new IllegalStateException("Unused version check");
                        },
                        ignored -> {
                            try {
                                SourceConfig created = sources.add(context, draft);
                                return new WriteReceipts.Result(
                                        201, created.sourceId() + ":" + created.configVersion());
                            } catch (SourceException error) {
                                throw mapError(error);
                            }
                        });
        SourceConfig saved = loadReceipt(outcome.result().reference());
        return ResponseEntity.status(201)
                .header("Location", "/api/v1/sources/" + saved.sourceId())
                .body(Map.of("source", sourceBody(saved)));
    }

    @PutMapping("/api/v1/sources/{source_id}")
    Map<String, Object> replaceSource(
            @PathVariable("source_id") String rawId,
            @RequestBody JsonNode body,
            HttpServletRequest request) {
        requireAdmin(request);
        UUID sourceId = parseUuid(rawId);
        requireExactObject(body, EDIT_SOURCE_KEYS);
        String expectedVersion = requireString(body, "expected_config_version");
        SourceDraft draft = parseDraft(body);
        RequestContext context = requestContext(request);
        var writeRequest =
                new WriteReceipts.Request(
                        context.requestId(),
                        idempotencyKey(request),
                        "replaceSource",
                        "PUT",
                        "/api/v1/sources/" + sourceId,
                        null);
        var outcome =
                receipts.execute(
                        writeRequest,
                        fingerprints.json(body),
                        () -> new WriteReceipts.Account(requireAdmin(request).account().id()),
                        () -> {
                            throw new IllegalStateException("Unused version check");
                        },
                        ignored -> {
                            try {
                                SourceConfig updated =
                                        sources.replace(context, sourceId, expectedVersion, draft);
                                return new WriteReceipts.Result(
                                        200, updated.sourceId() + ":" + updated.configVersion());
                            } catch (SourceException error) {
                                throw mapError(error);
                            }
                        });
        return Map.of("source", sourceBody(loadReceipt(outcome.result().reference())));
    }

    private SourceConfig loadReceipt(String reference) {
        int sep = reference.indexOf(':');
        if (sep < 0) throw new ApiFailure(CONFLICT, "回执引用不可用，请重新查询来源");
        UUID sourceId = parseUuid(reference.substring(0, sep));
        String version = reference.substring(sep + 1);
        return sources.getVersion(sourceId, version)
                .orElseThrow(() -> new ApiFailure(NOT_FOUND, "来源配置不存在"));
    }

    private static Map<String, Object> sourceBody(SourceConfig source) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("source_id", source.sourceId());
        body.put("config_version", source.configVersion());
        body.put("source_name", source.sourceName());
        body.put("endpoint", source.endpoint());
        body.put("license_note", source.licenseNote());
        body.put("enabled", source.enabled());
        body.put("min_interval_ms", source.minIntervalMs());
        if (source.verifiedAt() != null) {
            body.put("verified_at", source.verifiedAt());
        }
        return body;
    }

    private static SourceDraft parseDraft(JsonNode body) {
        String sourceName = requireString(body, "source_name");
        String endpoint = requireString(body, "endpoint");
        String licenseNote = requireString(body, "license_note");
        boolean enabled = requireBoolean(body, "enabled");
        int minIntervalMs = requireInt(body, "min_interval_ms");
        Instant verifiedAt = parseOptionalDateTime(body, "verified_at");
        if (enabled && verifiedAt == null) {
            throw invalid("启用来源时必须填写许可核验时间");
        }
        return new SourceDraft(
                sourceName, endpoint, licenseNote, enabled, minIntervalMs, verifiedAt);
    }

    private static void requireExactObject(JsonNode body, Set<String> allowedKeys) {
        if (body == null || !body.isObject()) {
            throw invalid("请求正文必须为对象");
        }
        for (String name : body.propertyNames()) {
            if (!allowedKeys.contains(name)) {
                throw invalid("请求包含未定义的参数");
            }
        }
    }

    private static String requireString(JsonNode body, String field) {
        JsonNode node = body.get(field);
        if (node == null || !node.isString()) {
            throw invalid("请求参数无效");
        }
        return node.asString();
    }

    private static boolean requireBoolean(JsonNode body, String field) {
        JsonNode node = body.get(field);
        if (node == null || !node.isBoolean()) {
            throw invalid("请求参数无效");
        }
        return node.booleanValue();
    }

    private static int requireInt(JsonNode body, String field) {
        JsonNode node = body.get(field);
        if (node == null || !node.isIntegralNumber() || !node.canConvertToInt()) {
            throw invalid("请求参数无效");
        }
        return node.intValue();
    }

    private static Instant parseOptionalDateTime(JsonNode body, String field) {
        JsonNode node = body.get(field);
        if (node == null) return null;
        if (!node.isString()) {
            throw invalid("许可核验时间格式无效");
        }
        String raw = node.asString();
        if (!RFC3339_DATE_TIME.matcher(raw).matches()) {
            throw invalid("许可核验时间格式无效");
        }
        try {
            return OffsetDateTime.parse(raw, STRICT_DATE_TIME).toInstant();
        } catch (DateTimeParseException error) {
            throw invalid("许可核验时间格式无效");
        }
    }

    private static AuthenticatedSession requireSession(HttpServletRequest request) {
        Object value = request.getAttribute(AuthenticatedSession.class.getName());
        if (value instanceof AuthenticatedSession session) return session;
        throw new ApiFailure(UNAUTHENTICATED, "需要登录");
    }

    private static AuthenticatedSession requireReader(HttpServletRequest request) {
        AuthenticatedSession session = requireSession(request);
        Set<Account.Role> roles = session.account().roles();
        if (!roles.contains(Account.Role.collector) && !roles.contains(Account.Role.admin)) {
            throw new ApiFailure(FORBIDDEN, "无权查看来源配置");
        }
        return session;
    }

    private static AuthenticatedSession requireAdmin(HttpServletRequest request) {
        AuthenticatedSession session = requireSession(request);
        if (!session.account().roles().contains(Account.Role.admin)) {
            throw new ApiFailure(FORBIDDEN, "需要管理员权限");
        }
        return session;
    }

    private static RequestContext requestContext(HttpServletRequest request) {
        return (RequestContext) request.getAttribute(RequestContext.class.getName());
    }

    private static UUID idempotencyKey(HttpServletRequest request) {
        return parseUuid(request.getHeader("Idempotency-Key"));
    }

    private static UUID parseUuid(String raw) {
        if (!ApiFilter.uuid(raw)) throw invalid("编号格式无效");
        return UUID.fromString(raw);
    }

    private static String single(HttpServletRequest request, String name) {
        String[] values = request.getParameterValues(name);
        if (values == null) return null;
        if (values.length != 1) throw invalid("查询参数重复");
        return values[0];
    }

    private static Boolean parseBoolean(String value) {
        if (value == null) return null;
        if ("true".equals(value)) return true;
        if ("false".equals(value)) return false;
        throw invalid("enabled 参数必须为 true 或 false");
    }

    private static int parseInt(String raw, int defaultValue, int min, int max) {
        if (raw == null) return defaultValue;
        try {
            int value = Integer.parseInt(raw);
            if (value < min || value > max) throw invalid("分页参数超出范围");
            return value;
        } catch (NumberFormatException error) {
            throw invalid("分页参数无效");
        }
    }

    private static ApiFailure mapError(SourceException error) {
        return switch (error.kind()) {
            case INVALID_INPUT -> new ApiFailure(INVALID_INPUT, error.getMessage());
            case PAYLOAD_TOO_LARGE -> new ApiFailure(PAYLOAD_TOO_LARGE, error.getMessage());
            case UNSUPPORTED_MEDIA_TYPE ->
                    new ApiFailure(UNSUPPORTED_MEDIA_TYPE, error.getMessage());
            case NOT_FOUND -> new ApiFailure(NOT_FOUND, error.getMessage());
            case CONFLICT -> new ApiFailure(CONFLICT, error.getMessage());
        };
    }

    private static ApiFailure invalid(String message) {
        return new ApiFailure(INVALID_INPUT, message);
    }
}
