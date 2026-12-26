package org.scholarflow.web.http;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Clock;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.scholarflow.auth.api.Sessions;
import org.scholarflow.web.application.RequestFingerprint;
import org.scholarflow.web.application.WriteReceipts;
import org.scholarflow.web.infrastructure.SearchHealthIndicator;
import org.scholarflow.web.security.CsrfTokens;
import org.springframework.boot.autoconfigure.EnableAutoConfiguration;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.context.annotation.Profile;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RestController;
import tools.jackson.databind.ObjectMapper;

/** T-35：实际启动本地 HTTP 连接器，验证代理转发后的同源判断与访客防伪绑定。 */
class LocalProxyTest {
    @TestConfiguration(proxyBeanMethods = false)
    @Profile("proxy-test")
    @EnableAutoConfiguration(
            excludeName = "org.springframework.boot.jdbc.autoconfigure.DataSourceAutoConfiguration")
    @Import({ApiFilter.class, SessionController.class})
    @RestController
    static class Fixture {
        @Bean
        Sessions sessions() {
            return mock(Sessions.class);
        }

        @Bean
        WriteReceipts receipts() {
            return mock(WriteReceipts.class);
        }

        @Bean
        RequestFingerprint fingerprints() {
            return mock(RequestFingerprint.class);
        }

        @Bean
        Clock clock() {
            return Clock.systemUTC();
        }

        @Bean
        CsrfTokens csrf() {
            return new CsrfTokens(UUID.randomUUID().toString());
        }

        @Bean
        SearchHealthIndicator search() {
            return mock(SearchHealthIndicator.class);
        }

        @PostMapping("/api/v1/test-write")
        void write() {}
    }

    @Test
    void checksOriginalHttpsOriginBeforeAcceptingWrites() throws Exception {
        try (var context =
                        new SpringApplicationBuilder(Fixture.class)
                                .profiles("local", "proxy-test")
                                .run(
                                        "--server.port=0",
                                        "--logging.file.name=",
                                        "--logging.level.root=WARN");
                var client = HttpClient.newHttpClient()) {
            var base =
                    URI.create(
                            "http://127.0.0.1:"
                                    + context.getEnvironment()
                                            .getRequiredProperty("local.server.port"));
            var response =
                    client.send(
                            HttpRequest.newBuilder(base.resolve("/api/v1/sessions/csrf"))
                                    .GET()
                                    .build(),
                            HttpResponse.BodyHandlers.ofString());
            assertThat(response.statusCode()).isEqualTo(200);
            String cookie =
                    response.headers().firstValue("Set-Cookie").orElseThrow().split(";", 2)[0];
            String token =
                    context.getBean(ObjectMapper.class)
                            .readTree(response.body())
                            .get("csrf_token")
                            .asString();
            var write =
                    HttpRequest.newBuilder(base.resolve("/api/v1/test-write"))
                            .header("Cookie", cookie)
                            .header("X-CSRF-Token", token)
                            .header("Idempotency-Key", UUID.randomUUID().toString())
                            .header("Content-Type", "application/json")
                            .POST(HttpRequest.BodyPublishers.ofString("{}"));
            String origin = "https://127.0.0.1:5173";
            var forwarded =
                    write.copy()
                            .header("X-Forwarded-Proto", "https")
                            .header("X-Forwarded-Port", "5173");
            assertThat(status(client, forwarded.copy().header("Origin", origin))).isEqualTo(200);
            assertThat(status(client, forwarded.copy().header("Referer", origin + "/register")))
                    .isEqualTo(200);
            var foreign = forwarded.copy().header("Origin", "https://other.invalid:5173");
            assertThat(status(client, foreign.header("Referer", origin + "/register")))
                    .isEqualTo(403);
            assertThat(status(client, forwarded.copy().header("Origin", "https://127.0.0.1")))
                    .isEqualTo(403);
            var invalid =
                    forwarded
                            .copy()
                            .header("Origin", origin)
                            .setHeader("X-CSRF-Token", "a".repeat(43));
            assertThat(status(client, invalid)).isEqualTo(403);
            var direct = write.header("Origin", "https://127.0.0.1:" + base.getPort());
            assertThat(status(client, direct)).isEqualTo(403);
        }
    }

    private static int status(HttpClient client, HttpRequest.Builder request) throws Exception {
        return client.send(request.build(), HttpResponse.BodyHandlers.discarding()).statusCode();
    }
}
