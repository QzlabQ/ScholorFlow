package org.scholarflow.web.config;

import org.scholarflow.auth.config.AdminAccountConfiguration;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Import;

@Configuration(proxyBeanMethods = false)
@Import(AdminAccountConfiguration.class)
class AccountAdminConfiguration {}
