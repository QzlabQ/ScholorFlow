package org.scholarflow.web.application;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.HexFormat;
import java.util.UUID;
import java.util.function.Supplier;
import org.scholarflow.common.api.AuditTrail;
import org.scholarflow.common.api.ObjectReference;
import org.scholarflow.common.api.ObjectStorage;
import org.scholarflow.common.api.RequestContext;
import org.scholarflow.portal.api.Claims;
import org.scholarflow.portal.api.Claims.*;
import org.scholarflow.web.application.WriteReceipts.Request;
import org.scholarflow.web.application.WriteReceipts.Result;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.security.crypto.encrypt.Encryptors;
import org.springframework.security.crypto.encrypt.TextEncryptor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import tools.jackson.databind.ObjectMapper;

@Service
public class ClaimWrites {
    public record Call(Actor actor, RequestContext context, UUID key) {}

    public record UploadReceipt(
            UUID attachmentId, UUID applicationId, String mediaType, int sizeBytes) {}

    public record Download(InputStream content, String mediaType, int sizeBytes) {}

    private record Snapshot(UUID applicantId, UUID key, Receipt receipt) {}

    private record ReviewSnapshot(UUID reviewerId, UUID key, Receipt receipt) {}

    private final Claims claims;
    private final WriteReceipts receipts;
    private final RequestFingerprint fingerprints;
    private final AuditTrail audit;
    private final ObjectMapper mapper;
    private final TextEncryptor encryptor;
    private final ObjectStorage proofs;

    ClaimWrites(
            Claims claims,
            WriteReceipts receipts,
            RequestFingerprint fingerprints,
            AuditTrail audit,
            ObjectMapper mapper,
            @Qualifier("proofStorage") ObjectStorage proofs,
            @Value("${scholarflow.request-hmac-key}") String secret) {
        this.claims = claims;
        this.receipts = receipts;
        this.fingerprints = fingerprints;
        this.audit = audit;
        this.mapper = mapper;
        this.proofs = proofs;
        // 驳回理由可能包含个人信息。只加密保存首次响应，不保存申请正文和证明。
        this.encryptor =
                Encryptors.delux(
                        secret,
                        HexFormat.of()
                                .formatHex(
                                        "scholarflow:claim-receipt:v1"
                                                .getBytes(StandardCharsets.UTF_8)));
    }

    public Receipt newClaim(Call call, UUID portalId, Draft initial) {
        var request =
                new Request(
                        call.context().requestId(),
                        call.key(),
                        "newClaim",
                        "POST",
                        "/api/v1/claims",
                        null);
        var body = mapper.createObjectNode().put("portal_id", portalId.toString());
        body.set("initial", mapper.valueToTree(initial));
        return write(
                call,
                request,
                null,
                fingerprints.json(body),
                201,
                "claim_draft",
                () -> claims.newClaim(call.actor(), portalId, initial));
    }

    public Receipt saveDraft(Call call, UUID id, long version, long draftVersion, Draft draft) {
        var request =
                new Request(
                        call.context().requestId(),
                        call.key(),
                        "saveDraft",
                        "PATCH",
                        "/api/v1/claims/" + id,
                        version);
        var body = mapper.createObjectNode().put("expected_draft_version", draftVersion);
        body.set("draft", mapper.valueToTree(draft));
        return write(
                call,
                request,
                id,
                fingerprints.json(body),
                200,
                "claim_draft",
                () -> claims.saveDraft(call.actor(), id, draftVersion, draft));
    }

    public Receipt submitClaim(
            Call call, UUID id, long version, long draftVersion, Submission submission) {
        var request =
                new Request(
                        call.context().requestId(),
                        call.key(),
                        "submitClaim",
                        "POST",
                        "/api/v1/claims/" + id + "/submissions",
                        version);
        var body = mapper.createObjectNode().put("expected_draft_version", draftVersion);
        body.set("submission", mapper.valueToTree(submission));
        return write(
                call,
                request,
                id,
                fingerprints.json(body),
                201,
                "claim_submission",
                () -> claims.submitClaim(call.actor(), id, draftVersion, call.key(), submission));
    }

    public Receipt withdraw(Call call, UUID id, long version) {
        var request =
                new Request(
                        call.context().requestId(),
                        call.key(),
                        "withdraw",
                        "POST",
                        "/api/v1/claims/" + id + "/withdrawals",
                        version);
        var body = mapper.createObjectNode().put("expected_version", version);
        return write(
                call,
                request,
                id,
                fingerprints.json(body),
                200,
                null,
                () -> claims.withdraw(call.actor(), id, version, call.context().requestId()));
    }

    public Receipt decideClaim(
            Call call,
            UUID id,
            long version,
            State decision,
            boolean evidenceChecked,
            String reason) {
        var request =
                new Request(
                        call.context().requestId(),
                        call.key(),
                        "decideClaim",
                        "POST",
                        "/api/v1/claims/" + id + "/decisions",
                        version);
        var body =
                mapper.createObjectNode()
                        .put("decision", decision.name())
                        .put("evidence_checked", evidenceChecked)
                        .put("reason", reason);
        UUID actor = call.actor().accountId();
        var outcome =
                receipts.execute(
                        request,
                        fingerprints.json(body),
                        () -> {
                            claims.authorizeReview(call.actor(), id);
                            return new WriteReceipts.Account(actor);
                        },
                        () -> claims.lockReviewVersion(call.actor(), id),
                        ignored -> {
                            var receipt =
                                    claims.decideClaim(
                                            call.actor(),
                                            id,
                                            version,
                                            decision,
                                            reason,
                                            call.context().requestId());
                            return new Result(
                                    200,
                                    encryptor.encrypt(
                                            mapper.writeValueAsString(
                                                    new ReviewSnapshot(
                                                            actor, call.key(), receipt))));
                        });
        var snapshot =
                mapper.readValue(
                        encryptor.decrypt(outcome.result().reference()), ReviewSnapshot.class);
        if (!actor.equals(snapshot.reviewerId()) || !call.key().equals(snapshot.key()))
            throw new IllegalStateException("回执与审核人不符");
        return snapshot.receipt();
    }

    public UploadReceipt uploadProof(Call call, UUID applicationId, ProofFile file) {
        var request =
                new Request(
                        call.context().requestId(),
                        call.key(),
                        "uploadProof",
                        "POST",
                        "/api/v1/claims/" + applicationId + "/attachments",
                        null);
        var fields =
                mapper.createObjectNode()
                        .put("application_id", applicationId.toString())
                        .put("media_type", file.mediaType())
                        .put("size_bytes", file.sizeBytes());
        final RequestFingerprint.Content content;
        try {
            content = fingerprints.upload(fields, new ByteArrayInputStream(file.bytes()));
        } catch (IOException impossible) {
            throw new IllegalStateException("Cannot fingerprint in-memory proof", impossible);
        }
        var outcome =
                receipts.execute(
                        request,
                        content,
                        () -> {
                            claims.authorizeWrite(call.actor(), applicationId);
                            return new WriteReceipts.Account(call.actor().accountId());
                        },
                        () -> 0L,
                        ignored -> {
                            claims.lockAttachmentUpload(call.actor(), applicationId);
                            UUID attachmentId = UUID.randomUUID();
                            ObjectReference reference =
                                    new ObjectReference(
                                            ObjectReference.Area.PROOF,
                                            "claims/"
                                                    + applicationId
                                                    + "/"
                                                    + attachmentId
                                                    + "."
                                                    + file.extension());
                            final ObjectReference stored;
                            try {
                                stored =
                                        proofs.put(
                                                reference.key(),
                                                new ByteArrayInputStream(file.bytes()),
                                                file.mediaType());
                            } catch (IOException failure) {
                                throw new ProofUnavailable();
                            }
                            cleanProofOnRollback(stored);
                            claims.addAttachment(
                                    call.actor(),
                                    applicationId,
                                    attachmentId,
                                    file.mediaType(),
                                    file.sizeBytes(),
                                    stored);
                            audit.record(
                                    new AuditTrail.Context(
                                            call.context(),
                                            "claim_attachment",
                                            attachmentId,
                                            null,
                                            null),
                                    new AuditTrail.Action("claim", applicationId, "uploadProof"));
                            return new Result(
                                    201,
                                    attachmentId + "|" + file.mediaType() + "|" + file.sizeBytes());
                        });
        String[] parts = outcome.result().reference().split("\\|", -1);
        if (parts.length != 3) throw new IllegalStateException("Invalid proof receipt");
        return new UploadReceipt(
                UUID.fromString(parts[0]), applicationId, parts[1], Integer.parseInt(parts[2]));
    }

    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    public Download readProof(Actor actor, UUID applicationId, UUID attachmentId) {
        Attachment attachment = claims.readableAttachment(actor, applicationId, attachmentId);
        try {
            return new Download(
                    proofs.open(attachment.ref()), attachment.mediaType(), attachment.sizeBytes());
        } catch (IOException failure) {
            throw new ProofUnavailable();
        }
    }

    private void cleanProofOnRollback(ObjectReference reference) {
        TransactionSynchronizationManager.registerSynchronization(
                new TransactionSynchronization() {
                    @Override
                    public void afterCompletion(int status) {
                        if (status != STATUS_ROLLED_BACK) return;
                        try {
                            proofs.delete(reference);
                        } catch (IOException ignored) {
                            // The only identifier logged is the generated, non-sensitive object
                            // key.
                            org.slf4j.LoggerFactory.getLogger(ClaimWrites.class)
                                    .warn("Failed to clean rolled-back proof {}", reference.key());
                        }
                    }
                });
    }

    public static final class ProofUnavailable extends RuntimeException {
        ProofUnavailable() {
            super("Proof storage is unavailable");
        }
    }

    private Receipt write(
            Call call,
            Request request,
            UUID id,
            RequestFingerprint.Content content,
            int status,
            String auditReasonCode,
            Supplier<Receipt> perform) {
        UUID actor = call.actor().accountId();
        var outcome =
                receipts.execute(
                        request,
                        content,
                        () -> {
                            claims.authorizeWrite(call.actor(), id);
                            return new WriteReceipts.Account(actor);
                        },
                        () -> claims.lockVersion(call.actor(), id),
                        ignored -> {
                            var receipt = perform.get();
                            if (auditReasonCode != null) {
                                audit.record(
                                        new AuditTrail.Context(
                                                call.context(), auditReasonCode, null, null, null),
                                        new AuditTrail.Action(
                                                "claim",
                                                receipt.applicationId(),
                                                request.operation()));
                            }
                            String reference =
                                    encryptor.encrypt(
                                            mapper.writeValueAsString(
                                                    new Snapshot(actor, call.key(), receipt)));
                            return new Result(status, reference);
                        });
        var snapshot =
                mapper.readValue(encryptor.decrypt(outcome.result().reference()), Snapshot.class);
        if (!actor.equals(snapshot.applicantId()) || !call.key().equals(snapshot.key()))
            throw new IllegalStateException("回执与申请不符");
        return snapshot.receipt();
    }
}
