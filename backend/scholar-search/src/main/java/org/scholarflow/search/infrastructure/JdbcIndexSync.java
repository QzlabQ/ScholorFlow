package org.scholarflow.search.infrastructure;

import java.util.Locale;
import java.util.UUID;
import java.util.function.Consumer;
import java.util.function.Function;
import org.scholarflow.search.api.IndexKind;
import org.scholarflow.search.api.IndexSync;
import org.springframework.jdbc.core.ConnectionCallback;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.datasource.SingleConnectionDataSource;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import tools.jackson.databind.ObjectMapper;

final class JdbcIndexSync implements IndexSync {
    private static final ObjectMapper JSON = new ObjectMapper();
    private final JdbcTemplate database;
    private final SearchConnection connection;

    JdbcIndexSync(JdbcTemplate database, SearchConnection connection) {
        this.database = database;
        this.connection = connection;
    }

    @Override
    public Result processNext() {
        return exclusive(this::process, Result.IDLE);
    }

    @Override
    public void verify() {
        maintenance(IndexRebuilder::verify);
    }

    @Override
    public void rebuild() {
        maintenance(IndexRebuilder::rebuild);
    }

    private void maintenance(Consumer<IndexRebuilder> action) {
        boolean started =
                exclusive(
                        jdbc -> {
                            action.accept(new IndexRebuilder(connection, jdbc));
                            return true;
                        },
                        false);
        if (!started) throw new IllegalStateException("索引同步正在执行，请稍后重试");
    }

    // 一期只有一个同步消费者。会话锁让多实例和重建互斥，不锁业务表，不跨网络持有数据库事务。
    private <T> T exclusive(Function<JdbcClient, T> action, T busy) {
        if (TransactionSynchronizationManager.isActualTransactionActive())
            throw new IllegalStateException("索引同步须在数据库事务外执行");
        return database.execute(
                (ConnectionCallback<T>)
                        c -> {
                            if (!c.getAutoCommit()) throw new IllegalStateException("索引同步需要自动提交");
                            var jdbc = JdbcClient.create(new SingleConnectionDataSource(c, true));
                            if (!jdbc.sql(
                                            "SELECT pg_try_advisory_lock(hashtextextended('scholar.index_task',0))")
                                    .query(Boolean.class)
                                    .single()) return busy;
                            try {
                                return action.apply(jdbc);
                            } finally {
                                jdbc.sql(
                                                "SELECT pg_advisory_unlock(hashtextextended('scholar.index_task',0))")
                                        .query(Boolean.class)
                                        .single();
                            }
                        });
    }

    private record Task(UUID update, UUID lease, String type, UUID id, long version) {}

    private Result process(JdbcClient jdbc) {
        var next =
                jdbc.sql(CLAIM)
                        .query(
                                (rs, n) ->
                                        new Task(
                                                rs.getObject("update_id", UUID.class),
                                                rs.getObject("lease_id", UUID.class),
                                                rs.getString("entity_type"),
                                                rs.getObject("entity_id", UUID.class),
                                                rs.getLong("to_version")))
                        .optional();
        if (next.isEmpty()) return Result.IDLE;
        var task = next.get();
        Result result;
        try {
            result = synchronize(jdbc, task);
        } catch (RuntimeException failed) {
            // 响应或异常可能含有未公开的字段。仅登记可安全展示的错误，按原 update_id 重试。
            result = Result.FAILED;
        }
        var attempts =
                jdbc.sql(FINISH)
                        .param("state", result.name().toLowerCase(Locale.ROOT))
                        .param("update", task.update())
                        .param("lease", task.lease())
                        .query(Integer.class)
                        .optional();
        if (attempts.isEmpty()) return Result.FAILED;
        return result == Result.FAILED && attempts.get() >= 4 ? Result.PAUSED : result;
    }

    private boolean superseded(JdbcClient jdbc, Task task) {
        return jdbc.sql(
                        """
                SELECT EXISTS(SELECT FROM update_record u JOIN index_task t ON t.update_id=u.id
                WHERE u.entity_type=:type AND u.entity_id=:id AND u.to_version>:version)
                """)
                .param("type", task.type())
                .param("id", task.id())
                .param("version", task.version())
                .query(Boolean.class)
                .single();
    }

    private Result synchronize(JdbcClient jdbc, Task task) {
        var kind = IndexKind.valueOf(task.type().toUpperCase(Locale.ROOT));
        // 即使最新版已经删除了 CSS 文档，正式库里仍有该版本的同步依据。
        if (superseded(jdbc, task)) return Result.OBSOLETE;
        var documents = new PublicDocuments(jdbc);
        var data = documents.load(kind, task.id());
        var writer = new IndexConfiguration.Writer(connection, documents);
        if (data.isPresent()) {
            if (JSON.readTree(data.get()).path("record_version").asLong(-1) != task.version())
                return versionMismatch(jdbc, task);
            writer.put(kind, task.id(), data.get(), task.version());
        } else {
            // 以当前公开资格为准。投影为空时仍须核对正式版本，不能按迟到的操作类型盲删。
            String sql =
                    switch (kind) {
                        case ACHIEVEMENT -> "SELECT record_version FROM achievement WHERE id=:id";
                        case SCHOLAR -> "SELECT version FROM scholar WHERE id=:id";
                        case INSTITUTION -> "SELECT version FROM institution WHERE id=:id";
                    };
            if (jdbc.sql(sql).param("id", task.id()).query(Long.class).single() != task.version())
                return versionMismatch(jdbc, task);
            writer.remove(kind, task.id(), task.version());
        }
        return Result.DONE;
    }

    // 读取投影期间可能刚好提交了新版。只有确认新待办已接手，旧项才能结束。
    private Result versionMismatch(JdbcClient jdbc, Task task) {
        return superseded(jdbc, task) ? Result.OBSOLETE : Result.FAILED;
    }

    private static final String CLAIM =
            """
            WITH next AS (
                SELECT i.update_id,u.entity_type,u.entity_id,u.to_version
                FROM index_task i JOIN update_record u ON u.id=i.update_id
                WHERE ((i.state IN ('pending','failed') AND i.ready_at<=now())
                     OR (i.state='running' AND i.lease_until<=now()))
                AND (i.state<>'failed' OR i.attempts<4 OR EXISTS (
                    SELECT FROM update_record r JOIN index_task t ON t.update_id=r.id
                    WHERE r.entity_type=u.entity_type AND r.entity_id=u.entity_id AND r.to_version>u.to_version
                ))
                AND NOT EXISTS (
                    SELECT FROM update_record r JOIN index_task t ON t.update_id=r.id
                    WHERE r.entity_type=u.entity_type AND r.entity_id=u.entity_id
                        AND t.state='running' AND t.lease_until>now())
                ORDER BY i.ready_at,i.update_id
                LIMIT 1 FOR UPDATE OF i SKIP LOCKED
            )
            UPDATE index_task i SET state='running',attempts=attempts+1,
                lease_id=gen_random_uuid(),lease_until=now()+interval '90 seconds'
            FROM next WHERE i.update_id=next.update_id
            RETURNING i.update_id,i.lease_id,next.entity_type,next.entity_id,next.to_version
            """;

    private static final String FINISH =
            """
            UPDATE index_task SET state=:state,lease_id=NULL,lease_until=NULL,
                ready_at=CASE WHEN :state='failed' THEN now() +
                    CASE attempts WHEN 1 THEN interval '30 seconds'
                        WHEN 2 THEN interval '60 seconds' ELSE interval '120 seconds' END
                    ELSE ready_at END,
                last_error=CASE WHEN :state='failed' AND attempts>=4 THEN '索引同步已暂停，请核实后重试'
                                WHEN :state='failed' THEN '索引同步失败，稍后重试' END
            WHERE update_id=:update AND state='running' AND lease_id=:lease AND lease_until>now()
            RETURNING attempts
            """;
}
