package org.scholarflow.web.http;

import static org.scholarflow.common.api.ApplicationError.Code.*;

import jakarta.servlet.http.HttpServletRequest;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import org.scholarflow.auth.api.Account;
import org.scholarflow.auth.api.AuthenticatedSession;
import org.scholarflow.collection.api.ImportFile;
import org.scholarflow.collection.api.ImportFiles;
import org.scholarflow.collection.api.SourceException;
import org.scholarflow.collection.domain.ImportFileRules;
import org.scholarflow.common.api.RequestContext;
import org.scholarflow.web.application.RequestFingerprint;
import org.scholarflow.web.application.WriteReceipts;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestPart;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.multipart.MultipartFile;
import tools.jackson.databind.ObjectMapper;

@RestController
final class ImportsController {
    private final ImportFiles imports;
    private final WriteReceipts receipts;
    private final RequestFingerprint fingerprints;
    private final ObjectMapper mapper;

    ImportsController(
            ImportFiles imports,
            WriteReceipts receipts,
            RequestFingerprint fingerprints,
            ObjectMapper mapper) {
        this.imports = imports;
        this.receipts = receipts;
        this.fingerprints = fingerprints;
        this.mapper = mapper;
    }

    @PostMapping("/api/v1/sources/{source_id}/imports")
    ResponseEntity<Map<String, Object>> importFile(
            @PathVariable("source_id") String source,
            @RequestPart("file") MultipartFile file,
            HttpServletRequest request)
            throws IOException {
        AuthenticatedSession actor = requireCollector(request);
        UUID sourceId = uuid(source);
        if (file.getSize() > ImportFileRules.MAX_BYTES) {
            throw new ApiFailure(PAYLOAD_TOO_LARGE, "导入文件超过 50 MiB");
        }
        byte[] bytes = file.getBytes();
        String kind;
        try {
            kind = ImportFileRules.validate(file.getOriginalFilename(), bytes);
        } catch (SourceException invalid) {
            throw map(invalid);
        }
        RequestContext context =
                (RequestContext) request.getAttribute(RequestContext.class.getName());
        var fields = mapper.createObjectNode().put("kind", kind);
        var content = fingerprints.upload(fields, new ByteArrayInputStream(bytes));
        var write =
                new WriteReceipts.Request(
                        context.requestId(),
                        uuid(request.getHeader("Idempotency-Key")),
                        "importFile",
                        "POST",
                        "/api/v1/sources/" + sourceId + "/imports",
                        null);
        var outcome =
                receipts.execute(
                        write,
                        content,
                        () -> new WriteReceipts.Account(requireCollector(request).account().id()),
                        () -> {
                            throw new IllegalStateException("Unused version check");
                        },
                        ignored -> {
                            try {
                                ImportFile saved =
                                        imports.save(
                                                context,
                                                sourceId,
                                                actor.account().id(),
                                                kind,
                                                bytes.length,
                                                new ByteArrayInputStream(bytes));
                                return new WriteReceipts.Result(201, saved.importId());
                            } catch (IOException failure) {
                                throw new ApiFailure(SERVICE_UNAVAILABLE, "原件存储暂不可用");
                            } catch (SourceException failure) {
                                throw map(failure);
                            }
                        });
        UUID importId = uuid(outcome.result().reference());
        ImportFile saved =
                imports.get(sourceId, importId)
                        .orElseThrow(() -> new ApiFailure(NOT_FOUND, "导入文件不存在"));
        return ResponseEntity.status(201)
                .header("Location", "/api/v1/sources/" + sourceId + "/imports/" + importId)
                .body(body(saved));
    }

    @GetMapping("/api/v1/sources/{source_id}/imports/{import_id}")
    Map<String, Object> getImport(
            @PathVariable("source_id") String source,
            @PathVariable("import_id") String imported,
            HttpServletRequest request) {
        AuthenticatedSession actor = requireCollector(request);
        ImportFile saved =
                imports.get(uuid(source), uuid(imported))
                        .orElseThrow(() -> new ApiFailure(NOT_FOUND, "导入文件不存在"));
        if (!actor.account().roles().contains(Account.Role.admin)
                && !saved.uploaderId().equals(actor.account().id())) {
            throw new ApiFailure(FORBIDDEN, "无权读取导入文件");
        }
        return body(saved);
    }

    private static Map<String, Object> body(ImportFile saved) {
        return Map.of(
                "import_id",
                saved.importId(),
                "source_id",
                saved.sourceId(),
                "size_bytes",
                saved.sizeBytes());
    }

    private static AuthenticatedSession requireCollector(HttpServletRequest request) {
        Object value = request.getAttribute(AuthenticatedSession.class.getName());
        if (!(value instanceof AuthenticatedSession actor)) {
            throw new ApiFailure(UNAUTHENTICATED, "需要登录");
        }
        Set<Account.Role> roles = actor.account().roles();
        if (!roles.contains(Account.Role.collector) && !roles.contains(Account.Role.admin)) {
            throw new ApiFailure(FORBIDDEN, "需要采集权限");
        }
        return actor;
    }

    private static UUID uuid(String value) {
        if (!ApiFilter.uuid(value)) throw new ApiFailure(INVALID_INPUT, "编号格式无效");
        return UUID.fromString(value);
    }

    private static ApiFailure map(SourceException error) {
        return switch (error.kind()) {
            case INVALID_INPUT -> new ApiFailure(INVALID_INPUT, error.getMessage());
            case PAYLOAD_TOO_LARGE -> new ApiFailure(PAYLOAD_TOO_LARGE, error.getMessage());
            case UNSUPPORTED_MEDIA_TYPE ->
                    new ApiFailure(UNSUPPORTED_MEDIA_TYPE, error.getMessage());
            case NOT_FOUND -> new ApiFailure(NOT_FOUND, error.getMessage());
            case CONFLICT -> new ApiFailure(CONFLICT, error.getMessage());
        };
    }
}
