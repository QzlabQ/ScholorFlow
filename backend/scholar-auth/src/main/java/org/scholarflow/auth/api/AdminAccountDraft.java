package org.scholarflow.auth.api;

import java.util.Set;

/** 管理员创建账号时的输入；日志中禁止输出密码与联系信息。 */
public record AdminAccountDraft(
        String loginName,
        String password,
        String displayName,
        String email,
        String institutionName,
        Set<Account.Role> roles) {
    public AdminAccountDraft {
        roles = roles == null ? Set.of() : Set.copyOf(roles);
    }

    @Override
    public String toString() {
        return "AdminAccountDraft[redacted]";
    }
}
