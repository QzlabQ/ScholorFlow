package org.scholarflow.web.config;

import org.scholarflow.processing.api.CandidateQueries;
import org.scholarflow.processing.infrastructure.JdbcCandidateQueries;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.jdbc.core.simple.JdbcClient;

@Configuration(proxyBeanMethods = false)
public class CandidateQueriesConfiguration {
    @Bean
    CandidateQueries candidateQueries(JdbcClient jdbc) {
        return new JdbcCandidateQueries(jdbc);
    }
}
