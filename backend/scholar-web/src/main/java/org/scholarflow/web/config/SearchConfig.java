package org.scholarflow.web.config;

import org.scholarflow.search.infrastructure.JdbcPublicSearch;
import org.scholarflow.search.infrastructure.PublicDetailsConfiguration;
import org.scholarflow.search.infrastructure.QueryConfiguration;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Import;

@Configuration(proxyBeanMethods = false)
@Import({QueryConfiguration.class, JdbcPublicSearch.class, PublicDetailsConfiguration.class})
class SearchConfig {}
