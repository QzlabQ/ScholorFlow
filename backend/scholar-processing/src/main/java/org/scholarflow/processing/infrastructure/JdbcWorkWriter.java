package org.scholarflow.processing.infrastructure;

import java.util.LinkedHashMap;
import java.util.Optional;
import java.util.UUID;
import org.scholarflow.common.api.AuditTrail;
import org.scholarflow.common.api.Operator;
import org.scholarflow.common.api.RequestContext;
import org.scholarflow.processing.api.MatchCandidate;
import org.scholarflow.processing.api.NormalizedRecord;
import org.scholarflow.processing.api.ProcessingResult;
import org.scholarflow.processing.api.RecordMatcher;
import org.scholarflow.processing.api.RecordMatcher.Work;
import org.scholarflow.processing.api.WorkWriter;
import org.scholarflow.processing.matching.WorkNumber;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.databind.json.JsonMapper;

/** 沿用采集方锁定执行权的事务。任务进度和逐行计数由采集方提交。 */
public class JdbcWorkWriter implements WorkWriter {
    private static final JsonMapper JSON = JsonMapper.builder().build();
    private final JdbcClient jdbc;
    private final AuditTrail audit;
    private final RecordMatcher matcher;
    private final JdbcMatchPool pool;
    private final JdbcWorkRelations relations;

    public JdbcWorkWriter(JdbcClient jdbc, AuditTrail audit, RecordMatcher matcher) {
        this.jdbc = jdbc;
        this.audit = audit;
        this.matcher = matcher;
        this.pool = new JdbcMatchPool(jdbc, JSON);
        this.relations = new JdbcWorkRelations(jdbc);
    }

    @Override
    @Transactional(propagation = Propagation.MANDATORY)
    public Saved save(RequestContext request, ProcessingResult row) {
        if (!(request.operator().orElse(null) instanceof Operator.SystemActor)
                || row.status() != ProcessingResult.Status.ACCEPTED) {
            throw new IllegalArgumentException("Expected an accepted collection row");
        }
        return persist(request, row).orElseThrow();
    }

    @Override
    @Transactional(propagation = Propagation.MANDATORY)
    public boolean holdRevision(RequestContext request, ProcessingResult row) {
        if (!(request.operator().orElse(null) instanceof Operator.SystemActor)
                || row.status() != ProcessingResult.Status.DUPLICATE) {
            throw new IllegalArgumentException("Expected a duplicate collection row");
        }
        return persist(request, row)
                .filter(saved -> saved.status() == Status.REVISION_PENDING)
                .isPresent();
    }

    private Optional<Saved> persist(RequestContext request, ProcessingResult row) {
        NormalizedRecord record = row.normalizedRecord();
        UUID batch = row.location().batchId();
        var context =
                new AuditTrail.Context(
                        request, "collection", record.recordId(), batch, row.ruleVersion());
        var input = MatchInput.from(row);
        var previous = existing(row, input);
        // 无稳定编号时，清洗也可能按题名、年份和作者判重，此时不能据此修订或新建成果。
        if (previous.isEmpty() && row.status() == ProcessingResult.Status.DUPLICATE)
            return Optional.empty();
        if (previous.isPresent() && previous.get().status() == Status.DUPLICATE) return previous;
        int inserted =
                jdbc.sql(
                                "UPDATE source_record SET match_input=?::jsonb WHERE id=? AND match_input IS NULL")
                        .params(JSON.writeValueAsString(input), record.recordId())
                        .update();
        if (inserted != 1) throw new IllegalStateException("Source already processed");
        if (previous.isPresent()) {
            var saved = previous.get();
            audit.record(
                    context,
                    new AuditTrail.Action(
                            "achievement", saved.achievementId(), "revision_pending"));
            return previous;
        }

        audit.prepareAchievement(context);
        var flags =
                row.warnings().stream()
                        .map(ProcessingResult.Issue::code)
                        .distinct()
                        .toArray(String[]::new);
        UUID id =
                jdbc.sql(
                                """
                INSERT INTO achievement(type,title,title_normalized,year,primary_source_id,quality_flags)
                VALUES (?,?,?,?,?,?) RETURNING id
                """)
                        .params(
                                record.type().value(),
                                record.title(),
                                record.titleNormalized(),
                                record.year(),
                                record.recordId(),
                                flags)
                        .query(UUID.class)
                        .single();
        jdbc.sql("INSERT INTO achievement_source(achievement_id,record_id) VALUES (?,?)")
                .params(id, record.recordId())
                .update();
        WorkNumber number = WorkNumber.of(record);
        // 两个来源也可能并发提交同一编号。唯一约束决定哪条详情暂存该编号。
        if (insertDetail(id, record, number, number.number()) == 0) {
            insertDetail(id, record, number, null);
        }
        relations.assignDomains(id, record.domains());
        for (var person : relations.contributors(id, record)) {
            matcher.findContributors(person, pool.scholars(person.author()))
                    .forEach(result -> candidate(batch, result));
        }
        var work = new Work(id, record.withVersion(1), Optional.empty());
        matcher.findWorks(work, pool.works(work, number))
                .forEach(result -> candidate(batch, result));
        return Optional.of(new Saved(id, 1, Status.CREATED));
    }

    private record Source(UUID id, boolean processed) {}

    private Optional<Saved> existing(ProcessingResult row, MatchInput input) {
        var record = row.normalizedRecord();
        var location = row.location();
        Source source =
                jdbc.sql(
                                """
                SELECT s.id, r.match_input IS NOT NULL FROM processing_batch b
                  JOIN data_source s ON s.id=b.source_id
                  JOIN source_record r ON r.source_id=s.id
                 WHERE b.id=? AND b.task_id=? AND r.id=? AND r.raw_ref=?
                   AND s.source_name=? AND r.source_record_id IS NOT DISTINCT FROM ?
                   AND (r.match_input IS NOT NULL OR
                        (r.source_url=? AND r.license_note=? AND r.collected_at=?::timestamptz))
                 FOR UPDATE OF r
                """)
                        .params(
                                location.batchId(),
                                location.taskId(),
                                record.recordId(),
                                row.rawRecordRef().key(),
                                record.source().sourceName(),
                                record.source().sourceRecordId().orElse(null),
                                record.source().sourceUrl().toString(),
                                record.source().licenseNote(),
                                record.source().collectedAt().toString())
                        .query((rs, n) -> new Source(rs.getObject(1, UUID.class), rs.getBoolean(2)))
                        .optional()
                        .orElseThrow(() -> new IllegalArgumentException("Batch source mismatch"));

        // 同一来源只有一个运行任务。同号修订在人工决定前仅登记待核原件，保留原有公开资料。
        var matches =
                jdbc.sql(
                                """
                SELECT DISTINCT a.id,a.record_version,r.id=? AS replay
                  FROM source_record r JOIN achievement_source x ON x.record_id=r.id
                  JOIN achievement a ON a.id=x.achievement_id
                 WHERE r.source_id=? AND a.type=? AND (r.id=? OR EXISTS (
                     SELECT FROM jsonb_array_elements(?::jsonb) AS k(item)
                      WHERE r.match_input->'sourceKeys' @> jsonb_build_array(k.item)
                         OR (r.match_input IS NULL AND k.item->>'scope'='source'
                             AND lower(normalize(r.source_record_id,NFKC))=k.item->>'value')
                 ))
                 ORDER BY replay DESC LIMIT 2
                """)
                        .params(
                                record.recordId(),
                                source.id(),
                                record.type().value(),
                                record.recordId(),
                                JSON.writeValueAsString(input.sourceKeys()))
                        .query(
                                (rs, n) ->
                                        new Saved(
                                                rs.getObject(1, UUID.class),
                                                rs.getLong(2),
                                                rs.getBoolean(3)
                                                        ? Status.DUPLICATE
                                                        : Status.REVISION_PENDING))
                        .list();
        if (matches.size() > 1 && matches.getFirst().status() != Status.DUPLICATE) {
            throw new IllegalStateException("Ambiguous source record");
        }
        if (source.processed() && !matches.isEmpty()) {
            var current = matches.getFirst();
            return Optional.of(
                    new Saved(current.achievementId(), current.version(), Status.DUPLICATE));
        }
        return matches.stream().findFirst();
    }

    private int insertDetail(UUID id, NormalizedRecord record, WorkNumber key, String number) {
        return switch (record.type()) {
            case PAPER ->
                    jdbc.sql(
                                    "INSERT INTO paper(achievement_id,doi) VALUES (?,?) ON CONFLICT(doi) DO NOTHING")
                            .params(id, number)
                            .update();
            case PATENT ->
                    jdbc.sql(
                                    """
                    INSERT INTO patent(achievement_id,country_code,application_no) VALUES (?,?,?)
                    ON CONFLICT(country_code,application_no) DO NOTHING
                    """)
                            .params(id, key.scope(), number)
                            .update();
            case PROJECT ->
                    jdbc.sql(
                                    """
                    INSERT INTO research_project(achievement_id,funder,approval_no) VALUES (?,?,?)
                    ON CONFLICT(funder,approval_no) DO NOTHING
                    """)
                            .params(id, key.scope(), number)
                            .update();
            case AWARD ->
                    jdbc.sql(
                                    """
                    INSERT INTO award(achievement_id,issuer,award_year,award_no) VALUES (?,?,?,?)
                    ON CONFLICT(issuer,award_year,award_no) DO NOTHING
                    """)
                            .params(id, key.scope(), key.awardYear(), number)
                            .update();
        };
    }

    private void candidate(UUID batch, RecordMatcher.Result<?> result) {
        var c = result.candidate();
        if (c.evidenceLevel() == MatchCandidate.EvidenceLevel.INDEPENDENT) return;
        var scores = new LinkedHashMap<String, Object>();
        c.featureScores().forEach((key, value) -> scores.put(key.value(), value));
        // 分项得分保持为数字。快照与候选同次保存，避免后续修订改变判断依据。
        jdbc.sql(
                        """
                INSERT INTO match_candidate(id,entity_type,left_id,right_id,feature_scores,score,
                    evidence_level,evidence_ref,algorithm_version,batch_id,evidence)
                VALUES (?,?,?,?,?::jsonb,?,?,?,?,?,?::jsonb)
                """)
                .params(
                        c.candidateId(),
                        c.entityType().value(),
                        c.leftId(),
                        c.rightId(),
                        JSON.writeValueAsString(scores),
                        c.score().orElse(null),
                        c.evidenceLevel().value(),
                        c.evidenceRef(),
                        c.algorithmVersion(),
                        batch,
                        JSON.writeValueAsString(result))
                .update();
    }
}
