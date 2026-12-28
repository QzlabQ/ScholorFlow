package org.scholarflow.web.http;

import static org.scholarflow.common.api.ApplicationError.Code.*;

import com.fasterxml.jackson.annotation.JsonSetter;
import com.fasterxml.jackson.annotation.Nulls;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.validation.Valid;
import jakarta.validation.constraints.*;
import java.net.URI;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import org.hibernate.validator.constraints.CodePointLength;
import org.scholarflow.auth.api.AuthenticatedSession;
import org.scholarflow.common.api.RequestContext;
import org.scholarflow.portal.api.Claims;
import org.scholarflow.portal.api.Claims.*;
import org.scholarflow.web.application.ClaimWrites;
import org.scholarflow.web.application.ProofFile;
import org.springframework.core.io.InputStreamResource;
import org.springframework.http.ContentDisposition;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.multipart.MultipartFile;

@RestController
@RequestMapping("/api/v1/claims")
final class ClaimController {
    private final Claims claims;
    private final ClaimWrites writes;
    private static final Set<String> FILTERS =
            Set.of("applicant_only", "state", "page", "page_size");

    ClaimController(Claims claims, ClaimWrites writes) {
        this.claims = claims;
        this.writes = writes;
    }

    @PostMapping
    ResponseEntity<Receipt> newClaim(
            @RequestBody @Valid Start input,
            @RequestHeader("Idempotency-Key") UUID key,
            HttpServletRequest request) {
        var call = call(request, key);
        Draft initial =
                input.statement == null && input.evidence == null
                        ? null
                        : new Draft(
                                input.statement == null ? "" : input.statement,
                                input.evidence == null
                                        ? new Evidence(null, null, null, null)
                                        : input.evidence.value());
        var receipt = writes.newClaim(call, id(input.portalId), initial);
        return ResponseEntity.created(URI.create("/api/v1/claims/" + receipt.applicationId()))
                .body(receipt);
    }

    @PatchMapping("/{applicationId}")
    Receipt saveDraft(
            @PathVariable String applicationId,
            @RequestBody @Valid Edit input,
            @RequestHeader("Idempotency-Key") UUID key,
            HttpServletRequest request) {
        return writes.saveDraft(
                call(request, key),
                id(applicationId),
                input.expectedVersion(),
                input.expectedDraftVersion(),
                new Draft(input.statement(), input.evidence().value()));
    }

    @PostMapping(
            path = "/{applicationId}/attachments",
            consumes = MediaType.MULTIPART_FORM_DATA_VALUE)
    ResponseEntity<ClaimWrites.UploadReceipt> uploadProof(
            @PathVariable String applicationId,
            @RequestPart("file") List<MultipartFile> files,
            @RequestHeader("Idempotency-Key") UUID key,
            HttpServletRequest request) {
        if (files.size() != 1) throw invalid();
        UUID id = id(applicationId);
        var receipt = writes.uploadProof(call(request, key), id, ProofFile.read(files.get(0)));
        return ResponseEntity.created(
                        URI.create(
                                "/api/v1/claims/" + id + "/attachments/" + receipt.attachmentId()))
                .body(receipt);
    }

    @GetMapping("/{applicationId}/attachments/{attachmentId}")
    ResponseEntity<InputStreamResource> downloadProof(
            @PathVariable String applicationId,
            @PathVariable String attachmentId,
            HttpServletRequest request) {
        var download = writes.readProof(actor(request), id(applicationId), id(attachmentId));
        String extension =
                switch (download.mediaType()) {
                    case "application/pdf" -> "pdf";
                    case "image/jpeg" -> "jpg";
                    case "image/png" -> "png";
                    default -> throw new IllegalStateException("Unsupported stored proof type");
                };
        return ResponseEntity.ok()
                .contentType(MediaType.parseMediaType(download.mediaType()))
                .contentLength(download.sizeBytes())
                .header(
                        HttpHeaders.CONTENT_DISPOSITION,
                        ContentDisposition.attachment()
                                .filename("claim-proof." + extension)
                                .build()
                                .toString())
                .body(new InputStreamResource(download.content()));
    }

    @GetMapping
    Page listClaims(HttpServletRequest request) {
        var actor = actor(request);
        var params = request.getParameterMap();
        if (!FILTERS.containsAll(params.keySet())
                || params.values().stream().anyMatch(v -> v.length != 1)) throw invalid();
        String mine = request.getParameter("applicant_only");
        if (mine != null && !Set.of("true", "false").contains(mine)) throw invalid();
        String state = request.getParameter("state");
        State filter;
        try {
            filter = state == null ? null : State.valueOf(state);
        } catch (IllegalArgumentException unknownState) {
            throw invalid();
        }
        int page = number(request.getParameter("page"), 1);
        int size = number(request.getParameter("page_size"), 20);
        if (size > 100) throw invalid();
        return claims.listClaims(actor, !"false".equals(mine), filter, page, size);
    }

    @GetMapping("/{applicationId}")
    Detail getClaim(@PathVariable String applicationId, HttpServletRequest request) {
        if (!request.getParameterMap().isEmpty()) throw invalid();
        return claims.getClaim(actor(request), id(applicationId));
    }

    @PostMapping("/{applicationId}/submissions")
    ResponseEntity<Receipt> submitClaim(
            @PathVariable String applicationId,
            @RequestBody @Valid Submit input,
            @RequestHeader("Idempotency-Key") UUID key,
            HttpServletRequest request) {
        Evidence evidence = input.evidence().value();
        if (evidence.orcid() == null && evidence.institutionUrl() == null) throw invalid();
        var receipt =
                writes.submitClaim(
                        call(request, key),
                        id(applicationId),
                        input.expectedVersion(),
                        input.expectedDraftVersion(),
                        new Submission(input.statement(), evidence, input.consent()));
        return ResponseEntity.created(
                        URI.create(
                                "/api/v1/claims/"
                                        + receipt.applicationId()
                                        + "/submissions/"
                                        + receipt.materialVersion()))
                .body(receipt);
    }

    @GetMapping("/{applicationId}/submissions/{materialVersion}")
    Material getSubmission(
            @PathVariable String applicationId,
            @PathVariable String materialVersion,
            HttpServletRequest request) {
        if (!request.getParameterMap().isEmpty()) throw invalid();
        return claims.getSubmission(
                actor(request), id(applicationId), positiveInt(materialVersion));
    }

    @PostMapping("/{applicationId}/withdrawals")
    Receipt withdraw(
            @PathVariable String applicationId,
            @RequestBody @Valid VersionCheck input,
            @RequestHeader("Idempotency-Key") UUID key,
            HttpServletRequest request) {
        return writes.withdraw(call(request, key), id(applicationId), input.expectedVersion());
    }

    @PostMapping("/{applicationId}/decisions")
    Receipt decideClaim(
            @PathVariable String applicationId,
            @RequestBody @Valid Review input,
            @RequestHeader("Idempotency-Key") UUID key,
            HttpServletRequest request) {
        State decision;
        try {
            decision = State.valueOf(input.decision());
        } catch (IllegalArgumentException unknown) {
            throw invalid();
        }
        if (decision != State.approved && decision != State.rejected) throw invalid();
        String reason = input.reason() == null ? null : input.reason().strip();
        if (decision == State.approved) {
            if (!input.evidenceChecked() || (reason != null && reason.isEmpty())) throw invalid();
        } else if (reason == null || reason.codePointCount(0, reason.length()) < 10) {
            throw invalid();
        }
        return writes.decideClaim(
                call(request, key),
                id(applicationId),
                input.expectedVersion(),
                decision,
                input.evidenceChecked(),
                reason);
    }

    private static Actor actor(HttpServletRequest request) {
        if (request.getAttribute(AuthenticatedSession.class.getName())
                instanceof AuthenticatedSession session)
            return new Actor(session.id(), session.account().id());
        throw new ApiFailure(UNAUTHENTICATED, "请先登录");
    }

    private static ClaimWrites.Call call(HttpServletRequest request, UUID key) {
        return new ClaimWrites.Call(
                actor(request),
                (RequestContext) request.getAttribute(RequestContext.class.getName()),
                key);
    }

    private static int number(String text, int fallback) {
        if (text == null) return fallback;
        try {
            int value = Integer.parseInt(text);
            if (value > 0) return value;
        } catch (NumberFormatException ignored) {
            // 与超出范围的页码使用相同提示。
        }
        throw invalid();
    }

    private static int positiveInt(String text) {
        try {
            int value = Integer.parseInt(text);
            if (value > 0) return value;
        } catch (NumberFormatException ignored) {
            // 与超出范围的材料版本使用相同提示。
        }
        throw invalid();
    }

    private static UUID id(String text) {
        if (!ApiFilter.uuid(text)) throw invalid();
        return UUID.fromString(text);
    }

    private static ApiFailure invalid() {
        return new ApiFailure(INVALID_INPUT, "请检查申请编号、证明格式或分页参数");
    }

    static final class Start {
        @NotNull @JsonSetter String portalId;

        @JsonSetter(nulls = Nulls.FAIL)
        @CodePointLength(max = 2000)
        @Pattern(regexp = "[^\\x00]*")
        String statement;

        @JsonSetter(nulls = Nulls.FAIL)
        @Valid
        Proof evidence;
    }

    record Edit(
            @NotNull @Positive Long expectedVersion,
            @NotNull @PositiveOrZero Long expectedDraftVersion,
            @NotNull @CodePointLength(max = 2000) @Pattern(regexp = "[^\\x00]*") String statement,
            @NotNull @Valid Proof evidence) {
        @Override
        public String toString() {
            return "Edit[redacted]";
        }
    }

    record Submit(
            @NotNull @Positive Long expectedVersion,
            @NotNull @PositiveOrZero Long expectedDraftVersion,
            @NotNull
                    @CodePointLength(min = 1, max = 2000)
                    @Pattern(regexp = "[^\\x00]*\\S[^\\x00]*")
                    String statement,
            @NotNull @Valid Proof evidence,
            @NotNull @AssertTrue Boolean consent) {
        @Override
        public String toString() {
            return "Submit[redacted]";
        }
    }

    record VersionCheck(@NotNull @Positive Long expectedVersion) {}

    record Review(
            @NotNull @Positive Long expectedVersion,
            @NotNull String decision,
            @NotNull Boolean evidenceChecked,
            @CodePointLength(max = 2000) @Pattern(regexp = "[^\\x00]*") String reason) {
        @Override
        public String toString() {
            return "Review[redacted]";
        }
    }

    static final class Proof {
        @JsonSetter(nulls = Nulls.FAIL)
        @Pattern(regexp = "[0-9]{4}-[0-9]{4}-[0-9]{4}-[0-9]{3}[0-9X]")
        String orcid;

        @JsonSetter(nulls = Nulls.FAIL)
        @CodePointLength(max = 2048)
        @Pattern(regexp = "https?://.+")
        String institutionUrl;

        @JsonSetter(nulls = Nulls.FAIL)
        @CodePointLength(min = 1, max = 200)
        @Pattern(regexp = "[^\\x00]+")
        String doi;

        @JsonSetter(nulls = Nulls.FAIL, contentNulls = Nulls.FAIL)
        @Size(max = 5)
        List<String> attachmentIds;

        Evidence value() {
            if (institutionUrl != null) {
                try {
                    if (URI.create(institutionUrl).getHost() == null) throw invalid();
                } catch (IllegalArgumentException malformed) {
                    throw invalid();
                }
            }
            List<UUID> ids =
                    attachmentIds == null
                            ? null
                            : attachmentIds.stream().map(ClaimController::id).toList();
            if (ids != null && Set.copyOf(ids).size() != ids.size()) throw invalid();
            return new Evidence(orcid, institutionUrl, doi, ids);
        }
    }
}
