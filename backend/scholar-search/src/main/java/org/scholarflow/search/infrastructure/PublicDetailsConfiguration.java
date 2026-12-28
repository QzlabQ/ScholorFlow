package org.scholarflow.search.infrastructure;

import org.scholarflow.search.api.PublicDetails;
import org.scholarflow.search.api.SearchReader;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.jdbc.core.simple.JdbcClient;

@Configuration(proxyBeanMethods = false)
public class PublicDetailsConfiguration {
    @Bean
    public PublicDetails publicDetails(JdbcClient jdbc, SearchReader reader) {
        return new JdbcPublicDetails(jdbc, new PublicSuggestions(reader, jdbc));
    }
}
