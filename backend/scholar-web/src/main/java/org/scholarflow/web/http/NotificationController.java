package org.scholarflow.web.http;

import static org.scholarflow.common.api.ApplicationError.Code.*;

import jakarta.servlet.http.HttpServletRequest;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import org.scholarflow.auth.api.Account;
import org.scholarflow.auth.api.AuthenticatedSession;
import org.scholarflow.auth.api.UnauthenticatedException;
import org.scholarflow.common.api.RequestContext;
import org.scholarflow.notification.api.NotificationRecords;
import org.scholarflow.notification.api.NotificationRecords.*;
import org.scholarflow.web.application.ReadNotice;
import org.scholarflow.web.application.RequestFingerprint;
import org.springframework.web.bind.annotation.*;
import tools.jackson.databind.JsonNode;

@RestController
@RequestMapping("/api/v1")
final class NotificationController {
    private final NotificationRecords records;
    private final ReadNotice readNotice;
    private final RequestFingerprint fingerprints;

    NotificationController(
            NotificationRecords records, ReadNotice readNotice, RequestFingerprint fingerprints) {
        this.records = records;
        this.readNotice = readNotice;
        this.fingerprints = fingerprints;
    }

    @GetMapping("/notifications")
    Page<Notice> notices(HttpServletRequest request) {
        UUID recipient = account(request).id();
        Pagination page = pagination(request, Set.of("unread_only", "page", "page_size"));
        String unread = request.getParameter("unread_only");
        if (unread != null && !unread.equals("true") && !unread.equals("false")) throw invalid();
        return records.notices(recipient, Boolean.parseBoolean(unread), page);
    }

    @PutMapping("/notifications/{event_id}/read-status")
    Map<String, Notice> readNotice(
            @PathVariable("event_id") String eventId,
            @RequestHeader("Idempotency-Key") UUID key,
            @RequestBody JsonNode body,
            HttpServletRequest request) {
        UUID recipient = account(request).id();
        if (!request.getParameterMap().isEmpty()
                || !body.isObject()
                || body.size() != 1
                || !body.path("read").isBoolean()
                || !body.path("read").asBoolean()) throw invalid();
        var context = (RequestContext) request.getAttribute(RequestContext.class.getName());
        var notice =
                readNotice
                        .execute(
                                recipient,
                                uuid(eventId),
                                context.requestId(),
                                key,
                                fingerprints.json(body))
                        .orElseThrow(NotificationController::missing);
        return Map.of("notice", notice);
    }

    @GetMapping("/notifications/{event_id}/attempts")
    Page<Attempt> deliveries(@PathVariable("event_id") String eventId, HttpServletRequest request) {
        requireAdmin(request);
        return records.deliveries(uuid(eventId), pagination(request, Set.of("page", "page_size")))
                .orElseThrow(NotificationController::missing);
    }

    @GetMapping("/audit-logs")
    Page<LogEntry> logs(HttpServletRequest request) {
        requireAdmin(request);
        Pagination page =
                pagination(request, Set.of("object_id", "request_id", "page", "page_size"));
        String object = request.getParameter("object_id");
        String trace = request.getParameter("request_id");
        return records.logs(
                object == null ? null : uuid(object), trace == null ? null : uuid(trace), page);
    }

    private static Account account(HttpServletRequest request) {
        if (request.getAttribute(AuthenticatedSession.class.getName())
                instanceof AuthenticatedSession session) return session.account();
        throw new UnauthenticatedException();
    }

    private static void requireAdmin(HttpServletRequest request) {
        if (!account(request).roles().contains(Account.Role.admin))
            throw new ApiFailure(FORBIDDEN, "仅管理员可查询办理和投递记录");
    }

    private static Pagination pagination(HttpServletRequest request, Set<String> allowed) {
        for (var entry : request.getParameterMap().entrySet()) {
            if (!allowed.contains(entry.getKey()) || entry.getValue().length != 1) throw invalid();
        }
        try {
            return new Pagination(
                    number(request.getParameter("page"), 1),
                    number(request.getParameter("page_size"), 20));
        } catch (IllegalArgumentException invalidPage) {
            throw invalid();
        }
    }

    private static int number(String value, int fallback) {
        if (value == null) return fallback;
        if (!value.matches("[0-9]+")) throw invalid();
        return Integer.parseInt(value);
    }

    private static UUID uuid(String value) {
        if (!ApiFilter.uuid(value)) throw invalid();
        return UUID.fromString(value);
    }

    private static ApiFailure invalid() {
        return new ApiFailure(INVALID_INPUT, "消息或办理记录的请求参数无效");
    }

    private static ApiFailure missing() {
        return new ApiFailure(NOT_FOUND, "消息不存在或不可见");
    }
}
