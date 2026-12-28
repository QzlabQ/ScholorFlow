package org.scholarflow.auth.application;

import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import org.scholarflow.auth.api.Account;
import org.scholarflow.auth.api.AccountDetails;
import org.scholarflow.auth.api.AccountPage;
import org.scholarflow.auth.api.ResearcherProfile;

/** 后台账号管理的持久化端口。 */
public interface AdminAccountStore {
    record LockedAccount(AccountDetails details, String credentialRef) {}

    AccountPage list(String normalizedQuery, Boolean enabled, int page, int pageSize);

    Optional<AccountDetails> findById(UUID accountId);

    void lockAdminAccess();

    void lockAccount(UUID accountId);

    boolean isActiveAdmin(UUID accountId);

    long countOtherEnabledAdmins(UUID excludeAccountId);

    Optional<LockedAccount> findForUpdate(UUID accountId);

    AccountDetails insertAccount(
            UUID id,
            String normalizedName,
            String credentialRef,
            String passwordHash,
            ResearcherProfile profile,
            Set<Account.Role> roles);

    AccountDetails updateAccess(
            UUID accountId, Set<Account.Role> roles, boolean updateRoles, boolean enabled);

    /** 若账号已有凭据记录则原地更新；若缺少凭据（历史遗留）则轮换引用并补建凭据。 */
    AccountDetails replacePassword(
            UUID accountId, String existingCredentialRef, String newCredentialRef, String hash);
}
