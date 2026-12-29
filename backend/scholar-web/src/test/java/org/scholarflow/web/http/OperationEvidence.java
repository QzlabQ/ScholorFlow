package org.scholarflow.web.http;

import java.util.Map;
import java.util.Set;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.web.servlet.HandlerMapping;

/** 仅向当前测试的 JUnit 报告写入路由模板，不记录实际对象编号、查询串或正文。 */
final class OperationEvidence {
    // 过滤器拒绝请求时尚无 Spring 路由。仅允许这些不含路径变量的端点。
    private static final Set<String> FILTER_ROUTES =
            Set.of(
                    "/api/v1/accounts/me",
                    "/api/v1/accounts/me/password",
                    "/api/v1/sessions/csrf",
                    "/api/v1/sessions",
                    "/api/v1/sessions/current",
                    "/api/v1/search",
                    "/api/v1/suggestions");

    private OperationEvidence() {}

    static void capture(MvcResult result) {
        var request = result.getRequest();
        var pattern = request.getAttribute(HandlerMapping.BEST_MATCHING_PATTERN_ATTRIBUTE);
        if (pattern == null
                && result.getResponse().getStatus() / 100 != 2
                && FILTER_ROUTES.contains(request.getRequestURI())) {
            pattern = request.getRequestURI();
        }
        if (pattern != null) {
            String template = pattern.toString();
            // 三种采集命令共用 Spring 映射，在 OpenAPI 中分别计数。
            if (template.contains("{action:start|stop|retry}")) {
                var variables =
                        (Map<?, ?>)
                                request.getAttribute(
                                        HandlerMapping.URI_TEMPLATE_VARIABLES_ATTRIBUTE);
                String action = String.valueOf(variables.get("action"));
                if (!action.matches("start|stop|retry")) return;
                template = template.replace("{action:start|stop|retry}", action);
            }
            record(request.getMethod(), template, result.getResponse().getStatus());
        }
    }

    static void record(String method, String pattern, int status) {
        System.out.printf("SF_OPERATION %s %s %d%n", method, pattern, status);
    }
}
