package org.scholarflow.notification.infrastructure;

import org.scholarflow.notification.api.NotificationRecords;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.jdbc.core.simple.JdbcClient;

/** 仅由网站装配，后台进程继续使用通知登记接口。 */
@Configuration(proxyBeanMethods = false)
public class NotificationRecordsConfiguration {
    @Bean
    NotificationRecords notificationRecords(JdbcClient jdbc) {
        return new JdbcNotificationRecords(jdbc);
    }
}
