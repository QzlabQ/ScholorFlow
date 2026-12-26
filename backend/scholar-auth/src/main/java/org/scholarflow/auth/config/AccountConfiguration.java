package org.scholarflow.auth.config;

import java.time.Clock;
import javax.sql.DataSource;
import org.scholarflow.auth.api.Accounts;
import org.scholarflow.auth.api.Sessions;
import org.scholarflow.auth.application.AccountService;
import org.scholarflow.auth.application.SessionService;
import org.scholarflow.auth.infrastructure.Argon2Passwords;
import org.scholarflow.auth.infrastructure.JdbcAccountStore;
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
    Accounts accounts(DataSource dataSource, PlatformTransactionManager transactionManager) {
        return new AccountService(
                new JdbcAccountStore(JdbcClient.create(dataSource)),
                new Argon2Passwords(),
                new TransactionTemplate(transactionManager));
    }

    @Bean
    @Primary
    Clock clock() {
        return Clock.systemUTC();
    }

    @Bean
    Sessions sessions(
            Accounts accounts,
            DataSource dataSource,
            PlatformTransactionManager transactionManager,
            Clock clock) {
        return new SessionService(
                accounts,
                new JdbcSessionStore(JdbcClient.create(dataSource)),
                new TransactionTemplate(transactionManager),
                clock);
    }
}
