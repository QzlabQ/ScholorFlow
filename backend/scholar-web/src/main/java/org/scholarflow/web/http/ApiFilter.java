package org.scholarflow.web.http;

import static org.scholarflow.common.api.ApplicationError.Code.*;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.Cookie;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.Collections;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import org.scholarflow.auth.api.AuthenticatedSession;
import org.scholarflow.auth.api.Sessions;
import org.scholarflow.common.api.Operator;
import org.scholarflow.common.api.RequestContext;
import org.scholarflow.search.api.SearchRequest;
import org.scholarflow.web.infrastructure.SearchHealthIndicator;
import org.scholarflow.web.security.CsrfTokens;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.core.annotation.Order;
import org.springframework.http.InvalidMediaTypeException;
import org.springframework.http.MediaType;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;
import tools.jackson.databind.ObjectMapper;

@Component
@Order(0)
final class ApiFilter extends OncePerRequestFilter {
    private static final String ID = "X-Request-Id";
    private static final String VERSION = "X-Schema-Version";
    private final ObjectMapper mapper;
    private final SearchHealthIndicator search;
    private final Sessions sessions;
    private final CsrfTokens csrfTokens;

    ApiFilter(ObjectMapper mapper, SearchHealthIndicator search) {
        this(mapper, null, null, search);
    }

    @Autowired
    ApiFilter(
            ObjectMapper mapper,
            Sessions sessions,
            CsrfTokens csrfTokens,
            SearchHealthIndicator search) {
        this.mapper = mapper;
        this.search = search;
        this.sessions = sessions;
        this.csrfTokens = csrfTokens;
    }

    @Override
    protected boolean shouldNotFilter(HttpServletRequest request) {
        return !request.getRequestURI().startsWith("/api/v1/");
    }

    static boolean uuid(String value) {
        if (value == null || value.length() != 36) return false;
        try {
            return UUID.fromString(value).toString().equalsIgnoreCase(value);
        } catch (IllegalArgumentException invalid) {
            return false;
        }
    }

    @Override
    protected void doFilterInternal(
            HttpServletRequest request, HttpServletResponse response, FilterChain chain)
            throws ServletException, IOException {
        String supplied = request.getHeader(ID);
        boolean validId = uuid(supplied) && single(request, ID);
        UUID id = validId ? UUID.fromString(supplied) : UUID.randomUUID();
        var context = new RequestContext(id, "1.0", Optional.empty());
        response.setHeader(ID, id.toString());
        response.setHeader(VERSION, context.schemaVersion());
        response.setHeader("Cache-Control", "no-store");
        try {
            if ((supplied != null && !validId)
                    || !single(request, VERSION)
                    || (request.getHeader(VERSION) != null
                            && !context.schemaVersion().equals(request.getHeader(VERSION)))) {
                throw new ApiFailure(INVALID_INPUT, "请求编号或结构版本无效");
            }
            Optional<AuthenticatedSession> authenticated;
            try {
                authenticated =
                        sessions == null
                                ? Optional.empty()
                                : sessions.resolve(cookie(request, CsrfTokens.SESSION_COOKIE));
            } catch (org.springframework.dao.DataAccessException
                    | org.springframework.transaction.CannotCreateTransactionException
                            unavailable) {
                throw ApiAdvice.databaseUnavailable();
            }
            if (authenticated.isPresent()) {
                var session = authenticated.orElseThrow();
                context =
                        new RequestContext(
                                id, "1.0", Optional.of(new Operator.Human(session.account().id())));
                request.setAttribute(AuthenticatedSession.class.getName(), session);
            }
            request.setAttribute(RequestContext.class.getName(), context);
            validate(request);
        } catch (ApiFailure failure) {
            var result = failure.response(context);
            response.setStatus(result.getStatusCode().value());
            result.getHeaders()
                    .forEach((name, values) -> response.setHeader(name, values.getFirst()));
            response.setContentType(MediaType.APPLICATION_JSON_VALUE);
            mapper.writeValue(response.getOutputStream(), result.getBody());
            return;
        }
        chain.doFilter(request, response);
    }

    private static boolean single(HttpServletRequest request, String name) {
        return Collections.list(request.getHeaders(name)).size() <= 1;
    }

    private void validate(HttpServletRequest request) {
        String path = request.getRequestURI();
        String method = request.getMethod();
        String sessionToken = cookie(request, CsrfTokens.SESSION_COOKIE);
        Optional<AuthenticatedSession> authenticated =
                Optional.ofNullable(
                        (AuthenticatedSession)
                                request.getAttribute(AuthenticatedSession.class.getName()));
        if (authenticated.isEmpty()
                && (path.equals("/api/v1/accounts/me")
                        || path.equals("/api/v1/accounts/me/password"))) {
            throw new ApiFailure(UNAUTHENTICATED, "需要登录");
        }
        if (authenticated.isEmpty() && path.matches("/api/v1/claims(/[^/]+)?"))
            throw new ApiFailure(UNAUTHENTICATED, "请先登录");
        if (method.equals("GET")
                && Set.of("/api/v1/search", "/api/v1/suggestions").contains(path)) {
            if (path.endsWith("/suggestions"))
                SearchParameters.validate(request.getParameterMap(), true);
            else
                request.setAttribute(
                        SearchRequest.class.getName(),
                        SearchParameters.parse(request.getParameterMap()));
            if (request.getParameter("snapshot_token") == null && !search.available())
                throw new ApiFailure(SERVICE_UNAVAILABLE, "检索服务暂不可用");
        }
        if (!Set.of("POST", "PUT", "PATCH", "DELETE").contains(method)) return;
        // 入口只检查来源和头部格式，令牌与会话的绑定须由认证服务核实。
        String csrf = request.getHeader("X-CSRF-Token");
        if (!sameOrigin(request)
                || !single(request, "X-CSRF-Token")
                || csrf == null
                || csrf.length() < 32
                || csrf.length() > 256
                || csrf.isBlank()) {
            throw new ApiFailure(FORBIDDEN, "请求来源或防伪校验失败");
        }
        if (sessions != null && csrfTokens != null) {
            String binding =
                    authenticated.isPresent()
                            ? CsrfTokens.sessionBinding(sessionToken)
                            : Optional.ofNullable(cookie(request, CsrfTokens.GUEST_COOKIE))
                                    .filter(CsrfTokens::validGuestToken)
                                    .map(CsrfTokens::guestBinding)
                                    .orElse(null);
            if (binding == null || !csrfTokens.verify(csrf, binding)) {
                throw new ApiFailure(FORBIDDEN, "请求来源或防伪校验失败");
            }
        }
        if (method.equals("DELETE")) return;
        boolean upload = path.matches("/api/v1/(claims/[^/]+/attachments|sources/[^/]+/imports)");
        if (!validType(request, upload)) throw new ApiFailure(UNSUPPORTED_MEDIA_TYPE, "请求正文类型无效");
        if (!(method.equals("POST") && path.equals("/api/v1/sessions"))
                && (!single(request, "Idempotency-Key")
                        || !uuid(request.getHeader("Idempotency-Key")))) {
            throw new ApiFailure(INVALID_INPUT, "缺少有效的请求去重键");
        }
    }

    private static boolean validType(HttpServletRequest request, boolean upload) {
        if (request.getContentType() == null || !single(request, "Content-Type")) return false;
        try {
            MediaType type = MediaType.parseMediaType(request.getContentType());
            if (upload) return MediaType.MULTIPART_FORM_DATA.equalsTypeAndSubtype(type);
            return MediaType.APPLICATION_JSON.equalsTypeAndSubtype(type)
                    && (type.getCharset() == null
                            || StandardCharsets.UTF_8.equals(type.getCharset()));
        } catch (InvalidMediaTypeException invalid) {
            return false;
        }
    }

    private static String cookie(HttpServletRequest request, String name) {
        Cookie[] cookies = request.getCookies();
        if (cookies == null) return null;
        for (Cookie cookie : cookies) {
            if (name.equals(cookie.getName())) return cookie.getValue();
        }
        return null;
    }

    private static boolean sameOrigin(HttpServletRequest request) {
        String origin = request.getHeader("Origin");
        String value = origin != null ? origin : request.getHeader("Referer");
        if (value == null || !single(request, origin != null ? "Origin" : "Referer")) return false;
        try {
            URI source = URI.create(value);
            return "https".equalsIgnoreCase(source.getScheme())
                    && request.isSecure()
                    && source.getHost() != null
                    && source.getUserInfo() == null
                    && source.getFragment() == null
                    && (origin == null || (source.getPath().isEmpty() && source.getQuery() == null))
                    && request.getServerName().equalsIgnoreCase(source.getHost())
                    && request.getServerPort() == (source.getPort() < 0 ? 443 : source.getPort());
        } catch (IllegalArgumentException invalid) {
            return false;
        }
    }
}
