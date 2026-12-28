package org.scholarflow.statistics.application;

import org.scholarflow.statistics.api.StatisticsQuery;
import org.scholarflow.statistics.domain.StatisticsSnapshot;

/** 在一致读取中提供统计需要的公开成果和覆盖状态。 */
public interface StatisticsRepository {
    /** Reads the committed public-data epoch without loading the statistics inputs. */
    long currentPublicVersion();

    StatisticsSnapshot load(StatisticsQuery query);
}
