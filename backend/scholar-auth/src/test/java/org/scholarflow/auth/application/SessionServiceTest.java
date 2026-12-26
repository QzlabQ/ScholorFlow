package org.scholarflow.auth.application;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.*;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.scholarflow.auth.api.Account;
import org.scholarflow.auth.api.Accounts;
import org.scholarflow.auth.api.AuthenticatedSession;
import org.scholarflow.auth.api.SessionGrant;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

class SessionServiceTest {
    private static final Instant NOW = Instant.parse("2026-01-01T00:00:00Z");
    private final Accounts accounts = mock(Accounts.class);
    private final SessionStore store = mock(SessionStore.class);
    private SessionService service;
    private Account researcher;

    @BeforeEach
    void setup() {
        researcher = account(Set.of(Account.Role.researcher));
        service =
                new SessionService(
                        accounts,
                        store,
                        new TransactionTemplate(mock(PlatformTransactionManager.class)),
                        Clock.fixed(NOW, ZoneOffset.UTC));
        when(accounts.verify(anyString(), anyString())).thenReturn(Optional.of(researcher));
    }

    @Test
    void researcherSessionsHaveConfiguredLifetimesAndOnlyDigestIsStored() {
        SessionGrant normal = service.login("alice", "a-long-password", false);
        assertThat(normal.expiresAt()).isEqualTo(NOW.plusSeconds(7 * 24 * 3600));
        verify(store)
                .insert(
                        any(),
                        eq(researcher.id()),
                        argThat(value -> value.matches("[a-f0-9]{64}")),
                        eq(NOW),
                        eq(normal.expiresAt()));

        SessionGrant remembered = service.login("alice", "a-long-password", true);
        assertThat(remembered.expiresAt()).isEqualTo(NOW.plusSeconds(30 * 24 * 3600));
        assertThat(remembered.token()).hasSize(43).matches("[A-Za-z0-9_-]{43}");
    }

    @Test
    void staffSessionsIgnoreRememberMeAndInvalidTokensNeverReachStore() {
        Account staff = account(Set.of(Account.Role.reviewer, Account.Role.researcher));
        when(accounts.verify(anyString(), anyString())).thenReturn(Optional.of(staff));
        SessionGrant grant = service.login("reviewer", "a-long-password", true);
        assertThat(grant.expiresAt()).isEqualTo(NOW.plusSeconds(2 * 3600));
        assertThat(service.resolve("bad-token")).isEmpty();
        verify(store, never()).findValid("bad-token");
    }

    @Test
    void resolveAndLogoutUseSha256Digest() {
        String token = "a".repeat(43);
        AuthenticatedSession expected =
                new AuthenticatedSession(UUID.randomUUID(), researcher, NOW.plusSeconds(60), null);
        when(store.findValid(anyString())).thenReturn(Optional.of(expected));
        assertThat(service.resolve(token)).contains(expected);
        service.logout(token);
        String digest = SessionService.digest(token);
        verify(store).findValid(digest);
        verify(store).revoke(digest, NOW);
        assertThat(digest).hasSize(64).doesNotContain(token);
    }

    @Test
    void logoutAllUsesTheApplicationClockForImmediateRevocation() {
        UUID accountId = researcher.id();

        service.logoutAll(accountId);

        verify(store).revokeAll(accountId, NOW);
    }

    private static Account account(Set<Account.Role> roles) {
        return new Account(UUID.randomUUID(), "alice", "Alice", roles, true, 1);
    }
}
