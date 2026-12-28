package org.scholarflow.worker.config;

import java.util.Optional;
import java.util.UUID;
import java.util.function.BooleanSupplier;
import org.scholarflow.collection.api.CollectionFailure;
import org.scholarflow.collection.api.CollectionRunner;
import org.scholarflow.collection.api.TaskIndexSync;
import org.scholarflow.collection.api.TaskLeases;
import org.scholarflow.collection.config.BatchCommitConfiguration;
import org.scholarflow.collection.config.BatchConfiguration;
import org.scholarflow.collection.config.LeaseConfiguration;
import org.scholarflow.collection.config.RunnerConfiguration;
import org.scholarflow.collection.config.SourceConfiguration;
import org.scholarflow.search.api.IndexKind;
import org.scholarflow.search.api.SearchWriter;
import org.scholarflow.worker.jobs.CollectionJob;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

@Configuration(proxyBeanMethods = false)
@Import({
    LeaseConfiguration.class,
    BatchConfiguration.class,
    BatchCommitConfiguration.class,
    SourceConfiguration.class,
    RunnerConfiguration.class
})
class CollectionConfiguration {
    @Bean
    TaskIndexSync taskIndexSync(
            JdbcClient jdbc, PlatformTransactionManager manager, SearchWriter searchWriter) {
        return new JdbcTaskIndexSync(jdbc, new TransactionTemplate(manager), searchWriter);
    }

    @Bean
    @ConditionalOnProperty(name = "scholarflow.collection.enabled", havingValue = "true")
    CollectionJob collectionJob(TaskLeases leases, Optional<CollectionRunner> runner) {
        return new CollectionJob(leases, runner);
    }

    private static final class JdbcTaskIndexSync implements TaskIndexSync {
        private final JdbcClient jdbc;
        private final TransactionTemplate transaction;
        private final SearchWriter searchWriter;

        private JdbcTaskIndexSync(
                JdbcClient jdbc, TransactionTemplate transaction, SearchWriter searchWriter) {
            this.jdbc = jdbc;
            this.transaction = transaction;
            this.searchWriter = searchWriter;
        }

        private record Pending(UUID updateId, UUID entityId, String action) {}

        @Override
        public void syncPending(TaskLeases.Lease lease, BooleanSupplier active) {
            while (active.getAsBoolean()) {
                UUID runId = UUID.randomUUID();
                Pending pending =
                        transaction.execute(
                                status -> {
                                    var next =
                                            jdbc.sql(
                                                            """
                                            SELECT i.update_id, u.entity_id, i.action
                                              FROM index_task i
                                              JOIN update_record u ON u.id = i.update_id
                                              JOIN processing_batch b ON b.id = u.batch_id
                                             WHERE b.task_id = ?
                                               AND (i.state IN ('pending', 'failed')
                                                    OR (i.state = 'running' AND i.lease_until <= clock_timestamp()))
                                               AND u.entity_type = 'achievement'
                                             ORDER BY i.ready_at, i.update_id
                                             LIMIT 1
                                             FOR UPDATE OF i SKIP LOCKED
                                            """)
                                                    .param(lease.taskId())
                                                    .query(
                                                            (rs, n) ->
                                                                    new Pending(
                                                                            rs.getObject(
                                                                                    "update_id",
                                                                                    UUID.class),
                                                                            rs.getObject(
                                                                                    "entity_id",
                                                                                    UUID.class),
                                                                            rs.getString("action")))
                                                    .optional();
                                    if (next.isEmpty()) return null;
                                    jdbc.sql(
                                                    """
                                            UPDATE index_task
                                               SET state = 'running',
                                                   lease_id = ?,
                                                   lease_until = clock_timestamp() + interval '60 seconds'
                                             WHERE update_id = ?
                                            """)
                                            .params(runId, next.get().updateId())
                                            .update();
                                    return next.get();
                                });
                if (pending == null) return;
                try {
                    if ("upsert".equals(pending.action())) {
                        if (!searchWriter.index(IndexKind.ACHIEVEMENT, pending.entityId())) {
                            searchWriter.remove(IndexKind.ACHIEVEMENT, pending.entityId());
                        }
                    } else {
                        searchWriter.remove(IndexKind.ACHIEVEMENT, pending.entityId());
                    }
                    transaction.executeWithoutResult(
                            status ->
                                    jdbc.sql(
                                                    """
                                            UPDATE index_task
                                               SET state = 'done',
                                                   attempts = attempts + 1,
                                                   lease_id = NULL,
                                                   lease_until = NULL,
                                                   last_error = NULL
                                             WHERE update_id = ? AND lease_id = ?
                                            """)
                                            .params(pending.updateId(), runId)
                                            .update());
                } catch (RuntimeException error) {
                    transaction.executeWithoutResult(
                            status ->
                                    jdbc.sql(
                                                    """
                                            UPDATE index_task
                                               SET state = 'failed',
                                                   attempts = attempts + 1,
                                                   lease_id = NULL,
                                                   lease_until = NULL,
                                                   last_error = ?
                                             WHERE update_id = ? AND lease_id = ?
                                            """)
                                            .params(
                                                    error.getClass().getSimpleName(),
                                                    pending.updateId(),
                                                    runId)
                                            .update());
                    throw new CollectionFailure(
                            new TaskLeases.Failure(TaskLeases.FailureKind.TEMPORARY_SERVER, null));
                }
            }
        }
    }
}
