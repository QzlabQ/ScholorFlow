package org.scholarflow.auth.application;

import java.util.Map;
import java.util.UUID;
import org.scholarflow.auth.api.AccountProfiles;
import org.scholarflow.auth.api.AuthenticatedSession;
import org.scholarflow.auth.api.UnauthenticatedException;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

public class ProfileService implements AccountProfiles {
    private final ProfileStore profiles;
    private final SessionStore sessions;
    private final Passwords passwords;

    public ProfileService(ProfileStore profiles, SessionStore sessions, Passwords passwords) {
        this.profiles = profiles;
        this.sessions = sessions;
        this.passwords = passwords;
    }

    @Override
    public Profile getProfile(AuthenticatedSession session) {
        return profiles.find(session.id(), session.account().id())
                .orElseThrow(UnauthenticatedException::new);
    }

    @Override
    @Transactional(propagation = Propagation.MANDATORY)
    public long lockVersion(AuthenticatedSession session) {
        sessions.lockAccount(session.account().id());
        // 等待行锁期间，其他设备可能已经改密或退出。
        return getProfile(session).account().version();
    }

    @Override
    @Transactional(propagation = Propagation.MANDATORY)
    public Profile updateProfile(AuthenticatedSession session, Map<Field, String> changes) {
        if (changes.isEmpty()) throw new IllegalArgumentException("changes");
        profiles.update(session.id(), session.account().id(), changes);
        return getProfile(session);
    }

    private record Verified(UUID sessionId, UUID accountId, String previous, String replacement)
            implements PreparedPassword {
        @Override
        public String toString() {
            return "Verified[redacted]";
        }
    }

    @Override
    @Transactional(propagation = Propagation.NEVER)
    public PreparedPassword preparePassword(
            AuthenticatedSession session, String currentPassword, String newPassword) {
        int length = newPassword.codePointCount(0, newPassword.length());
        if (length < 12 || length > 128 || newPassword.equals(currentPassword))
            throw new IllegalArgumentException("new_password");
        var id = session.account().id();
        String previous = profiles.passwordHash(session.id(), id);
        if (!passwords.matches(currentPassword, previous)) throw new UnauthenticatedException();
        return new Verified(session.id(), id, previous, passwords.encode(newPassword));
    }

    @Override
    @Transactional(propagation = Propagation.MANDATORY)
    public long changePassword(AuthenticatedSession session, PreparedPassword prepared) {
        if (!(prepared instanceof Verified verified)
                || !verified.sessionId().equals(session.id())
                || !verified.accountId().equals(session.account().id()))
            throw new UnauthenticatedException();
        return profiles.replacePassword(
                session.id(), session.account().id(), verified.previous(), verified.replacement());
    }
}
