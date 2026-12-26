package org.scholarflow.auth.application;

import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import org.scholarflow.auth.api.AccountProfiles.Field;
import org.scholarflow.auth.api.AccountProfiles.Profile;

public interface ProfileStore {
    Optional<Profile> find(UUID sessionId, UUID accountId);

    void update(UUID sessionId, UUID accountId, Map<Field, String> changes);

    String passwordHash(UUID accountId);

    long replacePassword(UUID sessionId, UUID accountId, String hash);
}
