package org.scholarflow.processing.config;

import org.scholarflow.common.api.AuditTrail;
import org.scholarflow.processing.api.MatchDecisions;
import org.scholarflow.processing.api.WorkReviews;
import org.scholarflow.processing.infrastructure.JdbcMatchDecisions;
import org.scholarflow.processing.infrastructure.JdbcWorkReviews;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.jdbc.core.simple.JdbcClient;

@Configuration(proxyBeanMethods = false)
public class ReviewConfiguration {
    @Bean
    WorkReviews workReviews(JdbcClient jdbc, AuditTrail audit) {
        return new JdbcWorkReviews(jdbc, audit);
    }

    @Bean
    MatchDecisions matchDecisions(JdbcClient jdbc, AuditTrail audit) {
        return new JdbcMatchDecisions(jdbc, audit);
    }
}
