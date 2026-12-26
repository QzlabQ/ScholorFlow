package org.scholarflow.web.http;

import static org.assertj.core.api.Assertions.assertThat;

import com.zaxxer.hikari.HikariDataSource;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Path;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.scholarflow.common.testing.RoleDatabase;
import org.scholarflow.web.WebApplication;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.web.bind.annotation.RequestMethod;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.servlet.mvc.method.RequestMappingInfo;
import org.springframework.web.servlet.mvc.method.annotation.RequestMappingHandlerMapping;
import tools.jackson.databind.ObjectMapper;

class DependencyTest {
    @RestController
    static class ReadProbe {
        private final JdbcClient jdbc;

        ReadProbe(JdbcClient jdbc) {
            this.jdbc = jdbc;
        }

        Map<String, Integer> read() {
            return Map.of("total", jdbc.sql("select 1").query(Integer.class).single());
        }
    }

    @Test
    void distinguishesUnavailableSearchFromLostDatabase(@TempDir Path storage) throws Exception {
        try (var database = new RoleDatabase();
                var context = database.start(WebApplication.class, storage, RoleDatabase.Role.WEB);
                var client = HttpClient.newHttpClient()) {
            var mapping =
                    context.getBean(
                            "requestMappingHandlerMapping", RequestMappingHandlerMapping.class);
            mapping.registerMapping(
                    RequestMappingInfo.paths("/api/v1/test-read")
                            .methods(RequestMethod.GET)
                            .options(mapping.getBuilderConfiguration())
                            .build(),
                    new ReadProbe(context.getBean(JdbcClient.class)),
                    ReadProbe.class.getDeclaredMethod("read"));
            String root =
                    "http://127.0.0.1:"
                            + context.getEnvironment().getRequiredProperty("local.server.port");
            var health = HttpRequest.newBuilder(URI.create(root + "/actuator/health")).build();
            var read = HttpRequest.newBuilder(URI.create(root + "/api/v1/test-read")).build();
            var search = HttpRequest.newBuilder(URI.create(root + "/api/v1/search")).build();
            var handler = HttpResponse.BodyHandlers.ofString();
            var partial = client.send(health, handler);
            assertThat(partial.statusCode()).isEqualTo(200);
            assertThat(partial.body()).contains("DEGRADED").doesNotContain("request_id");
            assertThat(client.send(read, handler).statusCode()).isEqualTo(200);
            var unavailable = client.send(search, handler);
            assertThat(unavailable.statusCode()).isEqualTo(503);
            assertThat(unavailable.body()).contains("检索服务暂不可用");
            context.getBean(HikariDataSource.class).close();
            var withCookie =
                    HttpRequest.newBuilder(URI.create(root + "/api/v1/sessions/current"))
                            .header("Cookie", "__Host-sf_session=" + "a".repeat(43))
                            .build();
            var failed = client.send(withCookie, handler);
            assertThat(failed.statusCode()).isEqualTo(503);
            var problem = context.getBean(ObjectMapper.class).readTree(failed.body());
            assertThat(problem.get("request_id").asString())
                    .isEqualTo(failed.headers().firstValue("X-Request-Id").orElseThrow());
            assertThat(problem.get("code").asString()).isEqualTo("SERVICE_UNAVAILABLE");
            assertThat(failed.headers().firstValue("Cache-Control")).contains("no-store");
            var down = client.send(health, handler);
            assertThat(down.statusCode()).isEqualTo(503);
            assertThat(down.body()).contains("DOWN");
            var rejected = client.send(read, handler);
            assertThat(rejected.statusCode()).isEqualTo(503);
            String id = rejected.headers().firstValue("X-Request-Id").orElseThrow();
            var body = context.getBean(ObjectMapper.class).readTree(rejected.body());
            assertThat(body.get("request_id").asString()).isEqualTo(UUID.fromString(id).toString());
            assertThat(body.get("code").asString()).isEqualTo("SERVICE_UNAVAILABLE");
            assertThat(body.get("message").asString()).contains("数据库");
            assertThat(body.has("total")).isFalse();
        }
    }
}
