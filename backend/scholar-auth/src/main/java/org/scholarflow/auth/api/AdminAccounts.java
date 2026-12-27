package org.scholarflow.auth.api;

import java.util.Set;
import java.util.UUID;
import org.scholarflow.common.api.RequestContext;

/** 后台管理员账号与角色管理入口。写入均在事务内核实管理员权限并记录操作日志。 */
public interface AdminAccounts {
    AccountPage list(RequestContext context, String query, Boolean enabled, int page, int pageSize);

    AccountDetails get(RequestContext context, UUID accountId);

    AccountDetails create(RequestContext context, AdminAccountDraft draft);

    AccountDetails updateAccess(
            RequestContext context,
            UUID accountId,
            long expectedVersion,
            Set<Account.Role> roles,
            Boolean enabled);

    AccountDetails resetPassword(
            RequestContext context, UUID accountId, long expectedVersion, String newPassword);
}
