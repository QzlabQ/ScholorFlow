package org.scholarflow.collection.config;

import org.scholarflow.collection.api.BatchCommits;
import org.scholarflow.collection.api.TaskLeases;
import org.scholarflow.collection.infrastructure.JdbcBatchCommits;
import org.scholarflow.common.api.AuditTrail;
import org.scholarflow.common.api.ObjectStorage;
import org.scholarflow.processing.api.WorkWriter;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.transaction.PlatformTransactionManager;

@Configuration(proxyBeanMethods = false)
public class BatchCommitConfiguration {
    @Bean
    BatchCommits batchCommits(
            JdbcClient jdbc,
            PlatformTransactionManager manager,
            TaskLeases leases,
            ObjectStorage sourceStorage,
            WorkWriter writer,
            AuditTrail audit) {
        return new JdbcBatchCommits(jdbc, manager, leases, sourceStorage, writer, audit);
    }
}
