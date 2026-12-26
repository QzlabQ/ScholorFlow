package org.scholarflow.web.application;

import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import org.scholarflow.web.application.WriteReceipts.Account;
import org.scholarflow.web.application.WriteReceipts.Principal;
import org.scholarflow.web.application.WriteReceipts.Request;
import org.scholarflow.web.application.WriteReceipts.Result;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

/** 纠错受理、受限回执及按身份读取。HTTP 层负责解析 OpenAPI 输入和权限。 */
@Service
public class CorrectionService {
    public record Draft(
            String targetType,
            UUID targetId,
            long expectedVersion,
            String issueType,
            String reason,
            String evidenceUrl) {}

    public record Submission(CorrectionStore.Receipt receipt, String receiptToken) {}

    public static class NotFound extends RuntimeException {}

    private final CorrectionStore corrections;
    private final WriteReceipts writeReceipts;
    private final RequestFingerprint fingerprints;

    public CorrectionService(
            CorrectionStore corrections,
            WriteReceipts writeReceipts,
            RequestFingerprint fingerprints) {
        this.corrections = corrections;
        this.writeReceipts = writeReceipts;
        this.fingerprints = fingerprints;
    }

    public Submission submit(
            Request request, Principal principal, RequestFingerprint.Content content, Draft draft) {
        Objects.requireNonNull(principal);
        Objects.requireNonNull(draft);
        var outcome =
                writeReceipts.execute(
                        request,
                        content,
                        () -> principal,
                        () -> {
                            var version =
                                    corrections.lockPublicTargetVersion(
                                            draft.targetType(), draft.targetId());
                            if (version.isEmpty()) throw new NotFound();
                            return version.getAsLong();
                        },
                        requestKey -> {
                            UUID correctionId = UUID.randomUUID();
                            UUID receiptNo = UUID.randomUUID();
                            String token = fingerprints.receiptToken(receiptNo);
                            UUID reporterId =
                                    principal instanceof Account account
                                            ? account.accountId()
                                            : null;
                            corrections.submit(
                                    correctionId,
                                    receiptNo,
                                    requestKey,
                                    reporterId,
                                    draft.targetType(),
                                    draft.targetId(),
                                    draft.expectedVersion(),
                                    draft.issueType(),
                                    draft.reason(),
                                    draft.evidenceUrl(),
                                    fingerprints.receiptDigest(token));
                            return new Result(201, correctionId);
                        });
        UUID correctionId = UUID.fromString(outcome.result().reference());
        var receipt = corrections.receiptByCorrectionId(correctionId).orElseThrow(NotFound::new);
        return new Submission(receipt, fingerprints.receiptToken(receipt.receiptNo()));
    }

    public Optional<CorrectionStore.Receipt> receipt(UUID receiptNo, String token) {
        return corrections.receipt(receiptNo, fingerprints.receiptDigest(token));
    }

    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    public CorrectionStore.Page list(
            UUID reporterId, boolean reporterOnly, String state, int page, int pageSize) {
        return corrections.list(reporterId, reporterOnly, state, page, pageSize);
    }

    @Transactional(readOnly = true)
    public Optional<CorrectionStore.Detail> detail(
            UUID correctionId, UUID reporterId, boolean administrator) {
        return corrections.detail(correctionId, reporterId, administrator);
    }
}
