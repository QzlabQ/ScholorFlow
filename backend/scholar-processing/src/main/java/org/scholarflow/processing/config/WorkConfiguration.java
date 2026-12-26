package org.scholarflow.processing.config;

import org.scholarflow.common.api.AuditTrail;
import org.scholarflow.processing.api.WorkWriter;
import org.scholarflow.processing.infrastructure.JdbcWorkWriter;
import org.scholarflow.processing.matching.MatchingService;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.jdbc.core.simple.JdbcClient;

@Configuration(proxyBeanMethods = false)
public class WorkConfiguration {
    @Bean
    WorkWriter workWriter(JdbcClient jdbc, AuditTrail audit) {
        return new JdbcWorkWriter(jdbc, audit, new MatchingService());
    }
}
