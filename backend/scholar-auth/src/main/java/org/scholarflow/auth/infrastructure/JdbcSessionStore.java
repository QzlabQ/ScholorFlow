package org.scholarflow.auth.infrastructure;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.util.Arrays;
import java.util.Optional;
import java.util.UUID;
import java.util.stream.Collectors;
import org.scholarflow.auth.api.Account;
import org.scholarflow.auth.api.AuthenticatedSession;
import org.scholarflow.auth.application.SessionStore;
import org.springframework.jdbc.core.simple.JdbcClient;

/** 只把会话摘要交给数据库，原始 Cookie 令牌从不落库。 */
public final class JdbcSessionStore implements SessionStore {
    private static final String ACCOUNT_COLUMNS =
            "a.id AS account_id, a.login_name, COALESCE(a.display_name,a.login_name) AS display_name, "
                    + "a.roles, a.enabled, a.version";
    private final JdbcClient jdbc;

    public JdbcSessionStore(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    @Override
    public void insert(
            UUID sessionId,
            UUID accountId,
            String tokenDigest,
            Instant issuedAt,
            Instant expiresAt) {
        jdbc.sql(
                        """
                        INSERT INTO scholar.access_session(id,account_id,token_digest,issued_at,expires_at)
                        VALUES (:id,:accountId,:digest,:issuedAt,:expiresAt)
                        """)
                .param("id", sessionId)
                .param("accountId", accountId)
                .param("digest", tokenDigest)
                .param("issuedAt", java.sql.Timestamp.from(issuedAt))
                .param("expiresAt", java.sql.Timestamp.from(expiresAt))
                .update();
    }

    @Override
    public Optional<AuthenticatedSession> findValid(String tokenDigest) {
        return jdbc.sql(
                        """
                        SELECT s.id AS session_id, p.id AS managed_portal_id, s.expires_at, %s
                        FROM scholar.valid_session s
                        JOIN scholar.user_account a ON a.id=s.account_id
                        LEFT JOIN scholar.scholar_portal p ON p.owner_id=a.id
                        WHERE s.token_digest=:digest
                        """
                                .formatted(ACCOUNT_COLUMNS))
                .param("digest", tokenDigest)
                .query(
                        (rs, row) ->
                                new AuthenticatedSession(
                                        rs.getObject("session_id", UUID.class),
                                        account(rs),
                                        rs.getTimestamp("expires_at").toInstant(),
                                        rs.getObject("managed_portal_id", UUID.class)))
                .optional();
    }

    @Override
    public void lockAccount(UUID accountId) {
        jdbc.sql("SELECT id FROM scholar.user_account WHERE id=:id FOR UPDATE")
                .param("id", accountId)
                .query((rs, row) -> rs.getObject("id", UUID.class))
                .optional();
    }

    @Override
    public void revoke(String tokenDigest, Instant revokedAt) {
        jdbc.sql(
                        "UPDATE scholar.access_session SET revoked_at=GREATEST(:revokedAt, issued_at) "
                                + "WHERE token_digest=:digest AND revoked_at IS NULL")
                .param("digest", tokenDigest)
                .param("revokedAt", java.sql.Timestamp.from(revokedAt))
                .update();
    }

    @Override
    public void revokeAll(UUID accountId, Instant revokedAt) {
        jdbc.sql(
                        "UPDATE scholar.access_session SET revoked_at=GREATEST(:revokedAt, issued_at) "
                                + "WHERE account_id=:accountId AND revoked_at IS NULL")
                .param("accountId", accountId)
                .param("revokedAt", java.sql.Timestamp.from(revokedAt))
                .update();
    }

    private static org.scholarflow.auth.api.Account account(ResultSet rs) throws SQLException {
        var roles = rs.getArray("roles");
        try {
            return new Account(
                    rs.getObject("account_id", UUID.class),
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
