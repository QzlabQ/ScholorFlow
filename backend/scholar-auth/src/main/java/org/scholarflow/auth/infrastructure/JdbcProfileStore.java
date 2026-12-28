package org.scholarflow.auth.infrastructure;

import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import org.scholarflow.auth.api.AccountProfiles.Field;
import org.scholarflow.auth.api.AccountProfiles.Profile;
import org.scholarflow.auth.api.UnauthenticatedException;
import org.scholarflow.auth.application.ProfileStore;
import org.springframework.jdbc.core.simple.JdbcClient;

public final class JdbcProfileStore implements ProfileStore {
    private final JdbcClient jdbc;

    public JdbcProfileStore(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    @Override
    public Optional<Profile> find(UUID sessionId, UUID accountId) {
        return jdbc.sql(
                        """
                SELECT a.id,a.login_name,coalesce(a.display_name,a.login_name) AS display_name,
                       a.roles,a.enabled,a.version,a.email,a.institution_name,p.id AS managed_portal_id
                FROM scholar.valid_session s
                JOIN scholar.user_account a ON a.id=s.account_id
                LEFT JOIN scholar.scholar_portal p ON p.owner_id=a.id
                WHERE s.id=? AND s.account_id=?
                """)
                .params(sessionId, accountId)
                .query(
                        (rs, row) ->
                                new Profile(
                                        JdbcAccountStore.account(rs),
                                        rs.getString("email"),
                                        rs.getString("institution_name"),
                                        rs.getObject("managed_portal_id", UUID.class)))
                .optional();
    }

    @Override
    public void update(UUID sessionId, UUID accountId, Map<Field, String> changes) {
        int updated =
                jdbc.sql(
                                """
                UPDATE scholar.user_account SET
                    display_name=CASE WHEN :hasName THEN :name ELSE display_name END,
                    email=CASE WHEN :hasEmail THEN :email ELSE email END,
                    institution_name=CASE WHEN :hasInstitution THEN :institution ELSE institution_name END
                WHERE id=:id AND enabled
                    AND EXISTS (SELECT FROM scholar.valid_session WHERE id=:session AND account_id=:id)
                """)
                        .param("hasName", changes.containsKey(Field.display_name))
                        .param("name", changes.get(Field.display_name))
                        .param("hasEmail", changes.containsKey(Field.email))
                        .param("email", changes.get(Field.email))
                        .param("hasInstitution", changes.containsKey(Field.institution_name))
                        .param("institution", changes.get(Field.institution_name))
                        .param("session", sessionId)
                        .param("id", accountId)
                        .update();
        if (updated != 1) throw new UnauthenticatedException();
    }

    @Override
    public String passwordHash(UUID sessionId, UUID accountId) {
        return jdbc.sql(
                        """
                SELECT c.password_hash FROM scholar.account_credential c
                JOIN scholar.valid_session s ON s.account_id=c.account_id
                WHERE s.id=? AND c.account_id=?
                """)
                .params(sessionId, accountId)
                .query(String.class)
                .optional()
                .orElseThrow(UnauthenticatedException::new);
    }

    @Override
    public long replacePassword(UUID sessionId, UUID accountId, String previous, String hash) {
        // password_revocation 触发器递增账号版本并撤销全部会话，更新后重新读取版本。
        int updated =
                jdbc.sql(
                                """
                UPDATE scholar.account_credential SET password_hash=? WHERE account_id=? AND password_hash=?
                AND EXISTS (SELECT FROM scholar.valid_session WHERE id=? AND account_id=?)
                """)
                        .params(hash, accountId, previous, sessionId, accountId)
                        .update();
        if (updated != 1) throw new UnauthenticatedException();
        return jdbc.sql("SELECT version FROM scholar.user_account WHERE id=?")
                .param(accountId)
                .query(Long.class)
                .single();
    }
}
