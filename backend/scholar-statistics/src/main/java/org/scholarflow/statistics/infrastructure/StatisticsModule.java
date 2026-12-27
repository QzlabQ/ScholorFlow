package org.scholarflow.statistics.infrastructure;

import java.time.Clock;
import javax.sql.DataSource;
import org.scholarflow.statistics.api.RelationStatistics;
import org.scholarflow.statistics.api.StatisticsService;
import org.scholarflow.statistics.application.PublicRelationStatistics;
import org.scholarflow.statistics.application.PublicStatisticsService;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.transaction.PlatformTransactionManager;

@Configuration(proxyBeanMethods = false)
public class StatisticsModule {
    @Bean
    Clock statisticsClock() {
        return Clock.systemUTC();
    }

    @Bean
    JdbcStatisticsRepository statisticsRepository(
            DataSource dataSource, PlatformTransactionManager transactionManager) {
        return new JdbcStatisticsRepository(dataSource, transactionManager);
    }

    @Bean
    StatisticsService statisticsService(
            JdbcStatisticsRepository repository, Clock statisticsClock) {
        return new PublicStatisticsService(repository, statisticsClock);
    }

    @Bean
    RelationStatistics relationStatistics(
            JdbcStatisticsRepository repository, Clock statisticsClock) {
        return new PublicRelationStatistics(
                repository::loadRelations, repository::currentPublicVersion, statisticsClock);
    }
}
