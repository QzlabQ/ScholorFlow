package org.scholarflow.web.config;

import org.scholarflow.statistics.infrastructure.StatisticsModule;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Import;

@Configuration(proxyBeanMethods = false)
@Import(StatisticsModule.class)
class StatisticsConfiguration {}
