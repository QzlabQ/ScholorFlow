package org.scholarflow.worker.jobs;

import org.scholarflow.notification.api.DeliveryQueue;
import org.scholarflow.notification.api.DeliveryQueue.Result;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Profile;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/** 仅模拟投递。测试按需调用，避免定时任务抢先消费测试记录。 */
@Component
@Profile("!test")
@ConditionalOnProperty(name = "scholarflow.notification.mode", havingValue = "mock")
final class NotificationJob {
    private final DeliveryQueue queue;

    NotificationJob(DeliveryQueue queue) {
        this.queue = queue;
    }

    @Scheduled(fixedDelay = 1000)
    void dispatch() {
        // 限制单轮数量，给同一调度器上的采集和心跳任务留出时间。
        for (int i = 0; i < 20; i++) {
            if (!queue.deliverNext(
                    (channel, message) ->
                            switch (channel) {
                                case "mock-failure" -> Result.FAILED;
                                case "mock-timeout" -> Result.TIMEOUT;
                                default -> Result.SENT;
                            })) return;
        }
    }
}
