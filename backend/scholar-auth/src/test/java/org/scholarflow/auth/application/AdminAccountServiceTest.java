package org.scholarflow.auth.application;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.scholarflow.auth.api.Account;
import org.scholarflow.auth.api.AccountDetails;
import org.scholarflow.auth.api.AccountPage;
import org.scholarflow.auth.api.AdminAccountDraft;
import org.scholarflow.auth.api.AdminAccountException;
import org.scholarflow.auth.api.AdminAccountException.Kind;
import org.scholarflow.auth.api.ResearcherProfile;
import org.scholarflow.common.api.AuditTrail;
import org.scholarflow.common.api.Operator;
import org.scholarflow.common.api.RequestContext;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.TransactionStatus;
import org.springframework.transaction.support.SimpleTransactionStatus;
import org.springframework.transaction.support.TransactionTemplate;

/** AUTH-06：后台账号管理规则与校验的单元测试。 */
class AdminAccountServiceTest {
    private static final UUID ADMIN_ID = UUID.fromString("00000000-0000-0000-0000-000000000001");
    private static final UUID TARGET_ID = UUID.fromString("00000000-0000-0000-0000-000000000002");

    private FakeStore store;
    private List<AuditTrail.Action> auditActions;
    private AdminAccountService service;

    @BeforeEach
    void setup() {
        store = new FakeStore();
        auditActions = new ArrayList<>();
        Passwords passwords =
                new Passwords() {
                    @Override
                    public String encode(String value) {
                        return "$argon2id$encoded:" + value.length();
                    }

                    @Override
                    public boolean matches(String value, String encoded) {
                        return false;
                    }
                };
        AuditTrail audit =
                new AuditTrail() {
                    @Override
                    public void prepareAchievement(Context context) {}

                    @Override
                    public UUID record(Context context, Action action) {
                        auditActions.add(action);
                        return UUID.randomUUID();
                    }

                    @Override
                    public UUID recordChange(Context context, Action action, Change change) {
                        return record(context, action);
                    }
                };
        PlatformTransactionManager manager =
                new PlatformTransactionManager() {
                    @Override
                    public TransactionStatus getTransaction(TransactionDefinition definition) {
                        return new SimpleTransactionStatus();
                    }

                    @Override
                    public void commit(TransactionStatus status) {}

                    @Override
                    public void rollback(TransactionStatus status) {}
                };
        service =
                new AdminAccountService(store, passwords, audit, new TransactionTemplate(manager));
    }

    @Test
    void rejectsMissingSystemOrNonAdminOperator() {
        var missing = new RequestContext(UUID.randomUUID(), "1.0", Optional.empty());
        var system =
                new RequestContext(
                        UUID.randomUUID(), "1.0", Optional.of(new Operator.SystemActor("worker")));
        assertKind(() -> service.list(null, null, null, 1, 20), Kind.FORBIDDEN);
        assertKind(() -> service.list(missing, null, null, 1, 20), Kind.FORBIDDEN);
        assertKind(() -> service.get(system, TARGET_ID), Kind.FORBIDDEN);

        store.activeAdmins.remove(ADMIN_ID);
        assertKind(() -> service.list(adminContext(), null, null, 1, 20), Kind.FORBIDDEN);
        assertKind(() -> service.get(adminContext(), TARGET_ID), Kind.FORBIDDEN);
        assertKind(
                () ->
                        service.create(
                                adminContext(),
                                new AdminAccountDraft(
                                        "staff01",
                                        "CorrectHorse1!",
                                        null,
                                        null,
                                        null,
                                        Set.of(Account.Role.reviewer))),
                Kind.FORBIDDEN);
        assertKind(
                () -> service.resetPassword(adminContext(), TARGET_ID, 1, "NewPassword123!"),
                Kind.FORBIDDEN);
    }

    @Test
    void normalizesQueryAndValidatesPaginationAndInputs() {
        var page = service.list(adminContext(), "  Alice   Chen  ", true, 1, 20);
        assertThat(page.total()).isZero();
        assertThat(store.lastQuery).isEqualTo("Alice Chen");

        service.list(adminContext(), "   ", false, 1, 100);
        assertThat(store.lastQuery).isNull();

        assertKind(() -> service.list(adminContext(), null, null, 0, 20), Kind.INVALID_INPUT);
        assertKind(() -> service.list(adminContext(), null, null, 1, 0), Kind.INVALID_INPUT);
        assertKind(() -> service.list(adminContext(), null, null, 1, 101), Kind.INVALID_INPUT);
        assertKind(
                () -> service.list(adminContext(), "a".repeat(201), null, 1, 20),
                Kind.INVALID_INPUT);
        assertKind(
                () -> service.list(adminContext(), "bad\0query", null, 1, 20), Kind.INVALID_INPUT);
        assertKind(() -> service.get(adminContext(), null), Kind.INVALID_INPUT);
        assertKind(() -> service.get(adminContext(), TARGET_ID), Kind.NOT_FOUND);
    }

    @Test
    void validatesCreateDraftAndRedactsSensitiveToString() {
        var draft =
                new AdminAccountDraft(
                        " NewStaff ",
                        "CorrectHorse1!",
                        "测试管理员",
                        "staff@example.edu",
                        "示例学院",
                        Set.of(Account.Role.reviewer));
        assertThat(draft.toString())
                .doesNotContain("CorrectHorse1!")
                .doesNotContain("staff@example.edu");

        var created = service.create(adminContext(), draft);
        assertThat(created.loginName()).isEqualTo("newstaff");
        assertThat(created.toString()).doesNotContain("staff@example.edu");
        assertThat(auditActions).hasSize(1);
        assertThat(auditActions.getFirst().action()).isEqualTo("account_created");

        assertKind(() -> service.create(adminContext(), null), Kind.INVALID_INPUT);
        assertKind(
                () ->
                        service.create(
                                adminContext(),
                                new AdminAccountDraft(
                                        "ab",
                                        "CorrectHorse1!",
                                        null,
                                        null,
                                        null,
                                        Set.of(Account.Role.reviewer))),
                Kind.INVALID_INPUT);
        assertKind(
                () ->
                        service.create(
                                adminContext(),
                                new AdminAccountDraft(
                                        "staff02",
                                        "short",
                                        null,
                                        null,
                                        null,
                                        Set.of(Account.Role.reviewer))),
                Kind.INVALID_INPUT);
        assertKind(
                () ->
                        service.create(
                                adminContext(),
                                new AdminAccountDraft(
                                        "staff02", "CorrectHorse1!", null, null, null, Set.of())),
                Kind.INVALID_INPUT);
        assertKind(
                () ->
                        service.create(
                                adminContext(),
                                new AdminAccountDraft(
                                        "staff02",
                                        "CorrectHorse1!",
                                        "   ",
                                        null,
                                        null,
                                        Set.of(Account.Role.reviewer))),
                Kind.INVALID_INPUT);
        assertKind(
                () ->
                        service.create(
                                adminContext(),
                                new AdminAccountDraft(
                                        "staff02",
                                        "CorrectHorse1!",
                                        null,
                                        "invalid-email",
                                        null,
                                        Set.of(Account.Role.reviewer))),
                Kind.INVALID_INPUT);
        assertKind(
                () ->
                        service.create(
                                adminContext(),
                                new AdminAccountDraft(
                                        "staff02",
                                        "CorrectHorse1!",
                                        null,
                                        null,
                                        "a".repeat(201),
                                        Set.of(Account.Role.reviewer))),
                Kind.INVALID_INPUT);
    }

    @Test
    void enforcesLastAdminGuardAndLockOrdering() {
        store.target =
                new AccountDetails(
                        ADMIN_ID,
                        "admin",
                        Set.of(Account.Role.admin),
                        null,
                        "admin",
                        null,
                        null,
                        true,
                        1);
        store.otherAdmins = 0;

        assertKind(
                () ->
                        service.updateAccess(
                                adminContext(), ADMIN_ID, 1, Set.of(Account.Role.reviewer), null),
                Kind.CONFLICT);
        assertKind(
                () -> service.updateAccess(adminContext(), ADMIN_ID, 1, null, false),
                Kind.CONFLICT);
        assertKind(
                () -> service.updateAccess(adminContext(), ADMIN_ID, 0, null, false),
                Kind.INVALID_INPUT);
        assertKind(
                () -> service.updateAccess(adminContext(), ADMIN_ID, 1, null, null),
                Kind.INVALID_INPUT);
        assertKind(
                () -> service.updateAccess(adminContext(), ADMIN_ID, 1, Set.of(), null),
                Kind.INVALID_INPUT);
        assertKind(
                () -> service.updateAccess(adminContext(), ADMIN_ID, 2, null, false),
                Kind.CONFLICT);

        // 其他管理员存在时允许降权，并保持锁序稳定。
        store.otherAdmins = 1;
        store.target =
                new AccountDetails(
                        TARGET_ID,
                        "admin2",
                        Set.of(Account.Role.admin),
                        null,
                        "admin2",
                        null,
                        null,
                        true,
                        1);
        var updated =
                service.updateAccess(
                        adminContext(), TARGET_ID, 1, Set.of(Account.Role.collector), null);
        assertThat(updated.roles()).containsExactly(Account.Role.collector);
        assertThat(store.lastRolesChanged).isTrue();
        assertThat(auditActions.getLast().action()).isEqualTo("account_access_updated");
    }

    @Test
    void handlesResetPasswordValidationAndVersionCheck() {
        store.target =
                new AccountDetails(
                        TARGET_ID,
                        "user01",
                        Set.of(Account.Role.researcher),
                        null,
                        "user01",
                        null,
                        null,
                        true,
                        3);
        assertKind(
                () -> service.resetPassword(adminContext(), null, 3, "NewPassword123!"),
                Kind.INVALID_INPUT);
        assertKind(
                () -> service.resetPassword(adminContext(), TARGET_ID, 0, "NewPassword123!"),
                Kind.INVALID_INPUT);
        assertKind(
                () -> service.resetPassword(adminContext(), TARGET_ID, 3, "too-short"),
                Kind.INVALID_INPUT);
        assertKind(
                () -> service.resetPassword(adminContext(), TARGET_ID, 3, "NewPass\0word123!"),
                Kind.INVALID_INPUT);
        assertKind(
                () -> service.resetPassword(adminContext(), TARGET_ID, 2, "NewPassword123!"),
                Kind.CONFLICT);

        var changed = service.resetPassword(adminContext(), TARGET_ID, 3, "NewPassword123!");
        assertThat(changed.version()).isEqualTo(4);
        assertThat(auditActions.getLast().action()).isEqualTo("account_password_reset");
    }

    private static RequestContext adminContext() {
        return new RequestContext(
                UUID.randomUUID(), "1.0", Optional.of(new Operator.Human(ADMIN_ID)));
    }

    private static void assertKind(Runnable action, Kind expected) {
        assertThatThrownBy(action::run)
                .isInstanceOf(AdminAccountException.class)
                .extracting(error -> ((AdminAccountException) error).kind())
                .isEqualTo(expected);
    }

    private static final class FakeStore implements AdminAccountStore {
        final Set<UUID> activeAdmins = new java.util.HashSet<>(Set.of(ADMIN_ID));
        AccountDetails target;
        long otherAdmins;
        String lastQuery;
        boolean lastRolesChanged;

        @Override
        public AccountPage list(String normalizedQuery, Boolean enabled, int page, int pageSize) {
            lastQuery = normalizedQuery;
            return new AccountPage(List.of(), page, pageSize, 0);
        }

        @Override
        public Optional<AccountDetails> findById(UUID accountId) {
            return target != null && target.id().equals(accountId)
                    ? Optional.of(target)
                    : Optional.empty();
        }

        @Override
        public void lockAdminAccess() {}

        @Override
        public void lockAccount(UUID accountId) {}

        @Override
        public boolean isActiveAdmin(UUID accountId) {
            return activeAdmins.contains(accountId);
        }

        @Override
        public long countOtherEnabledAdmins(UUID excludeAccountId) {
            return otherAdmins;
        }

        @Override
        public Optional<LockedAccount> findForUpdate(UUID accountId) {
            return findById(accountId).map(details -> new LockedAccount(details, "cred-ref"));
        }

        @Override
        public AccountDetails insertAccount(
                UUID id,
                String normalizedName,
                String credentialRef,
                String passwordHash,
                ResearcherProfile profile,
                Set<Account.Role> roles) {
            return new AccountDetails(
                    id,
                    normalizedName,
                    roles,
                    null,
                    profile.displayName() == null ? normalizedName : profile.displayName(),
                    profile.email(),
                    profile.institutionName(),
                    true,
                    1);
        }

        @Override
        public AccountDetails updateAccess(
                UUID accountId, Set<Account.Role> roles, boolean updateRoles, boolean enabled) {
            lastRolesChanged = updateRoles;
            return new AccountDetails(
                    accountId,
                    target.loginName(),
                    roles,
                    target.managedPortalId(),
                    target.displayName(),
                    target.email(),
                    target.institutionName(),
                    enabled,
                    target.version() + 1);
        }

        @Override
        public AccountDetails replacePassword(
                UUID accountId,
                String existingCredentialRef,
                String newCredentialRef,
                String hash) {
            return new AccountDetails(
                    accountId,
                    target.loginName(),
                    target.roles(),
                    target.managedPortalId(),
                    target.displayName(),
                    target.email(),
                    target.institutionName(),
                    target.enabled(),
                    target.version() + 1);
        }
    }
}
