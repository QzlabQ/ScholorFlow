package org.scholarflow.auth.api;

import java.util.Set;
import java.util.UUID;

/** 供管理员后台查看和办理的账号详情；不含凭据引用与密码验证值。 */
public record AccountDetails(
        UUID id,
        String loginName,
        Set<Account.Role> roles,
        UUID managedPortalId,
        String displayName,
        String email,
        String institutionName,
        boolean enabled,
        long version) {
    public AccountDetails {
        roles = Set.copyOf(roles);
    }

    @Override
    public String toString() {
        return "AccountDetails[id="
                + id
                + ", loginName="
                + loginName
                + ", enabled="
                + enabled
                + ", version="
                + version
                + "]";
    }
}
