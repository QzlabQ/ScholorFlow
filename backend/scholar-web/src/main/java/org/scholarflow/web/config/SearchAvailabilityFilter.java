package org.scholarflow.web.config;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.util.Map;
import java.util.UUID;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Profile;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;
import tools.jackson.databind.ObjectMapper;

/** 分阶段开通期间，只暂停依赖 CSS 的查询。 */
@Component
@Profile("demo")
class SearchAvailabilityFilter extends OncePerRequestFilter {
    private final boolean configured;
    private final ObjectMapper mapper;

    SearchAvailabilityFilter(@Value("${scholarflow.search.url}") String url, ObjectMapper mapper) {
        this.configured = !url.isBlank();
        this.mapper = mapper;
    }

    @Override
    protected boolean shouldNotFilter(HttpServletRequest request) {
        return configured
                || !"GET".equals(request.getMethod())
                || ("/api/v1/search".equals(request.getRequestURI())
                        && request.getParameter("snapshot_token") != null)
                || !("/api/v1/search".equals(request.getRequestURI())
                        || "/api/v1/suggestions".equals(request.getRequestURI()));
    }

    @Override
    protected void doFilterInternal(
            HttpServletRequest request, HttpServletResponse response, FilterChain chain)
            throws ServletException, IOException {
        String supplied = request.getHeader("X-Request-Id");
        UUID id;
        try {
            id = supplied == null ? UUID.randomUUID() : UUID.fromString(supplied);
        } catch (IllegalArgumentException invalid) {
            id = UUID.randomUUID();
        }
        boolean valid =
                (supplied == null || id.toString().equalsIgnoreCase(supplied))
                        && (request.getHeader("X-Schema-Version") == null
                                || "1.0".equals(request.getHeader("X-Schema-Version")));
        response.setStatus(valid ? 503 : 400);
        response.setHeader("X-Request-Id", id.toString());
        response.setHeader("X-Schema-Version", "1.0");
        response.setHeader("Cache-Control", "no-store");
        response.setContentType("application/json");
        mapper.writeValue(
                response.getOutputStream(),
                Map.of(
                        "request_id",
                        id,
                        "schema_version",
                        "1.0",
                        "code",
                        valid ? "SERVICE_UNAVAILABLE" : "INVALID_INPUT",
                        "message",
                        valid ? "检索服务尚未开通" : "请求编号或结构版本无效"));
    }
}
