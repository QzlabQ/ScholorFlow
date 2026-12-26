package org.scholarflow.auth.application;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.Base64;
import java.util.HexFormat;
import java.util.Optional;
import java.util.UUID;
import org.scholarflow.auth.api.Account;
import org.scholarflow.auth.api.Accounts;
import org.scholarflow.auth.api.AuthenticatedSession;
import org.scholarflow.auth.api.ResearcherProfile;
import org.scholarflow.auth.api.SessionGrant;
import org.scholarflow.auth.api.Sessions;
import org.scholarflow.auth.api.UnauthenticatedException;
import org.springframework.transaction.support.TransactionTemplate;

/** 创建和核实不透明会话，原始令牌只在当前请求内存在。 */
public final class SessionService implements Sessions {
    private static final Duration RESEARCHER_SESSION = Duration.ofDays(7);
    private static final Duration REMEMBERED_SESSION = Duration.ofDays(30);
    private static final Duration STAFF_SESSION = Duration.ofHours(2);
    private static final SecureRandom RANDOM = new SecureRandom();

    private final Accounts accounts;
    private final SessionStore store;
    private final TransactionTemplate transaction;
    private final Clock clock;

    public SessionService(
            Accounts accounts, SessionStore store, TransactionTemplate transaction, Clock clock) {
        this.accounts = accounts;
        this.store = store;
        this.transaction = transaction;
        this.clock = clock;
    }

    @Override
    public SessionGrant register(
            String loginName, String password, ResearcherProfile profile, boolean rememberMe) {
        return transaction.execute(
                status ->
                        issue(accounts.createResearcher(loginName, password, profile), rememberMe));
    }

    @Override
    public SessionGrant login(String loginName, String password, boolean rememberMe) {
        return transaction.execute(
                status -> {
                    Account verified =
                            accounts.verify(loginName, password)
                                    .orElseThrow(UnauthenticatedException::new);
                    store.lockAccount(verified.id());
                    Account current =
                            accounts.verify(loginName, password)
                                    .orElseThrow(UnauthenticatedException::new);
                    return issue(current, rememberMe);
                });
    }

    @Override
    public Optional<AuthenticatedSession> resolve(String rawToken) {
        if (!validTokenShape(rawToken)) return Optional.empty();
        return store.findValid(digest(rawToken));
    }

    @Override
    public void logout(String rawToken) {
        if (validTokenShape(rawToken)) store.revoke(digest(rawToken), clock.instant());
    }

    @Override
    public void logoutAll(UUID accountId) {
        store.revokeAll(accountId, clock.instant());
    }

    private SessionGrant issue(Account account, boolean rememberMe) {
        Instant issued = clock.instant();
        Duration lifetime =
                account.roles().stream().anyMatch(role -> role != Account.Role.researcher)
                        ? STAFF_SESSION
                        : rememberMe ? REMEMBERED_SESSION : RESEARCHER_SESSION;
        Instant expires = issued.plus(lifetime);
        String token = token();
        store.insert(UUID.randomUUID(), account.id(), digest(token), issued, expires);
        return new SessionGrant(token, account, expires);
    }

    static String digest(String token) {
        try {
            return HexFormat.of()
                    .formatHex(
                            MessageDigest.getInstance("SHA-256")
                                    .digest(token.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException impossible) {
            throw new IllegalStateException(impossible);
        }
    }

    private static String token() {
        byte[] bytes = new byte[32];
        RANDOM.nextBytes(bytes);
        return Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
    }

    private static boolean validTokenShape(String value) {
        return value != null && value.length() == 43 && value.matches("[A-Za-z0-9_-]{43}");
    }
}
