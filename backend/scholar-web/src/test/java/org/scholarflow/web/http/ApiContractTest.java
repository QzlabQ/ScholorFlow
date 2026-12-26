package org.scholarflow.web.http;

import static org.scholarflow.common.api.ApplicationError.Code.NOT_FOUND;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

import jakarta.servlet.http.Cookie;
import java.nio.file.Path;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.scholarflow.common.testing.RoleDatabase;
import org.scholarflow.web.WebApplication;
import org.scholarflow.web.security.CsrfTokens;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.context.annotation.Import;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.test.web.servlet.request.MockMultipartHttpServletRequestBuilder;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.context.WebApplicationContext;
import org.springframework.web.multipart.MultipartFile;

/** 使用网站实际的消息转换器、内容协商和异常处理配置。 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class ApiContractTest {
    private final RoleDatabase database = new RoleDatabase();
    private ConfigurableApplicationContext context;
    private MockMvc mvc;

    @TestConfiguration(proxyBeanMethods = false)
    @Import(WebApplication.class)
    @RestController
    static class Fixture {
        record Login(String loginName, String password, Boolean rememberMe) {}

        @PostMapping("/api/v1/test-sessions")
        Map<String, Boolean> login(@RequestBody Login login) {
            return Map.of("remember_me", Boolean.TRUE.equals(login.rememberMe()));
        }

        @PostMapping("/api/v1/claims/{id}/attachments")
        Map<String, Long> upload(@RequestPart("file") MultipartFile file) {
            return Map.of("size", file.getSize());
        }

        @GetMapping(
                value = "/api/v1/claims/{id}/attachments/{file}",
                produces = MediaType.APPLICATION_PDF_VALUE)
        byte[] download() {
            throw new ApiFailure(NOT_FOUND, "证明不存在或不可见");
        }
    }

    @BeforeAll
    void start(@TempDir Path storage) throws Exception {
        context = database.start(Fixture.class, storage, RoleDatabase.Role.WEB);
        mvc =
                MockMvcBuilders.webAppContextSetup((WebApplicationContext) context)
                        .addFilters(context.getBean(ApiFilter.class))
                        .build();
    }

    @AfterAll
    void stop() {
        try (database) {
            if (context != null) context.close();
        }
    }

    private MockMultipartHttpServletRequestBuilder upload() {
        return multipart("https://localhost:443/api/v1/claims/{id}/attachments", UUID.randomUUID())
                .secure(true)
                .header("Origin", "https://localhost")
                .cookie(guestCookie())
                .header("X-CSRF-Token", csrf())
                .header("Idempotency-Key", UUID.randomUUID().toString());
    }

    @Test
    void requiresFilePart() throws Exception {
        mvc.perform(upload().file("file", new byte[] {1}))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.size").value(1));
        mvc.perform(upload().file("other", new byte[] {1}))
                .andExpect(status().isBadRequest())
                .andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_JSON))
                .andExpect(jsonPath("$.code").value("INVALID_INPUT"));
    }

    @Test
    void pdfDownloadFailureStillReturnsJson() throws Exception {
        String id = UUID.randomUUID().toString();
        mvc.perform(
                        get(
                                        "/api/v1/claims/{id}/attachments/{file}",
                                        UUID.randomUUID(),
                                        UUID.randomUUID())
                                .accept(MediaType.APPLICATION_PDF)
                                .header("X-Request-Id", id))
                .andExpect(status().isNotFound())
                .andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_JSON))
                .andExpect(jsonPath("$.code").value("NOT_FOUND"))
                .andExpect(jsonPath("$.request_id").value(id))
                .andExpect(jsonPath("$.schema_version").value("1.0"));
    }

    private ResultActions login(String fields) throws Exception {
        return mvc.perform(
                post("https://localhost:443/api/v1/test-sessions")
                        .secure(true)
                        .header("Origin", "https://localhost")
                        .cookie(guestCookie())
                        .header("X-CSRF-Token", csrf())
                        .header("Idempotency-Key", UUID.randomUUID().toString())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"password\":\"sample\"," + fields + "}"));
    }

    private Cookie guestCookie() {
        return new Cookie(CsrfTokens.GUEST_COOKIE, "a".repeat(43));
    }

    private String csrf() {
        return context.getBean(CsrfTokens.class).issue(CsrfTokens.guestBinding("a".repeat(43)));
    }

    @ParameterizedTest
    @ValueSource(
            strings = {
                "\"login_name\":\"sample\",\"remember_me\":1",
                "\"login_name\":\"sample\",\"remember_me\":\"true\"",
                "\"login_name\":\"sample\",\"remember_me\":0",
                "\"login_name\":\"sample\",\"remember_me\":\"\"",
                "\"login_name\":123",
                "\"login_name\":false",
                "\"login_name\":1.5"
            })
    void rejectsImplicitConversions(String fields) throws Exception {
        login(fields)
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("INVALID_INPUT"));
    }

    @Test
    void acceptsBooleanOrOmittedRememberMe() throws Exception {
        login("\"login_name\":\"123\",\"remember_me\":true")
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.remember_me").value(true));
        login("\"login_name\":\"sample\",\"remember_me\":false")
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.remember_me").value(false));
        login("\"login_name\":\"sample\"")
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.remember_me").value(false));
    }

    @Test
    void rejectsNullRememberMeOnSessionLogin() throws Exception {
        String name = "null_remember_" + UUID.randomUUID().toString().replace("-", "");
        String loginName = name.substring(0, 32);
        String password = UUID.randomUUID().toString();
        context.getBean(org.scholarflow.auth.api.Accounts.class)
                .createResearcher(loginName, password);

        mvc.perform(
                        post(SESSIONS)
                                .secure(true)
                                .header("Origin", "https://localhost")
                                .cookie(guestCookie())
                                .header("X-CSRF-Token", csrf())
                                .contentType(MediaType.APPLICATION_JSON)
                                .content(
                                        "{\"login_name\":\""
                                                + loginName
                                                + "\",\"password\":\""
                                                + password
                                                + "\",\"remember_me\":null}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("INVALID_INPUT"));
    }

    @Test
    void loginPasswordValidationMatchesAccountServiceWhitespaceRule() throws Exception {
        String loginName =
                "space_" + UUID.randomUUID().toString().replace("-", "").substring(0, 20);
        String password = " ".repeat(12);
        var account =
                context.getBean(org.scholarflow.auth.api.Accounts.class)
                        .createResearcher(loginName, password);

        signIn(loginName, password)
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.account.account_id").value(account.id().toString()));
    }

    @Test
    void loginPasswordLengthUsesUnicodeCodePoints() throws Exception {
        // 513 supplementary characters occupy 1026 UTF-16 code units and remain valid.
        String password = "😀".repeat(513);
        signIn("unknown_unicode_user", password)
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.code").value("UNAUTHENTICATED"));

        signIn("unknown_unicode_user", "😀".repeat(1025))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("INVALID_INPUT"));
    }

    @Test
    void rejectsCsrfTokenThatIsNotBoundToGuestContext() throws Exception {
        mvc.perform(
                        post("https://localhost:443/api/v1/test-sessions")
                                .secure(true)
                                .header("Origin", "https://localhost")
                                .cookie(guestCookie())
                                .header("X-CSRF-Token", "b".repeat(43))
                                .header("Idempotency-Key", UUID.randomUUID().toString())
                                .contentType(MediaType.APPLICATION_JSON)
                                .content("{\"login_name\":\"sample\",\"password\":\"sample\"}"))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code").value("FORBIDDEN"));
    }

    private static final String SESSIONS = "https://localhost:443/api/v1/sessions";

    private ResultActions signIn(String name, String password) throws Exception {
        return signIn(name, password, false);
    }

    private ResultActions signIn(String name, String password, boolean rememberMe)
            throws Exception {
        return mvc.perform(
                post(SESSIONS)
                        .secure(true)
                        .header("Origin", "https://localhost")
                        .cookie(guestCookie())
                        .header("X-CSRF-Token", csrf())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(
                                context.getBean(tools.jackson.databind.ObjectMapper.class)
                                        .writeValueAsString(
                                                Map.of(
                                                        "login_name",
                                                        name,
                                                        "password",
                                                        password,
                                                        "remember_me",
                                                        rememberMe))));
    }

    @Test
    void loginCookieKeepsTheRequestedPersistentLifetime() throws Exception {
        var accounts = context.getBean(org.scholarflow.auth.api.Accounts.class);
        String password = "persistent-password";
        String normalName =
                "cookie_normal_" + UUID.randomUUID().toString().replace("-", "").substring(0, 16);
        accounts.createResearcher(normalName, password);
        var normalCookie =
                signIn(normalName, password)
                        .andExpect(status().isCreated())
                        .andReturn()
                        .getResponse()
                        .getCookie(CsrfTokens.SESSION_COOKIE);
        org.assertj.core.api.Assertions.assertThat(normalCookie.getMaxAge())
                .isEqualTo(7 * 24 * 3600);

        String rememberedName =
                "cookie_remember_" + UUID.randomUUID().toString().replace("-", "").substring(0, 14);
        accounts.createResearcher(rememberedName, password);
        var rememberedCookie =
                signIn(rememberedName, password, true)
                        .andExpect(status().isCreated())
                        .andReturn()
                        .getResponse()
                        .getCookie(CsrfTokens.SESSION_COOKIE);
        org.assertj.core.api.Assertions.assertThat(rememberedCookie.getMaxAge())
                .isEqualTo(30 * 24 * 3600);
    }

    private Cookie device(String password, UUID id) throws Exception {
        return device("portal_owner", password, id);
    }

    private Cookie device(String loginName, String password, UUID id) throws Exception {
        var result =
                signIn(loginName, password)
                        .andExpect(status().isCreated())
                        .andExpect(jsonPath("$.account.account_id").value(id.toString()))
                        .andReturn();
        var cookie = result.getResponse().getCookie(CsrfTokens.SESSION_COOKIE);
        org.assertj.core.api.Assertions.assertThat(cookie.getSecure() && cookie.isHttpOnly())
                .isTrue();
        return cookie;
    }

    private String token(Cookie device) throws Exception {
        var result =
                mvc.perform(get(SESSIONS + "/csrf").secure(true).cookie(device))
                        .andExpect(status().isOk())
                        .andReturn();
        return context.getBean(tools.jackson.databind.ObjectMapper.class)
                .readTree(result.getResponse().getContentAsByteArray())
                .get("csrf_token")
                .asString();
    }

    @Test
    void restoresAccountAndCurrentPortalAndLogsOutBothDevices() throws Exception {
        var password = UUID.randomUUID().toString();
        var owner =
                context.getBean(org.scholarflow.auth.api.Accounts.class)
                        .createResearcher("portal_owner", password);
        var first = device(password, owner.id());
        var second = device(password, owner.id());
        String current = SESSIONS + "/current";
        mvc.perform(get(current).cookie(first))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.account.managed_portal_id").doesNotExist());
        var portal = UUID.randomUUID();
        context.getBean(org.springframework.jdbc.core.simple.JdbcClient.class)
                .sql(
                        """
            WITH s AS (INSERT INTO scholar.scholar(name) VALUES ('示例') RETURNING id)
            INSERT INTO scholar.scholar_portal(id,scholar_id,owner_id) SELECT ?,id,? FROM s
            """)
                .param(portal)
                .param(owner.id())
                .update();
        for (var cookie : java.util.List.of(first, second)) {
            mvc.perform(get(current).cookie(cookie))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.account.account_id").value(owner.id().toString()))
                    .andExpect(jsonPath("$.account.managed_portal_id").value(portal.toString()));
        }
        mvc.perform(
                        delete(SESSIONS)
                                .secure(true)
                                .cookie(first)
                                .header("Origin", "https://localhost")
                                .header("X-CSRF-Token", token(second)))
                .andExpect(status().isForbidden());
        mvc.perform(
                        delete(SESSIONS)
                                .secure(true)
                                .cookie(first)
                                .header("Origin", "https://localhost")
                                .header("X-CSRF-Token", token(first)))
                .andExpect(status().isNoContent());
        for (var cookie : java.util.List.of(first, second)) {
            mvc.perform(get(current).cookie(cookie)).andExpect(status().isUnauthorized());
        }
    }

    @Test
    void immediatelyLogsOutOnlyTheCurrentDevice() throws Exception {
        var password = UUID.randomUUID().toString();
        var owner =
                context.getBean(org.scholarflow.auth.api.Accounts.class)
                        .createResearcher(
                                "current_logout_"
                                        + UUID.randomUUID()
                                                .toString()
                                                .replace("-", "")
                                                .substring(0, 16),
                                password);
        var first = device(owner.loginName(), password, owner.id());
        var second = device(owner.loginName(), password, owner.id());

        mvc.perform(
                        delete(SESSIONS + "/current")
                                .secure(true)
                                .cookie(first)
                                .header("Origin", "https://localhost")
                                .header("X-CSRF-Token", token(first)))
                .andExpect(status().isNoContent());
        mvc.perform(get(SESSIONS + "/current").cookie(first)).andExpect(status().isUnauthorized());
        mvc.perform(get(SESSIONS + "/current").cookie(second)).andExpect(status().isOk());
    }

    @Test
    void onlyCountsLoginFailuresAfterCsrfAndLimitsByNormalizedName() throws Exception {
        for (var path : java.util.List.of(SESSIONS, "https://localhost:443/api/v1/registrations")) {
            mvc.perform(
                            post(path)
                                    .secure(true)
                                    .cookie(guestCookie())
                                    .header("Origin", "https://localhost"))
                    .andExpect(status().isForbidden());
        }
        for (int i = 0; i < 5; i++) {
            signIn("missing_user", "test")
                    .andExpect(status().isUnauthorized())
                    .andExpect(jsonPath("$.code").value("UNAUTHENTICATED"));
        }
        signIn(" MISSING_USER ", "test")
                .andExpect(status().isTooManyRequests())
                .andExpect(header().exists("Retry-After"))
                .andExpect(jsonPath("$.code").value("RATE_LIMITED"));
        signIn("other_user", "test").andExpect(status().isUnauthorized());
    }
}
