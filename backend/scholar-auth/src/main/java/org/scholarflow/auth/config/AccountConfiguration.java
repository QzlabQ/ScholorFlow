package org.scholarflow.auth.config;

import java.time.Clock;
import javax.sql.DataSource;
import org.scholarflow.auth.api.AccountProfiles;
import org.scholarflow.auth.api.Accounts;
import org.scholarflow.auth.api.Sessions;
import org.scholarflow.auth.application.AccountService;
import org.scholarflow.auth.application.Passwords;
import org.scholarflow.auth.application.ProfileService;
import org.scholarflow.auth.application.SessionService;
import org.scholarflow.auth.application.SessionStore;
import org.scholarflow.auth.infrastructure.Argon2Passwords;
import org.scholarflow.auth.infrastructure.JdbcAccountStore;
import org.scholarflow.auth.infrastructure.JdbcProfileStore;
import org.scholarflow.auth.infrastructure.JdbcSessionStore;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Primary;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

@Configuration(proxyBeanMethods = false)
public class AccountConfiguration {
    @Bean
    Passwords passwords() {
        return new Argon2Passwords();
    }

    @Bean
    SessionStore sessionStore(DataSource dataSource) {
        return new JdbcSessionStore(JdbcClient.create(dataSource));
    }

    @Bean
    Accounts accounts(
            DataSource dataSource,
            PlatformTransactionManager transactionManager,
            Passwords passwords) {
        return new AccountService(
                new JdbcAccountStore(JdbcClient.create(dataSource)),
                passwords,
                new TransactionTemplate(transactionManager));
    }

    @Bean
    AccountProfiles profiles(DataSource dataSource, SessionStore sessions, Passwords passwords) {
        return new ProfileService(
                new JdbcProfileStore(JdbcClient.create(dataSource)), sessions, passwords);
    }

    @Bean
    @Primary
    Clock clock() {
        return Clock.systemUTC();
    }

    @Bean
    Sessions sessions(
            Accounts accounts,
            SessionStore store,
            PlatformTransactionManager transactionManager,
            Clock clock) {
        return new SessionService(
                accounts, store, new TransactionTemplate(transactionManager), clock);
    }
}
