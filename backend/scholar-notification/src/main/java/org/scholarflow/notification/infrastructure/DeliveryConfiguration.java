package org.scholarflow.notification.infrastructure;

import org.scholarflow.notification.api.DeliveryQueue;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.jdbc.core.simple.JdbcClient;

@Configuration(proxyBeanMethods = false)
public class DeliveryConfiguration {
    @Bean
    DeliveryQueue deliveryQueue(JdbcClient jdbc) {
        return new JdbcDeliveryQueue(jdbc);
    }
}
