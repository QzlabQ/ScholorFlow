package org.scholarflow.auth.api;

import java.util.Map;
import java.util.UUID;

/** 账号取自已核实的会话。写入由网站在同一事务内锁定账号、检查版本并登记回执。 */
public interface AccountProfiles {
    enum Field {
        display_name,
        email,
        institution_name
    }

    record Profile(Account account, String email, String institutionName, UUID managedPortalId) {
        @Override
        public String toString() {
            return "Profile[redacted]";
        }
    }

    Profile getProfile(AuthenticatedSession session);

    long lockVersion(AuthenticatedSession session);

    /** 省略时保留原值，显式传入 null 时清空。 */
    Profile updateProfile(AuthenticatedSession session, Map<Field, String> changes);

    long changePassword(AuthenticatedSession session, String currentPassword, String newPassword);
}
