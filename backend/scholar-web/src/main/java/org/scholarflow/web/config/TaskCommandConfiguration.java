package org.scholarflow.web.config;

import org.scholarflow.collection.api.TaskCommands;
import org.scholarflow.collection.infrastructure.JdbcTaskCommands;
import org.scholarflow.common.api.AuditTrail;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.jdbc.core.simple.JdbcClient;

@Configuration(proxyBeanMethods = false)
class TaskCommandConfiguration {
    @Bean
    TaskCommands taskCommands(JdbcClient jdbc, AuditTrail audit) {
        return new JdbcTaskCommands(jdbc, audit);
    }
}
