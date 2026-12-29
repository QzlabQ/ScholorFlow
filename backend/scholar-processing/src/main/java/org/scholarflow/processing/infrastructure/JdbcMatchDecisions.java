package org.scholarflow.processing.infrastructure;

import static org.scholarflow.processing.infrastructure.MergeSnapshotSupport.*;

import java.math.BigDecimal;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import org.scholarflow.common.api.AuditTrail;
import org.scholarflow.common.api.AuditTrail.Action;
import org.scholarflow.common.api.AuditTrail.Change;
import org.scholarflow.common.api.AuditTrail.Context;
import org.scholarflow.common.api.Operator;
import org.scholarflow.common.api.RequestContext;
import org.scholarflow.processing.api.CandidateQueries.Candidate;
import org.scholarflow.processing.api.MatchDecisions;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/** 匹配候选决策、同类对象合并与撤销恢复的数据库实现。 */
public class JdbcMatchDecisions implements MatchDecisions {
    private static final JsonMapper JSON = JsonMapper.builder().build();
    private static final Set<String> IDENTIFIER_CONFLICTS =
            Set.of(
                    "DOI",
                    "PATENT_APPLICATION",
                    "PROJECT_APPROVAL",
                    "AWARD",
                    "ISSUING_SCOPE",
                    "ORCID");
    private static final Set<String> SCHOLAR_PROPS = Set.of("name", "orcid", "research_area");
    private static final Set<String> INSTITUTION_PROPS =
            Set.of("name", "country_code", "parent_id", "authority_key");
    private static final Set<String> WORK_COMMON_PROPS =
            Set.of("title", "year", "abstract", "keywords");

    private final JdbcClient jdbc;
    private final AuditTrail audit;

    public JdbcMatchDecisions(JdbcClient jdbc, AuditTrail audit) {
        this.jdbc = jdbc;
        this.audit = audit;
    }

    private record CandidateRow(Candidate candidate, String decision, String evidenceJson) {}

    private record MergeRow(
            UUID id,
            UUID candidateId,
            String entityType,
            UUID masterId,
            UUID absorbedId,
            String algorithmVersion,
            String beforeRef,
            UUID rollbackLogId) {}

    private enum Side {
        MASTER,
        ABSORBED,
        BOTH
    }

    private record SourceLink(UUID recordId, UUID sourceId) {}

    @Override
    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    public Optional<Snapshot> prepareMergeSnapshot(UUID candidateId, UUID masterId) {
        Optional<CandidateRow> found =
                jdbc.sql(
                                """
                        SELECT id,entity_type,left_id,right_id,score,algorithm_version,decision,
                               evidence_level,evidence::text AS evidence_json
                        FROM match_candidate WHERE id=:id
                        """)
                        .param("id", candidateId)
                        .query(JdbcMatchDecisions::candidateRow)
                        .optional();
        if (found.isEmpty()) return Optional.empty();
        CandidateRow row = found.get();
        if (!"pending".equals(row.decision())) {
            throw new Conflict("候选已处理，请勿重复提交");
        }
        String type = row.candidate().entityType();
        if ("contribution_scholar".equals(type)) return Optional.empty();
        if (masterId == null
                || (!masterId.equals(row.candidate().leftId())
                        && !masterId.equals(row.candidate().rightId()))) {
            throw new InvalidInput("确认同类对象合并时必须指定属于该候选的保留对象");
        }
        UUID absorbedId =
                masterId.equals(row.candidate().leftId())
                        ? row.candidate().rightId()
                        : row.candidate().leftId();
        ensureBothExist(type, masterId, absorbedId);
        SnapshotData snap = capture(jdbc, type, candidateId, masterId, absorbedId);
        return Optional.of(new Snapshot(candidateId, serialize(snap)));
    }

    @Override
    @Transactional(propagation = Propagation.MANDATORY)
    public Result decide(
            RequestContext context,
            UUID candidateId,
            Request request,
            UUID reasonEvidenceId,
            String mergeBeforeRef,
            String mergeBeforeJson) {
        UUID actor = requireHuman(context);
        if (reasonEvidenceId == null) throw new IllegalArgumentException("Missing evidence id");
        CandidateRow row =
                jdbc.sql(
                                """
                        SELECT id,entity_type,left_id,right_id,score,algorithm_version,decision,
                               evidence_level,evidence::text AS evidence_json
                        FROM match_candidate WHERE id=:id FOR UPDATE
                        """)
                        .param("id", candidateId)
                        .query(JdbcMatchDecisions::candidateRow)
                        .optional()
                        .orElseThrow(Missing::new);
        if (!"pending".equals(row.decision())) {
            throw new Conflict("候选已处理，请重新查询");
        }
        Candidate c = row.candidate();
        if (!c.algorithmVersion().equals(request.algorithmVersion())) {
            throw new Conflict("算法版本已变化，请重新读取候选");
        }
        if (request.decision() == Decision.rejected) {
            return reject(context, actor, row, request, reasonEvidenceId);
        }
        if ("contribution_scholar".equals(c.entityType())) {
            return confirmContribution(context, actor, row, request, reasonEvidenceId);
        }
        return mergeEntities(
                context, actor, row, request, reasonEvidenceId, mergeBeforeRef, mergeBeforeJson);
    }

    @Override
    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    public Result replayDecision(
            UUID candidateId, Decision decision, UUID mergeId, Long recordVersion) {
        Candidate c =
                jdbc.sql(
                                """
                        SELECT id,entity_type,left_id,right_id,score,algorithm_version,decision,evidence_level
                        FROM match_candidate WHERE id=:id
                        """)
                        .param("id", candidateId)
                        .query((rs, n) -> candidate(rs))
                        .optional()
                        .orElseThrow(Missing::new);
        return new Result(withDecision(c, decision.name()), mergeId, recordVersion);
    }

    @Override
    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    public Optional<String> mergeSnapshotRef(UUID mergeId) {
        return jdbc.sql("SELECT before_ref FROM merge_event WHERE id=:id")
                .param("id", mergeId)
                .query(String.class)
                .optional();
    }

    @Override
    @Transactional(propagation = Propagation.MANDATORY)
    public UndoResult undoMerge(
            RequestContext context,
            UUID mergeId,
            long expectedVersion,
            UUID reasonEvidenceId,
            String beforeSnapshotJson) {
        requireHuman(context);
        if (reasonEvidenceId == null || beforeSnapshotJson == null) {
            throw new IllegalArgumentException("Missing undo snapshot or evidence");
        }
        MergeRow merge =
                jdbc.sql(
                                """
                        SELECT m.id,m.candidate_id,c.entity_type,m.master_id,m.absorbed_id,
                               m.algorithm_version,m.before_ref,m.rollback_log_id
                        FROM merge_event m JOIN match_candidate c ON c.id=m.candidate_id
                        WHERE m.id=:id FOR UPDATE OF m,c
                        """)
                        .param("id", mergeId)
                        .query(
                                (rs, n) ->
                                        new MergeRow(
                                                rs.getObject("id", UUID.class),
                                                rs.getObject("candidate_id", UUID.class),
                                                rs.getString("entity_type"),
                                                rs.getObject("master_id", UUID.class),
                                                rs.getObject("absorbed_id", UUID.class),
                                                rs.getString("algorithm_version"),
                                                rs.getString("before_ref"),
                                                rs.getObject("rollback_log_id", UUID.class)))
                        .optional()
                        .orElseThrow(Missing::new);
        if (merge.rollbackLogId() != null) {
            throw new Conflict("该合并已撤销，请勿重复操作");
        }
        SnapshotData snap = deserialize(beforeSnapshotJson);
        if (!merge.entityType().equals(snap.entityType())
                || !merge.masterId().equals(snap.masterId())
                || !merge.absorbedId().equals(snap.absorbedId())) {
            throw new Conflict("合并快照与记录不一致，请人工核实");
        }
        Map<UUID, Long> versions =
                lockPair(merge.entityType(), merge.masterId(), merge.absorbedId());
        long masterVersion = versions.get(merge.masterId());
        long absorbedVersion = versions.get(merge.absorbedId());
        if (masterVersion != expectedVersion) {
            throw new Conflict("保留对象版本已变化，请重新读取后提交");
        }
        if (masterVersion != snap.masterVersion() + 1
                || absorbedVersion != snap.absorbedVersion()) {
            throw new Conflict("合并后已有后续修订，请交人工处理");
        }
        ensureNotAbsorbed(merge.entityType(), merge.masterId());

        long nextMasterVersion = restoreFromSnapshot(context, merge, snap, reasonEvidenceId);
        UUID rollbackLogId =
                audit.record(
                        auditContext(
                                context, "undo_merge", reasonEvidenceId, merge.algorithmVersion()),
                        new Action("merge", mergeId, "undoMerge"));
        int updated =
                jdbc.sql(
                                "UPDATE merge_event SET rollback_log_id=:log WHERE id=:id AND rollback_log_id IS NULL")
                        .param("log", rollbackLogId)
                        .param("id", mergeId)
                        .update();
        if (updated != 1) throw new Conflict("该合并已撤销");
        return new UndoResult(mergeId, merge.masterId(), merge.absorbedId(), nextMasterVersion);
    }

    private Result reject(
            RequestContext context,
            UUID actor,
            CandidateRow row,
            Request request,
            UUID reasonEvidenceId) {
        if (request.masterId() != null || !request.choices().isEmpty()) {
            throw new InvalidInput("驳回候选时不得指定保留对象或采用字段");
        }
        Candidate c = row.candidate();
        if ("contribution_scholar".equals(c.entityType())) {
            var ids = lockContributionPair(c.leftId(), c.rightId());
            if (ids.achievementVersion() != request.leftVersion()
                    || ids.scholarVersion() != request.rightVersion()) {
                throw new Conflict("候选两端版本已变化，请重新读取后再试");
            }
        } else {
            Map<UUID, Long> versions = lockPair(c.entityType(), c.leftId(), c.rightId());
            if (versions.get(c.leftId()) != request.leftVersion()
                    || versions.get(c.rightId()) != request.rightVersion()) {
                throw new Conflict("候选两端版本已变化，请重新读取后再试");
            }
        }
        markCandidate(c.candidateId(), "rejected", actor);
        audit.record(
                auditContext(context, "reject_match", reasonEvidenceId, c.algorithmVersion()),
                new Action("match_candidate", c.candidateId(), "reject"));
        return new Result(withDecision(c, "rejected"), null, null);
    }

    private Result confirmContribution(
            RequestContext context,
            UUID actor,
            CandidateRow row,
            Request request,
            UUID reasonEvidenceId) {
        if (request.masterId() != null || !request.choices().isEmpty()) {
            throw new InvalidInput("确认署名只关联学者，不得指定保留对象或采用字段");
        }
        Candidate c = row.candidate();
        ContributionLock lock = lockContributionPair(c.leftId(), c.rightId());
        if (lock.achievementVersion() != request.leftVersion()
                || lock.scholarVersion() != request.rightVersion()) {
            throw new Conflict("署名或学者版本已变化，请重新读取后再试");
        }
        if (lock.confirmed() || lock.existingScholarId() != null) {
            throw new Conflict("该署名已确认归属，请重新核对");
        }
        ensureNotAbsorbed("achievement", lock.achievementId());
        ensureNotAbsorbed("scholar", c.rightId());
        checkContributionOrcidConflict(row.evidenceJson(), lock.scholarOrcid());

        jdbc.sql("UPDATE contribution SET scholar_id=:scholar,confirmed=true WHERE id=:id")
                .param("scholar", c.rightId())
                .param("id", c.leftId())
                .update();
        markCandidate(c.candidateId(), "accepted", actor);
        audit.prepareAchievement(
                auditContext(
                        context, "confirm_contribution", reasonEvidenceId, c.algorithmVersion()));
        long nextVersion =
                jdbc.sql(
                                "UPDATE achievement SET record_version=record_version+1 WHERE id=:id RETURNING record_version")
                        .param("id", lock.achievementId())
                        .query(Long.class)
                        .single();
        return new Result(withDecision(c, "accepted"), null, nextVersion);
    }

    private Result mergeEntities(
            RequestContext context,
            UUID actor,
            CandidateRow row,
            Request request,
            UUID reasonEvidenceId,
            String mergeBeforeRef,
            String mergeBeforeJson) {
        Candidate c = row.candidate();
        String entityType = c.entityType();
        UUID masterId = request.masterId();
        if (masterId == null || (!masterId.equals(c.leftId()) && !masterId.equals(c.rightId()))) {
            throw new InvalidInput("确认同类对象合并时必须指定保留对象");
        }
        if (mergeBeforeRef == null
                || mergeBeforeRef.isBlank()
                || mergeBeforeJson == null
                || mergeBeforeJson.isBlank()) {
            throw new IllegalArgumentException("Missing merge snapshot reference");
        }
        UUID absorbedId = masterId.equals(c.leftId()) ? c.rightId() : c.leftId();
        Map<UUID, Long> versions = lockPair(entityType, c.leftId(), c.rightId());
        long currentLeftVersion = versions.get(c.leftId());
        long currentRightVersion = versions.get(c.rightId());
        if (currentLeftVersion != request.leftVersion()
                || currentRightVersion != request.rightVersion()) {
            throw new Conflict("候选两端版本已变化，请重新读取后再试");
        }
        ensureNotAbsorbed(entityType, masterId);
        ensureNotAbsorbed(entityType, absorbedId);

        SnapshotData snap = capture(jdbc, entityType, c.candidateId(), masterId, absorbedId);
        if (!matches(snap, mergeBeforeJson)) {
            throw new Conflict("合并前对象状态或关联已变化，请重试");
        }
        ensureAbsorbedPrivate(entityType, snap.absorbedFields());
        ensureNoIdentifierConflict(
                entityType, row.evidenceJson(), snap, currentLeftVersion, currentRightVersion);
        if ("institution".equals(entityType)) {
            ensureNoHierarchyConflict(masterId, absorbedId, snap);
        }

        Map<String, Object> adopted = new LinkedHashMap<>();
        Map<String, Object> provenance =
                applyChoicesAndAssociations(entityType, snap, request.choices(), adopted);
        markCandidate(c.candidateId(), "accepted", actor);

        Context auditCtx =
                auditContext(context, "merge_decision", reasonEvidenceId, c.algorithmVersion());
        long nextMasterVersion;
        UUID decisionLogId;
        if ("achievement".equals(entityType)) {
            audit.prepareAchievement(auditCtx);
            nextMasterVersion = updateMergedAchievement(masterId, snap, adopted);
            var update =
                    jdbc.sql(
                                    """
                            SELECT id,audit_id FROM update_record
                            WHERE entity_type='achievement' AND entity_id=:id AND to_version=:ver
                            """)
                            .param("id", masterId)
                            .param("ver", nextMasterVersion)
                            .query(
                                    (rs, n) ->
                                            new UUID[] {
                                                rs.getObject(1, UUID.class),
                                                rs.getObject(2, UUID.class)
                                            })
                            .single();
            UUID updateId = update[0];
            decisionLogId = update[1];
            List<UUID> extraRecords =
                    jdbc.sql("SELECT record_id FROM achievement_source WHERE achievement_id=:id")
                            .param("id", absorbedId)
                            .query(UUID.class)
                            .list();
            for (UUID rec : extraRecords) {
                jdbc.sql(
                                "INSERT INTO update_source(update_id,record_id) VALUES (:u,:r) ON CONFLICT DO NOTHING")
                        .param("u", updateId)
                        .param("r", rec)
                        .update();
            }
        } else {
            nextMasterVersion = snap.masterVersion() + 1;
            String table = "scholar".equals(entityType) ? "scholar" : "institution";
            jdbc.sql("UPDATE " + table + " SET version=:ver WHERE id=:id")
                    .param("ver", nextMasterVersion)
                    .param("id", masterId)
                    .update();
            Set<UUID> sourceRecords = profileSourceRecordIds(entityType, masterId);
            decisionLogId =
                    audit.recordChange(
                            auditCtx,
                            new Action(entityType, masterId, "merge"),
                            new Change(snap.masterVersion(), nextMasterVersion, sourceRecords));
            if (Boolean.TRUE.equals(snap.masterFields().get("is_public"))) {
                enqueueIndexTask(decisionLogId);
            }
            if ("scholar".equals(entityType) && !snap.movedContributions().isEmpty()) {
                bumpAffectedAchievements(auditCtx, snap.movedContributions());
            }
        }

        UUID mergeId =
                jdbc.sql(
                                """
                        INSERT INTO merge_event(candidate_id,master_id,absorbed_id,decision_log_id,
                            before_ref,provenance,algorithm_version)
                        VALUES (:candidate,:master,:absorbed,:log,:ref,:prov::jsonb,:alg)
                        RETURNING id
                        """)
                        .param("candidate", c.candidateId())
                        .param("master", masterId)
                        .param("absorbed", absorbedId)
                        .param("log", decisionLogId)
                        .param("ref", mergeBeforeRef)
                        .param("prov", JSON.writeValueAsString(provenance))
                        .param("alg", c.algorithmVersion())
                        .query(UUID.class)
                        .single();
        return new Result(withDecision(c, "accepted"), mergeId, nextMasterVersion);
    }

    private Map<String, Object> applyChoicesAndAssociations(
            String entityType,
            SnapshotData snap,
            List<Choice> choices,
            Map<String, Object> adoptedFromAbsorbed) {
        validateChoices(entityType, snap.subtype(), choices);
        Map<UUID, Side> sourceSides = sourceSides(entityType, snap.masterId(), snap.absorbedId());
        Map<String, Object> provenance = new LinkedHashMap<>();
        for (Choice choice : choices) {
            Side side = sourceSides.get(choice.sourceId());
            if (side == null) {
                throw new InvalidInput("所选来源未关联本次合并对象");
            }
            String chosenSide = side == Side.ABSORBED ? "absorbed" : "master";
            provenance.put(
                    choice.property(),
                    Map.of("source_id", choice.sourceId().toString(), "side", chosenSide));
            if (side == Side.ABSORBED) {
                adoptedFromAbsorbed.put(
                        choice.property(), snap.absorbedFields().get(choice.property()));
            }
        }

        switch (entityType) {
            case "achievement" -> applyAchievementAssociations(snap, adoptedFromAbsorbed);
            case "scholar" -> applyScholarMerge(snap, adoptedFromAbsorbed);
            case "institution" -> applyInstitutionMerge(snap, adoptedFromAbsorbed);
            default -> throw new IllegalStateException("Unsupported type");
        }
        return provenance;
    }

    private long updateMergedAchievement(
            UUID master, SnapshotData snap, Map<String, Object> adopted) {
        Map<String, Object> mf = snap.masterFields();
        Map<String, Object> af = snap.absorbedFields();
        String title =
                adopted.containsKey("title")
                        ? (String) adopted.get("title")
                        : (String) mf.get("title");
        String titleNorm =
                adopted.containsKey("title")
                        ? (String) af.get("title_normalized")
                        : (String) mf.get("title_normalized");
        Integer year =
                adopted.containsKey("year") ? asInt(adopted.get("year")) : asInt(mf.get("year"));
        String abs =
                adopted.containsKey("abstract")
                        ? (String) adopted.get("abstract")
                        : (String) mf.get("abstract");
        @SuppressWarnings("unchecked")
        List<String> kw =
                (List<String>)
                        (adopted.containsKey("keywords")
                                ? adopted.get("keywords")
                                : mf.get("keywords"));
        return jdbc.sql(
                        """
                UPDATE achievement
                SET title=:t,title_normalized=:tn,year=:y,abstract=:a,keywords=:k,
                    record_version=record_version+1
                WHERE id=:id RETURNING record_version
                """)
                .param("t", title)
                .param("tn", titleNorm)
                .param("y", year)
                .param("a", abs)
                .param("k", kw == null ? new String[0] : kw.toArray(String[]::new))
                .param("id", master)
                .query(Long.class)
                .single();
    }

    private void applyAchievementAssociations(SnapshotData snap, Map<String, Object> adopted) {
        UUID master = snap.masterId();
        UUID absorbed = snap.absorbedId();
        applySubtypeMerge(snap, adopted, master, absorbed);
        if (!snap.movedSourceRecords().isEmpty()) {
            jdbc.sql(
                            "UPDATE achievement_source SET achievement_id=:master WHERE record_id IN (:ids)")
                    .param("master", master)
                    .param("ids", snap.movedSourceRecords())
                    .update();
        }
    }

    private void applySubtypeMerge(
            SnapshotData snap, Map<String, Object> adopted, UUID master, UUID absorbed) {
        switch (snap.subtype()) {
            case "paper" -> {
                if (adopted.containsKey("doi")) {
                    String doi = (String) adopted.get("doi");
                    if (doi != null) {
                        jdbc.sql("UPDATE paper SET doi=NULL WHERE achievement_id=:id")
                                .param("id", absorbed)
                                .update();
                    }
                    jdbc.sql("UPDATE paper SET doi=:doi WHERE achievement_id=:id")
                            .param("doi", doi)
                            .param("id", master)
                            .update();
                }
                if (adopted.containsKey("venue")) {
                    jdbc.sql("UPDATE paper SET venue=:v WHERE achievement_id=:id")
                            .param("v", (String) adopted.get("venue"))
                            .param("id", master)
                            .update();
                }
            }
            case "patent" -> {
                if (adopted.containsKey("application_no")) {
                    jdbc.sql("UPDATE patent SET application_no=NULL WHERE achievement_id=:id")
                            .param("id", absorbed)
                            .update();
                }
                if (adopted.containsKey("country_code") || adopted.containsKey("application_no")) {
                    String cc =
                            adopted.containsKey("country_code")
                                    ? (String) adopted.get("country_code")
                                    : (String) snap.masterFields().get("country_code");
                    String appNo =
                            adopted.containsKey("application_no")
                                    ? (String) adopted.get("application_no")
                                    : (String) snap.masterFields().get("application_no");
                    jdbc.sql(
                                    "UPDATE patent SET country_code=:cc,application_no=:no WHERE achievement_id=:id")
                            .param("cc", cc)
                            .param("no", appNo)
                            .param("id", master)
                            .update();
                }
            }
            case "project" -> {
                if (adopted.containsKey("approval_no")) {
                    jdbc.sql(
                                    "UPDATE research_project SET approval_no=NULL WHERE achievement_id=:id")
                            .param("id", absorbed)
                            .update();
                }
                if (adopted.containsKey("funder")
                        || adopted.containsKey("approval_no")
                        || adopted.containsKey("start_on")
                        || adopted.containsKey("end_on")) {
                    String funder =
                            adopted.containsKey("funder")
                                    ? (String) adopted.get("funder")
                                    : (String) snap.masterFields().get("funder");
                    String appNo =
                            adopted.containsKey("approval_no")
                                    ? (String) adopted.get("approval_no")
                                    : (String) snap.masterFields().get("approval_no");
                    var start =
                            asLocalDate(
                                    adopted.containsKey("start_on")
                                            ? adopted.get("start_on")
                                            : snap.masterFields().get("start_on"));
                    var end =
                            asLocalDate(
                                    adopted.containsKey("end_on")
                                            ? adopted.get("end_on")
                                            : snap.masterFields().get("end_on"));
                    jdbc.sql(
                                    """
                            UPDATE research_project
                            SET funder=:f,approval_no=:a,start_on=:s,end_on=:e,
                                start_year=:sy,end_year=:ey
                            WHERE achievement_id=:id
                            """)
                            .param("f", funder)
                            .param("a", appNo)
                            .param("s", start)
                            .param("e", end)
                            .param("sy", start == null ? null : start.getYear())
                            .param("ey", end == null ? null : end.getYear())
                            .param("id", master)
                            .update();
                }
            }
            case "award" -> {
                if (adopted.containsKey("award_no")) {
                    jdbc.sql("UPDATE award SET award_no=NULL WHERE achievement_id=:id")
                            .param("id", absorbed)
                            .update();
                }
                if (adopted.containsKey("issuer")
                        || adopted.containsKey("award_year")
                        || adopted.containsKey("award_no")
                        || adopted.containsKey("grade")) {
                    String issuer =
                            adopted.containsKey("issuer")
                                    ? (String) adopted.get("issuer")
                                    : (String) snap.masterFields().get("issuer");
                    Integer awardYear =
                            asInt(
                                    adopted.containsKey("award_year")
                                            ? adopted.get("award_year")
                                            : snap.masterFields().get("award_year"));
                    String awardNo =
                            adopted.containsKey("award_no")
                                    ? (String) adopted.get("award_no")
                                    : (String) snap.masterFields().get("award_no");
                    String grade =
                            adopted.containsKey("grade")
                                    ? (String) adopted.get("grade")
                                    : (String) snap.masterFields().get("grade");
                    jdbc.sql(
                                    "UPDATE award SET issuer=:i,award_year=:y,award_no=:n,grade=:g WHERE achievement_id=:id")
                            .param("i", issuer)
                            .param("y", awardYear)
                            .param("n", awardNo)
                            .param("g", grade)
                            .param("id", master)
                            .update();
                }
            }
            default -> throw new IllegalStateException("Unknown subtype");
        }
    }

    private void applyScholarMerge(SnapshotData snap, Map<String, Object> adopted) {
        UUID master = snap.masterId();
        UUID absorbed = snap.absorbedId();
        if (adopted.containsKey("orcid")) {
            String orcid = (String) adopted.get("orcid");
            if (orcid != null) {
                jdbc.sql("UPDATE scholar SET orcid=NULL WHERE id=:id")
                        .param("id", absorbed)
                        .update();
            }
            jdbc.sql("UPDATE scholar SET orcid=:orcid WHERE id=:id")
                    .param("orcid", orcid)
                    .param("id", master)
                    .update();
        }
        if (adopted.containsKey("name")) {
            jdbc.sql("UPDATE scholar SET name=:n WHERE id=:id")
                    .param("n", (String) adopted.get("name"))
                    .param("id", master)
                    .update();
        }
        if (adopted.containsKey("research_area")) {
            jdbc.sql("UPDATE scholar SET research_area=:r WHERE id=:id")
                    .param("r", (String) adopted.get("research_area"))
                    .param("id", master)
                    .update();
        }
        if (!snap.movedContributions().isEmpty()) {
            jdbc.sql("UPDATE contribution SET scholar_id=:master WHERE id IN (:ids)")
                    .param("master", master)
                    .param("ids", snap.movedContributions())
                    .update();
        }
        if (!snap.movedAffiliations().isEmpty()) {
            jdbc.sql("UPDATE affiliation SET scholar_id=:master WHERE id IN (:ids)")
                    .param("master", master)
                    .param("ids", snap.movedAffiliations())
                    .update();
        }
        if (!snap.movedProfileSources().isEmpty()) {
            jdbc.sql("UPDATE profile_source SET scholar_id=:master WHERE id IN (:ids)")
                    .param("master", master)
                    .param("ids", snap.movedProfileSources())
                    .update();
        }
    }

    private void applyInstitutionMerge(SnapshotData snap, Map<String, Object> adopted) {
        UUID master = snap.masterId();
        UUID absorbed = snap.absorbedId();
        if (adopted.containsKey("authority_key")) {
            String key = (String) adopted.get("authority_key");
            if (key != null) {
                jdbc.sql("UPDATE institution SET authority_key=NULL WHERE id=:id")
                        .param("id", absorbed)
                        .update();
            }
            jdbc.sql("UPDATE institution SET authority_key=:k WHERE id=:id")
                    .param("k", key)
                    .param("id", master)
                    .update();
        }
        if (adopted.containsKey("name")) {
            jdbc.sql("UPDATE institution SET name=:n WHERE id=:id")
                    .param("n", (String) adopted.get("name"))
                    .param("id", master)
                    .update();
        }
        if (adopted.containsKey("country_code")) {
            jdbc.sql("UPDATE institution SET country_code=:c WHERE id=:id")
                    .param("c", (String) adopted.get("country_code"))
                    .param("id", master)
                    .update();
        }
        if (adopted.containsKey("parent_id")) {
            jdbc.sql("UPDATE institution SET parent_id=:p WHERE id=:id")
                    .param("p", asUuid(adopted.get("parent_id")))
                    .param("id", master)
                    .update();
        }
        if (!snap.movedChildInstitutions().isEmpty()) {
            jdbc.sql("UPDATE institution SET parent_id=:master WHERE id IN (:ids)")
                    .param("master", master)
                    .param("ids", snap.movedChildInstitutions())
                    .update();
        }
        if (!snap.movedAffiliations().isEmpty()) {
            jdbc.sql("UPDATE affiliation SET institution_id=:master WHERE id IN (:ids)")
                    .param("master", master)
                    .param("ids", snap.movedAffiliations())
                    .update();
        }
        if (!snap.movedContributionInstitutions().isEmpty()) {
            jdbc.sql(
                            """
                    UPDATE contribution_institution SET institution_id=:master
                    WHERE institution_id=:absorbed AND contribution_id IN (:ids)
                    """)
                    .param("master", master)
                    .param("absorbed", absorbed)
                    .param("ids", snap.movedContributionInstitutions())
                    .update();
        }
        if (!snap.movedAchievementInstitutions().isEmpty()) {
            jdbc.sql(
                            """
                    UPDATE achievement_institution SET institution_id=:master
                    WHERE institution_id=:absorbed AND achievement_id IN (:ids)
                    """)
                    .param("master", master)
                    .param("absorbed", absorbed)
                    .param("ids", snap.movedAchievementInstitutions())
                    .update();
        }
        if (!snap.movedProfileSources().isEmpty()) {
            jdbc.sql("UPDATE profile_source SET institution_id=:master WHERE id IN (:ids)")
                    .param("master", master)
                    .param("ids", snap.movedProfileSources())
                    .update();
        }
    }

    private long restoreFromSnapshot(
            RequestContext context, MergeRow merge, SnapshotData snap, UUID reasonEvidenceId) {
        Context auditCtx =
                auditContext(context, "undo_merge", reasonEvidenceId, merge.algorithmVersion());
        return switch (merge.entityType()) {
            case "achievement" -> restoreAchievement(auditCtx, snap);
            case "scholar" -> restoreScholar(auditCtx, snap);
            case "institution" -> restoreInstitution(auditCtx, snap);
            default -> throw new IllegalStateException("Unsupported entity type");
        };
    }

    private long restoreAchievement(Context auditCtx, SnapshotData snap) {
        UUID master = snap.masterId();
        UUID absorbed = snap.absorbedId();
        Map<String, Object> mf = snap.masterFields();
        Map<String, Object> af = snap.absorbedFields();
        switch (snap.subtype()) {
            case "paper" -> {
                jdbc.sql("UPDATE paper SET doi=NULL WHERE achievement_id IN (:ids)")
                        .param("ids", List.of(master, absorbed))
                        .update();
                jdbc.sql("UPDATE paper SET doi=:d,venue=:v WHERE achievement_id=:id")
                        .param("d", (String) mf.get("doi"))
                        .param("v", (String) mf.get("venue"))
                        .param("id", master)
                        .update();
                jdbc.sql("UPDATE paper SET doi=:d,venue=:v WHERE achievement_id=:id")
                        .param("d", (String) af.get("doi"))
                        .param("v", (String) af.get("venue"))
                        .param("id", absorbed)
                        .update();
            }
            case "patent" -> {
                jdbc.sql("UPDATE patent SET application_no=NULL WHERE achievement_id IN (:ids)")
                        .param("ids", List.of(master, absorbed))
                        .update();
                jdbc.sql(
                                "UPDATE patent SET country_code=:c,application_no=:n WHERE achievement_id=:id")
                        .param("c", (String) mf.get("country_code"))
                        .param("n", (String) mf.get("application_no"))
                        .param("id", master)
                        .update();
                jdbc.sql(
                                "UPDATE patent SET country_code=:c,application_no=:n WHERE achievement_id=:id")
                        .param("c", (String) af.get("country_code"))
                        .param("n", (String) af.get("application_no"))
                        .param("id", absorbed)
                        .update();
            }
            case "project" -> {
                jdbc.sql(
                                "UPDATE research_project SET approval_no=NULL WHERE achievement_id IN (:ids)")
                        .param("ids", List.of(master, absorbed))
                        .update();
                restoreProjectRow(master, mf);
                restoreProjectRow(absorbed, af);
            }
            case "award" -> {
                jdbc.sql("UPDATE award SET award_no=NULL WHERE achievement_id IN (:ids)")
                        .param("ids", List.of(master, absorbed))
                        .update();
                restoreAwardRow(master, mf);
                restoreAwardRow(absorbed, af);
            }
            default -> throw new IllegalStateException("Unknown subtype");
        }
        if (!snap.movedSourceRecords().isEmpty()) {
            jdbc.sql(
                            "UPDATE achievement_source SET achievement_id=:absorbed WHERE record_id IN (:ids)")
                    .param("absorbed", absorbed)
                    .param("ids", snap.movedSourceRecords())
                    .update();
        }
        audit.prepareAchievement(auditCtx);
        jdbc.sql("UPDATE achievement SET record_version=record_version+1 WHERE id=:id")
                .param("id", absorbed)
                .update();
        audit.prepareAchievement(auditCtx);
        @SuppressWarnings("unchecked")
        List<String> kw = (List<String>) mf.get("keywords");
        @SuppressWarnings("unchecked")
        List<String> flags = (List<String>) mf.get("quality_flags");
        return jdbc.sql(
                        """
                UPDATE achievement
                SET title=:t,title_normalized=:tn,year=:y,abstract=:ab,keywords=:kw,
                    quality_flags=:qf,record_version=record_version+1
                WHERE id=:id RETURNING record_version
                """)
                .param("t", (String) mf.get("title"))
                .param("tn", (String) mf.get("title_normalized"))
                .param("y", asInt(mf.get("year")))
                .param("ab", (String) mf.get("abstract"))
                .param("kw", kw == null ? new String[0] : kw.toArray(String[]::new))
                .param("qf", flags == null ? new String[0] : flags.toArray(String[]::new))
                .param("id", master)
                .query(Long.class)
                .single();
    }

    private void restoreProjectRow(UUID id, Map<String, Object> f) {
        jdbc.sql(
                        """
                UPDATE research_project
                SET funder=:f,approval_no=:a,start_on=:s,end_on=:e,start_year=:sy,end_year=:ey
                WHERE achievement_id=:id
                """)
                .param("f", (String) f.get("funder"))
                .param("a", (String) f.get("approval_no"))
                .param("s", asLocalDate(f.get("start_on")))
                .param("e", asLocalDate(f.get("end_on")))
                .param("sy", asInt(f.get("start_year")))
                .param("ey", asInt(f.get("end_year")))
                .param("id", id)
                .update();
    }

    private void restoreAwardRow(UUID id, Map<String, Object> f) {
        jdbc.sql(
                        "UPDATE award SET issuer=:i,award_year=:y,award_no=:n,grade=:g WHERE achievement_id=:id")
                .param("i", (String) f.get("issuer"))
                .param("y", asInt(f.get("award_year")))
                .param("n", (String) f.get("award_no"))
                .param("g", (String) f.get("grade"))
                .param("id", id)
                .update();
    }

    private long restoreScholar(Context auditCtx, SnapshotData snap) {
        UUID master = snap.masterId();
        UUID absorbed = snap.absorbedId();
        Map<String, Object> mf = snap.masterFields();
        Map<String, Object> af = snap.absorbedFields();
        jdbc.sql("UPDATE scholar SET orcid=NULL WHERE id IN (:ids)")
                .param("ids", List.of(master, absorbed))
                .update();
        long nextMasterVersion = snap.masterVersion() + 2;
        jdbc.sql("UPDATE scholar SET name=:n,orcid=:o,research_area=:r,version=:v WHERE id=:id")
                .param("n", (String) mf.get("name"))
                .param("o", (String) mf.get("orcid"))
                .param("r", (String) mf.get("research_area"))
                .param("v", nextMasterVersion)
                .param("id", master)
                .update();
        jdbc.sql("UPDATE scholar SET name=:n,orcid=:o,research_area=:r WHERE id=:id")
                .param("n", (String) af.get("name"))
                .param("o", (String) af.get("orcid"))
                .param("r", (String) af.get("research_area"))
                .param("id", absorbed)
                .update();
        if (!snap.movedContributions().isEmpty()) {
            jdbc.sql("UPDATE contribution SET scholar_id=:absorbed WHERE id IN (:ids)")
                    .param("absorbed", absorbed)
                    .param("ids", snap.movedContributions())
                    .update();
            bumpAffectedAchievements(auditCtx, snap.movedContributions());
        }
        if (!snap.movedAffiliations().isEmpty()) {
            jdbc.sql("UPDATE affiliation SET scholar_id=:absorbed WHERE id IN (:ids)")
                    .param("absorbed", absorbed)
                    .param("ids", snap.movedAffiliations())
                    .update();
        }
        if (!snap.movedProfileSources().isEmpty()) {
            jdbc.sql("UPDATE profile_source SET scholar_id=:absorbed WHERE id IN (:ids)")
                    .param("absorbed", absorbed)
                    .param("ids", snap.movedProfileSources())
                    .update();
        }
        UUID auditId =
                audit.recordChange(
                        auditCtx,
                        new Action("scholar", master, "undo_merge"),
                        new Change(
                                nextMasterVersion - 1,
                                nextMasterVersion,
                                profileSourceRecordIds("scholar", master)));
        if (Boolean.TRUE.equals(mf.get("is_public"))) {
            enqueueIndexTask(auditId);
        }
        return nextMasterVersion;
    }

    private long restoreInstitution(Context auditCtx, SnapshotData snap) {
        UUID master = snap.masterId();
        UUID absorbed = snap.absorbedId();
        Map<String, Object> mf = snap.masterFields();
        Map<String, Object> af = snap.absorbedFields();
        jdbc.sql("UPDATE institution SET authority_key=NULL WHERE id IN (:ids)")
                .param("ids", List.of(master, absorbed))
                .update();
        long nextMasterVersion = snap.masterVersion() + 2;
        jdbc.sql(
                        """
                UPDATE institution
                SET name=:n,country_code=:c,parent_id=:p,authority_key=:k,version=:v
                WHERE id=:id
                """)
                .param("n", (String) mf.get("name"))
                .param("c", (String) mf.get("country_code"))
                .param("p", asUuid(mf.get("parent_id")))
                .param("k", (String) mf.get("authority_key"))
                .param("v", nextMasterVersion)
                .param("id", master)
                .update();
        jdbc.sql(
                        "UPDATE institution SET name=:n,country_code=:c,parent_id=:p,authority_key=:k WHERE id=:id")
                .param("n", (String) af.get("name"))
                .param("c", (String) af.get("country_code"))
                .param("p", asUuid(af.get("parent_id")))
                .param("k", (String) af.get("authority_key"))
                .param("id", absorbed)
                .update();
        if (!snap.movedChildInstitutions().isEmpty()) {
            jdbc.sql("UPDATE institution SET parent_id=:absorbed WHERE id IN (:ids)")
                    .param("absorbed", absorbed)
                    .param("ids", snap.movedChildInstitutions())
                    .update();
        }
        if (!snap.movedAffiliations().isEmpty()) {
            jdbc.sql("UPDATE affiliation SET institution_id=:absorbed WHERE id IN (:ids)")
                    .param("absorbed", absorbed)
                    .param("ids", snap.movedAffiliations())
                    .update();
        }
        if (!snap.movedContributionInstitutions().isEmpty()) {
            jdbc.sql(
                            """
                    UPDATE contribution_institution SET institution_id=:absorbed
                    WHERE institution_id=:master AND contribution_id IN (:ids)
                    """)
                    .param("absorbed", absorbed)
                    .param("master", master)
                    .param("ids", snap.movedContributionInstitutions())
                    .update();
        }
        if (!snap.movedAchievementInstitutions().isEmpty()) {
            jdbc.sql(
                            """
                    UPDATE achievement_institution SET institution_id=:absorbed
                    WHERE institution_id=:master AND achievement_id IN (:ids)
                    """)
                    .param("absorbed", absorbed)
                    .param("master", master)
                    .param("ids", snap.movedAchievementInstitutions())
                    .update();
        }
        if (!snap.movedProfileSources().isEmpty()) {
            jdbc.sql("UPDATE profile_source SET institution_id=:absorbed WHERE id IN (:ids)")
                    .param("absorbed", absorbed)
                    .param("ids", snap.movedProfileSources())
                    .update();
        }
        UUID auditId =
                audit.recordChange(
                        auditCtx,
                        new Action("institution", master, "undo_merge"),
                        new Change(
                                nextMasterVersion - 1,
                                nextMasterVersion,
                                profileSourceRecordIds("institution", master)));
        if (Boolean.TRUE.equals(mf.get("is_public"))) {
            enqueueIndexTask(auditId);
        }
        return nextMasterVersion;
    }

    private void bumpAffectedAchievements(Context auditCtx, List<UUID> contributionIds) {
        List<UUID> achievementIds =
                jdbc.sql(
                                """
                        SELECT DISTINCT a.id FROM contribution c
                        JOIN achievement a ON a.id=c.achievement_id
                        WHERE c.id IN (:ids)
                        ORDER BY a.id
                        """)
                        .param("ids", contributionIds)
                        .query(UUID.class)
                        .list();
        if (achievementIds.isEmpty()) return;
        audit.prepareAchievement(auditCtx);
        jdbc.sql("UPDATE achievement SET record_version=record_version+1 WHERE id IN (:ids)")
                .param("ids", achievementIds)
                .update();
    }

    private void enqueueIndexTask(UUID auditId) {
        UUID updateId =
                jdbc.sql("SELECT id FROM update_record WHERE audit_id=:audit")
                        .param("audit", auditId)
                        .query(UUID.class)
                        .single();
        jdbc.sql("INSERT INTO index_task(update_id,action) VALUES (:u,'upsert')")
                .param("u", updateId)
                .update();
    }

    private Set<UUID> profileSourceRecordIds(String entityType, UUID entityId) {
        String col = "scholar".equals(entityType) ? "scholar_id" : "institution_id";
        return new LinkedHashSet<>(
                jdbc.sql("SELECT record_id FROM profile_source WHERE " + col + "=:id")
                        .param("id", entityId)
                        .query(UUID.class)
                        .list());
    }

    private Map<UUID, Side> sourceSides(String entityType, UUID masterId, UUID absorbedId) {
        List<UUID> masterSources = linkedSources(entityType, masterId);
        List<UUID> absorbedSources = linkedSources(entityType, absorbedId);
        var map = new HashMap<UUID, Side>();
        for (UUID s : masterSources) map.put(s, Side.MASTER);
        for (UUID s : absorbedSources) {
            map.merge(s, Side.ABSORBED, (a, b) -> Side.BOTH);
        }
        return map;
    }

    private List<UUID> linkedSources(String entityType, UUID id) {
        if ("achievement".equals(entityType)) {
            return jdbc.sql(
                            """
                    SELECT DISTINCT r.source_id FROM achievement_source x
                    JOIN source_record r ON r.id=x.record_id
                    WHERE x.achievement_id=:id
                    """)
                    .param("id", id)
                    .query(UUID.class)
                    .list();
        }
        String col = "scholar".equals(entityType) ? "scholar_id" : "institution_id";
        return jdbc.sql(
                        """
                SELECT DISTINCT r.source_id FROM profile_source p
                JOIN source_record r ON r.id=p.record_id
                WHERE p."""
                                + col
                                + "=:id")
                .param("id", id)
                .query(UUID.class)
                .list();
    }

    private void validateChoices(String entityType, String subtype, List<Choice> choices) {
        Set<String> allowed =
                switch (entityType) {
                    case "scholar" -> SCHOLAR_PROPS;
                    case "institution" -> INSTITUTION_PROPS;
                    case "achievement" -> {
                        var set = new HashSet<>(WORK_COMMON_PROPS);
                        switch (subtype) {
                            case "paper" -> set.addAll(Set.of("doi", "venue"));
                            case "patent" -> set.addAll(Set.of("country_code", "application_no"));
                            case "project" ->
                                    set.addAll(
                                            Set.of("funder", "approval_no", "start_on", "end_on"));
                            case "award" ->
                                    set.addAll(Set.of("issuer", "award_year", "award_no", "grade"));
                            default -> throw new IllegalStateException("Unknown subtype");
                        }
                        yield set;
                    }
                    default -> Set.of();
                };
        Set<String> seen = new HashSet<>();
        for (Choice choice : choices) {
            if (!allowed.contains(choice.property())) {
                throw new InvalidInput("不支持的采用属性: " + choice.property());
            }
            if (!seen.add(choice.property())) {
                throw new InvalidInput("同一属性只能指定一个采用来源: " + choice.property());
            }
        }
    }

    private void ensureAbsorbedPrivate(String entityType, Map<String, Object> absorbedFields) {
        boolean isPublic =
                "achievement".equals(entityType)
                        ? "public".equals(absorbedFields.get("visibility"))
                        : Boolean.TRUE.equals(absorbedFields.get("is_public"));
        if (isPublic) {
            throw new Conflict("被合并对象尚未停止公开，请先撤回公开");
        }
    }

    private void ensureNoIdentifierConflict(
            String entityType,
            String evidenceJson,
            SnapshotData snap,
            long currentLeftVersion,
            long currentRightVersion) {
        Map<String, Object> m = snap.masterFields();
        Map<String, Object> a = snap.absorbedFields();
        boolean formalConflict =
                switch (entityType) {
                    case "scholar" -> diffNonNull(m.get("orcid"), a.get("orcid"));
                    case "institution" ->
                            diffNonNull(m.get("authority_key"), a.get("authority_key"));
                    case "achievement" ->
                            switch (snap.subtype()) {
                                case "paper" -> diffNonNull(m.get("doi"), a.get("doi"));
                                case "patent" ->
                                        m.get("application_no") != null
                                                && a.get("application_no") != null
                                                && (!Objects.equals(
                                                                m.get("country_code"),
                                                                a.get("country_code"))
                                                        || !Objects.equals(
                                                                m.get("application_no"),
                                                                a.get("application_no")));
                                case "project" ->
                                        m.get("approval_no") != null
                                                && a.get("approval_no") != null
                                                && (!Objects.equals(
                                                                m.get("funder"), a.get("funder"))
                                                        || !Objects.equals(
                                                                m.get("approval_no"),
                                                                a.get("approval_no")));
                                case "award" ->
                                        m.get("award_no") != null
                                                && a.get("award_no") != null
                                                && (!Objects.equals(
                                                                m.get("issuer"), a.get("issuer"))
                                                        || !Objects.equals(
                                                                m.get("award_year"),
                                                                a.get("award_year"))
                                                        || !Objects.equals(
                                                                m.get("award_no"),
                                                                a.get("award_no")));
                                default -> false;
                            };
                    default -> false;
                };
        if (formalConflict) {
            throw new Conflict("存在互斥标识冲突，须先解决");
        }
        if (evidenceJson != null) {
            JsonNode ev = JSON.readTree(evidenceJson);
            boolean hasIdConflict = false;
            for (JsonNode item : ev.path("conflicts")) {
                if (IDENTIFIER_CONFLICTS.contains(item.asString())) {
                    hasIdConflict = true;
                    break;
                }
            }
            if (hasIdConflict) {
                long evLeft = snapshotVersion(ev.path("left"), entityType);
                long evRight = snapshotVersion(ev.path("right"), entityType);
                if (evLeft == currentLeftVersion && evRight == currentRightVersion) {
                    throw new Conflict("存在互斥标识冲突，须先解决");
                }
            }
        }
    }

    private void checkContributionOrcidConflict(String evidenceJson, String scholarOrcid) {
        if (evidenceJson == null) return;
        JsonNode ev = JSON.readTree(evidenceJson);
        for (JsonNode item : ev.path("conflicts")) {
            if ("ORCID".equals(item.asString())) {
                String contribOrcid = ev.path("left").path("author").path("orcid").asString(null);
                if (scholarOrcid != null
                        && contribOrcid != null
                        && !contribOrcid.isBlank()
                        && !contribOrcid.equals(scholarOrcid)) {
                    throw new Conflict("存在互斥 ORCID 冲突，须先解决");
                }
            }
        }
    }

    private void ensureNoHierarchyConflict(UUID masterId, UUID absorbedId, SnapshotData snap) {
        boolean ancestorCycle =
                jdbc.sql(
                                """
                        WITH RECURSIVE m_up AS (
                            SELECT id,parent_id FROM institution WHERE id=:master
                            UNION
                            SELECT i.id,i.parent_id FROM institution i JOIN m_up ON i.id=m_up.parent_id
                        ), a_up AS (
                            SELECT id,parent_id FROM institution WHERE id=:absorbed
                            UNION
                            SELECT i.id,i.parent_id FROM institution i JOIN a_up ON i.id=a_up.parent_id
                        )
                        SELECT EXISTS(
                            SELECT 1 FROM m_up WHERE id=:absorbed
                            UNION
                            SELECT 1 FROM a_up WHERE id=:master
                        )
                        """)
                        .param("master", masterId)
                        .param("absorbed", absorbedId)
                        .query(Boolean.class)
                        .single();
        if (ancestorCycle) {
            throw new Conflict("存在机构上下级层级冲突，不能合并");
        }
        Object mp = snap.masterFields().get("parent_id");
        Object ap = snap.absorbedFields().get("parent_id");
        if (diffNonNull(mp, ap)) {
            throw new Conflict("两家机构的上级机构不一致，须先核实层级");
        }
    }

    private void ensureNotAbsorbed(String entityType, UUID id) {
        boolean absorbed =
                jdbc.sql(
                                """
                        SELECT EXISTS(
                            SELECT FROM merge_event m JOIN match_candidate c ON c.id=m.candidate_id
                            WHERE c.entity_type=:type AND m.absorbed_id=:id AND m.rollback_log_id IS NULL
                        )
                        """)
                        .param("type", entityType)
                        .param("id", id)
                        .query(Boolean.class)
                        .single();
        if (absorbed) {
            throw new Conflict("对象已被其他合并吸收，请先撤销或改用保留对象");
        }
    }

    private void ensureBothExist(String entityType, UUID leftId, UUID rightId) {
        String sql =
                switch (entityType) {
                    case "achievement" -> "SELECT count(*) FROM achievement WHERE id IN (:ids)";
                    case "scholar" -> "SELECT count(*) FROM scholar WHERE id IN (:ids)";
                    case "institution" -> "SELECT count(*) FROM institution WHERE id IN (:ids)";
                    default -> throw new IllegalStateException("Unsupported entity type");
                };
        int count =
                jdbc.sql(sql).param("ids", List.of(leftId, rightId)).query(Integer.class).single();
        if (count != 2) throw new Missing();
    }

    private Map<UUID, Long> lockPair(String entityType, UUID first, UUID second) {
        String sql =
                switch (entityType) {
                    case "achievement" ->
                            "SELECT id,record_version AS ver FROM achievement WHERE id IN (:ids) ORDER BY id FOR UPDATE";
                    case "scholar" ->
                            "SELECT id,version AS ver FROM scholar WHERE id IN (:ids) ORDER BY id FOR UPDATE";
                    case "institution" ->
                            "SELECT id,version AS ver FROM institution WHERE id IN (:ids) ORDER BY id FOR UPDATE";
                    default -> throw new IllegalStateException("Unsupported entity type");
                };
        var rows =
                jdbc.sql(sql)
                        .param("ids", List.of(first, second))
                        .query(
                                (rs, n) ->
                                        Map.entry(
                                                rs.getObject("id", UUID.class), rs.getLong("ver")))
                        .list();
        if (rows.size() != 2) throw new Missing();
        var map = new HashMap<UUID, Long>();
        for (var e : rows) map.put(e.getKey(), e.getValue());
        return map;
    }

    private record ContributionLock(
            UUID achievementId,
            long achievementVersion,
            UUID existingScholarId,
            boolean confirmed,
            long scholarVersion,
            String scholarOrcid) {}

    private ContributionLock lockContributionPair(UUID contributionId, UUID scholarId) {
        var contrib =
                jdbc.sql(
                                "SELECT achievement_id,scholar_id,confirmed FROM contribution WHERE id=:id FOR UPDATE")
                        .param("id", contributionId)
                        .query(
                                (rs, n) ->
                                        new Object[] {
                                            rs.getObject("achievement_id", UUID.class),
                                            rs.getObject("scholar_id", UUID.class),
                                            rs.getBoolean("confirmed")
                                        })
                        .optional()
                        .orElseThrow(Missing::new);
        UUID achievementId = (UUID) contrib[0];
        long achievementVersion =
                jdbc.sql("SELECT record_version FROM achievement WHERE id=:id FOR UPDATE")
                        .param("id", achievementId)
                        .query(Long.class)
                        .optional()
                        .orElseThrow(Missing::new);
        var scholar =
                jdbc.sql("SELECT version,orcid FROM scholar WHERE id=:id FOR UPDATE")
                        .param("id", scholarId)
                        .query(
                                (rs, n) ->
                                        new Object[] {rs.getLong("version"), rs.getString("orcid")})
                        .optional()
                        .orElseThrow(Missing::new);
        return new ContributionLock(
                achievementId,
                achievementVersion,
                (UUID) contrib[1],
                (boolean) contrib[2],
                (long) scholar[0],
                (String) scholar[1]);
    }

    private void markCandidate(UUID candidateId, String decision, UUID actor) {
        int updated =
                jdbc.sql(
                                "UPDATE match_candidate SET decision=:dec,reviewer_id=:actor WHERE id=:id AND decision='pending'")
                        .param("dec", decision)
                        .param("actor", actor)
                        .param("id", candidateId)
                        .update();
        if (updated != 1) throw new Conflict("候选已处理，请重新查询");
    }

    private static long snapshotVersion(JsonNode node, String entityType) {
        if ("achievement".equals(entityType)) {
            return node.path("record").path("recordVersion").asLong(-1);
        }
        return node.path("version").asLong(-1);
    }

    private static boolean diffNonNull(Object a, Object b) {
        return a != null && b != null && !Objects.equals(a, b);
    }

    private static UUID requireHuman(RequestContext context) {
        if (!(context.operator().orElse(null) instanceof Operator.Human human)) {
            throw new IllegalArgumentException("Human operator required");
        }
        return human.id();
    }

    private static Context auditContext(
            RequestContext context, String reasonCode, UUID evidenceId, String algorithmVersion) {
        return new Context(context, reasonCode, evidenceId, null, algorithmVersion);
    }

    private static CandidateRow candidateRow(ResultSet rs, int row) throws SQLException {
        return new CandidateRow(
                candidate(rs), rs.getString("decision"), rs.getString("evidence_json"));
    }

    private static Candidate candidate(ResultSet rs) throws SQLException {
        BigDecimal score = rs.getBigDecimal("score");
        return new Candidate(
                rs.getObject("id", UUID.class),
                rs.getString("entity_type"),
                rs.getObject("left_id", UUID.class),
                rs.getObject("right_id", UUID.class),
                score,
                rs.getString("algorithm_version"),
                rs.getString("decision"),
                rs.getString("evidence_level"));
    }

    private static Candidate withDecision(Candidate c, String decision) {
        return new Candidate(
                c.candidateId(),
                c.entityType(),
                c.leftId(),
                c.rightId(),
                c.score(),
                c.algorithmVersion(),
                decision,
                c.evidenceLevel());
    }
}
