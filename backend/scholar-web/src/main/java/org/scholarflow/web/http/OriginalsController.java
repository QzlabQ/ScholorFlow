package org.scholarflow.web.http;

import static org.scholarflow.common.api.ApplicationError.Code.*;

import jakarta.servlet.http.HttpServletRequest;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import org.scholarflow.auth.api.Account;
import org.scholarflow.auth.api.AuthenticatedSession;
import org.scholarflow.collection.api.OriginalRecord;
import org.scholarflow.collection.api.OriginalRecords;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RestController;

@RestController
final class OriginalsController {
    private final OriginalRecords originals;

    OriginalsController(OriginalRecords originals) {
        this.originals = originals;
    }

    @GetMapping("/api/v1/source-records/{record_id}")
    Map<String, Object> getOriginal(
            @PathVariable("record_id") String rawId, HttpServletRequest request) {
        Object value = request.getAttribute(AuthenticatedSession.class.getName());
        if (!(value instanceof AuthenticatedSession actor)) {
            throw new ApiFailure(UNAUTHENTICATED, "需要登录");
        }
        Set<Account.Role> roles = actor.account().roles();
        if (!roles.contains(Account.Role.collector)
                && !roles.contains(Account.Role.reviewer)
                && !roles.contains(Account.Role.admin)) {
            throw new ApiFailure(FORBIDDEN, "需要资料复核权限");
        }
        if (!ApiFilter.uuid(rawId)) throw new ApiFailure(INVALID_INPUT, "编号格式无效");
        OriginalRecord record =
                originals
                        .get(UUID.fromString(rawId))
                        .orElseThrow(() -> new ApiFailure(NOT_FOUND, "原件不存在"));
        if (!record.sourceEnabled() && !roles.contains(Account.Role.admin)) {
            throw new ApiFailure(FORBIDDEN, "来源当前不可读取");
        }
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("record_id", record.recordId());
        body.put("source_id", record.sourceId());
        body.put("source_url", record.sourceUrl());
        body.put("collected_at", record.collectedAt());
        body.put("last_seen_at", record.lastSeenAt());
        body.put("license_note", record.licenseNote());
        if (record.sourceRecordId() != null) body.put("source_record_id", record.sourceRecordId());
        body.put("batch_ids", record.batchIds());
        body.put("digest", record.digest());
        return body;
    }
}
