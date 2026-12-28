package org.scholarflow.portal.infrastructure;

import org.scholarflow.portal.api.Claims;
import org.scholarflow.portal.api.PortalManagement;
import org.scholarflow.portal.api.PortalReads;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.jdbc.core.simple.JdbcClient;
import tools.jackson.databind.ObjectMapper;

@Configuration(proxyBeanMethods = false)
public class ClaimConfiguration {
    @Bean
    Claims claims(JdbcClient jdbc, ObjectMapper mapper) {
        return new JdbcClaims(jdbc, mapper);
    }

    @Bean
    PortalReads portalReads(JdbcClient jdbc, ObjectMapper mapper) {
        return new JdbcPortalReads(jdbc, mapper);
    }

    @Bean
    PortalManagement portalManagement(JdbcClient jdbc) {
        return new JdbcPortalManagement(jdbc);
    }
}
