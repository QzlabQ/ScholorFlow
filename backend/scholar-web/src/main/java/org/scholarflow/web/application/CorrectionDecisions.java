package org.scholarflow.web.application;

import java.util.Locale;
import java.util.Set;
import java.util.UUID;
import org.scholarflow.common.api.AuditTrail;
import org.scholarflow.common.api.RequestContext;
import org.scholarflow.notification.api.NotificationRegistry;
import org.scholarflow.processing.api.RevisionValues;
import org.scholarflow.web.application.RevisionStore.Case;
import org.scholarflow.web.application.RevisionStore.Revision;
import org.scholarflow.web.application.WriteReceipts.Conflict;
import org.scholarflow.web.application.WriteReceipts.Result;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.databind.JsonNode;

@Service
public class CorrectionDecisions {
    public record Call(
            UUID id,
            RequestContext context,
            UUID actor,
            UUID sessionId,
            UUID key,
            long version,
            RequestFingerprint.Content content) {
        WriteReceipts.Request request(String operation, String suffix) {
            return new WriteReceipts.Request(
                    context.requestId(),
                    key,
                    operation,
                    "POST",
                    "/api/v1/corrections/" + id + "/" + suffix,
                    version);
        }
    }

    public record Decision(String expected, String state, String reason, UUID ref) {}

    private final WriteReceipts writes;
    private final RevisionStore revisions;
    private final CorrectionStore corrections;
    private final AuditTrail audit;
    private final NotificationRegistry notifications;
    private final ReviewDecisions.SessionCheck sessions;

    public CorrectionDecisions(
            WriteReceipts writes,
            RevisionStore revisions,
            CorrectionStore corrections,
            AuditTrail audit,
            NotificationRegistry notifications,
            ReviewDecisions.SessionCheck sessions) {
        this.sessions = sessions;
        this.writes = writes;
        this.revisions = revisions;
        this.corrections = corrections;
        this.audit = audit;
        this.notifications = notifications;
    }

    public Revision get(UUID id, UUID ref) {
        return revisions.find(id, ref).orElseThrow(CorrectionService.NotFound::new);
    }

    // 先查已完成的请求回执。只有首次办理才锁定申请和正式资料，避免重试被后续状态挡住。
    private long lockVersion(Call call, String expected) {
        Case item = revisions.lock(call.id());
        if (!item.state().equals(expected) || item.version() != call.version())
            throw new Conflict("办理状态或目标版本已变化，请重新核对");
        return corrections.lockPublicTargetVersion(item.type(), item.target()).orElse(-1);
    }

    private WriteReceipts.Account authorize(Call call) {
        sessions.lock(call.sessionId(), call.actor(), true);
        return new WriteReceipts.Account(call.actor());
    }

    @Transactional
    public Revision prepare(Call call, JsonNode changes, String reason) {
        var result =
                writes.execute(
                        call.request("prepareResolution", "revisions"),
                        call.content(),
                        () -> authorize(call),
                        () -> lockVersion(call, "processing"),
                        key -> {
                            Case item = revisions.lock(call.id());
                            RevisionValues.validate(item.type(), changes);
                            UUID ref = revisions.save(item, call.actor(), changes, reason);
                            audit.record(
                                    new AuditTrail.Context(
                                            call.context(), "correction_draft", ref, null, null),
                                    new AuditTrail.Action(
                                            "correction", item.id(), "prepareResolution"));
                            return new Result(201, ref);
                        });
        return get(call.id(), UUID.fromString(result.result().reference()));
    }

    @Transactional
    public CorrectionStore.Detail handle(Call call, Decision decision) {
        writes.execute(
                call.request("handleIssue", "decisions"),
                call.content(),
                () -> authorize(call),
                () -> lockVersion(call, decision.expected()),
                key -> {
                    Case item = revisions.lock(call.id());
                    var context =
                            new AuditTrail.Context(
                                    call.context(),
                                    "correction_" + decision.state(),
                                    decision.ref(),
                                    null,
                                    null);
                    if (decision.ref() != null) apply(item, decision.ref(), context);
                    revisions.decide(item.id(), call.actor(), decision);
                    UUID log =
                            audit.record(
                                    context,
                                    new AuditTrail.Action(
                                            "correction", item.id(), decision.state()));
                    if (item.reporter() != null) {
                        var status =
                                NotificationRegistry.Status.valueOf(
                                        decision.state().toUpperCase(Locale.ROOT));
                        notifications.register(
                                log,
                                item.reporter(),
                                new NotificationRegistry.Message(item.id(), status),
                                Set.of("email"));
                    }
                    return new Result(200, item.id());
                });
        // 申请原文不可变。重放受理回执时不能把后来的采纳结论和理由带给调用者。
        var d =
                corrections
                        .detail(call.id(), call.actor(), true)
                        .orElseThrow(CorrectionService.NotFound::new);
        return new CorrectionStore.Detail(
                d.correctionId(),
                decision.state(),
                d.targetId(),
                d.targetType(),
                d.expectedVersion(),
                d.createdAt(),
                d.issueType(),
                d.reason(),
                d.evidenceUrl(),
                decision.reason());
    }

    private void apply(Case item, UUID ref, AuditTrail.Context context) {
        Revision draft =
                revisions.find(item.id(), ref).orElseThrow(() -> new Conflict("修订与当前纠错申请不符"));
        if (draft.version() != item.version()) throw new Conflict("修订依据的版本已变化");
        var values = RevisionValues.validate(item.type(), draft.changes());
        audit.prepareAchievement(context);
        try {
            revisions.revise(item, values);
        } catch (DataIntegrityViolationException invalid) {
            throw new Conflict("修订与现有资料冲突，请重新核对");
        }
        // 成果和署名的正式版本、操作记录与检索待办由成果表触发器统一登记。
        if (!Set.of("achievement", "contribution").contains(item.type())) {
            audit.recordChange(
                    context,
                    new AuditTrail.Action(item.type(), item.target(), "correct"),
                    new AuditTrail.Change(item.version(), item.version() + 1, Set.of()));
        }
    }
}
