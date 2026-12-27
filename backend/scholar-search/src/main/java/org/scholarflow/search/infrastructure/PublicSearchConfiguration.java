package org.scholarflow.search.infrastructure;

import org.scholarflow.search.api.PublicSearch;
import org.scholarflow.search.api.SearchReader;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.jdbc.core.simple.JdbcClient;

@Configuration(proxyBeanMethods = false)
public class PublicSearchConfiguration {
    @Bean
    public PublicSearch publicSearch(JdbcClient jdbc, SearchReader reader) {
        return new JdbcPublicSearch(jdbc, new PublicSuggestions(reader, jdbc));
    }
}
