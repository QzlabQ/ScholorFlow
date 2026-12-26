package org.scholarflow.web;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.nio.file.Path;
import java.sql.Connection;
import java.sql.SQLException;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import javax.sql.DataSource;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.io.TempDir;
import org.scholarflow.collection.config.BatchConfiguration;
import org.scholarflow.common.api.ObjectReference;
import org.scholarflow.common.api.Operator;
import org.scholarflow.common.api.RequestContext;
import org.scholarflow.common.testing.RoleDatabase;
import org.scholarflow.notification.infrastructure.AuditConfiguration;
import org.scholarflow.processing.api.*;
import org.scholarflow.processing.api.WorkWriter.Saved;
import org.scholarflow.processing.api.WorkWriter.Status;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.datasource.AbstractDataSource;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.transaction.IllegalTransactionStateException;
import org.springframework.transaction.annotation.EnableTransactionManagement;
import org.springframework.transaction.support.TransactionTemplate;

/** 通过采集配置装配真实写入和审计服务，分别从后台事务和网站连接核实结果。 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class WorkWriterIT {
    private final RoleDatabase database = new RoleDatabase();
    private final RequestContext request =
            new RequestContext(
                    UUID.randomUUID(), "1.0", Optional.of(new Operator.SystemActor("collection")));
    private ConfigurableApplicationContext app;
    private final AnnotationConfigApplicationContext worker =
            new AnnotationConfigApplicationContext();
    private JdbcClient web;
    private JdbcClient jdbc;
    private TransactionTemplate tx;
    private WorkWriter writer;

    @EnableTransactionManagement
    static class Transactions {}

    @BeforeAll
    void start(@TempDir Path root) throws Exception {
        app = database.start(WebApplication.class, root, RoleDatabase.Role.WEB);
        web = app.getBean(JdbcClient.class);
        DataSource source =
                new AbstractDataSource() {
                    public Connection getConnection() throws SQLException {
                        return database.openConnection(RoleDatabase.Role.WORKER);
                    }

                    public Connection getConnection(String name, String password) {
                        throw new UnsupportedOperationException();
                    }
                };
        jdbc = JdbcClient.create(source);
        var manager = new DataSourceTransactionManager(source);
        tx = new TransactionTemplate(manager);
        worker.registerBean(JdbcClient.class, () -> jdbc);
        worker.registerBean(DataSourceTransactionManager.class, () -> manager);
        worker.register(Transactions.class, AuditConfiguration.class, BatchConfiguration.class);
        worker.refresh();
        writer = worker.getBean(WorkWriter.class);
        web.sql(
                        """
                INSERT INTO institution(name,authority_key)
                VALUES ('模拟青岚大学','SIM-ORG-1'),('模拟云川研究院','SIM-ORG-2')
                """)
                .update();
        web.sql(
                        """
                WITH d AS (INSERT INTO domain(code,name) VALUES('CS','计算机科学') RETURNING id)
                INSERT INTO domain(code,name,parent_id) SELECT 'DM','数据管理',id FROM d
                """)
                .update();
    }

    @AfterAll
    void stop() {
        try (database;
                worker) {
            if (app != null) app.close();
        }
    }

    private record Batch(UUID task, UUID batch, UUID source, String name) {}

    private Batch batch() {
        String name = UUID.randomUUID().toString();
        UUID source =
                web.sql(
                                """
                INSERT INTO data_source(source_name,endpoint,license_note,verified_at,enabled)
                VALUES (?,'https://source.invalid','fixture',now(),true) RETURNING id
                """)
                        .param(name)
                        .query(UUID.class)
                        .single();
        UUID task =
                web.sql(
                                """
                INSERT INTO collection_task(source_id,name,mode,scope,config_version,request_key)
                VALUES (?,'test','full','{"year_from":2020}','1',?) RETURNING id
                """)
                        .params(source, name)
                        .query(UUID.class)
                        .single();
        return new Batch(task, UUID.randomUUID(), source, name);
    }

    private void begin(Batch b, int index) {
        jdbc.sql("INSERT INTO processing_batch(id,task_id,source_id,batch_no) VALUES (?,?,?,?)")
                .params(b.batch(), b.task(), b.source(), index)
                .update();
    }

    private ProcessingResult row(
            Batch b, int position, NormalizedRecord sample, String title, String key) {
        UUID id = UUID.randomUUID();
        var raw = new ObjectReference(ObjectReference.Area.SOURCE, "records/" + id);
        var s = sample.source();
        var source =
                new SourceMetadata(
                        b.name(),
                        s.sourceUrl(),
                        s.collectedAt(),
                        s.licenseNote(),
                        Optional.of(key));
        var record =
                new NormalizedRecord(
                        id,
                        sample.type(),
                        title,
                        title,
                        sample.year(),
                        sample.identifiers(),
                        sample.authors(),
                        sample.institutions(),
                        sample.domains(),
                        source,
                        0);
        jdbc.sql(
                        """
                INSERT INTO source_record(id,source_id,source_record_id,source_url,collected_at,last_seen_at,license_note,raw_ref,digest)
                VALUES (?,?,?,?,?::timestamptz,?::timestamptz,?,?,repeat(md5(?),2))
                """)
                .params(
                        id,
                        b.source(),
                        key,
                        source.sourceUrl().toString(),
                        s.collectedAt().toString(),
                        s.collectedAt().toString(),
                        s.licenseNote(),
                        raw.key(),
                        id.toString())
                .update();
        return new ProcessingResult(
                new ProcessingResult.Location(b.task(), b.batch(), position),
                ProcessingResult.Status.ACCEPTED,
                record,
                List.of(),
                List.of(),
                raw,
                "clean-v1");
    }

    private Saved create(Batch b, NormalizedRecord sample) {
        return tx.execute(
                status -> {
                    begin(b, 1);
                    return writer.save(request, row(b, 1, sample, sample.title(), "original"));
                });
    }

    private int count(String sql, UUID id) {
        return web.sql("SELECT count(*) FROM " + sql).param(id).query(Integer.class).single();
    }

    @Test
    void fourTypesShareOneBatchAndKeepUnconfirmedBylinesAndClassifications() {
        var b = batch();
        var saved =
                tx.execute(
                        status -> {
                            begin(b, 1);
                            var examples =
                                    List.of(
                                            ProcessingExamples.paper(),
                                            ProcessingExamples.patent(),
                                            ProcessingExamples.project(),
                                            ProcessingExamples.award());
                            var results = new java.util.ArrayList<Saved>();
                            for (var example : examples) {
                                var record = example.normalizedRecord();
                                results.add(
                                        writer.save(
                                                request,
                                                row(
                                                        b,
                                                        results.size() + 1,
                                                        record,
                                                        record.title(),
                                                        record.type().value())));
                            }
                            assertThat(count("audit_log WHERE batch_id=?", b.batch())).isZero();
                            return results;
                        });
        assertThat(saved)
                .hasSize(4)
                .allMatch(s -> s.status() == Status.CREATED && s.version() == 1);
        UUID paper = saved.getFirst().achievementId();
        assertThat(
                        web.sql(
                                        "SELECT raw_name FROM contribution WHERE achievement_id=? AND NOT confirmed AND scholar_id IS NULL ORDER BY position_no")
                                .param(paper)
                                .query(String.class)
                                .list())
                .containsExactly("模拟林甲", "模拟周乙");
        assertThat(
                        count(
                                "contribution c JOIN contribution_institution i ON i.contribution_id=c.id WHERE c.achievement_id=?",
                                paper))
                .isEqualTo(4);
        assertThat(count("achievement_institution WHERE achievement_id=?", paper)).isZero();
        assertThat(
                        count(
                                "domain_assignment WHERE achievement_id=? AND NOT is_primary AND reviewer_id IS NULL AND confidence=0.9 AND evidence='模拟目录'",
                                paper))
                .isEqualTo(2);
        assertThat(
                        count(
                                "patent WHERE achievement_id=? AND country_code='CN' AND application_no='sim-cn-0001'",
                                saved.get(1).achievementId()))
                .isOne();
        assertThat(
                        count(
                                "research_project WHERE achievement_id=? AND approval_no='sim-p-0001'",
                                saved.get(2).achievementId()))
                .isOne();
        assertThat(
                        count(
                                "award WHERE achievement_id=? AND issuer='模拟计算机学会' AND award_year=2025 AND award_no='sim-a-0001'",
                                saved.get(3).achievementId()))
                .isOne();
        assertThat(
                        count(
                                """
                audit_log l JOIN update_record u ON u.audit_id=l.id
                JOIN update_source s ON s.update_id=u.id JOIN achievement_source x ON x.record_id=s.record_id
                JOIN achievement a ON a.id=x.achievement_id AND a.id=l.object_id
                WHERE l.batch_id=? AND system_actor='collection' AND a.visibility='private'
                AND a.review_status='pending' AND NOT a.classified AND a.record_version=1
                """,
                                b.batch()))
                .isEqualTo(4);
        assertThat(
                        count(
                                "index_task i JOIN update_record u ON u.id=i.update_id WHERE u.batch_id=?",
                                b.batch()))
                .isZero();
    }

    private NormalizedRecord paper(String doi) {
        var r = ProcessingExamples.paper().normalizedRecord();
        var ids =
                doi == null
                        ? List.<NormalizedRecord.Identifier>of()
                        : List.of(
                                new NormalizedRecord.Identifier(
                                        NormalizedRecord.IdentifierKind.DOI,
                                        "doi",
                                        doi,
                                        Optional.of(doi)));
        return new NormalizedRecord(
                r.recordId(),
                r.type(),
                r.title(),
                r.titleNormalized(),
                r.year(),
                ids,
                r.authors(),
                r.institutions(),
                r.domains(),
                r.source(),
                0);
    }

    @Test
    void concurrentSourcesCompeteForOneDoiButNeverMergeAutomatically() throws Exception {
        var a = batch();
        var b = batch();
        var record = paper("10.9999/parallel");
        try (var executor = Executors.newFixedThreadPool(2)) {
            var one = executor.submit(() -> create(a, record));
            var two = executor.submit(() -> create(b, record));
            UUID left = one.get(20, TimeUnit.SECONDS).achievementId();
            UUID right = two.get(20, TimeUnit.SECONDS).achievementId();
            assertThat(left).isNotEqualTo(right);
            assertThat(
                            web.sql(
                                            "SELECT doi FROM paper WHERE achievement_id IN (?,?) AND doi IS NOT NULL")
                                    .params(left, right)
                                    .query(String.class)
                                    .list())
                    .containsExactly("10.9999/parallel");
            assertThat(
                            web.sql(
                                            """
                    SELECT count(*) FROM match_candidate
                     WHERE entity_type='achievement' AND left_id IN (?,?) AND right_id IN (?,?)
                       AND decision='pending' AND reviewer_id IS NULL AND algorithm_version='match-v1'
                       AND evidence_ref='matching/'||id AND evidence_level='high'
                       AND evidence->'strongEvidence' @> '["DOI"]'
                       AND evidence#>>'{left,record,recordVersion}'='1'
                       AND evidence#>>'{right,record,recordVersion}'='1'
                       AND feature_scores->>'title'='1'
                    """)
                                    .params(left, right, left, right)
                                    .query(Integer.class)
                                    .single())
                    .isOne();
        }
    }

    @Test
    void sameSourceReplayAndRevisedInputRetainTheOriginal() {
        var first = batch();
        var next = new Batch(first.task(), UUID.randomUUID(), first.source(), first.name());
        var original = paper("10.9999/stable");
        var row =
                tx.execute(
                        status -> {
                            begin(first, 1);
                            return row(first, 1, original, "原题名", "stable");
                        });
        assertThatThrownBy(() -> writer.save(request, row))
                .isInstanceOf(IllegalTransactionStateException.class);
        var saved = tx.execute(status -> writer.save(request, row));
        tx.executeWithoutResult(
                status -> {
                    begin(next, 2);
                    var replay =
                            new ProcessingResult(
                                    new ProcessingResult.Location(next.task(), next.batch(), 1),
                                    row.status(),
                                    row.normalizedRecord(),
                                    row.warnings(),
                                    row.errors(),
                                    row.rawRecordRef(),
                                    row.ruleVersion());
                    assertThat(writer.save(request, replay))
                            .isEqualTo(new Saved(saved.achievementId(), 1, Status.DUPLICATE));
                    var changed = row(next, 2, original, "修订题名", "stable");
                    assertThat(writer.save(request, changed))
                            .isEqualTo(
                                    new Saved(saved.achievementId(), 1, Status.REVISION_PENDING));
                });
        assertThat(
                        count(
                                "achievement WHERE id=? AND title='原题名' AND record_version=1",
                                saved.achievementId()))
                .isOne();
        assertThat(count("audit_log WHERE batch_id=? AND action='revision_pending'", next.batch()))
                .isOne();
        assertThat(count("update_record WHERE batch_id=?", next.batch())).isZero();
    }

    @Test
    void failureAfterWritingCandidatesRollsBackWholeBatch() {
        var original = paper("10.9999/rollback");
        create(batch(), original);
        var b = batch();
        assertThatThrownBy(
                        () ->
                                tx.executeWithoutResult(
                                        status -> {
                                            begin(b, 1);
                                            var row = row(b, 1, original, original.title(), "same");
                                            writer.save(request, row);
                                            assertThat(
                                                            jdbc.sql(
                                                                            "SELECT count(*) FROM match_candidate WHERE batch_id=?")
                                                                    .param(b.batch())
                                                                    .query(Integer.class)
                                                                    .single())
                                                    .isPositive();
                                            jdbc.sql(
                                                            "SELECT confirm_batch(?,gen_random_uuid(),?,NULL)")
                                                    .params(b.task(), b.batch())
                                                    .query((rs, n) -> true)
                                                    .single();
                                        }))
                .isInstanceOf(org.springframework.dao.DataAccessException.class)
                .hasStackTraceContaining("CONFLICT");
        assertThat(count("processing_batch WHERE id=?", b.batch())).isZero();
        assertThat(count("source_record WHERE source_id=?", b.source())).isZero();
        assertThat(count("audit_log WHERE batch_id=?", b.batch())).isZero();
        assertThat(count("match_candidate WHERE batch_id=?", b.batch())).isZero();
    }

    @Test
    void matchingOrcidAndConflictingNamesakesRemainSeparatePendingCandidates() {
        web.sql(
                        """
                INSERT INTO scholar(name,orcid) VALUES ('模拟同名','0000-0002-1825-0097'),
                    ('模拟同名','0000-0001-5109-3700')
                """)
                .update();
        web.sql(
                        """
                INSERT INTO affiliation(scholar_id,institution_id,start_on,evidence_ref)
                SELECT s.id,i.id,'2021-01-01','fixture' FROM scholar s CROSS JOIN institution i
                WHERE s.name='模拟同名' AND i.authority_key='SIM-ORG-1'
                """)
                .update();
        var sample = paper(null);
        var author =
                new NormalizedRecord.Author(
                        "模拟同名",
                        "模拟同名",
                        Optional.of("0000-0002-1825-0097"),
                        List.of("模拟青岚大学", "模拟青岚大学"));
        var second =
                new NormalizedRecord.Author("模拟同名", "模拟同名", Optional.empty(), List.of("模拟云川研究院"));
        var r =
                new NormalizedRecord(
                        sample.recordId(),
                        sample.type(),
                        "同名测试",
                        "同名测试",
                        null,
                        List.of(),
                        List.of(author, second),
                        sample.institutions(),
                        List.of(),
                        sample.source(),
                        0);
        var saved = create(batch(), r);
        assertThat(
                        count(
                                "contribution WHERE achievement_id=? AND scholar_id IS NULL AND NOT confirmed",
                                saved.achievementId()))
                .isEqualTo(2);
        assertThat(
                        web.sql(
                                        """
                SELECT i.authority_key FROM contribution c JOIN contribution_institution ci ON ci.contribution_id=c.id
                JOIN institution i ON i.id=ci.institution_id WHERE c.achievement_id=? ORDER BY c.position_no
                """)
                                .param(saved.achievementId())
                                .query(String.class)
                                .list())
                .containsExactly("SIM-ORG-1", "SIM-ORG-2");
        assertThat(
                        web.sql(
                                        """
                SELECT m.evidence_level FROM contribution c JOIN match_candidate m ON m.left_id=c.id
                WHERE c.achievement_id=? AND c.position_no=1 AND m.entity_type='contribution_scholar'
                  AND m.decision='pending' AND m.evidence#>>'{right,version}'='1'
                  AND m.evidence#>>'{right,affiliations,0,start}'='2021-01-01'
                ORDER BY m.evidence_level
                """)
                                .param(saved.achievementId())
                                .query(String.class)
                                .list())
                .containsExactly("conflict", "review");
    }

    @Test
    void weakAndStrongEvidenceUseTheSameRulesAsMatching() {
        var sample = paper(null);
        // T-05 题名 0.45，年份 0.20，作者交并比 3/4 贡献 0.15，缺期刊和机构。
        var authors =
                List.of("测试甲", "测试乙", "测试丙", "测试丁").stream()
                        .map(
                                name ->
                                        new NormalizedRecord.Author(
                                                name, name, Optional.empty(), List.of()))
                        .toList();
        var plain =
                new NormalizedRecord(
                        sample.recordId(),
                        sample.type(),
                        "规范%_试验",
                        "规范%_试验",
                        2025,
                        List.of(),
                        authors,
                        List.of(),
                        List.of(),
                        sample.source(),
                        0);
        var first = create(batch(), plain);
        var next =
                create(
                        batch(),
                        new NormalizedRecord(
                                sample.recordId(),
                                sample.type(),
                                plain.title(),
                                plain.titleNormalized(),
                                2025,
                                List.of(),
                                authors.subList(0, 3),
                                List.of(),
                                List.of(),
                                sample.source(),
                                0));
        assertThat(
                        web.sql(
                                        """
                SELECT score FROM match_candidate WHERE left_id=? AND right_id=? AND decision='pending' AND evidence_level='review'
                AND evidence->'missingLeft' @> '["VENUE_OR_INSTITUTION"]'
                """)
                                .params(next.achievementId(), first.achievementId())
                                .query(java.math.BigDecimal.class)
                                .single())
                .isEqualByComparingTo("0.80");

        var input = paper("10.9999/matching");
        var original = create(batch(), input);
        var different =
                new NormalizedRecord(
                        input.recordId(),
                        input.type(),
                        "完全不同",
                        "完全不同",
                        2018,
                        input.identifiers(),
                        List.of(),
                        List.of(),
                        List.of(),
                        input.source(),
                        0);
        var other = create(batch(), different);
        assertThat(
                        web.sql(
                                        """
                SELECT evidence_level FROM match_candidate WHERE left_id=? AND right_id=?
                """)
                                .params(other.achievementId(), original.achievementId())
                                .query(String.class)
                                .single())
                .isEqualTo("review");
    }

    @Test
    void cannotUseAnotherSourcesRecordOrSubmitARejectedRow() {
        var first = batch();
        var other = batch();
        var valid =
                tx.execute(
                        status -> {
                            begin(first, 1);
                            begin(other, 1);
                            return row(first, 1, paper(null), "来源校验", "one");
                        });
        var mismatched =
                new ProcessingResult(
                        new ProcessingResult.Location(other.task(), other.batch(), 1),
                        valid.status(),
                        valid.normalizedRecord(),
                        List.of(),
                        List.of(),
                        valid.rawRecordRef(),
                        "clean-v1");
        var rejected =
                new ProcessingResult(
                        valid.location(),
                        ProcessingResult.Status.REJECTED,
                        null,
                        List.of(),
                        List.of(new ProcessingResult.Issue("SCHEMA_INVALID", "来源校验")),
                        valid.rawRecordRef(),
                        "clean-v1");
        var r = valid.normalizedRecord();
        var source =
                new SourceMetadata(
                        r.source().sourceName(),
                        java.net.URI.create("https://other.invalid"),
                        r.source().collectedAt(),
                        r.source().licenseNote(),
                        r.source().sourceRecordId());
        var forged =
                new NormalizedRecord(
                        r.recordId(),
                        r.type(),
                        r.title(),
                        r.titleNormalized(),
                        r.year(),
                        r.identifiers(),
                        r.authors(),
                        r.institutions(),
                        r.domains(),
                        source,
                        r.recordVersion());
        var wrongUrl =
                new ProcessingResult(
                        valid.location(),
                        valid.status(),
                        forged,
                        List.of(),
                        List.of(),
                        valid.rawRecordRef(),
                        valid.ruleVersion());
        for (var invalid : List.of(mismatched, rejected, wrongUrl)) {
            assertThatThrownBy(() -> tx.execute(status -> writer.save(request, invalid)))
                    .isInstanceOf(IllegalArgumentException.class);
        }
        assertThat(
                        count(
                                "achievement_source WHERE record_id=?",
                                valid.normalizedRecord().recordId()))
                .isZero();
    }

    @Test
    void projectApprovalNumbersAreUniqueWithinTheirFunder() {
        var sample = ProcessingExamples.project().normalizedRecord();
        var first = create(batch(), project(sample, "基金甲"));
        var second = create(batch(), project(sample, "基金乙"));
        var third = create(batch(), project(sample, "基金甲"));
        assertThat(
                        web.sql(
                                        """
                SELECT funder FROM research_project WHERE approval_no='p-53' ORDER BY funder
                """)
                                .query(String.class)
                                .list())
                .containsExactlyInAnyOrder("基金甲", "基金乙");
        assertThat(
                        count(
                                "research_project WHERE achievement_id=? AND approval_no IS NULL",
                                third.achievementId()))
                .isOne();
        assertThat(
                        web.sql(
                                        """
                SELECT evidence_level FROM match_candidate WHERE left_id=? AND right_id=?
                AND evidence#>>'{conflicts,0}'='ISSUING_SCOPE'
                """)
                                .params(second.achievementId(), first.achievementId())
                                .query(String.class)
                                .single())
                .isEqualTo("conflict");
    }

    private NormalizedRecord project(NormalizedRecord sample, String funder) {
        var id =
                new NormalizedRecord.Identifier(
                        NormalizedRecord.IdentifierKind.PROJECT_APPROVAL,
                        funder,
                        "P-53",
                        Optional.of("p-53"));
        return new NormalizedRecord(
                sample.recordId(),
                sample.type(),
                sample.title(),
                sample.titleNormalized(),
                sample.year(),
                List.of(id),
                sample.authors(),
                sample.institutions(),
                sample.domains(),
                sample.source(),
                0);
    }

    private NormalizedRecord scopedPaper(String scope) {
        var p = paper(null);
        var id =
                new NormalizedRecord.Identifier(
                        NormalizedRecord.IdentifierKind.SOURCE_RECORD,
                        scope,
                        "42",
                        Optional.of("42"));
        return new NormalizedRecord(
                p.recordId(),
                p.type(),
                p.title(),
                p.titleNormalized(),
                p.year(),
                List.of(id),
                p.authors(),
                p.institutions(),
                p.domains(),
                p.source(),
                0);
    }

    @Test
    void t13SourceNumbersAreComparedWithinTheirIssuingScope() {
        var b = batch();
        tx.executeWithoutResult(
                status -> {
                    begin(b, 1);
                    var journal =
                            writer.save(request, row(b, 1, scopedPaper("Journal"), "期刊甲", "42"));
                    var conference =
                            writer.save(request, row(b, 2, scopedPaper("conference"), "会议乙", "42"));
                    assertThat(conference.status()).isEqualTo(Status.CREATED);
                    assertThat(conference.achievementId()).isNotEqualTo(journal.achievementId());
                    var revision = row(b, 3, scopedPaper("ＪＯＵＲＮＡＬ"), "期刊修订", "４２");
                    assertThat(writer.save(request, revision))
                            .isEqualTo(
                                    new Saved(journal.achievementId(), 1, Status.REVISION_PENDING));
                });
    }

    @Test
    void rereadingAnUnreviewedRevisionDoesNotQueueAnotherDecision() {
        var b = batch();
        tx.executeWithoutResult(
                status -> {
                    begin(b, 1);
                    var original = writer.save(request, row(b, 1, paper(null), "版本甲", "unchanged"));
                    var revision = row(b, 2, paper(null), "版本乙", "unchanged");
                    assertThat(writer.save(request, revision).status())
                            .isEqualTo(Status.REVISION_PENDING);
                    assertThat(writer.save(request, revision))
                            .isEqualTo(new Saved(original.achievementId(), 1, Status.DUPLICATE));
                });
        assertThat(count("audit_log WHERE batch_id=? AND action='revision_pending'", b.batch()))
                .isOne();
    }

    @Test
    void storedDoiUsesTheSameRulesAsTheIncomingIdentifier() {
        var sample = paper("10.9999/ß");
        var original = create(batch(), sample);
        var b = batch();
        var other =
                tx.execute(
                        status -> {
                            begin(b, 1);
                            return writer.save(request, row(b, 1, sample, "题名不同", "other"));
                        });
        assertThat(
                        web.sql(
                                        """
                SELECT count(*) FROM match_candidate WHERE left_id=? AND right_id=?
                AND decision='pending' AND evidence->'strongEvidence' @> '["DOI"]'
                """)
                                .params(other.achievementId(), original.achievementId())
                                .query(Integer.class)
                                .single())
                .isOne();
    }

    @Test
    void normalizedScholarNameStillFindsAConflictingOrcid() {
        web.sql("INSERT INTO scholar(name,orcid) VALUES ('Ｌｉ   Hua','0000-0003-1419-2405')")
                .update();
        var p = paper(null);
        var author =
                new NormalizedRecord.Author(
                        "Li Hua", "li hua", Optional.of("0000-0002-1825-0097"), List.of());
        var work =
                new NormalizedRecord(
                        p.recordId(),
                        p.type(),
                        "署名测试",
                        "署名测试",
                        2024,
                        List.of(),
                        List.of(author),
                        List.of(),
                        List.of(),
                        p.source(),
                        0);
        var saved = create(batch(), work);
        assertThat(
                        count(
                                """
                contribution c JOIN match_candidate m ON c.id=m.left_id
                WHERE c.achievement_id=? AND m.entity_type='contribution_scholar' AND m.evidence_level='conflict'
                """,
                                saved.achievementId()))
                .isOne();
    }

    @Test
    void legacySourceWithoutSnapshotRetainsItsOfficialIdentifierAndBylines() {
        var a = batch();
        var sample = paper("10.9999/legacy");
        var first = create(a, sample);
        // 模拟 V006 留下的原件。历史版本只有正式资料和出处可用。
        tx.executeWithoutResult(
                status ->
                        jdbc.sql(
                                        """
                UPDATE source_record SET match_input=NULL WHERE source_id=?
                """)
                                .param(a.source())
                                .update());
        var second = create(batch(), sample);
        assertThat(
                        web.sql(
                                        """
                SELECT count(*) FROM match_candidate
                 WHERE left_id=? AND right_id=? AND algorithm_version='match-v1'
                   AND jsonb_typeof(feature_scores->'authors')='number'
                   AND evidence->'strongEvidence' @> '["DOI"]'
                   AND jsonb_array_length(evidence#>'{right,record,authors}')=2
                """)
                                .params(second.achievementId(), first.achievementId())
                                .query(Integer.class)
                                .single())
                .isOne();
        var b = new Batch(a.task(), UUID.randomUUID(), a.source(), a.name());
        var result =
                tx.execute(
                        status -> {
                            begin(b, 2);
                            return writer.save(request, row(b, 1, sample, "修订甲", "original"));
                        });
        assertThat(result).isEqualTo(new Saved(first.achievementId(), 1, Status.REVISION_PENDING));
    }
}
