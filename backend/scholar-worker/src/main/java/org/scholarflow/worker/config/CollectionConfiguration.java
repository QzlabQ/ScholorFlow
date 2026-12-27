package org.scholarflow.worker.config;

import java.util.Optional;
import org.scholarflow.collection.api.CollectionRunner;
import org.scholarflow.collection.api.TaskLeases;
import org.scholarflow.collection.config.BatchCommitConfiguration;
import org.scholarflow.collection.config.BatchConfiguration;
import org.scholarflow.collection.config.LeaseConfiguration;
import org.scholarflow.worker.jobs.CollectionJob;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Import;

@Configuration(proxyBeanMethods = false)
@Import({LeaseConfiguration.class, BatchConfiguration.class, BatchCommitConfiguration.class})
class CollectionConfiguration {
    @Bean
    @ConditionalOnProperty(name = "scholarflow.collection.enabled", havingValue = "true")
    CollectionJob collectionJob(TaskLeases leases, Optional<CollectionRunner> runner) {
        return new CollectionJob(leases, runner);
    }
}
