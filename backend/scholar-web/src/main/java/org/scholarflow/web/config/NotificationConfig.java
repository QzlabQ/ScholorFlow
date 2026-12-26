package org.scholarflow.web.config;

import org.scholarflow.notification.infrastructure.NotificationConfiguration;
import org.scholarflow.notification.infrastructure.NotificationRecordsConfiguration;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Import;

@Configuration(proxyBeanMethods = false)
@Import({NotificationConfiguration.class, NotificationRecordsConfiguration.class})
class NotificationConfig {}
