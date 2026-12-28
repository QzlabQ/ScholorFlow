package org.scholarflow.web.config;

import org.scholarflow.search.infrastructure.QueryConfiguration;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Import;

@Configuration(proxyBeanMethods = false)
@Import({QueryConfiguration.class, org.scholarflow.search.infrastructure.JdbcPublicSearch.class})
class SearchConfig {}
