package org.scholarflow.auth.application;

import java.util.Optional;
import java.util.UUID;
import org.scholarflow.auth.api.Account;
import org.scholarflow.auth.api.Accounts;
import org.scholarflow.auth.api.ResearcherProfile;
import org.scholarflow.auth.domain.LoginName;
import org.springframework.transaction.support.TransactionTemplate;

public final class AccountService implements Accounts {
    private final AccountStore store;
    private final Passwords passwords;
    private final TransactionTemplate transaction;
    private final String dummyHash;

    public AccountService(
            AccountStore store, Passwords passwords, TransactionTemplate transaction) {
        this.store = store;
        this.passwords = passwords;
        this.transaction = transaction;
        this.dummyHash = passwords.encode(UUID.randomUUID().toString());
    }

    @Override
    public Optional<Account> findById(UUID id) {
        return store.findById(id);
    }

    @Override
    public Optional<Account> findByLoginName(String loginName) {
        return store.findByLoginName(LoginName.normalize(loginName));
    }

    @Override
    public boolean isLoginNameTaken(String loginName) {
        return findByLoginName(loginName).isPresent();
    }

    @Override
    public Account createResearcher(String loginName, String password, ResearcherProfile profile) {
        String name = LoginName.forCreation(loginName);
        int length = password == null ? 0 : password.codePointCount(0, password.length());
        if (length < 12 || length > 128) {
            throw new IllegalArgumentException("password");
        }
        String hash = passwords.encode(password);
        UUID id = UUID.randomUUID();
        String reference = UUID.randomUUID().toString();
        return transaction.execute(
                status -> store.insertResearcher(id, name, reference, hash, profile));
    }

    @Override
    public Optional<Account> verify(String loginName, String password) {
        if (loginName == null
                || password == null
                || loginName.length() > 128
                || password.codePointCount(0, password.length()) > 1024
                || password.isEmpty()) {
            return Optional.empty();
        }
        var credential = store.findCredential(LoginName.normalize(loginName));
        // 缺少账号时仍执行密码验证，避免直接返回暴露账号是否存在。
        boolean matches =
                passwords.matches(
                        password,
                        credential
                                .map(AccountStore.StoredCredential::passwordHash)
                                .orElse(dummyHash));
        return credential
                .filter(value -> matches && value.account().enabled())
                .map(AccountStore.StoredCredential::account);
    }
}
