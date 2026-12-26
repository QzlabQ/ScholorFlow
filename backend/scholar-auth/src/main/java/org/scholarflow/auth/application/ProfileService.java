package org.scholarflow.auth.application;

import java.util.Map;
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

    @Override
    @Transactional(propagation = Propagation.MANDATORY)
    public long changePassword(
            AuthenticatedSession session, String currentPassword, String newPassword) {
        var id = session.account().id();
        if (!passwords.matches(currentPassword, profiles.passwordHash(id)))
            throw new UnauthenticatedException();
        int length = newPassword.codePointCount(0, newPassword.length());
        if (length < 12 || length > 128) throw new IllegalArgumentException("new_password");
        return profiles.replacePassword(session.id(), id, passwords.encode(newPassword));
    }
}
