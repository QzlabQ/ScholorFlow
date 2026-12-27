package org.scholarflow.auth.application;

import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.regex.Pattern;
import org.scholarflow.auth.api.Account;
import org.scholarflow.auth.api.AccountDetails;
import org.scholarflow.auth.api.AccountPage;
import org.scholarflow.auth.api.AdminAccountDraft;
import org.scholarflow.auth.api.AdminAccountException;
import org.scholarflow.auth.api.AdminAccountException.Kind;
import org.scholarflow.auth.api.AdminAccounts;
import org.scholarflow.auth.api.ResearcherProfile;
import org.scholarflow.auth.domain.LoginName;
import org.scholarflow.common.api.AuditTrail;
import org.scholarflow.common.api.Operator;
import org.scholarflow.common.api.RequestContext;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

/** 后台账号查看、创建、权限调整与密码重置服务。 */
public final class AdminAccountService implements AdminAccounts {
    private static final String OBJECT_TYPE = "user_account";
    private static final Pattern NON_BLANK_TEXT = Pattern.compile("(?sU)(?=.*\\S)[^\\x00]+");
    private static final Pattern EMAIL_PATTERN =
            Pattern.compile("^[^\\s@\\x00]+@[^\\s@\\x00]+\\.[^\\s@\\x00]+$");

    private final AdminAccountStore store;
    private final Passwords passwords;
    private final AuditTrail audit;
    private final TransactionTemplate transaction;

    public AdminAccountService(
            AdminAccountStore store,
            Passwords passwords,
            AuditTrail audit,
            TransactionTemplate transaction) {
        this.store = Objects.requireNonNull(store);
        this.passwords = Objects.requireNonNull(passwords);
        this.audit = Objects.requireNonNull(audit);
        this.transaction = Objects.requireNonNull(transaction);
        this.transaction.setIsolationLevel(TransactionDefinition.ISOLATION_READ_COMMITTED);
        this.transaction.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRED);
    }

    @Override
    public AccountPage list(
            RequestContext context, String query, Boolean enabled, int page, int pageSize) {
        UUID actor = requireHumanActor(context);
        if (!store.isActiveAdmin(actor)) {
            throw forbidden("需要管理员权限");
        }
        if (page < 1 || pageSize < 1 || pageSize > 100) {
            throw invalid("分页参数超出范围");
        }
        String normalized = normalizeQuery(query);
        return store.list(normalized, enabled, page, pageSize);
    }

    @Override
    public AccountDetails get(RequestContext context, UUID accountId) {
        UUID actor = requireHumanActor(context);
        if (!store.isActiveAdmin(actor)) {
            throw forbidden("需要管理员权限");
        }
        if (accountId == null) {
            throw invalid("账号编号无效");
        }
        return store.findById(accountId).orElseThrow(() -> notFound("账号不存在"));
    }

    @Override
    public AccountDetails create(RequestContext context, AdminAccountDraft draft) {
        UUID actor = requireHumanActor(context);
        if (!store.isActiveAdmin(actor)) {
            throw forbidden("需要管理员权限");
        }
        if (draft == null) {
            throw invalid("请求正文无效");
        }
        String loginName = normalizeLoginName(draft.loginName());
        validatePassword(draft.password());
        validateRoles(draft.roles());
        ResearcherProfile profile =
                validateProfile(draft.displayName(), draft.email(), draft.institutionName());
        String passwordHash = passwords.encode(draft.password());
        UUID id = UUID.randomUUID();
        String credentialRef = UUID.randomUUID().toString();
        return transaction.execute(
                status -> {
                    store.lockAccount(actor);
                    if (!store.isActiveAdmin(actor)) {
                        throw forbidden("需要管理员权限");
                    }
                    AccountDetails created =
                            store.insertAccount(
                                    id,
                                    loginName,
                                    credentialRef,
                                    passwordHash,
                                    profile,
                                    draft.roles());
                    audit.record(
                            new AuditTrail.Context(
                                    context, "admin_create_account", null, null, null),
                            new AuditTrail.Action(OBJECT_TYPE, created.id(), "account_created"));
                    return created;
                });
    }

    @Override
    public AccountDetails updateAccess(
            RequestContext context,
            UUID accountId,
            long expectedVersion,
            Set<Account.Role> roles,
            Boolean enabled) {
        UUID actor = requireHumanActor(context);
        if (accountId == null || expectedVersion < 1) {
            throw invalid("账号编号或版本无效");
        }
        if (roles == null && enabled == null) {
            throw invalid("必须至少指定角色或启用状态");
        }
        if (roles != null) {
            validateRoles(roles);
        }
        return transaction.execute(
                status -> {
                    // 使用事务级咨询锁串行化所有角色与启停变更，避免并发降权后无有效管理员。
                    store.lockAdminAccess();
                    lockInOrder(actor, accountId);
                    if (!store.isActiveAdmin(actor)) {
                        throw forbidden("需要管理员权限");
                    }
                    AdminAccountStore.LockedAccount locked =
                            store.findForUpdate(accountId).orElseThrow(() -> notFound("账号不存在"));
                    AccountDetails current = locked.details();
                    if (current.version() != expectedVersion) {
                        throw conflict("账号版本已变化，请重新读取后提交");
                    }
                    boolean rolesChanged = roles != null && !current.roles().equals(roles);
                    Set<Account.Role> nextRoles = roles == null ? current.roles() : roles;
                    boolean nextEnabled = enabled == null ? current.enabled() : enabled;
                    boolean wasActiveAdmin =
                            current.enabled() && current.roles().contains(Account.Role.admin);
                    boolean staysActiveAdmin =
                            nextEnabled && nextRoles.contains(Account.Role.admin);
                    if (wasActiveAdmin
                            && !staysActiveAdmin
                            && store.countOtherEnabledAdmins(accountId) == 0) {
                        throw conflict("至少保留一名启用的管理员");
                    }
                    AccountDetails updated =
                            store.updateAccess(accountId, nextRoles, rolesChanged, nextEnabled);
                    audit.record(
                            new AuditTrail.Context(
                                    context, "admin_update_access", null, null, null),
                            new AuditTrail.Action(
                                    OBJECT_TYPE, updated.id(), "account_access_updated"));
                    return updated;
                });
    }

    @Override
    public AccountDetails resetPassword(
            RequestContext context, UUID accountId, long expectedVersion, String newPassword) {
        UUID actor = requireHumanActor(context);
        if (!store.isActiveAdmin(actor)) {
            throw forbidden("需要管理员权限");
        }
        if (accountId == null || expectedVersion < 1) {
            throw invalid("账号编号或版本无效");
        }
        validatePassword(newPassword);
        String passwordHash = passwords.encode(newPassword);
        String newCredentialRef = UUID.randomUUID().toString();
        return transaction.execute(
                status -> {
                    lockInOrder(actor, accountId);
                    if (!store.isActiveAdmin(actor)) {
                        throw forbidden("需要管理员权限");
                    }
                    AdminAccountStore.LockedAccount locked =
                            store.findForUpdate(accountId).orElseThrow(() -> notFound("账号不存在"));
                    if (locked.details().version() != expectedVersion) {
                        throw conflict("账号版本已变化，请重新读取后提交");
                    }
                    AccountDetails updated =
                            store.replacePassword(
                                    accountId,
                                    locked.credentialRef(),
                                    newCredentialRef,
                                    passwordHash);
                    audit.record(
                            new AuditTrail.Context(
                                    context, "admin_reset_password", null, null, null),
                            new AuditTrail.Action(
                                    OBJECT_TYPE, updated.id(), "account_password_reset"));
                    return updated;
                });
    }

    private void lockInOrder(UUID first, UUID second) {
        int cmp = first.compareTo(second);
        if (cmp == 0) {
            store.lockAccount(first);
        } else if (cmp < 0) {
            store.lockAccount(first);
            store.lockAccount(second);
        } else {
            store.lockAccount(second);
            store.lockAccount(first);
        }
    }

    private static UUID requireHumanActor(RequestContext context) {
        if (context == null) {
            throw forbidden("需要管理员权限");
        }
        return context.operator()
                .filter(Operator.Human.class::isInstance)
                .map(Operator.Human.class::cast)
                .map(Operator.Human::id)
                .orElseThrow(() -> forbidden("需要管理员权限"));
    }

    private static String normalizeLoginName(String value) {
        try {
            return LoginName.forCreation(value);
        } catch (IllegalArgumentException error) {
            throw invalid("登录名格式无效");
        }
    }

    private static void validatePassword(String password) {
        int length = password == null ? 0 : password.codePointCount(0, password.length());
        if (length < 12 || length > 128 || password.indexOf('\0') >= 0) {
            throw invalid("密码长度须为 12 至 128 个字符且不能包含空字符");
        }
    }

    private static void validateRoles(Set<Account.Role> roles) {
        if (roles == null || roles.isEmpty()) {
            throw invalid("至少选择一个有效角色");
        }
    }

    private static ResearcherProfile validateProfile(
            String displayName, String email, String institutionName) {
        if (displayName != null && !validText(displayName, 80)) {
            throw invalid("显示名格式无效");
        }
        if (email != null && !validEmail(email)) {
            throw invalid("邮箱格式无效");
        }
        if (institutionName != null && !validText(institutionName, 200)) {
            throw invalid("单位名称格式无效");
        }
        return new ResearcherProfile(displayName, email, institutionName);
    }

    private static boolean validText(String value, int maxCodePoints) {
        int len = value.codePointCount(0, value.length());
        return len >= 1 && len <= maxCodePoints && NON_BLANK_TEXT.matcher(value).matches();
    }

    private static boolean validEmail(String value) {
        int len = value.codePointCount(0, value.length());
        return len >= 1 && len <= 254 && EMAIL_PATTERN.matcher(value).matches();
    }

    private static String normalizeQuery(String query) {
        if (query == null) {
            return null;
        }
        if (query.indexOf('\0') >= 0) {
            throw invalid("搜索词包含非法字符");
        }
        if (query.codePointCount(0, query.length()) > 200) {
            throw invalid("搜索词长度超出上限");
        }
        String collapsed = query.replaceAll("\\s+", " ").strip();
        return collapsed.isEmpty() ? null : collapsed;
    }

    private static AdminAccountException invalid(String message) {
        return new AdminAccountException(Kind.INVALID_INPUT, message);
    }

    private static AdminAccountException forbidden(String message) {
        return new AdminAccountException(Kind.FORBIDDEN, message);
    }

    private static AdminAccountException notFound(String message) {
        return new AdminAccountException(Kind.NOT_FOUND, message);
    }

    private static AdminAccountException conflict(String message) {
        return new AdminAccountException(Kind.CONFLICT, message);
    }
}
