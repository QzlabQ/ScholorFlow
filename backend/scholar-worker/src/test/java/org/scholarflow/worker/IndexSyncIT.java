package org.scholarflow.worker;

import static org.assertj.core.api.Assertions.*;
import static org.scholarflow.search.api.IndexKind.*;
import static org.scholarflow.search.api.IndexSync.Result.*;

import java.time.OffsetDateTime;
import java.util.*;
import org.junit.jupiter.api.Test;
import org.scholarflow.common.api.AuditTrail;
import org.scholarflow.common.api.Operator;
import org.scholarflow.common.api.RequestContext;
import org.scholarflow.common.testing.RoleDatabase;
import org.scholarflow.notification.infrastructure.AuditConfiguration;
import org.scholarflow.processing.api.MatchDecisions;
import org.scholarflow.processing.infrastructure.JdbcMatchDecisions;
import org.scholarflow.search.api.IndexKind;
import org.scholarflow.search.api.PublicSearch;
import org.scholarflow.search.api.SearchRequest;
import org.scholarflow.search.infrastructure.JdbcPublicSearch;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.SingleConnectionDataSource;
import org.springframework.jdbc.support.JdbcTransactionManager;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.client.RestClientException;

class IndexSyncIT extends IndexFixture {
    @Test
    void issue101RealUndoRejectsOldIndexTasksAndRestoresSeparateSources() throws Exception {
        UUID master = paper(2024);
        UUID absorbed = paper(2024);
        jdbc.sql("UPDATE paper SET doi=NULL WHERE achievement_id=?").param(absorbed).update();
        UUID secondSource;
        try (var sourceConnection = database.openConnection(RoleDatabase.Role.WEB)) {
            secondSource =
                    JdbcClient.create(new SingleConnectionDataSource(sourceConnection, true))
                            .sql(
                                    "INSERT INTO data_source(source_name,endpoint,license_note,verified_at,enabled) "
                                            + "VALUES ('second catalog','https://example.invalid/second','test',now(),true) RETURNING id")
                            .query(UUID.class)
                            .single();
        }
        UUID extraRecord =
                insert(
                        "INSERT INTO source_record(source_id,source_record_id,source_url,collected_at,last_seen_at,license_note,raw_ref,digest) "
                                + "VALUES (?,'second','https://example.invalid/second/item',now(),now(),'test','private-key',repeat('c',64)) RETURNING id",
                        secondSource);
        jdbc.sql("INSERT INTO achievement_source(achievement_id,record_id) VALUES (?,?)")
                .params(absorbed, extraRecord)
                .update();
        visibility(absorbed, "private");
        drainSync();
        assertThat(hits(ACHIEVEMENT, master).size()).isOne();
        assertThat(hits(ACHIEVEMENT, absorbed).size()).isZero();
        UUID oldMaster = task(master, 1);
        UUID oldAbsorbed = task(absorbed, 2);
        UUID candidateId = candidate(master, absorbed);

        try (var connection = database.openConnection(RoleDatabase.Role.WEB);
                var context = new AnnotationConfigApplicationContext()) {
            var dataSource = new SingleConnectionDataSource(connection, true);
            var web = JdbcClient.create(dataSource);
            context.registerBean(JdbcClient.class, () -> web);
            context.register(AuditConfiguration.class);
            context.refresh();
            var decisions = new JdbcMatchDecisions(web, context.getBean(AuditTrail.class));
            var transaction = new TransactionTemplate(new DataSourceTransactionManager(dataSource));
            var actor =
                    new RequestContext(
                            UUID.randomUUID(), "1.0", Optional.of(new Operator.Human(reviewer)));
            var snapshot = decisions.prepareMergeSnapshot(candidateId, master).orElseThrow();
            var merged =
                    transaction.execute(
                            status ->
                                    decisions.decide(
                                            actor,
                                            candidateId,
                                            new MatchDecisions.Request(
                                                    MatchDecisions.Decision.accepted,
                                                    1,
                                                    2,
                                                    "v1",
                                                    master,
                                                    List.of()),
                                            UUID.randomUUID(),
                                            "matching/merges/issue101-index.json",
                                            snapshot.json()));
            assertThat(merged.recordVersion()).isEqualTo(2L);
            assertThat(
                            web.sql(
                                            "SELECT count(*) FROM achievement_source WHERE achievement_id=?")
                                    .param(master)
                                    .query(Integer.class)
                                    .single())
                    .isEqualTo(2);

            var undone =
                    transaction.execute(
                            status ->
                                    decisions.undoMerge(
                                            actor,
                                            merged.mergeId(),
                                            2,
                                            UUID.randomUUID(),
                                            snapshot.json()));
            assertThat(undone.recordVersion()).isEqualTo(3L);
            assertThat(
                            web.sql("SELECT record_version FROM achievement WHERE id=?")
                                    .param(absorbed)
                                    .query(Long.class)
                                    .single())
                    .isEqualTo(3L);
            assertThat(
                            web.sql(
                                            "SELECT count(*) FROM achievement_source WHERE achievement_id=?")
                                    .param(master)
                                    .query(Integer.class)
                                    .single())
                    .isOne();
            assertThat(
                            web.sql(
                                            "SELECT count(*) FROM achievement_source WHERE achievement_id=?")
                                    .param(absorbed)
                                    .query(Integer.class)
                                    .single())
                    .isEqualTo(2);
            assertThat(
                            web.sql(
                                            "SELECT achievement_id FROM achievement_source WHERE record_id=?")
                                    .param(extraRecord)
                                    .query(UUID.class)
                                    .single())
                    .isEqualTo(absorbed);
        }
        drainSync();
        assertThat(hits(ACHIEVEMENT, master).at("/0/_source/record_version").asLong())
                .isEqualTo(3L);
        assertThat(hits(ACHIEVEMENT, absorbed).size()).isZero();
        replayObsolete(oldMaster);
        replayObsolete(oldAbsorbed);
        assertThat(hits(ACHIEVEMENT, master).at("/0/_source/record_version").asLong())
                .isEqualTo(3L);
        assertThat(hits(ACHIEVEMENT, absorbed).size()).isZero();
        sync.verify();
    }

    private void drainSync() {
        for (int i = 0; i < 10; i++) {
            var result = sync.processNext();
            if (result == IDLE) return;
            assertThat(result).isIn(DONE, OBSOLETE);
        }
        fail("Index synchronization did not become idle");
    }

    private UUID task(UUID work, int version) {
        return jdbc.sql(
                        """
                        SELECT t.update_id FROM index_task t JOIN update_record u ON t.update_id=u.id
                        WHERE u.entity_type='achievement' AND u.entity_id=? AND u.to_version=?
                        """)
                .params(work, version)
                .query(UUID.class)
                .single();
    }

    private void visibility(UUID work, String value) {
        new TransactionTemplate(worker.getBean(PlatformTransactionManager.class))
                .executeWithoutResult(
                        status -> {
                            audit();
                            assertThat(
                                            jdbc.sql(
                                                            "UPDATE achievement SET visibility=?,record_version=record_version+1 WHERE id=?")
                                                    .params(value, work)
                                                    .update())
                                    .isOne();
                        });
    }

    private OffsetDateTime databaseTime() {
        return jdbc.sql("SELECT clock_timestamp()").query(OffsetDateTime.class).single();
    }

    // T-11：批次进度由 BatchCommitsIT 核对，这里让真实索引拒绝已提交成果的写入。
    @Test
    void retriesOnlyFailedWriteWithoutRepeatingBusinessChange() throws Exception {
        UUID work = paper(2024);
        UUID id = task(work, 1);
        String settings = "/" + ACHIEVEMENT.alias() + "/_settings";
        request("PUT", settings, "{\"index.blocks.write\":true}");
        try {
            for (int seconds : List.of(30, 60, 120)) {
                var before = databaseTime();
                assertThat(sync.processNext()).isEqualTo(FAILED);
                var retry =
                        jdbc.sql(
                                        """
                                SELECT ready_at FROM index_task WHERE update_id=? AND state='failed'
                                  AND last_error='索引同步失败，稍后重试' AND lease_id IS NULL
                                """)
                                .param(id)
                                .query(OffsetDateTime.class)
                                .single();
                assertThat(retry)
                        .isBetween(
                                before.plusSeconds(seconds), databaseTime().plusSeconds(seconds));
                assertThat(sync.processNext()).isEqualTo(IDLE);
                jdbc.sql("UPDATE index_task SET ready_at=now() WHERE update_id=?")
                        .param(id)
                        .update();
            }
            assertThat(
                            jdbc.sql("SELECT record_version FROM public_work WHERE id=?")
                                    .param(work)
                                    .query(Long.class)
                                    .single())
                    .isOne();
            assertThat(hits(ACHIEVEMENT, work).size()).isZero();
        } finally {
            request("PUT", settings, "{\"index.blocks.write\":false}");
        }
        assertThat(sync.processNext()).isEqualTo(DONE);
        assertThat(sync.processNext()).isEqualTo(IDLE);
        assertThat(hits(ACHIEVEMENT, work).at("/0/_source/record_version").asLong()).isOne();
        assertThat(
                        jdbc.sql(
                                        """
                        SELECT attempts FROM index_task WHERE update_id=? AND state='done'
                          AND last_error IS NULL AND lease_id IS NULL
                        """)
                                .param(id)
                                .query(Integer.class)
                                .single())
                .isEqualTo(4);
        assertThat(
                        jdbc.sql("SELECT count(*) FROM update_record WHERE entity_id=?")
                                .param(work)
                                .query(Integer.class)
                                .single())
                .isOne();
    }

    // QA-04 / T-11、T-16、T-24。读写恢复后先查旧索引，再处理撤回和迟到的旧写入。
    @Test
    void withdrawalSurvivesSearchOutageAndRepeatedSync() throws Exception {
        var withdrawn = paper(2024, "https://example.invalid/withdrawn", "Recovery108 A");
        var retained = paper(2024, "https://example.invalid/retained", "Recovery108 B");
        assertThat(sync.processNext()).isEqualTo(DONE);
        assertThat(sync.processNext()).isEqualTo(DONE);
        assertThat(hits(ACHIEVEMENT, withdrawn).size()).isOne();
        try (var connection = database.openConnection(RoleDatabase.Role.WEB)) {
            var web = new SingleConnectionDataSource(connection, true);
            var search =
                    new JdbcPublicSearch(
                            reader, JdbcClient.create(web), new JdbcTransactionManager(web));
            var before = search.page(recoveryQuery(null)).orElseThrow();
            assertThat(before.path("total").asInt()).isEqualTo(2);
            var snapshot = UUID.fromString(before.path("snapshot_token").asString());

            String settings = "/" + ACHIEVEMENT.alias() + "/_settings";
            request("PUT", settings, "{\"index.blocks.read\":true,\"index.blocks.write\":true}");
            try {
                visibility(withdrawn, "private");
                assertThat(sync.processNext()).isEqualTo(FAILED);
                assertThatThrownBy(() -> search.page(recoveryQuery(null)))
                        .isInstanceOf(RestClientException.class);
                assertOnlyRetained(search, snapshot, retained);
            } finally {
                request(
                        "PUT",
                        settings,
                        "{\"index.blocks.read\":false,\"index.blocks.write\":false}");
            }

            // 此时旧文档仍命中，公开页必须根据正式库排除它。
            assertThat(hits(ACHIEVEMENT, withdrawn).size()).isOne();
            assertOnlyRetained(search, null, retained);
            UUID removal = task(withdrawn, 2);
            assertThat(
                            jdbc.sql(
                                            "UPDATE index_task SET ready_at=now() WHERE update_id=? AND state='failed' AND attempts=1")
                                    .param(removal)
                                    .update())
                    .isOne();
            assertThat(sync.processNext()).isEqualTo(DONE);
            assertThat(hits(ACHIEVEMENT, withdrawn).size()).isZero();
            assertThat(
                            jdbc.sql(
                                            "UPDATE index_task SET state='pending',ready_at=now() WHERE update_id=? AND state='done' AND attempts=2")
                                    .param(removal)
                                    .update())
                    .isOne();
            assertThat(sync.processNext()).isEqualTo(DONE);
            replayObsolete(task(withdrawn, 1));
            assertThat(sync.processNext()).isEqualTo(IDLE);
            assertThat(hits(ACHIEVEMENT, withdrawn).size()).isZero();
            assertOnlyRetained(search, null, retained);
            assertOnlyRetained(search, snapshot, retained);
        }
    }

    private SearchRequest recoveryQuery(UUID snapshot) {
        return new SearchRequest(
                ACHIEVEMENT,
                "recovery108",
                Set.of(),
                null,
                null,
                Set.of(),
                Set.of(),
                Set.of(),
                SearchRequest.Sort.relevance,
                1,
                20,
                snapshot);
    }

    private void assertOnlyRetained(PublicSearch search, UUID snapshot, UUID retained) {
        var page = search.page(recoveryQuery(snapshot)).orElseThrow();
        assertThat(page.path("total").asInt()).isOne();
        assertThat(page.path("items").size()).isOne();
        assertThat(page.at("/items/0/achievement_id").asString()).isEqualTo(retained.toString());
        assertThat(page.at("/facets/year/0/count").asInt()).isOne();
        if (snapshot != null) assertThat(page.path("visibility_changed").asBoolean()).isTrue();
    }

    @Test
    void waitsForManualResumptionAfterFourFailures() throws Exception {
        UUID work = paper(2024);
        UUID id = task(work, 1);
        String settings = "/" + ACHIEVEMENT.alias() + "/_settings";
        request("PUT", settings, "{\"index.blocks.write\":true}");
        try {
            for (int attempt = 1; attempt <= 4; attempt++) {
                assertThat(sync.processNext()).isEqualTo(attempt == 4 ? PAUSED : FAILED);
                assertThat(
                                jdbc.sql(
                                                "UPDATE index_task SET ready_at=now() WHERE update_id=? AND state='failed' AND attempts=?")
                                        .params(id, attempt)
                                        .update())
                        .isOne();
            }
        } finally {
            request("PUT", settings, "{\"index.blocks.write\":false}");
        }
        assertThat(sync.processNext()).isEqualTo(IDLE);
        assertThat(hits(ACHIEVEMENT, work).size()).isZero();
        jdbc.sql("UPDATE index_task SET state='pending' WHERE update_id=?").param(id).update();
        assertThat(sync.processNext()).isEqualTo(DONE);
        assertThat(hits(ACHIEVEMENT, work).size()).isOne();
    }

    @Test
    void refusesToRunInsideBusinessTransaction() {
        new TransactionTemplate(worker.getBean(PlatformTransactionManager.class))
                .executeWithoutResult(
                        status -> {
                            assertThatThrownBy(sync::processNext)
                                    .isInstanceOf(IllegalStateException.class);
                            assertThatThrownBy(sync::rebuild)
                                    .isInstanceOf(IllegalStateException.class);
                        });
    }

    @Test
    void takesOverInterruptedSyncOnlyAfterLeaseExpires() throws Exception {
        UUID work = paper(2025);
        UUID id = task(work, 1);
        jdbc.sql(
                        """
                        UPDATE index_task SET state='running',attempts=1,lease_id=gen_random_uuid(),
                            lease_until=now()+interval '1 hour' WHERE update_id=?
                        """)
                .param(id)
                .update();
        assertThat(sync.processNext()).isEqualTo(IDLE);
        assertThat(hits(ACHIEVEMENT, work).size()).isZero();
        jdbc.sql("UPDATE index_task SET lease_until=now()-interval '1 second' WHERE update_id=?")
                .param(id)
                .update();
        assertThat(sync.processNext()).isEqualTo(DONE);
        assertThat(hits(ACHIEVEMENT, work).size()).isOne();
        assertThat(
                        jdbc.sql(
                                        "SELECT attempts FROM index_task WHERE update_id=? AND state='done' AND lease_id IS NULL")
                                .param(id)
                                .query(Integer.class)
                                .single())
                .isEqualTo(2);
    }

    private UUID candidate(UUID master, UUID work) {
        return insert(
                """
                INSERT INTO match_candidate(entity_type,left_id,right_id,evidence_level,evidence_ref,algorithm_version)
                VALUES ('achievement',?,?,'strong','sample','v1') RETURNING id
                """,
                master,
                work);
    }

    // 模拟审核事务的正式写入，合并和撤销均改变两项成果的署名和版本。
    private void moveCredit(JdbcClient web, UUID credit, UUID master, UUID work, boolean merge) {
        web.sql(
                        """
                        SELECT set_config('sf.request_id',gen_random_uuid()::text,true),
                               set_config('sf.actor_id',?::text,true),set_config('sf.reason',?,true)
                        """)
                .params(reviewer, merge ? "merge" : "undoMerge")
                .query((r, n) -> r.getString(1))
                .single();
        assertThat(
                        web.sql("UPDATE contribution SET achievement_id=? WHERE id=?")
                                .params(merge ? master : work, credit)
                                .update())
                .isOne();
        assertThat(
                        web.sql(
                                        """
                        UPDATE achievement SET record_version=record_version+1,
                            visibility=CASE WHEN id=? THEN ? ELSE visibility END WHERE id IN (?,?)
                        """)
                                .params(work, merge ? "private" : "public", master, work)
                                .update())
                .isEqualTo(2);
    }

    // T-17：旧的公开事项不能复活被合并的成果，旧的移除事项也不能删除撤销后恢复的署名。
    @Test
    void ignoresLateWritesAndRemovalsAfterMergeAndRollback() throws Exception {
        UUID master = paper(2025);
        UUID work = paper(2024);
        UUID author = scholar(null);
        UUID credit =
                insert(
                        "INSERT INTO contribution(achievement_id,raw_name,scholar_id,confirmed) VALUES (?,'王宁',?,true) RETURNING id",
                        work,
                        author);
        assertThat(sync.processNext()).isEqualTo(DONE);
        assertThat(sync.processNext()).isEqualTo(DONE);
        try (var connection = database.openConnection(RoleDatabase.Role.WEB)) {
            var web = JdbcClient.create(new SingleConnectionDataSource(connection, true));
            assertThat(
                            web.sql(
                                            "UPDATE match_candidate SET decision='rejected',reviewer_id=? WHERE id=?")
                                    .params(reviewer, candidate(master, work))
                                    .update())
                    .isOne();
            assertThat(
                            jdbc.sql("SELECT count(*) FROM public_work WHERE id IN (?,?)")
                                    .params(master, work)
                                    .query(Integer.class)
                                    .single())
                    .isEqualTo(2);

            UUID accepted = candidate(master, work);
            connection.setAutoCommit(false);
            // merge_check 要求写入合并记录时，被合并的成果已停止公开。
            moveCredit(web, credit, master, work, true);
            UUID merge =
                    web.sql(
                                    """
                            WITH decision AS (
                              UPDATE match_candidate SET decision='accepted',reviewer_id=? WHERE id=? RETURNING *
                            ), logged AS (
                              INSERT INTO audit_log(request_id,object_type,object_id,operator_id,action,reason)
                              SELECT gen_random_uuid(),'achievement',left_id,reviewer_id,'merge','confirmed'
                              FROM decision RETURNING id
                            )
                            INSERT INTO merge_event(candidate_id,master_id,absorbed_id,decision_log_id,
                                                    before_ref,provenance,algorithm_version)
                            SELECT d.id,d.left_id,d.right_id,l.id,'snapshot','{}',d.algorithm_version
                            FROM decision d,logged l RETURNING id
                            """)
                            .params(reviewer, accepted)
                            .query(UUID.class)
                            .single();
            connection.commit();
            assertThat(sync.processNext()).isEqualTo(DONE);
            assertThat(sync.processNext()).isEqualTo(DONE);
            replayObsolete(task(work, 1));
            assertThat(hits(ACHIEVEMENT, work).size()).isZero();
            assertThat(hits(ACHIEVEMENT, master).at("/0/_source/author_ids/0").asString())
                    .isEqualTo(author.toString());
            assertThat(
                            jdbc.sql("SELECT visibility FROM achievement WHERE id=?")
                                    .param(work)
                                    .query(String.class)
                                    .single())
                    .isEqualTo("private");

            assertThat(
                            web.sql(
                                            """
                            WITH undo AS (
                              INSERT INTO audit_log(request_id,object_type,object_id,operator_id,action,reason)
                              VALUES (gen_random_uuid(),'merge',?,?,'undoMerge','verified') RETURNING id,object_id
                            )
                            UPDATE merge_event m SET rollback_log_id=undo.id FROM undo
                            WHERE m.id=undo.object_id AND m.rollback_log_id IS NULL
                            """)
                                    .params(merge, reviewer)
                                    .update())
                    .isOne();
            moveCredit(web, credit, master, work, false);
            connection.commit();
        }
        assertThat(sync.processNext()).isEqualTo(DONE);
        assertThat(sync.processNext()).isEqualTo(DONE);
        replayObsolete(task(work, 2));
        var restored = hits(ACHIEVEMENT, work).at("/0/_source");
        assertThat(restored.path("record_version").asLong()).isEqualTo(3);
        assertThat(restored.at("/author_ids/0").asString()).isEqualTo(author.toString());
        assertThat(hits(ACHIEVEMENT, master).at("/0/_source/author_ids").size()).isZero();
        assertThat(
                        jdbc.sql("SELECT achievement_id FROM contribution WHERE id=?")
                                .param(credit)
                                .query(UUID.class)
                                .single())
                .isEqualTo(work);
    }

    private void replayObsolete(UUID id) {
        assertThat(
                        jdbc.sql(
                                        "UPDATE index_task SET state='pending',ready_at=now() WHERE update_id=? AND state='done'")
                                .param(id)
                                .update())
                .isOne();
        assertThat(sync.processNext()).isEqualTo(OBSOLETE);
        assertThat(
                        jdbc.sql("SELECT state FROM index_task WHERE update_id=?")
                                .param(id)
                                .query(String.class)
                                .single())
                .isEqualTo("obsolete");
    }

    private Map<IndexKind, String> aliases() throws Exception {
        var result = new EnumMap<IndexKind, String>(IndexKind.class);
        for (IndexKind kind : IndexKind.values()) {
            var indices = request("GET", "/_alias/" + kind.alias(), "").propertyNames();
            assertThat(indices).hasSize(1);
            result.put(kind, indices.iterator().next());
        }
        return result;
    }

    private UUID institution(String name) {
        UUID id =
                insert(
                        "INSERT INTO institution(name,is_public) VALUES (?,true) RETURNING id",
                        name);
        jdbc.sql(
                        "INSERT INTO profile_source(institution_id,record_id,display_allowed) VALUES (?,?,true)")
                .params(id, source())
                .update();
        return id;
    }

    @Test
    void switchesAllAliasesOnlyAfterRebuildingCurrentPublicData() throws Exception {
        UUID work = paper(2025);
        UUID first = institution("甲大学"), second = institution("乙大学");
        jdbc.sql("INSERT INTO achievement_institution VALUES (?,?),(?,?)")
                .params(work, first, work, second)
                .update();
        assertThat(sync.processNext()).isEqualTo(DONE);
        UUID withdrawn = paper(2024);
        assertThat(sync.processNext()).isEqualTo(DONE);
        visibility(withdrawn, "private");
        var previous = aliases();

        // 重建中途遇到不能公开的来源地址，读取别名仍应指向原来的三个索引。
        UUID person = insert("INSERT INTO scholar(name,is_public) VALUES ('王宁',true) RETURNING id");
        jdbc.sql(
                        "INSERT INTO profile_source(scholar_id,record_id,display_allowed) VALUES (?,?,true)")
                .params(person, source("https://private@example.invalid/item"))
                .update();
        assertThatThrownBy(sync::rebuild).isInstanceOf(RuntimeException.class);
        assertThat(aliases()).isEqualTo(previous);
        assertThat(hits(ACHIEVEMENT, work).size()).isOne();
        jdbc.sql("UPDATE profile_source SET display_allowed=false WHERE scholar_id=?")
                .param(person)
                .update();
        UUID approved = scholar(null), namesake = scholar(null);
        writer.remove(ACHIEVEMENT, work);
        assertThat(hits(ACHIEVEMENT, work).size()).isZero();
        assertThat(hits(ACHIEVEMENT, withdrawn).size()).isOne();
        assertThatThrownBy(sync::verify).isInstanceOf(RuntimeException.class);

        sync.rebuild();
        aliases().forEach((kind, index) -> assertThat(index).isNotEqualTo(previous.get(kind)));
        assertThat(hits(ACHIEVEMENT, work).at("/0/_source/institution_ids").values())
                .extracting(id -> id.asString())
                .containsExactlyInAnyOrder(first.toString(), second.toString());
        assertThat(hits(ACHIEVEMENT, withdrawn).size()).isZero();
        assertThat(hits(SCHOLAR, person).size()).isZero();
        assertThat(approved).isNotEqualTo(namesake);
        for (UUID id : List.of(approved, namesake)) {
            var doc = hits(SCHOLAR, id).at("/0/_source");
            assertThat(doc.path("name").asString()).isEqualTo("王宁");
            assertThat(doc.path("scholar_id").asString()).isEqualTo(id.toString());
        }
        assertThat(sync.processNext()).isEqualTo(DONE);
        assertThat(sync.processNext()).isEqualTo(IDLE);
        sync.verify();
    }
}
