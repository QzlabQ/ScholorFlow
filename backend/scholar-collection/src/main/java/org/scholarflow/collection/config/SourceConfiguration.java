package org.scholarflow.collection.config;

import org.scholarflow.collection.api.Sources;
import org.scholarflow.collection.infrastructure.JdbcSources;
import org.scholarflow.common.api.AuditTrail;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.transaction.PlatformTransactionManager;

@Configuration(proxyBeanMethods = false)
public class SourceConfiguration {
    @Bean
    Sources sources(JdbcClient jdbc, PlatformTransactionManager manager, AuditTrail audit) {
        return new JdbcSources(jdbc, manager, audit);
    }
}
