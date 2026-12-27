package org.scholarflow.search.infrastructure;

import javax.sql.DataSource;
import org.scholarflow.search.api.IndexSync;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.env.Environment;
import org.springframework.jdbc.core.JdbcTemplate;

@Configuration(proxyBeanMethods = false)
public class IndexSyncConfiguration {
    @Bean
    IndexSync indexSync(Environment env, DataSource database) {
        return new JdbcIndexSync(new JdbcTemplate(database), new SearchConnection(env));
    }
}
