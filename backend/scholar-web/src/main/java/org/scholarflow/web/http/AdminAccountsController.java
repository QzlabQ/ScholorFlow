package org.scholarflow.web.http;

import static org.scholarflow.common.api.ApplicationError.Code.CONFLICT;
import static org.scholarflow.common.api.ApplicationError.Code.FORBIDDEN;
import static org.scholarflow.common.api.ApplicationError.Code.INVALID_INPUT;
import static org.scholarflow.common.api.ApplicationError.Code.NOT_FOUND;
import static org.scholarflow.common.api.ApplicationError.Code.UNAUTHENTICATED;

import jakarta.servlet.http.HttpServletRequest;
import java.util.EnumSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import org.scholarflow.auth.api.Account;
import org.scholarflow.auth.api.AccountDetails;
import org.scholarflow.auth.api.AccountPage;
import org.scholarflow.auth.api.AdminAccountDraft;
import org.scholarflow.auth.api.AdminAccountException;
import org.scholarflow.auth.api.AdminAccounts;
import org.scholarflow.auth.api.AuthenticatedSession;
import org.scholarflow.common.api.RequestContext;
import org.scholarflow.web.application.RequestFingerprint;
import org.scholarflow.web.application.WriteReceipts;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PatchMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.JsonNodeFactory;
import tools.jackson.databind.node.ObjectNode;

@RestController
final class AdminAccountsController {
    private static final Set<String> LIST_PARAMS = Set.of("page", "page_size", "q", "enabled");
    private static final Set<String> CREATE_KEYS =
            Set.of("login_name", "password", "display_name", "email", "institution_name", "roles");
    private static final Set<String> ACCESS_KEYS = Set.of("roles", "enabled", "expected_version");
    private static final Set<String> RESET_KEYS = Set.of("new_password", "expected_version");

    private final AdminAccounts adminAccounts;
    private final WriteReceipts receipts;
    private final RequestFingerprint fingerprints;

    AdminAccountsController(
            AdminAccounts adminAccounts, WriteReceipts receipts, RequestFingerprint fingerprints) {
        this.adminAccounts = adminAccounts;
        this.receipts = receipts;
        this.fingerprints = fingerprints;
    }

    @GetMapping("/api/v1/admin/accounts")
    Map<String, Object> listAccounts(HttpServletRequest request) {
        requireAdmin(request);
        if (!LIST_PARAMS.containsAll(request.getParameterMap().keySet())) {
            throw invalid("查询参数无效");
        }
        String query = single(request, "q");
        Boolean enabled = parseBooleanParam(single(request, "enabled"));
        int page = parseIntParam(single(request, "page"), 1, 1, Integer.MAX_VALUE);
        int pageSize = parseIntParam(single(request, "page_size"), 20, 1, 100);
        try {
            AccountPage result =
                    adminAccounts.list(requestContext(request), query, enabled, page, pageSize);
            Map<String, Object> body = new LinkedHashMap<>();
            body.put(
                    "items",
                    result.items().stream().map(AdminAccountsController::accountBody).toList());
            body.put("page", result.page());
            body.put("page_size", result.pageSize());
            body.put("total", result.total());
            return body;
        } catch (AdminAccountException error) {
            throw mapError(error);
        }
    }

    @GetMapping("/api/v1/admin/accounts/{account_id}")
    Map<String, Object> getAccount(
            @PathVariable("account_id") String rawId, HttpServletRequest request) {
        requireAdmin(request);
        UUID accountId = parseUuid(rawId);
        try {
            AccountDetails account = adminAccounts.get(requestContext(request), accountId);
            return Map.of("account", accountBody(account));
        } catch (AdminAccountException error) {
            throw mapError(error);
        }
    }

    @PostMapping("/api/v1/admin/accounts")
    ResponseEntity<Map<String, Object>> createAccount(
            @RequestBody JsonNode body, HttpServletRequest request) {
        requireAdmin(request);
        requireExactObject(body, CREATE_KEYS);
        String loginName = requireString(body, "login_name");
        String password = requireString(body, "password");
        String displayName = optionalString(body, "display_name");
        String email = optionalString(body, "email");
        String institutionName = optionalString(body, "institution_name");
        Set<Account.Role> roles = parseRoles(body.get("roles"), true);

        ObjectNode canonical =
                JsonNodeFactory.instance
                        .objectNode()
                        .put("login_name", loginName.strip().toLowerCase(Locale.ROOT))
                        .put("password", password);
        if (displayName != null) canonical.put("display_name", displayName);
        if (email != null) canonical.put("email", email);
        if (institutionName != null) canonical.put("institution_name", institutionName);
        canonical.set("roles", roleArray(roles));

        RequestContext context = requestContext(request);
        var writeRequest =
                new WriteReceipts.Request(
                        context.requestId(),
                        idempotencyKey(request),
                        "createAccount",
                        "POST",
                        "/api/v1/admin/accounts",
                        null);
        var draft =
                new AdminAccountDraft(
                        loginName, password, displayName, email, institutionName, roles);
        var outcome =
                receipts.execute(
                        writeRequest,
                        fingerprints.json(canonical),
                        () -> new WriteReceipts.Account(requireAdmin(request).account().id()),
                        () -> {
                            throw new IllegalStateException("Unused version check");
                        },
                        ignored -> {
                            try {
                                AccountDetails created = adminAccounts.create(context, draft);
                                return new WriteReceipts.Result(201, created.id());
                            } catch (AdminAccountException error) {
                                throw mapError(error);
                            }
                        });
        AccountDetails saved = loadAccount(context, outcome.result().reference());
        return ResponseEntity.status(201)
                .header("Location", "/api/v1/admin/accounts/" + saved.id())
                .body(Map.of("account", accountBody(saved)));
    }

    @PatchMapping("/api/v1/admin/accounts/{account_id}")
    Map<String, Object> updateAccess(
            @PathVariable("account_id") String rawId,
            @RequestBody JsonNode body,
            HttpServletRequest request) {
        requireAdmin(request);
        UUID accountId = parseUuid(rawId);
        requireExactObject(body, ACCESS_KEYS);
        long expectedVersion = requirePositiveLong(body, "expected_version");
        Set<Account.Role> roles = body.has("roles") ? parseRoles(body.get("roles"), true) : null;
        Boolean enabled = body.has("enabled") ? requireBoolean(body, "enabled") : null;
        if (roles == null && enabled == null) {
            throw invalid("必须至少指定角色或启用状态");
        }

        ObjectNode canonical =
                JsonNodeFactory.instance.objectNode().put("expected_version", expectedVersion);
        if (roles != null) canonical.set("roles", roleArray(roles));
        if (enabled != null) canonical.put("enabled", enabled);

        RequestContext context = requestContext(request);
        var writeRequest =
                new WriteReceipts.Request(
                        context.requestId(),
                        idempotencyKey(request),
                        "updateAccess",
                        "PATCH",
                        "/api/v1/admin/accounts/" + accountId,
                        null);
        var outcome =
                receipts.execute(
                        writeRequest,
                        fingerprints.json(canonical),
                        () -> new WriteReceipts.Account(requireAdmin(request).account().id()),
                        () -> {
                            throw new IllegalStateException("Unused version check");
                        },
                        ignored -> {
                            try {
                                AccountDetails updated =
                                        adminAccounts.updateAccess(
                                                context,
                                                accountId,
                                                expectedVersion,
                                                roles,
                                                enabled);
                                return new WriteReceipts.Result(200, updated.id());
                            } catch (AdminAccountException error) {
                                throw mapError(error);
                            }
                        });
        return Map.of("account", accountBody(loadAccount(context, outcome.result().reference())));
    }

    @PutMapping("/api/v1/admin/accounts/{account_id}/password")
    Map<String, Object> resetPassword(
            @PathVariable("account_id") String rawId,
            @RequestBody JsonNode body,
            HttpServletRequest request) {
        requireAdmin(request);
        UUID accountId = parseUuid(rawId);
        requireExactObject(body, RESET_KEYS);
        String newPassword = requireString(body, "new_password");
        long expectedVersion = requirePositiveLong(body, "expected_version");

        ObjectNode canonical =
                JsonNodeFactory.instance
                        .objectNode()
                        .put("new_password", newPassword)
                        .put("expected_version", expectedVersion);

        RequestContext context = requestContext(request);
        var writeRequest =
                new WriteReceipts.Request(
                        context.requestId(),
                        idempotencyKey(request),
                        "resetPassword",
                        "PUT",
                        "/api/v1/admin/accounts/" + accountId + "/password",
                        null);
        var outcome =
                receipts.execute(
                        writeRequest,
                        fingerprints.json(canonical),
                        () -> new WriteReceipts.Account(requireAdmin(request).account().id()),
                        () -> {
                            throw new IllegalStateException("Unused version check");
                        },
                        ignored -> {
                            try {
                                AccountDetails updated =
                                        adminAccounts.resetPassword(
                                                context, accountId, expectedVersion, newPassword);
                                return new WriteReceipts.Result(
                                        200, updated.id() + ":" + updated.version());
                            } catch (AdminAccountException error) {
                                throw mapError(error);
                            }
                        });
        return parseChangeReceipt(outcome.result().reference());
    }

    private AccountDetails loadAccount(RequestContext context, String reference) {
        UUID accountId = parseUuid(reference);
        try {
            return adminAccounts.get(context, accountId);
        } catch (AdminAccountException error) {
            throw mapError(error);
        }
    }

    private static Map<String, Object> parseChangeReceipt(String reference) {
        int sep = reference.indexOf(':');
        if (sep < 0) {
            throw new ApiFailure(CONFLICT, "回执引用不可用，请重新查询账号");
        }
        UUID accountId = parseUuid(reference.substring(0, sep));
        try {
            long version = Long.parseLong(reference.substring(sep + 1));
            if (version < 1) {
                throw new ApiFailure(CONFLICT, "回执引用不可用，请重新查询账号");
            }
            Map<String, Object> body = new LinkedHashMap<>();
            body.put("account_id", accountId);
            body.put("version", version);
            return body;
        } catch (NumberFormatException error) {
            throw new ApiFailure(CONFLICT, "回执引用不可用，请重新查询账号");
        }
    }

    private static Map<String, Object> accountBody(AccountDetails account) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("account_id", account.id());
        body.put("login_name", account.loginName());
        body.put("roles", account.roles().stream().map(Enum::name).sorted().toList());
        if (account.managedPortalId() != null) {
            body.put("managed_portal_id", account.managedPortalId());
        }
        body.put("display_name", account.displayName());
        if (account.email() != null) {
            body.put("email", account.email());
        }
        if (account.institutionName() != null) {
            body.put("institution_name", account.institutionName());
        }
        body.put("enabled", account.enabled());
        body.put("version", account.version());
        return body;
    }

    private static ArrayNode roleArray(Set<Account.Role> roles) {
        ArrayNode array = JsonNodeFactory.instance.arrayNode();
        List<String> sorted = roles.stream().map(Enum::name).sorted().toList();
        for (String role : sorted) {
            array.add(role);
        }
        return array;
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

    private static String optionalString(JsonNode body, String field) {
        if (!body.has(field)) {
            return null;
        }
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

    private static long requirePositiveLong(JsonNode body, String field) {
        JsonNode node = body.get(field);
        if (node == null || !node.isIntegralNumber() || !node.canConvertToLong()) {
            throw invalid("请求参数无效");
        }
        long value = node.longValue();
        if (value < 1) {
            throw invalid("版本号必须大于或等于 1");
        }
        return value;
    }

    private static Set<Account.Role> parseRoles(JsonNode node, boolean required) {
        if (node == null) {
            if (required) throw invalid("必须指定至少一个角色");
            return null;
        }
        if (!node.isArray() || node.isEmpty()) {
            throw invalid("角色列表必须为非空数组");
        }
        EnumSet<Account.Role> roles = EnumSet.noneOf(Account.Role.class);
        for (JsonNode item : node) {
            if (!item.isString()) {
                throw invalid("角色名称无效");
            }
            Account.Role role;
            try {
                role = Account.Role.valueOf(item.asString());
            } catch (IllegalArgumentException error) {
                throw invalid("角色名称无效");
            }
            if (!roles.add(role)) {
                throw invalid("角色列表不能重复");
            }
        }
        return Set.copyOf(roles);
    }

    private static AuthenticatedSession requireAdmin(HttpServletRequest request) {
        Object value = request.getAttribute(AuthenticatedSession.class.getName());
        if (!(value instanceof AuthenticatedSession session)) {
            throw new ApiFailure(UNAUTHENTICATED, "需要登录");
        }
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

    private static Boolean parseBooleanParam(String value) {
        if (value == null) return null;
        if ("true".equals(value)) return true;
        if ("false".equals(value)) return false;
        throw invalid("enabled 参数必须为 true 或 false");
    }

    private static int parseIntParam(String raw, int defaultValue, int min, int max) {
        if (raw == null) return defaultValue;
        try {
            int value = Integer.parseInt(raw);
            if (value < min || value > max) throw invalid("分页参数超出范围");
            return value;
        } catch (NumberFormatException error) {
            throw invalid("分页参数无效");
        }
    }

    private static ApiFailure mapError(AdminAccountException error) {
        return switch (error.kind()) {
            case INVALID_INPUT -> new ApiFailure(INVALID_INPUT, error.getMessage());
            case FORBIDDEN -> new ApiFailure(FORBIDDEN, error.getMessage());
            case NOT_FOUND -> new ApiFailure(NOT_FOUND, error.getMessage());
            case CONFLICT -> new ApiFailure(CONFLICT, error.getMessage());
        };
    }

    private static ApiFailure invalid(String message) {
        return new ApiFailure(INVALID_INPUT, message);
    }
}
