package org.scholarflow.web.application;

import static org.assertj.core.api.Assertions.*;

import java.util.Set;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.scholarflow.auth.api.Account;
import org.scholarflow.auth.api.AccountProfiles.Profile;
import tools.jackson.databind.ObjectMapper;

class ProfileResultsTest {
    @Test
    void replayRequiresTheSameSecretVersionAccountAndRequestKey() {
        var secret = UUID.randomUUID().toString();
        var mapper = new ObjectMapper();
        var results = new ProfileResults(secret, mapper);
        var id = UUID.randomUUID();
        var key = UUID.randomUUID();
        var account = new Account(id, "owner", "昵称", Set.of(Account.Role.researcher), true, 2);
        var profile = new Profile(account, "private@example.org", null, null);
        var reference = results.save(profile, key);
        assertThat(reference)
                .startsWith("profile:v1:")
                .doesNotContain(profile.email(), key.toString());
        assertThat(results.save(profile, key)).isNotEqualTo(reference);
        assertThat(new ProfileResults(secret, mapper).read(id, key, reference)).isEqualTo(profile);
        assertThatThrownBy(() -> results.read(UUID.randomUUID(), key, reference))
                .isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(() -> results.read(id, UUID.randomUUID(), reference))
                .isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(() -> results.read(id, key, reference.replace("v1:", "v2:")))
                .isInstanceOf(IllegalStateException.class);
        var rotated = new ProfileResults(UUID.randomUUID().toString(), mapper);
        assertThatThrownBy(() -> rotated.read(id, key, reference))
                .isInstanceOf(IllegalStateException.class);
    }
}
