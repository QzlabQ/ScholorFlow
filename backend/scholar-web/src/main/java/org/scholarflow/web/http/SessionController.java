package org.scholarflow.web.http;

import static org.scholarflow.common.api.ApplicationError.Code.UNAUTHENTICATED;

import com.fasterxml.jackson.annotation.JsonSetter;
import com.fasterxml.jackson.annotation.Nulls;
import jakarta.servlet.http.Cookie;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;
import java.time.Clock;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;
import org.hibernate.validator.constraints.CodePointLength;
import org.scholarflow.auth.api.Account;
import org.scholarflow.auth.api.AuthenticatedSession;
import org.scholarflow.auth.api.SessionGrant;
import org.scholarflow.auth.api.Sessions;
import org.scholarflow.common.api.RequestContext;
import org.scholarflow.web.application.RequestFingerprint;
import org.scholarflow.web.application.WriteReceipts;
import org.scholarflow.web.security.CsrfTokens;
import org.scholarflow.web.security.LoginAttempts;
import org.springframework.http.ResponseCookie;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RestController;

@RestController
public class SessionController {
    private final Sessions sessions;
    private final CsrfTokens csrfTokens;
    private final Clock clock;
    private final LoginAttempts attempts;
    private final WriteReceipts receipts;
    private final RequestFingerprint fingerprints;

    public SessionController(
            Sessions sessions,
            CsrfTokens csrfTokens,
            Clock clock,
            WriteReceipts receipts,
            RequestFingerprint fingerprints) {
        this.receipts = receipts;
        this.fingerprints = fingerprints;
        this.sessions = sessions;
        this.csrfTokens = csrfTokens;
        this.clock = clock;
        this.attempts = new LoginAttempts(clock);
    }

    @GetMapping("/api/v1/sessions/csrf")
    Map<String, String> csrf(HttpServletRequest request, HttpServletResponse response) {
        String session = cookie(request, CsrfTokens.SESSION_COOKIE);
        if (request.getAttribute(AuthenticatedSession.class.getName()) != null) {
            return Map.of("csrf_token", csrfTokens.issue(CsrfTokens.sessionBinding(session)));
        }
        String guest = cookie(request, CsrfTokens.GUEST_COOKIE);
        if (!CsrfTokens.validGuestToken(guest)) {
            guest = CsrfTokens.newGuestToken();
            response.addHeader(
                    "Set-Cookie", cookie(CsrfTokens.GUEST_COOKIE, guest, Duration.ofDays(30)));
        }
        return Map.of("csrf_token", csrfTokens.issue(CsrfTokens.guestBinding(guest)));
    }

    @PostMapping("/api/v1/registrations")
    ResponseEntity<Map<String, Object>> register(
            @RequestBody @jakarta.validation.Valid Registration input,
            @RequestHeader("Idempotency-Key") UUID key,
            HttpServletRequest request,
            HttpServletResponse response) {
        var context = (RequestContext) request.getAttribute(RequestContext.class.getName());
        var session =
                (AuthenticatedSession) request.getAttribute(AuthenticatedSession.class.getName());
        WriteReceipts.Principal actor =
                session == null
                        ? new WriteReceipts.Guest(
                                csrfTokens.guestContextId(cookie(request, CsrfTokens.GUEST_COOKIE)))
                        : new WriteReceipts.Account(session.account().id());
        SessionGrant grant =
                receipts.register(
                        context.requestId(),
                        key,
                        actor,
                        input.fingerprint(fingerprints),
                        () ->
                                sessions.register(
                                        input.loginName,
                                        input.password,
                                        input.profile(),
                                        input.rememberMe));
        return created(response, grant);
    }

    @PostMapping("/api/v1/sessions")
    ResponseEntity<Map<String, Object>> login(
            @RequestBody @jakarta.validation.Valid Credentials input,
            HttpServletResponse response) {
        SessionGrant grant;
        try {
            grant =
                    attempts.verify(
                            input.loginName(),
                            () ->
                                    sessions.login(
                                            input.loginName(),
                                            input.password(),
                                            input.rememberMe()));
        } catch (LoginAttempts.Limited limited) {
            throw ApiFailure.rateLimited(limited.seconds());
        }
        return created(response, grant);
    }

    private ResponseEntity<Map<String, Object>> created(
            HttpServletResponse response, SessionGrant grant) {
        setSession(response, grant);
        clearGuest(response);
        return ResponseEntity.status(201)
                .header("Location", "/api/v1/sessions/current")
                .body(sessionBody(grant));
    }

    @GetMapping("/api/v1/sessions/current")
    Map<String, Object> current(HttpServletRequest request) {
        return sessionBody(requireSession(request));
    }

    @DeleteMapping("/api/v1/sessions/current")
    ResponseEntity<Void> logout(HttpServletRequest request, HttpServletResponse response) {
        requireSession(request);
        String token = cookie(request, CsrfTokens.SESSION_COOKIE);
        sessions.logout(token);
        clearSession(response);
        return ResponseEntity.noContent().build();
    }

    @DeleteMapping("/api/v1/sessions")
    ResponseEntity<Void> logoutAll(HttpServletRequest request, HttpServletResponse response) {
        AuthenticatedSession current = requireSession(request);
        sessions.logoutAll(current.account().id());
        clearSession(response);
        return ResponseEntity.noContent().build();
    }

    static AuthenticatedSession requireSession(HttpServletRequest request) {
        Object value = request.getAttribute(AuthenticatedSession.class.getName());
        if (value instanceof AuthenticatedSession session) return session;
        throw new ApiFailure(UNAUTHENTICATED, "需要登录");
    }

    private void setSession(HttpServletResponse response, SessionGrant grant) {
        Duration remaining = Duration.between(clock.instant(), grant.expiresAt());
        long seconds = remaining.getSeconds() + (remaining.getNano() == 0 ? 0 : 1);
        Duration maxAge = Duration.ofSeconds(Math.max(0, seconds));
        response.addHeader("Set-Cookie", cookie(CsrfTokens.SESSION_COOKIE, grant.token(), maxAge));
    }

    static void clearSession(HttpServletResponse response) {
        response.addHeader("Set-Cookie", cookie(CsrfTokens.SESSION_COOKIE, "", Duration.ZERO));
    }

    private static void clearGuest(HttpServletResponse response) {
        response.addHeader("Set-Cookie", cookie(CsrfTokens.GUEST_COOKIE, "", Duration.ZERO));
    }

    private static String cookie(HttpServletRequest request, String name) {
        Cookie[] cookies = request.getCookies();
        if (cookies == null) return null;
        for (Cookie cookie : cookies) if (name.equals(cookie.getName())) return cookie.getValue();
        return null;
    }

    private static String cookie(String name, String value, Duration maxAge) {
        return ResponseCookie.from(name, value)
                .httpOnly(true)
                .secure(true)
                .sameSite("Lax")
                .path("/")
                .maxAge(maxAge.isNegative() ? Duration.ZERO : maxAge)
                .build()
                .toString();
    }

    private static Map<String, Object> sessionBody(SessionGrant grant) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("account", accountBody(grant.account()));
        body.put("expires_at", grant.expiresAt());
        return body;
    }

    private static Map<String, Object> sessionBody(AuthenticatedSession session) {
        Map<String, Object> body = new LinkedHashMap<>();
        var account = new LinkedHashMap<>(accountBody(session.account()));
        if (session.managedPortalId() != null)
            account.put("managed_portal_id", session.managedPortalId());
        body.put("account", account);
        body.put("expires_at", session.expiresAt());
        return body;
    }

    private static Map<String, Object> accountBody(Account account) {
        return Map.of(
                "account_id", account.id(),
                "login_name", account.loginName(),
                "roles", account.roles().stream().map(Enum::name).sorted().toList());
    }

    static final class Credentials {
        @NotBlank
        @Size(max = 128)
        private String loginName;

        @jakarta.validation.constraints.NotNull
        @CodePointLength(min = 1, max = 1024)
        private String password;

        private boolean rememberMe;

        String loginName() {
            return loginName;
        }

        String password() {
            return password;
        }

        boolean rememberMe() {
            return rememberMe;
        }

        public void setLoginName(String loginName) {
            this.loginName = loginName;
        }

        public void setPassword(String password) {
            this.password = password;
        }

        @JsonSetter(nulls = Nulls.FAIL)
        public void setRememberMe(Boolean rememberMe) {
            this.rememberMe = rememberMe;
        }
    }
}
