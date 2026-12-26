package org.scholarflow.web.http;

import static org.assertj.core.api.Assertions.assertThat;
import static org.scholarflow.common.api.ApplicationError.Code.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

import com.sun.net.httpserver.HttpServer;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import java.net.InetSocketAddress;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.scholarflow.search.infrastructure.QueryConfiguration;
import org.scholarflow.web.infrastructure.SearchHealthIndicator;
import org.springframework.context.annotation.Profile;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.mock.env.MockEnvironment;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.client.ResourceAccessException;
import tools.jackson.databind.ObjectMapper;

class ApiTest {
    private final ObjectMapper mapper = new ObjectMapper();
    private final MockMvc mvc = build(health(new MockEnvironment()));

    private SearchHealthIndicator health(MockEnvironment env) {
        return new SearchHealthIndicator(new QueryConfiguration().searchReader(env));
    }

    private MockMvc build(SearchHealthIndicator health) {
        return MockMvcBuilders.standaloneSetup(new Fixture())
                .setControllerAdvice(new ApiAdvice(mapper))
                .addFilters(new ApiFilter(mapper, health))
                .build();
    }

    @RestController
    @Profile("mock-api-only")
    @RequestMapping("/api/v1")
    static class Fixture {
        record Input(@NotBlank String name) {}

        @PostMapping("/sessions")
        Map<String, String> login(@Valid @RequestBody Input input) {
            return Map.of("name", input.name());
        }

        @GetMapping("/stats")
        Map<String, Integer> stats(@RequestParam int year) {
            return Map.of("year", year);
        }

        @GetMapping("/empty")
        ResponseEntity<Void> empty() {
            return ResponseEntity.noContent().build();
        }

        @GetMapping("/file")
        ResponseEntity<byte[]> file() {
            return ResponseEntity.ok()
                    .contentType(MediaType.APPLICATION_OCTET_STREAM)
                    .body(new byte[] {1, 2});
        }

        @GetMapping("/search")
        Map<String, Integer> search() {
            return Map.of("total", 1);
        }

        @GetMapping("/suggestions")
        void unavailable() {
            throw new ResourceAccessException("internal endpoint");
        }

        @GetMapping("/errors/{kind}")
        void errors(@PathVariable String kind) {
            throw switch (kind) {
                case "audit" -> new org.scholarflow.common.api.AuditWriteException();
                case "auth" -> new ApiFailure(UNAUTHENTICATED, "需要登录");
                case "limit" -> ApiFailure.rateLimited(7);
                case "conflict" -> new ApiFailure(CONFLICT, "资料已变更");
                case "receipt" ->
                        new org.scholarflow.web.application.WriteReceipts.Conflict("对象版本已变化");
                default -> new IllegalStateException("private details");
            };
        }
    }

    @Test
    void stampsJsonButPreservesDownloadsAndEmptyResponses() throws Exception {
        String id = UUID.randomUUID().toString();
        mvc.perform(get("/api/v1/stats?year=2024").header("X-Request-Id", id))
                .andExpect(status().isOk())
                .andExpect(header().string("X-Request-Id", id))
                .andExpect(header().string("X-Schema-Version", "1.0"))
                .andExpect(header().string("Cache-Control", "no-store"))
                .andExpect(jsonPath("$.request_id").value(id))
                .andExpect(jsonPath("$.schema_version").value("1.0"))
                .andExpect(jsonPath("$.year").value(2024));
        mvc.perform(get("/api/v1/file"))
                .andExpect(status().isOk())
                .andExpect(header().exists("X-Request-Id"))
                .andExpect(content().bytes(new byte[] {1, 2}));
        mvc.perform(get("/api/v1/empty"))
                .andExpect(status().isNoContent())
                .andExpect(header().exists("X-Schema-Version"))
                .andExpect(content().string(""));
    }

    @Test
    void rejectsInvalidMetadataAndBindingWithoutEchoingInput() throws Exception {
        for (var request :
                java.util.List.of(
                        get("/api/v1/stats?year=private"),
                        get("/api/v1/stats"),
                        get("/api/v1/stats?year=1").header("X-Request-Id", "1-1-1-1-1"),
                        get("/api/v1/stats?year=1")
                                .header("X-Request-Id", UUID.randomUUID(), UUID.randomUUID()),
                        get("/api/v1/stats?year=1").header("X-Schema-Version", "2.0"))) {
            var response =
                    mvc.perform(request)
                            .andExpect(status().isBadRequest())
                            .andExpect(jsonPath("$.code").value("INVALID_INPUT"))
                            .andReturn()
                            .getResponse();
            String id = response.getHeader("X-Request-Id");
            assertThat(UUID.fromString(id).toString()).isEqualTo(id);
            assertThat(response.getContentAsString()).contains(id).doesNotContain("private");
        }
    }

    private MockHttpServletRequestBuilder write(String path) {
        return post("https://localhost:443/api/v1/" + path)
                .secure(true)
                .header("X-CSRF-Token", UUID.randomUUID().toString())
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"name\":\"sample\"}");
    }

    @Test
    void checksWriteOriginTokenFormatTypeAndKey() throws Exception {
        mvc.perform(write("sessions").header("Origin", "https://localhost"))
                .andExpect(status().isOk());
        mvc.perform(write("sessions").header("Referer", "https://localhost/page"))
                .andExpect(status().isOk());
        mvc.perform(write("sessions")).andExpect(status().isForbidden());
        mvc.perform(
                        write("sessions")
                                .header("Origin", "https://other.invalid")
                                .header("Referer", "https://localhost/page"))
                .andExpect(status().isForbidden());
        mvc.perform(
                        post("https://localhost:443/api/v1/sessions")
                                .secure(true)
                                .header("Origin", "https://localhost"))
                .andExpect(status().isForbidden());
        mvc.perform(
                        write("sessions")
                                .header("Origin", "https://localhost")
                                .contentType("text/plain"))
                .andExpect(status().isUnsupportedMediaType())
                .andExpect(jsonPath("$.code").value("UNSUPPORTED_MEDIA_TYPE"));
        mvc.perform(write("registrations").header("Origin", "https://localhost"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("INVALID_INPUT"));
        for (String body : new String[] {"{", "{\"name\":\"\"}"}) {
            mvc.perform(write("sessions").header("Origin", "https://localhost").content(body))
                    .andExpect(status().isBadRequest());
        }
    }

    @Test
    void mapsApplicationAndUnexpectedFailures() throws Exception {
        mvc.perform(get("/api/v1/errors/audit"))
                .andExpect(status().isInternalServerError())
                .andExpect(jsonPath("$.code").value("AUDIT_WRITE_FAILED"));
        mvc.perform(get("/api/v1/errors/auth"))
                .andExpect(status().isUnauthorized())
                .andExpect(header().string("WWW-Authenticate", "Session realm=\"ScholarFlow\""));
        mvc.perform(get("/api/v1/errors/limit"))
                .andExpect(status().isTooManyRequests())
                .andExpect(header().string("Retry-After", "7"));
        mvc.perform(get("/api/v1/errors/conflict"))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("CONFLICT"));
        var response =
                mvc.perform(get("/api/v1/errors/internal"))
                        .andExpect(status().isInternalServerError())
                        .andExpect(jsonPath("$.code").value("INTERNAL_ERROR"))
                        .andReturn()
                        .getResponse();
        assertThat(response.getContentAsString()).doesNotContain("private details");
    }

    @Test
    void mapsWriteReceiptConflictTo409WithBusinessMessage() throws Exception {
        mvc.perform(get("/api/v1/errors/receipt"))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("CONFLICT"))
                .andExpect(jsonPath("$.message").value("对象版本已变化"))
                .andExpect(jsonPath("$.request_id").isNotEmpty());
    }

    @Test
    void validatesSearchBeforeCheckingDependencies() throws Exception {
        for (String input :
                new String[] {
                    "search?bad=1",
                    "search?page=0",
                    "search?page=2",
                    "search?page_size=101",
                    "search?year_from=2025&year_to=2024",
                    "search?type=paper&type=paper",
                    "search?domain_id=bad",
                    "search?sort=unknown",
                    "suggestions",
                    "suggestions?q=ok&limit=0"
                }) {
            mvc.perform(get("/api/v1/" + input)).andExpect(status().isBadRequest());
        }
        mvc.perform(get("/api/v1/search?type=paper&type=project"))
                .andExpect(status().isServiceUnavailable())
                .andExpect(jsonPath("$.code").value("SERVICE_UNAVAILABLE"));
    }

    @Test
    void cssOutageOnlyStopsQueriesAndActualQueryCanStillFailAfterProbe() throws Exception {
        var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        var failed = new java.util.concurrent.atomic.AtomicInteger();
        server.createContext(
                "/sf-achievement,sf-scholar,sf-institution/_search",
                exchange -> {
                    try (exchange) {
                        byte[] body =
                                """
                                {"timed_out":false,"_shards":{"successful":3,"failed":%d}}
                                """
                                        .formatted(failed.get())
                                        .getBytes(java.nio.charset.StandardCharsets.UTF_8);
                        exchange.getResponseHeaders().set("Content-Type", "application/json");
                        exchange.sendResponseHeaders(200, body.length);
                        exchange.getResponseBody().write(body);
                    }
                });
        server.start();
        var env =
                new MockEnvironment()
                        .withProperty(
                                "scholarflow.search.url",
                                "http://127.0.0.1:" + server.getAddress().getPort());
        try {
            var health = health(env);
            var online = build(health);
            online.perform(get("/api/v1/search")).andExpect(status().isOk());
            online.perform(get("/api/v1/suggestions?q=ok"))
                    .andExpect(status().isServiceUnavailable())
                    .andExpect(jsonPath("$.message").value("检索服务暂不可用"));
            failed.set(1);
            assertThat(health(env).available()).isFalse();
        } finally {
            server.stop(0);
        }
        var health = health(env);
        var offline = build(health);
        assertThat(health.health().getStatus().getCode()).isEqualTo("DEGRADED");
        offline.perform(get("/api/v1/search")).andExpect(status().isServiceUnavailable());
        offline.perform(get("/api/v1/stats?year=2024")).andExpect(status().isOk());
    }
}
