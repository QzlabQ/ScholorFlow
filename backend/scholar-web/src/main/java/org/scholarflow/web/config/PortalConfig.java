package org.scholarflow.web.config;

import org.scholarflow.portal.infrastructure.PortalConfiguration;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Import;

@Configuration(proxyBeanMethods = false)
@Import(PortalConfiguration.class)
class PortalConfig {}
