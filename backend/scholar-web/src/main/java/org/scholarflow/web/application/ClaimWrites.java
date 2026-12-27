package org.scholarflow.web.application;

import java.nio.charset.StandardCharsets;
import java.util.HexFormat;
import java.util.UUID;
import java.util.function.Supplier;
import org.scholarflow.common.api.AuditTrail;
import org.scholarflow.common.api.RequestContext;
import org.scholarflow.portal.api.Claims;
import org.scholarflow.portal.api.Claims.*;
import org.scholarflow.web.application.WriteReceipts.Request;
import org.scholarflow.web.application.WriteReceipts.Result;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.security.crypto.encrypt.Encryptors;
import org.springframework.security.crypto.encrypt.TextEncryptor;
import org.springframework.stereotype.Service;
import tools.jackson.databind.ObjectMapper;

@Service
public final class ClaimWrites {
    public record Call(Actor actor, RequestContext context, UUID key) {}

    private record Snapshot(UUID applicantId, UUID key, Receipt receipt) {}

    private final Claims claims;
    private final WriteReceipts receipts;
    private final RequestFingerprint fingerprints;
    private final AuditTrail audit;
    private final ObjectMapper mapper;
    private final TextEncryptor encryptor;

    ClaimWrites(
            Claims claims,
            WriteReceipts receipts,
            RequestFingerprint fingerprints,
            AuditTrail audit,
            ObjectMapper mapper,
            @Value("${scholarflow.request-hmac-key}") String secret) {
        this.claims = claims;
        this.receipts = receipts;
        this.fingerprints = fingerprints;
        this.audit = audit;
        this.mapper = mapper;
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
                () -> claims.saveDraft(call.actor(), id, draftVersion, draft));
    }

    private Receipt write(
            Call call,
            Request request,
            UUID id,
            RequestFingerprint.Content content,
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
                            audit.record(
                                    new AuditTrail.Context(
                                            call.context(), "claim_draft", null, null, null),
                                    new AuditTrail.Action(
                                            "claim", receipt.applicationId(), request.operation()));
                            String reference =
                                    encryptor.encrypt(
                                            mapper.writeValueAsString(
                                                    new Snapshot(actor, call.key(), receipt)));
                            return new Result(id == null ? 201 : 200, reference);
                        });
        var snapshot =
                mapper.readValue(encryptor.decrypt(outcome.result().reference()), Snapshot.class);
        if (!actor.equals(snapshot.applicantId()) || !call.key().equals(snapshot.key()))
            throw new IllegalStateException("回执与申请不符");
        return snapshot.receipt();
    }
}
