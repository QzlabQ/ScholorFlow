package org.scholarflow.worker.jobs;

import org.scholarflow.search.api.IndexSync;
import org.scholarflow.search.api.IndexSync.Result;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Profile;
import org.springframework.core.env.Environment;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

@Component
@Profile("!test")
@ConditionalOnProperty(name = "scholarflow.search.sync-enabled", havingValue = "true")
final class IndexJob {
    private static final Logger LOG = LoggerFactory.getLogger(IndexJob.class);
    private final IndexSync sync;
    private final boolean enabled;

    IndexJob(IndexSync sync, Environment env) {
        this.sync = sync;
        enabled = !env.getProperty("scholarflow.search.url", "").isBlank();
    }

    @Scheduled(fixedDelay = 1000)
    void poll() {
        if (!enabled) return;
        // 限制单轮工作量。服务中断时不连续消耗其他事项的重试次数。
        for (int i = 0; i < 20; i++) {
            Result result;
            try {
                result = sync.processNext();
            } catch (RuntimeException failed) {
                LOG.warn("Could not process index tasks. Check the worker database connection.");
                return;
            }
            if (result == Result.IDLE) return;
            if (result == Result.PAUSED) {
                LOG.error(
                        "Index synchronization paused after four attempts. Check failed index tasks.");
                return;
            }
            if (result == Result.FAILED) {
                LOG.warn("Index synchronization failed. The task will be retried.");
                return;
            }
        }
    }

    @Scheduled(initialDelay = 3600000, fixedDelay = 3600000)
    void verify() {
        if (!enabled) return;
        try {
            sync.verify();
        } catch (RuntimeException failed) {
            LOG.warn("Could not confirm the public index. Check the backlog and public records.");
        }
    }
}
