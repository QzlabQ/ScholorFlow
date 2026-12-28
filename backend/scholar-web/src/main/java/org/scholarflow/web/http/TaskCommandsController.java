package org.scholarflow.web.http;

import static org.scholarflow.common.api.ApplicationError.Code.*;

import jakarta.servlet.http.HttpServletRequest;
import java.util.UUID;
import java.util.function.Function;
import java.util.function.LongSupplier;
import org.scholarflow.auth.api.Account;
import org.scholarflow.auth.api.AuthenticatedSession;
import org.scholarflow.collection.api.SourceException;
import org.scholarflow.collection.api.TaskCommands;
import org.scholarflow.collection.api.TaskCommands.Action;
import org.scholarflow.collection.api.TaskCommands.Receipt;
import org.scholarflow.common.api.RequestContext;
import org.scholarflow.web.application.RequestFingerprint;
import org.scholarflow.web.application.WriteReceipts;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

@RestController
@RequestMapping("/api/v1/collection-tasks")
final class TaskCommandsController {
    private static final String ROOT = "/api/v1/collection-tasks";
    private final TaskCommands tasks;
    private final WriteReceipts receipts;
    private final RequestFingerprint fingerprints;
    private final ObjectMapper mapper;

    TaskCommandsController(
            TaskCommands tasks,
            WriteReceipts receipts,
            RequestFingerprint fingerprints,
            ObjectMapper mapper) {
        this.tasks = tasks;
        this.receipts = receipts;
        this.fingerprints = fingerprints;
        this.mapper = mapper;
    }

    @PostMapping
    ResponseEntity<Receipt> create(@RequestBody JsonNode body, HttpServletRequest request) {
        UUID actor = collector(request);
        var draft = TaskInput.parse(body);
        var context = context(request);
        return write(
                request,
                body,
                "startTask",
                ROOT,
                null,
                () -> {
                    throw new IllegalStateException("No previous version");
                },
                key -> tasks.create(context, actor, draft, key));
    }

    @PostMapping("/{task_id}/{action:start|stop|retry}-requests")
    ResponseEntity<Receipt> control(
            @PathVariable("task_id") String task,
            @PathVariable("action") String name,
            @RequestBody JsonNode body,
            HttpServletRequest request) {
        UUID actor = collector(request);
        UUID id = TaskInput.id(task);
        long version = TaskInput.version(body);
        Action action = Action.valueOf(name);
        String operation =
                switch (action) {
                    case start -> "expediteTask";
                    case stop -> "stopTask";
                    case retry -> "retryTask";
                };
        return write(
                request,
                body,
                operation,
                ROOT + "/" + id + "/" + name + "-requests",
                version,
                () -> tasks.lockVersion(id),
                key -> tasks.control(context(request).requestId(), actor, id, version, action));
    }

    private ResponseEntity<Receipt> write(
            HttpServletRequest request,
            JsonNode body,
            String operation,
            String path,
            Long version,
            LongSupplier lock,
            Function<String, Receipt> perform) {
        var intent =
                new WriteReceipts.Request(
                        context(request).requestId(),
                        TaskInput.id(request.getHeader("Idempotency-Key")),
                        operation,
                        "POST",
                        path,
                        version);
        try {
            // 保存受理时的状态，后台推进任务后重放仍返回原版本。
            var outcome =
                    receipts.execute(
                            intent,
                            fingerprints.json(body),
                            () -> new WriteReceipts.Account(collector(request)),
                            lock,
                            key ->
                                    new WriteReceipts.Result(
                                            202, mapper.writeValueAsString(perform.apply(key))));
            Receipt receipt = mapper.readValue(outcome.result().reference(), Receipt.class);
            return ResponseEntity.accepted()
                    .header("Location", ROOT + "/" + receipt.task_id())
                    .header("Retry-After", "5")
                    .body(receipt);
        } catch (SourceException failure) {
            throw new ApiFailure(
                    switch (failure.kind()) {
                        case NOT_FOUND -> NOT_FOUND;
                        case CONFLICT -> CONFLICT;
                        default -> INVALID_INPUT;
                    },
                    failure.getMessage());
        }
    }

    private static RequestContext context(HttpServletRequest request) {
        return (RequestContext) request.getAttribute(RequestContext.class.getName());
    }

    private static UUID collector(HttpServletRequest request) {
        if (!(request.getAttribute(AuthenticatedSession.class.getName())
                instanceof AuthenticatedSession session))
            throw new ApiFailure(UNAUTHENTICATED, "需要登录");
        var roles = session.account().roles();
        if (!roles.contains(Account.Role.collector) && !roles.contains(Account.Role.admin))
            throw new ApiFailure(FORBIDDEN, "需要采集权限");
        return session.account().id();
    }
}
