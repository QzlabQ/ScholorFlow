package org.scholarflow.notification.api;

import org.scholarflow.notification.api.NotificationRegistry.Message;

/** 每次只处理一条已到期的投递，返回 false 表示当前没有可领取的记录。 */
public interface DeliveryQueue {
    enum Result {
        SENT,
        FAILED,
        TIMEOUT
    }

    @FunctionalInterface
    interface Channel {
        Result send(String channel, Message message);
    }

    boolean deliverNext(Channel channel);
}
