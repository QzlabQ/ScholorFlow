package org.scholarflow.auth.infrastructure;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Collectors;
import org.scholarflow.auth.api.Account;
import org.scholarflow.auth.api.AccountDetails;
import org.scholarflow.auth.api.AccountPage;
import org.scholarflow.auth.api.AdminAccountException;
import org.scholarflow.auth.api.AdminAccountException.Kind;
import org.scholarflow.auth.api.ResearcherProfile;
import org.scholarflow.auth.application.AdminAccountStore;
import org.springframework.jdbc.core.simple.JdbcClient;

/** 后台账号管理的 JDBC 实现，严格遵循最小权限表访问并保护凭据字段不外泄。 */
public final class JdbcAdminAccountStore implements AdminAccountStore {
    private static final String COLUMNS =
            """
            a.id, a.login_name, a.roles, p.id AS managed_portal_id,
            COALESCE(a.display_name, a.login_name) AS display_name,
            a.email, a.institution_name, a.enabled, a.version
            """;
    private static final String FROM =
            """
            FROM scholar.user_account a
            LEFT JOIN scholar.scholar_portal p ON p.owner_id = a.id
            """;

    private final JdbcClient jdbc;

    public JdbcAdminAccountStore(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    @Override
    public AccountPage list(String normalizedQuery, Boolean enabled, int page, int pageSize) {
        List<String> predicates = new ArrayList<>();
        if (normalizedQuery != null) {
            predicates.add(
                    "(lower(a.login_name) LIKE :pattern ESCAPE '\\' "
                            + "OR lower(COALESCE(a.display_name, a.login_name)) LIKE :pattern ESCAPE '\\')");
        }
        if (enabled != null) {
            predicates.add("a.enabled = :enabled");
        }
        String where = predicates.isEmpty() ? "" : " WHERE " + String.join(" AND ", predicates);
        String pattern =
                normalizedQuery == null
                        ? null
                        : "%" + escapeLike(normalizedQuery.toLowerCase(Locale.ROOT)) + "%";

        var countQuery = jdbc.sql("SELECT count(*) FROM scholar.user_account a" + where);
        if (pattern != null) {
            countQuery = countQuery.param("pattern", pattern);
        }
        if (enabled != null) {
            countQuery = countQuery.param("enabled", enabled);
        }
        long total = countQuery.query(Long.class).single();
        long offset = ((long) page - 1L) * pageSize;
        if (offset >= total) {
            return new AccountPage(List.of(), page, pageSize, total);
        }

        var listQuery =
                jdbc.sql(
                                "SELECT "
                                        + COLUMNS
                                        + FROM
                                        + where
                                        + " ORDER BY lower(btrim(a.login_name)) ASC, a.id ASC LIMIT :limit OFFSET :offset")
                        .param("limit", pageSize)
                        .param("offset", offset);
        if (pattern != null) {
            listQuery = listQuery.param("pattern", pattern);
        }
        if (enabled != null) {
            listQuery = listQuery.param("enabled", enabled);
        }
        List<AccountDetails> items = listQuery.query((rs, row) -> mapDetails(rs)).list();
        return new AccountPage(items, page, pageSize, total);
    }

    @Override
    public Optional<AccountDetails> findById(UUID accountId) {
        return jdbc.sql("SELECT " + COLUMNS + FROM + " WHERE a.id = :id")
                .param("id", accountId)
                .query((rs, row) -> mapDetails(rs))
                .optional();
    }

    @Override
    public void lockAdminAccess() {
        jdbc.sql("SELECT pg_advisory_xact_lock(hashtextextended('scholarflow.admin_access', 0))")
                .query((rs, row) -> 1)
                .single();
    }

    @Override
    public void lockAccount(UUID accountId) {
        jdbc.sql("SELECT id FROM scholar.user_account WHERE id = :id FOR UPDATE")
                .param("id", accountId)
                .query((rs, row) -> rs.getObject("id", UUID.class))
                .optional();
    }

    @Override
    public boolean isActiveAdmin(UUID accountId) {
        return jdbc.sql(
                        """
                        SELECT EXISTS (
                            SELECT 1 FROM scholar.user_account
                             WHERE id = :id AND enabled AND 'admin' = ANY(roles)
                        )
                        """)
                .param("id", accountId)
                .query(Boolean.class)
                .single();
    }

    @Override
    public long countOtherEnabledAdmins(UUID excludeAccountId) {
        return jdbc.sql(
                        """
                        SELECT count(*) FROM scholar.user_account
                         WHERE enabled AND 'admin' = ANY(roles) AND id <> :id
                        """)
                .param("id", excludeAccountId)
                .query(Long.class)
                .single();
    }

    @Override
    public Optional<LockedAccount> findForUpdate(UUID accountId) {
        return jdbc.sql(
                        "SELECT "
                                + COLUMNS
                                + ", a.credential_ref "
                                + FROM
                                + " WHERE a.id = :id FOR UPDATE OF a")
                .param("id", accountId)
                .query(
                        (rs, row) ->
                                new LockedAccount(mapDetails(rs), rs.getString("credential_ref")))
                .optional();
    }

    @Override
    public AccountDetails insertAccount(
            UUID id,
            String normalizedName,
            String credentialRef,
            String passwordHash,
            ResearcherProfile profile,
            Set<Account.Role> roles) {
        String[] roleNames = sortedRoles(roles);
        int inserted =
                jdbc.sql(
                                """
                                INSERT INTO scholar.user_account(
                                    id, login_name, credential_ref, roles,
                                    display_name, email, institution_name, enabled)
                                VALUES (
                                    :id, :name, :reference, :roles::text[],
                                    :displayName, :email, :institution, true)
                                ON CONFLICT (lower(btrim(login_name))) DO NOTHING
                                """)
                        .param("id", id)
                        .param("name", normalizedName)
                        .param("reference", credentialRef)
                        .param("roles", roleNames)
                        .param("displayName", profile.displayName())
                        .param("email", profile.email())
                        .param("institution", profile.institutionName())
                        .update();
        if (inserted == 0) {
            throw new AdminAccountException(Kind.CONFLICT, "登录名已被使用");
        }
        jdbc.sql(
                        """
                        INSERT INTO scholar.account_credential(account_id, credential_ref, password_hash)
                        VALUES (:id, :reference, :hash)
                        """)
                .param("id", id)
                .param("reference", credentialRef)
                .param("hash", passwordHash)
                .update();
        return findById(id).orElseThrow();
    }

    @Override
    public AccountDetails updateAccess(
            UUID accountId, Set<Account.Role> roles, boolean updateRoles, boolean enabled) {
        if (updateRoles) {
            jdbc.sql(
                            "UPDATE scholar.user_account SET roles = :roles::text[], enabled = :enabled WHERE id = :id")
                    .param("roles", sortedRoles(roles))
                    .param("enabled", enabled)
                    .param("id", accountId)
                    .update();
        } else {
            jdbc.sql("UPDATE scholar.user_account SET enabled = :enabled WHERE id = :id")
                    .param("enabled", enabled)
                    .param("id", accountId)
                    .update();
        }
        return findById(accountId).orElseThrow();
    }

    @Override
    public AccountDetails replacePassword(
            UUID accountId, String existingCredentialRef, String newCredentialRef, String hash) {
        int updated =
                jdbc.sql(
                                """
                                UPDATE scholar.account_credential
                                   SET password_hash = :hash
                                 WHERE account_id = :id AND credential_ref = :reference
                                """)
                        .param("hash", hash)
                        .param("id", accountId)
                        .param("reference", existingCredentialRef)
                        .update();
        if (updated == 0) {
            // 历史遗留账号缺少凭据行时，轮换引用以递增版本并撤销旧会话，再补建凭据记录。
            jdbc.sql("UPDATE scholar.user_account SET credential_ref = :reference WHERE id = :id")
                    .param("reference", newCredentialRef)
                    .param("id", accountId)
                    .update();
            jdbc.sql(
                            """
                            INSERT INTO scholar.account_credential(account_id, credential_ref, password_hash)
                            VALUES (:id, :reference, :hash)
                            """)
                    .param("id", accountId)
                    .param("reference", newCredentialRef)
                    .param("hash", hash)
                    .update();
        }
        return findById(accountId).orElseThrow();
    }

    private static String[] sortedRoles(Set<Account.Role> roles) {
        return roles.stream().map(Enum::name).sorted().toArray(String[]::new);
    }

    private static String escapeLike(String value) {
        return value.replace("\\", "\\\\").replace("%", "\\%").replace("_", "\\_");
    }

    private static AccountDetails mapDetails(ResultSet rs) throws SQLException {
        var roles = rs.getArray("roles");
        try {
            return new AccountDetails(
                    rs.getObject("id", UUID.class),
                    rs.getString("login_name"),
                    Arrays.stream((String[]) roles.getArray())
                            .map(Account.Role::valueOf)
                            .collect(Collectors.toUnmodifiableSet()),
                    rs.getObject("managed_portal_id", UUID.class),
                    rs.getString("display_name"),
                    rs.getString("email"),
                    rs.getString("institution_name"),
                    rs.getBoolean("enabled"),
                    rs.getLong("version"));
        } finally {
            roles.free();
        }
    }
}
