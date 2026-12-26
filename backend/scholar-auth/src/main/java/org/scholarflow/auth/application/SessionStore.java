package org.scholarflow.auth.application;

import java.time.Instant;
import java.util.Optional;
import java.util.UUID;
import org.scholarflow.auth.api.Account;
import org.scholarflow.auth.api.AuthenticatedSession;

public interface SessionStore {
    void insert(
            UUID sessionId,
            UUID accountId,
            String tokenDigest,
            Instant issuedAt,
            Instant expiresAt);

    Optional<AuthenticatedSession> findValid(String tokenDigest);

    void lockAccount(UUID accountId);

    void revoke(String tokenDigest, Instant revokedAt);

    void revokeAll(UUID accountId, Instant revokedAt);

    record Row(UUID id, Account account, Instant expiresAt) {}
}
