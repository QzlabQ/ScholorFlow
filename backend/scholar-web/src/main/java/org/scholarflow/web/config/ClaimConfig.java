package org.scholarflow.web.config;

import org.scholarflow.portal.infrastructure.ClaimConfiguration;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Import;

@Configuration(proxyBeanMethods = false)
@Import(ClaimConfiguration.class)
class ClaimConfig {}
