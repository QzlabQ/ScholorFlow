package org.scholarflow.web.http;

import static org.scholarflow.common.api.ApplicationError.Code.*;

import jakarta.servlet.http.HttpServletRequest;
import java.util.Set;
import java.util.UUID;
import org.scholarflow.auth.api.Account;
import org.scholarflow.auth.api.AuthenticatedSession;
import org.scholarflow.collection.api.TaskQueries;
import org.scholarflow.collection.api.TaskQueries.*;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

@RestController
@RequestMapping("/api/v1")
final class TaskQueriesController {
    private final TaskQueries tasks;

    TaskQueriesController(TaskQueries tasks) {
        this.tasks = tasks;
    }

    @GetMapping("/collection-tasks")
    Page<Summary> listTasks(HttpServletRequest request) {
        check(request, Set.of("source_id", "q", "state", "page", "page_size"));
        String query = request.getParameter("q");
        if (query == null) query = "";
        if (query.codePointCount(0, query.length()) > 200 || query.indexOf(0) >= 0) throw invalid();
        String state = request.getParameter("state");
        if (state != null
                && !Set.of("queued", "running", "retry", "success", "failed", "stopped")
                        .contains(state)) throw invalid();
        return tasks.listTasks(
                new Filter(query.replaceAll("(?U)\\s+", " ").strip(), source(request), state),
                window(request));
    }

    @GetMapping("/collection-task-counts")
    Stats taskStats(HttpServletRequest request) {
        check(request, Set.of("source_id"));
        return tasks.taskStats(source(request));
    }

    @GetMapping("/collection-tasks/{task_id}")
    ResponseEntity<Detail> getTask(
            @PathVariable("task_id") String taskId, HttpServletRequest request) {
        check(request, Set.of());
        var detail = tasks.getTask(id(taskId)).orElseThrow(TaskQueriesController::missing);
        var response = ResponseEntity.ok();
        if (!Set.of("success", "stopped").contains(detail.summary().state()))
            response.header("Retry-After", "5");
        return response.body(detail);
    }

    @GetMapping("/collection-tasks/{task_id}/batches")
    Page<Batch> listBatches(@PathVariable("task_id") String taskId, HttpServletRequest request) {
        check(request, Set.of("page", "page_size"));
        return tasks.listBatches(id(taskId), window(request))
                .orElseThrow(TaskQueriesController::missing);
    }

    @GetMapping("/collection-tasks/{task_id}/batches/{batch_id}/entries")
    Entries listEntries(
            @PathVariable("task_id") String taskId,
            @PathVariable("batch_id") String batchId,
            HttpServletRequest request) {
        check(request, Set.of("page", "page_size"));
        return tasks.listEntries(id(taskId), id(batchId), window(request))
                .orElseThrow(TaskQueriesController::missing);
    }

    private static void check(HttpServletRequest request, Set<String> allowed) {
        if (!(request.getAttribute(AuthenticatedSession.class.getName())
                instanceof AuthenticatedSession session))
            throw new ApiFailure(UNAUTHENTICATED, "需要登录");
        var roles = session.account().roles();
        if (!roles.contains(Account.Role.admin) && !roles.contains(Account.Role.collector))
            throw new ApiFailure(FORBIDDEN, "无权查看采集任务");
        request.getParameterMap()
                .forEach(
                        (key, values) -> {
                            if (!allowed.contains(key) || values.length != 1) throw invalid();
                        });
    }

    private static UUID source(HttpServletRequest request) {
        String value = request.getParameter("source_id");
        return value == null ? null : id(value);
    }

    private static UUID id(String value) {
        if (!ApiFilter.uuid(value)) throw invalid();
        return UUID.fromString(value);
    }

    private static Window window(HttpServletRequest request) {
        return new Window(
                number(request.getParameter("page"), 1, Integer.MAX_VALUE),
                number(request.getParameter("page_size"), 20, 100));
    }

    private static int number(String raw, int fallback, int max) {
        if (raw == null) return fallback;
        if (!raw.matches("[0-9]{1,10}")) throw invalid();
        long value = Long.parseLong(raw);
        if (value < 1 || value > max) throw invalid();
        return (int) value;
    }

    private static ApiFailure invalid() {
        return new ApiFailure(INVALID_INPUT, "查询参数无效");
    }

    private static ApiFailure missing() {
        return new ApiFailure(NOT_FOUND, "任务或批次不存在");
    }
}
