package org.scholarflow.auth.config;

import javax.sql.DataSource;
import org.scholarflow.auth.api.AdminAccounts;
import org.scholarflow.auth.application.AdminAccountService;
import org.scholarflow.auth.infrastructure.Argon2Passwords;
import org.scholarflow.auth.infrastructure.JdbcAdminAccountStore;
import org.scholarflow.common.api.AuditTrail;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

@Configuration(proxyBeanMethods = false)
public class AdminAccountConfiguration {
    @Bean
    AdminAccounts adminAccounts(
            DataSource dataSource,
            PlatformTransactionManager transactionManager,
            AuditTrail audit) {
        return new AdminAccountService(
                new JdbcAdminAccountStore(JdbcClient.create(dataSource)),
                new Argon2Passwords(),
                audit,
                new TransactionTemplate(transactionManager));
    }
}
