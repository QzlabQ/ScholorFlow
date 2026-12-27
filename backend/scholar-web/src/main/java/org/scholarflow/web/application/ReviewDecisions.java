package org.scholarflow.web.application;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.List;
import java.util.UUID;
import java.util.function.Function;
import java.util.stream.Collectors;
import org.scholarflow.common.api.ObjectReference;
import org.scholarflow.common.api.ObjectStorage;
import org.scholarflow.common.api.Operator;
import org.scholarflow.common.api.RequestContext;
import org.scholarflow.processing.api.WorkReviews;
import org.scholarflow.processing.api.WorkReviews.*;
import org.scholarflow.web.application.WriteReceipts.*;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

@Service
public class ReviewDecisions {
    public record Reviewer(RequestContext context, UUID sessionId) {}

    public interface SessionCheck {
        void lock(UUID sessionId, UUID accountId, boolean bulk);
    }

    public static class EvidenceUnavailable extends RuntimeException {}

    private static final Logger LOG = LoggerFactory.getLogger(ReviewDecisions.class);
    private final WorkReviews reviews;
    private final WriteReceipts receipts;
    private final ReceiptStore store;
    private final RequestFingerprint fingerprints;
    private final ObjectStorage proofs;
    private final SessionCheck sessions;

    public ReviewDecisions(
            WorkReviews reviews,
            WriteReceipts receipts,
            ReceiptStore store,
            RequestFingerprint fingerprints,
            SessionCheck sessions,
            @Qualifier("proofStorage") ObjectStorage proofs) {
        this.reviews = reviews;
        this.receipts = receipts;
        this.store = store;
        this.fingerprints = fingerprints;
        this.proofs = proofs;
        this.sessions = sessions;
    }

    public Item publish(
            Reviewer reviewer,
            UUID key,
            RequestFingerprint.Content content,
            Target target,
            Decision decision,
            String reason) {
        var context = reviewer.context();
        var request =
                new Request(
                        context.requestId(),
                        key,
                        "publish",
                        "POST",
                        "/api/v1/achievements/" + target.achievementId() + "/decisions",
                        null);
        return submit(
                        reviewer,
                        request,
                        content,
                        reason,
                        evidence -> List.of(reviews.decide(context, target, decision, evidence)))
                .getFirst();
    }

    public List<Item> approve(
            Reviewer reviewer,
            UUID key,
            RequestFingerprint.Content content,
            List<Target> targets,
            String reason) {
        var context = reviewer.context();
        var request =
                new Request(
                        context.requestId(),
                        key,
                        "bulkApprove",
                        "POST",
                        "/api/v1/achievement-approvals",
                        null);
        return submit(
                reviewer,
                request,
                content,
                reason,
                evidence -> reviews.approve(context, targets, evidence));
    }

    private List<Item> submit(
            Reviewer reviewer,
            Request request,
            RequestFingerprint.Content content,
            String reason,
            Function<UUID, List<UUID>> apply) {
        var actor =
                new Account(((Operator.Human) reviewer.context().operator().orElseThrow()).id());
        // 先查已提交的回执，避免重试依赖对象存储。最终判重仍由写入事务完成。
        boolean exists = store.find(fingerprints.principal(actor), request).isPresent();
        UUID evidence = exists ? null : UUID.randomUUID();
        ObjectReference ref = exists ? null : save(evidence, reason);
        Outcome outcome =
                receipts.execute(
                        request,
                        content,
                        () -> {
                            if (ref != null) cleanOnRollback(ref);
                            // 保存依据期间可能已退出登录或变更角色，重新核实并持有会话锁至提交。
                            sessions.lock(
                                    reviewer.sessionId(),
                                    actor.accountId(),
                                    request.operation().equals("bulkApprove"));
                            return actor;
                        },
                        () -> {
                            throw new IllegalStateException("Versions checked under work locks");
                        },
                        ignored -> {
                            if (evidence == null) throw new WriteReceipts.Conflict("回执已变化，请重新提交");
                            String changes =
                                    apply.apply(evidence).stream()
                                            .map(UUID::toString)
                                            .collect(Collectors.joining(","));
                            return new Result(200, changes);
                        });
        if (outcome.replayed() && ref != null) discard(ref);
        return reviews.results(
                Arrays.stream(outcome.result().reference().split(","))
                        .map(UUID::fromString)
                        .toList());
    }

    private ObjectReference save(UUID evidence, String reason) {
        try {
            return proofs.put(
                    "reviews/" + evidence + ".txt",
                    new ByteArrayInputStream(reason.getBytes(StandardCharsets.UTF_8)),
                    "text/plain; charset=utf-8");
        } catch (IOException failure) {
            throw new EvidenceUnavailable();
        }
    }

    private void cleanOnRollback(ObjectReference ref) {
        TransactionSynchronizationManager.registerSynchronization(
                new TransactionSynchronization() {
                    @Override
                    public void afterCompletion(int status) {
                        if (status == STATUS_ROLLED_BACK) discard(ref);
                    }
                });
    }

    private void discard(ObjectReference ref) {
        try {
            proofs.delete(ref);
        } catch (IOException failure) {
            LOG.warn("未能清理未引用的审核依据 {}", ref.key());
        }
    }
}
