package org.scholarflow.portal.infrastructure;

import org.scholarflow.portal.api.PublicPortals;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.jdbc.core.simple.JdbcClient;

@Configuration(proxyBeanMethods = false)
public class PortalConfiguration {
    @Bean
    PublicPortals publicPortals(JdbcClient jdbc) {
        return new JdbcPublicPortals(jdbc);
    }
}
