package org.scholarflow.search.infrastructure;

import static org.assertj.core.api.Assertions.*;
import static org.scholarflow.search.api.IndexKind.*;

import com.sun.net.httpserver.HttpServer;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.*;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;
import org.springframework.mock.env.MockEnvironment;
import org.springframework.web.client.RestClientException;
import tools.jackson.databind.ObjectMapper;

class SearchConnectionTest {
    private final QueryConfiguration config = new QueryConfiguration();
    private final ObjectMapper json = new ObjectMapper();

    private MockEnvironment settings(String url) {
        return new MockEnvironment().withProperty("scholarflow.search.url", url);
    }

    @Test
    void optionalUntilProvisionedAndRejectsUnsafeOrIncompleteSettings() {
        var absent = config.searchReader(new MockEnvironment());
        assertThat(absent.available()).isFalse();
        assertThatThrownBy(() -> absent.search(SCHOLAR, json.createObjectNode()))
                .isInstanceOf(RestClientException.class);
        for (String url :
                List.of(
                        "http://example.invalid",
                        "https://example.invalid?secret",
                        "https://account:secret@example.invalid",
                        "https://example.invalid/index",
                        "https://bad host")) {
            assertThatThrownBy(() -> config.searchReader(settings(url)))
                    .isInstanceOf(IllegalStateException.class)
                    .hasMessage("SF_SEARCH_URL")
                    .hasNoCause();
        }
        var demo = settings("http://localhost:9200");
        demo.setActiveProfiles("demo");
        assertThatThrownBy(() -> config.searchReader(demo)).hasMessage("SF_SEARCH_URL");
        demo.setProperty("scholarflow.search.url", "https://css.example.invalid");
        assertThatThrownBy(() -> config.searchReader(demo))
                .isInstanceOf(IllegalStateException.class);
        demo.setProperty("scholarflow.search.username", "reader");
        assertThatThrownBy(() -> config.searchReader(demo))
                .isInstanceOf(IllegalStateException.class);
        demo.setProperty("scholarflow.search.password", UUID.randomUUID().toString());
        assertThat(config.searchReader(demo)).isNotNull();
    }

    @Test
    void checksIdentityAndRejectsPartialOrFailedResults() throws Exception {
        var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        var seen = new ConcurrentLinkedQueue<String>();
        var reply = new AtomicReference<String>();
        var status = new java.util.concurrent.atomic.AtomicInteger(200);
        server.createContext(
                "/",
                exchange -> {
                    try (exchange) {
                        seen.add(
                                exchange.getRequestMethod()
                                        + " "
                                        + exchange.getRequestURI().getPath()
                                        + " "
                                        + exchange.getRequestHeaders().getFirst("Authorization"));
                        exchange.getRequestBody().readAllBytes();
                        byte[] data = reply.get().getBytes(StandardCharsets.UTF_8);
                        exchange.getResponseHeaders().set("Content-Type", "application/json");
                        exchange.sendResponseHeaders(
                                reply.get().contains("private") ? 503 : status.get(), data.length);
                        exchange.getResponseBody().write(data);
                    }
                });
        server.start();
        try {
            String url = "http://127.0.0.1:" + server.getAddress().getPort();
            String value = UUID.randomUUID().toString();
            var reader =
                    config.searchReader(
                            settings(url)
                                    .withProperty("scholarflow.search.username", "read")
                                    .withProperty("scholarflow.search.password", value));
            var writer =
                    new IndexConfiguration()
                            .searchWriter(
                                    settings(url)
                                            .withProperty("scholarflow.search.username", "write")
                                            .withProperty("scholarflow.search.password", value),
                                    org.mockito.Mockito.mock(
                                            org.springframework.jdbc.core.simple.JdbcClient.class));
            var id = UUID.randomUUID();
            reply.set(
                    """
                    {"timed_out":false,"_shards":{"failed":0,"successful":1},"hits":{"hits":[]}}
                    """);
            var query = json.createObjectNode();
            assertThat(reader.search(ACHIEVEMENT, query).at("/hits/hits").isArray()).isTrue();
            assertThatThrownBy(() -> writer.remove(SCHOLAR, id))
                    .isInstanceOf(RestClientException.class);
            assertThat(seen)
                    .containsExactly(
                            "POST /sf-achievement/_search " + basic("read", value),
                            "DELETE /sf-scholar/_doc/" + id + " " + basic("write", value));
            for (String response :
                    List.of(
                            """
                    {"timed_out":true,"_shards":{"failed":0,"successful":1},"hits":{"hits":[]}}
                    """,
                            """
                    {"timed_out":false,"_shards":{"failed":1,"successful":1},"hits":{"hits":[]}}
                    """,
                            "{}",
                            "{\"error\":\"private\"}")) {
                reply.set(response);
                assertThatThrownBy(() -> reader.search(SCHOLAR, query))
                        .isInstanceOf(RestClientException.class)
                        .hasMessageNotContaining("private")
                        .hasNoCause();
            }
            for (int code : List.of(403, 404, 503)) {
                status.set(code);
                reply.set(
                        """
                    {"_id":"%s","result":"not_found","_shards":{"failed":0,"successful":1}}
                    """
                                .formatted(id));
                if (code == 404) writer.remove(SCHOLAR, id);
                else
                    assertThatThrownBy(() -> writer.remove(SCHOLAR, id))
                            .isInstanceOf(RestClientException.class);
                assertThatThrownBy(() -> writer.remove(SCHOLAR, UUID.randomUUID()))
                        .isInstanceOf(RestClientException.class);
                reply.set("{\"error\":\"index_not_found_exception\"}");
                assertThatThrownBy(() -> writer.remove(SCHOLAR, id))
                        .isInstanceOf(RestClientException.class);
            }
        } finally {
            server.stop(0);
        }
    }

    private static String basic(String name, String value) {
        return "Basic "
                + Base64.getEncoder()
                        .encodeToString((name + ":" + value).getBytes(StandardCharsets.UTF_8));
    }
}
