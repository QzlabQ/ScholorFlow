package org.scholarflow.web.infrastructure;

import java.util.UUID;
import org.scholarflow.auth.api.UnauthenticatedException;
import org.scholarflow.web.application.ReviewDecisions;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

@Repository
class JdbcReviewSession implements ReviewDecisions.SessionCheck {
    private final JdbcClient jdbc;

    JdbcReviewSession(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    @Override
    public void lock(UUID sessionId, UUID accountId, boolean bulk) {
        jdbc.sql(
                        """
                SELECT s.id FROM access_session s JOIN user_account a ON a.id=s.account_id
                WHERE s.id=? AND a.id=? AND a.enabled AND s.revoked_at IS NULL
                  AND s.expires_at>clock_timestamp()
                  AND ('admin'=ANY(a.roles) OR (NOT ? AND 'reviewer'=ANY(a.roles)))
                FOR SHARE OF a,s
                """)
                .params(sessionId, accountId, bulk)
                .query(UUID.class)
                .optional()
                .orElseThrow(UnauthenticatedException::new);
    }
}
