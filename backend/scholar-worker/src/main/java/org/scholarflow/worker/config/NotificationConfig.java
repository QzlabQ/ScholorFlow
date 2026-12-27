package org.scholarflow.worker.config;

import org.scholarflow.notification.infrastructure.DeliveryConfiguration;
import org.scholarflow.notification.infrastructure.NotificationConfiguration;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Import;

@Configuration(proxyBeanMethods = false)
@Import({NotificationConfiguration.class, DeliveryConfiguration.class})
class NotificationConfig {}
