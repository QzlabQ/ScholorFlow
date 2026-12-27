package org.scholarflow.web.infrastructure;

import java.time.Duration;
import org.scholarflow.search.api.SearchReader;
import org.springframework.boot.health.contributor.Health;
import org.springframework.boot.health.contributor.HealthIndicator;
import org.springframework.boot.health.contributor.Status;
import org.springframework.stereotype.Component;

/** 只用网站查询权限核对三个别名，避免申请集群管理权限。 */
@Component
public final class SearchHealthIndicator implements HealthIndicator {
    private static final Health DEGRADED = Health.status("DEGRADED").build();
    private final SearchReader reader;
    private Health last;
    private long checkedAt;

    public SearchHealthIndicator(SearchReader reader) {
        this.reader = reader;
    }

    public boolean available() {
        return health().getStatus().equals(Status.UP);
    }

    @Override
    public synchronized Health health() {
        // 合并短时间内的探测。真实查询仍须单独处理请求期间发生的中断。
        if (last == null || System.nanoTime() - checkedAt >= Duration.ofSeconds(2).toNanos()) {
            last = reader.available() ? Health.up().build() : DEGRADED;
            checkedAt = System.nanoTime();
        }
        return last;
    }
}
