package org.scholarflow.auth.api;

import java.time.Instant;
import java.util.Objects;
import java.util.UUID;

/** 已通过数据库有效性视图核实的当前会话。 */
public record AuthenticatedSession(
        UUID id, Account account, Instant expiresAt, UUID managedPortalId) {
    public AuthenticatedSession {
        Objects.requireNonNull(id, "id");
        Objects.requireNonNull(account, "account");
        Objects.requireNonNull(expiresAt, "expiresAt");
    }
}
