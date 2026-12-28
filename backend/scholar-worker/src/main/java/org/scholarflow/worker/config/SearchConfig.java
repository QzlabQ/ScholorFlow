package org.scholarflow.worker.config;

import org.scholarflow.search.infrastructure.IndexConfiguration;
import org.scholarflow.search.infrastructure.IndexSyncConfiguration;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Import;

@Configuration(proxyBeanMethods = false)
@Import({IndexConfiguration.class, IndexSyncConfiguration.class})
class SearchConfig {}
