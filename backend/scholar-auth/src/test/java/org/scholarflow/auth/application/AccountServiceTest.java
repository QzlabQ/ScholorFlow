package org.scholarflow.auth.application;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.*;

import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.NullAndEmptySource;
import org.junit.jupiter.params.provider.ValueSource;
import org.scholarflow.auth.api.Account;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.json.JsonMapper;

class AccountServiceTest {
    private final AccountStore store = mock(AccountStore.class);
    private final Passwords passwords = mock(Passwords.class);
    private AccountService service;

    @BeforeEach
    void setup() {
        when(passwords.encode(anyString())).thenReturn("dummy-hash");
        service =
                new AccountService(
                        store,
                        passwords,
                        new TransactionTemplate(mock(PlatformTransactionManager.class)));
        clearInvocations(passwords);
    }

    @ParameterizedTest
    @NullAndEmptySource
    @ValueSource(strings = {"short", "12345678901"})
    void rejectsShortPasswordsBeforeWriting(String password) {
        assertThatThrownBy(() -> service.createResearcher("alice", password))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessage("password");
        verifyNoInteractions(store, passwords);
    }

    @Test
    void countsPasswordUnicodeCodePoints() {
        assertThatThrownBy(() -> service.createResearcher("alice", "a".repeat(129)))
                .isInstanceOf(IllegalArgumentException.class);
        service.createResearcher("alice", "😀".repeat(128));
        verify(passwords).encode("😀".repeat(128));
        verify(store).insertResearcher(any(), eq("alice"), anyString(), eq("dummy-hash"), any());
    }

    @Test
    void unknownAccountStillChecksDummyCredential() {
        when(store.findCredential("alice")).thenReturn(Optional.empty());
        assertThat(service.verify(" ALICE ", "some-password")).isEmpty();
        verify(passwords).matches("some-password", "dummy-hash");
    }

    @Test
    void disabledAndWrongPasswordHaveSameEmptyResult() {
        Account disabled =
                new Account(
                        UUID.randomUUID(),
                        "alice",
                        "Alice",
                        Set.of(Account.Role.researcher),
                        false,
                        1);
        when(store.findCredential("alice"))
                .thenReturn(
                        Optional.of(new AccountStore.StoredCredential(disabled, "stored-hash")));
        when(passwords.matches("correct-password", "stored-hash")).thenReturn(true);
        assertThat(service.verify("alice", "correct-password")).isEmpty();
        assertThat(service.verify("alice", "wrong-password")).isEmpty();
    }

    @Test
    void rejectsInvalidLoginInputWithoutDatabaseAccess() {
        assertThat(service.verify(null, "password")).isEmpty();
        assertThat(service.verify("alice", null)).isEmpty();
        assertThat(service.verify("alice", "")).isEmpty();
        assertThat(service.verify("a".repeat(129), "password")).isEmpty();
        assertThat(service.verify("alice", "a".repeat(1025))).isEmpty();
        verifyNoInteractions(store, passwords);
    }

    @Test
    void publicAccountAndDiagnosticsContainNoCredential() {
        Account account =
                new Account(
                        UUID.randomUUID(),
                        "alice",
                        "Alice",
                        Set.of(Account.Role.researcher),
                        true,
                        1);
        String json = JsonMapper.builder().build().writeValueAsString(account);
        assertThat(json).doesNotContain("password", "hash", "credential");
        assertThat(new AccountStore.StoredCredential(account, "secret-hash").toString())
                .doesNotContain("secret-hash");
    }
}
