package org.scholarflow.auth.infrastructure;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.Arrays;
import java.util.Optional;
import java.util.UUID;
import java.util.stream.Collectors;
import org.scholarflow.auth.api.Account;
import org.scholarflow.auth.api.LoginNameTakenException;
import org.scholarflow.auth.api.ResearcherProfile;
import org.scholarflow.auth.application.AccountStore;
import org.springframework.jdbc.core.simple.JdbcClient;

public final class JdbcAccountStore implements AccountStore {
    private static final String COLUMNS =
            """
            a.id, a.login_name, COALESCE(a.display_name,a.login_name) AS display_name,
            a.roles, a.enabled, a.version
            """;
    private final JdbcClient jdbc;

    public JdbcAccountStore(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    @Override
    public Optional<Account> findById(UUID id) {
        return jdbc.sql("SELECT " + COLUMNS + " FROM scholar.user_account a WHERE a.id=:id")
                .param("id", id)
                .query((rs, row) -> account(rs))
                .optional();
    }

    @Override
    public Optional<Account> findByLoginName(String normalizedName) {
        return jdbc.sql(
                        "SELECT "
                                + COLUMNS
                                + " FROM scholar.user_account a WHERE lower(btrim(a.login_name))=:name")
                .param("name", normalizedName)
                .query((rs, row) -> account(rs))
                .optional();
    }

    @Override
    public Account insertResearcher(
            UUID id,
            String normalizedName,
            String credentialRef,
            String hash,
            ResearcherProfile profile) {
        // 以唯一索引裁定并发冲突，预先查询只能用于页面提示。
        int inserted =
                jdbc.sql(
                                """
                INSERT INTO scholar.user_account(id,login_name,credential_ref,roles,
                                                 display_name,email,institution_name)
                VALUES (:id,:name,:reference,ARRAY['researcher'],:displayName,:email,:institution)
                ON CONFLICT (lower(btrim(login_name))) DO NOTHING
                """)
                        .param("id", id)
                        .param("name", normalizedName)
                        .param("reference", credentialRef)
                        .param("displayName", profile.displayName())
                        .param("email", profile.email())
                        .param("institution", profile.institutionName())
                        .update();
        if (inserted == 0) {
            throw new LoginNameTakenException();
        }
        jdbc.sql(
                        """
                INSERT INTO scholar.account_credential(account_id,credential_ref,password_hash)
                VALUES (:id,:reference,:hash)
                """)
                .param("id", id)
                .param("reference", credentialRef)
                .param("hash", hash)
                .update();
        return findById(id).orElseThrow();
    }

    @Override
    public Optional<StoredCredential> findCredential(String normalizedName) {
        return jdbc.sql(
                        "SELECT "
                                + COLUMNS
                                + """
                , c.password_hash FROM scholar.user_account a
                JOIN scholar.account_credential c
                    ON c.account_id=a.id AND c.credential_ref=a.credential_ref
                WHERE lower(btrim(a.login_name))=:name
                """)
                .param("name", normalizedName)
                .query(
                        (rs, row) ->
                                new StoredCredential(account(rs), rs.getString("password_hash")))
                .optional();
    }

    private static Account account(ResultSet rs) throws SQLException {
        var roles = rs.getArray("roles");
        try {
            return new Account(
                    rs.getObject("id", UUID.class),
                    rs.getString("login_name"),
                    rs.getString("display_name"),
                    Arrays.stream((String[]) roles.getArray())
                            .map(Account.Role::valueOf)
                            .collect(Collectors.toUnmodifiableSet()),
                    rs.getBoolean("enabled"),
                    rs.getLong("version"));
        } finally {
            roles.free();
        }
    }
}
