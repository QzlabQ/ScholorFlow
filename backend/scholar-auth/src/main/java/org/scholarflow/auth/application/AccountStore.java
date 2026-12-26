package org.scholarflow.auth.application;

import java.util.Optional;
import java.util.UUID;
import org.scholarflow.auth.api.Account;
import org.scholarflow.auth.api.ResearcherProfile;

public interface AccountStore {
    Optional<Account> findById(UUID id);

    Optional<Account> findByLoginName(String normalizedName);

    Account insertResearcher(
            UUID id,
            String normalizedName,
            String credentialRef,
            String hash,
            ResearcherProfile profile);

    Optional<StoredCredential> findCredential(String normalizedName);

    record StoredCredential(Account account, String passwordHash) {
        @Override
        public String toString() {
            return "StoredCredential[redacted]";
        }
    }
}
