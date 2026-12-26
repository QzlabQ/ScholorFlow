package org.scholarflow.collection.config;

import org.scholarflow.collection.api.Sources;
import org.scholarflow.collection.api.TaskQueries;
import org.scholarflow.collection.infrastructure.CrossrefReader;
import org.scholarflow.collection.infrastructure.JdbcSources;
import org.scholarflow.collection.infrastructure.JdbcTaskQueries;
import org.scholarflow.collection.infrastructure.OpenAlexReader;
import org.scholarflow.common.api.AuditTrail;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.transaction.PlatformTransactionManager;

@Configuration(proxyBeanMethods = false)
public class SourceConfiguration {
    @Bean
    OpenAlexReader openAlexReader() {
        return new OpenAlexReader();
    }

    @Bean
    CrossrefReader crossrefReader() {
        return new CrossrefReader();
    }

    @Bean
    TaskQueries taskQueries(JdbcClient jdbc) {
        return new JdbcTaskQueries(jdbc);
    }

    @Bean
    Sources sources(JdbcClient jdbc, PlatformTransactionManager manager, AuditTrail audit) {
        return new JdbcSources(jdbc, manager, audit);
    }
}
