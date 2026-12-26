package org.scholarflow.web.config;

import org.scholarflow.collection.config.SourceConfiguration;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Import;

@Configuration(proxyBeanMethods = false)
@Import(SourceConfiguration.class)
class CollectionSourcesConfiguration {}
