package org.scholarflow.web.application;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.UUID;
import org.scholarflow.common.api.ObjectReference;
import org.scholarflow.common.api.ObjectReference.Area;
import org.scholarflow.common.api.ObjectStorage;
import org.scholarflow.common.api.Operator;
import org.scholarflow.processing.api.MatchDecisions;
import org.scholarflow.processing.api.MatchDecisions.*;
import org.scholarflow.web.application.ReviewDecisions.Reviewer;
import org.scholarflow.web.application.ReviewDecisions.SessionCheck;
import org.scholarflow.web.application.WriteReceipts.*;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

@Service
public class CandidateDecisions {
    public static class EvidenceUnavailable extends RuntimeException {}

    private static final Logger LOG = LoggerFactory.getLogger(CandidateDecisions.class);
    private final MatchDecisions decisions;
    private final WriteReceipts receipts;
    private final ReceiptStore store;
    private final RequestFingerprint fingerprints;
    private final SessionCheck sessions;
    private final ObjectStorage proofs;

    public CandidateDecisions(
            MatchDecisions decisions,
            WriteReceipts receipts,
            ReceiptStore store,
            RequestFingerprint fingerprints,
            SessionCheck sessions,
            @Qualifier("proofStorage") ObjectStorage proofs) {
        this.decisions = decisions;
        this.receipts = receipts;
        this.store = store;
        this.fingerprints = fingerprints;
        this.sessions = sessions;
        this.proofs = proofs;
    }

    public MatchDecisions.Result decide(
            Reviewer reviewer,
            UUID key,
            RequestFingerprint.Content content,
            UUID candidateId,
            MatchDecisions.Request body,
            String reason) {
        var context = reviewer.context();
        var actor = new Account(((Operator.Human) context.operator().orElseThrow()).id());
        var request =
                new WriteReceipts.Request(
                        context.requestId(),
                        key,
                        "matchDecision",
                        "POST",
                        "/api/v1/match-candidates/" + candidateId + "/decisions",
                        null);
        boolean exists = store.find(fingerprints.principal(actor), request).isPresent();
        UUID reasonId = exists ? null : UUID.randomUUID();
        ObjectReference reasonRef =
                exists
                        ? null
                        : putText(
                                "reviews/" + reasonId + ".txt",
                                reason,
                                "text/plain; charset=utf-8");
        ObjectReference snapshotRef = null;
        String mergeBeforeRef = null;
        String mergeBeforeJson = null;
        if (!exists && body.decision() == Decision.accepted) {
            var snap = decisions.prepareMergeSnapshot(candidateId, body.masterId());
            if (snap.isPresent()) {
                mergeBeforeJson = snap.get().json();
                mergeBeforeRef = "matching/merges/" + UUID.randomUUID() + ".json";
                snapshotRef =
                        putText(mergeBeforeRef, mergeBeforeJson, "application/json; charset=utf-8");
            }
        }
        final ObjectReference cleanReason = reasonRef;
        final ObjectReference cleanSnapshot = snapshotRef;
        final String beforeRef = mergeBeforeRef;
        final String beforeJson = mergeBeforeJson;

        Outcome outcome =
                receipts.execute(
                        request,
                        content,
                        () -> {
                            if (cleanReason != null) cleanOnRollback(cleanReason);
                            if (cleanSnapshot != null) cleanOnRollback(cleanSnapshot);
                            sessions.lock(reviewer.sessionId(), actor.accountId(), false);
                            return actor;
                        },
                        () -> {
                            throw new IllegalStateException("Versions checked under row locks");
                        },
                        ignored -> {
                            if (reasonId == null) {
                                throw new WriteReceipts.Conflict("回执已变化，请重新提交");
                            }
                            var res =
                                    decisions.decide(
                                            context,
                                            candidateId,
                                            body,
                                            reasonId,
                                            beforeRef,
                                            beforeJson);
                            return new WriteReceipts.Result(200, encodeDecision(res));
                        });
        if (outcome.replayed()) {
            if (reasonRef != null) discard(reasonRef);
            if (snapshotRef != null) discard(snapshotRef);
        }
        return decodeDecision(outcome.result().reference());
    }

    public UndoResult undoMerge(
            Reviewer reviewer,
            UUID key,
            RequestFingerprint.Content content,
            UUID mergeId,
            long expectedVersion,
            String reason) {
        var context = reviewer.context();
        var actor = new Account(((Operator.Human) context.operator().orElseThrow()).id());
        var request =
                new WriteReceipts.Request(
                        context.requestId(),
                        key,
                        "undoMerge",
                        "POST",
                        "/api/v1/merges/" + mergeId + "/reversals",
                        null);
        boolean exists = store.find(fingerprints.principal(actor), request).isPresent();
        String snapshotJson = null;
        UUID reasonId = null;
        ObjectReference reasonRef = null;
        if (!exists) {
            String beforeRef =
                    decisions.mergeSnapshotRef(mergeId).orElseThrow(MatchDecisions.Missing::new);
            snapshotJson = readText(beforeRef);
            reasonId = UUID.randomUUID();
            reasonRef =
                    putText("reviews/" + reasonId + ".txt", reason, "text/plain; charset=utf-8");
        }
        final UUID finalReasonId = reasonId;
        final ObjectReference cleanReason = reasonRef;
        final String beforeSnapshot = snapshotJson;

        Outcome outcome =
                receipts.execute(
                        request,
                        content,
                        () -> {
                            if (cleanReason != null) cleanOnRollback(cleanReason);
                            sessions.lock(reviewer.sessionId(), actor.accountId(), true);
                            return actor;
                        },
                        () -> {
                            throw new IllegalStateException("Versions checked under row locks");
                        },
                        ignored -> {
                            if (finalReasonId == null) {
                                throw new WriteReceipts.Conflict("回执已变化，请重新提交");
                            }
                            var res =
                                    decisions.undoMerge(
                                            context,
                                            mergeId,
                                            expectedVersion,
                                            finalReasonId,
                                            beforeSnapshot);
                            return new WriteReceipts.Result(200, encodeUndo(res));
                        });
        if (outcome.replayed() && reasonRef != null) discard(reasonRef);
        return decodeUndo(outcome.result().reference());
    }

    private static String encodeDecision(MatchDecisions.Result result) {
        return String.join(
                ":",
                "decision",
                result.candidate().candidateId().toString(),
                result.candidate().decision(),
                result.mergeId() == null ? "-" : result.mergeId().toString(),
                result.recordVersion() == null ? "-" : result.recordVersion().toString());
    }

    private MatchDecisions.Result decodeDecision(String reference) {
        String[] parts = reference.split(":", 5);
        if (parts.length != 5 || !"decision".equals(parts[0])) {
            throw new IllegalStateException("Invalid decision receipt");
        }
        return decisions.replayDecision(
                UUID.fromString(parts[1]),
                Decision.valueOf(parts[2]),
                "-".equals(parts[3]) ? null : UUID.fromString(parts[3]),
                "-".equals(parts[4]) ? null : Long.parseLong(parts[4]));
    }

    private static String encodeUndo(UndoResult result) {
        return String.join(
                ":",
                "undo",
                result.mergeId().toString(),
                result.masterId().toString(),
                result.restoredId().toString(),
                Long.toString(result.recordVersion()));
    }

    private static UndoResult decodeUndo(String reference) {
        String[] parts = reference.split(":", 5);
        if (parts.length != 5 || !"undo".equals(parts[0])) {
            throw new IllegalStateException("Invalid undo receipt");
        }
        return new UndoResult(
                UUID.fromString(parts[1]),
                UUID.fromString(parts[2]),
                UUID.fromString(parts[3]),
                Long.parseLong(parts[4]));
    }

    private ObjectReference putText(String key, String text, String contentType) {
        try {
            return proofs.put(
                    key,
                    new ByteArrayInputStream(text.getBytes(StandardCharsets.UTF_8)),
                    contentType);
        } catch (IOException failure) {
            throw new EvidenceUnavailable();
        }
    }

    private String readText(String key) {
        try (var stream = proofs.open(new ObjectReference(Area.PROOF, key))) {
            return new String(stream.readAllBytes(), StandardCharsets.UTF_8);
        } catch (IOException | IllegalArgumentException failure) {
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
            LOG.warn("未能清理未引用的候选处理依据 {}", ref.key());
        }
    }
}
