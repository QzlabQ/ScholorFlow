package org.scholarflow.worker.config;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.scholarflow.collection.api.CollectionFailure;
import org.scholarflow.collection.api.TaskLeases.FailureKind;
import org.scholarflow.collection.api.TaskLeases.Lease;
import org.scholarflow.search.api.IndexKind;
import org.scholarflow.search.api.SearchWriter;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionStatus;

class TaskIndexSyncTest {
    private final Lease lease =
            new Lease(UUID.randomUUID(), UUID.randomUUID(), UUID.randomUUID(), null);

    @Test
    @SuppressWarnings({"unchecked", "rawtypes"})
    void syncsPendingUpsertAndRemoveAndPropagatesSearchFailure() throws Exception {
        UUID upsertId = UUID.randomUUID();
        UUID removeId = UUID.randomUUID();
        UUID workUpsert = UUID.randomUUID();
        UUID workRemove = UUID.randomUUID();
        var calls = new AtomicInteger();

        JdbcClient jdbc = mock(JdbcClient.class);
        var spec = mock(JdbcClient.StatementSpec.class);
        var mapped = mock(JdbcClient.MappedQuerySpec.class);
        RowMapper[] capturedMapper = new RowMapper[1];

        when(jdbc.sql(any())).thenReturn(spec);
        when(spec.param(any())).thenReturn(spec);
        when(spec.params(any(), any())).thenReturn(spec);
        when(spec.params(any(), any(), any())).thenReturn(spec);
        when(spec.update()).thenReturn(1);
        when(spec.query(any(RowMapper.class)))
                .thenAnswer(
                        q -> {
                            capturedMapper[0] = q.getArgument(0);
                            return mapped;
                        });
        when(mapped.optional())
                .thenAnswer(
                        inv -> {
                            int call = calls.incrementAndGet();
                            if (call > 2) return Optional.empty();
                            var rs = mock(java.sql.ResultSet.class);
                            when(rs.getObject("update_id", UUID.class))
                                    .thenReturn(call == 1 ? upsertId : removeId);
                            when(rs.getObject("entity_id", UUID.class))
                                    .thenReturn(call == 1 ? workUpsert : workRemove);
                            when(rs.getString("action"))
                                    .thenReturn(call == 1 ? "upsert" : "remove");
                            return Optional.of(capturedMapper[0].mapRow(rs, 1));
                        });

        var txManager = mock(PlatformTransactionManager.class);
        when(txManager.getTransaction(any())).thenReturn(mock(TransactionStatus.class));
        var searchWriter = mock(SearchWriter.class);
        when(searchWriter.index(IndexKind.ACHIEVEMENT, workUpsert)).thenReturn(false);

        var sync = new CollectionConfiguration().taskIndexSync(jdbc, txManager, searchWriter);
        sync.syncPending(lease, () -> true);

        verify(searchWriter).index(IndexKind.ACHIEVEMENT, workUpsert);
        verify(searchWriter).remove(IndexKind.ACHIEVEMENT, workUpsert);
        verify(searchWriter).remove(IndexKind.ACHIEVEMENT, workRemove);

        // 搜索不可用时，记录失败并抛出 CollectionFailure(TEMPORARY_SERVER)
        calls.set(0);
        when(searchWriter.index(IndexKind.ACHIEVEMENT, workUpsert))
                .thenThrow(new IllegalStateException("es down"));
        assertThatThrownBy(() -> sync.syncPending(lease, () -> true))
                .isInstanceOfSatisfying(
                        CollectionFailure.class,
                        err ->
                                assertThat(err.failure().kind())
                                        .isEqualTo(FailureKind.TEMPORARY_SERVER));
        verify(searchWriter, times(2)).index(IndexKind.ACHIEVEMENT, workUpsert);
    }
}
