package org.scholarflow.search.infrastructure;

import java.net.URI;
import java.net.http.HttpClient;
import java.time.Duration;
import java.util.Set;
import org.springframework.core.env.Environment;
import org.springframework.http.client.JdkClientHttpRequestFactory;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.RestClientException;
import tools.jackson.databind.JsonNode;

/** 每个进程只使用自身的 CSS 环境变量，部署期间允许暂不开通检索。 */
final class SearchConnection {
    private final RestClient client;

    SearchConnection(Environment env) {
        String url = env.getProperty("scholarflow.search.url", "");
        if (url.isBlank()) {
            client = null;
            return;
        }
        URI uri;
        try {
            uri = URI.create(url);
        } catch (IllegalArgumentException invalid) {
            throw new IllegalStateException("SF_SEARCH_URL");
        }
        boolean demo = env.matchesProfiles("demo");
        if (uri.getHost() == null
                || uri.getUserInfo() != null
                || uri.getQuery() != null
                || uri.getFragment() != null
                || !Set.of("", "/").contains(uri.getPath())
                || !("https".equals(uri.getScheme())
                        || (!demo
                                && "http".equals(uri.getScheme())
                                && Set.of("127.0.0.1", "localhost").contains(uri.getHost())))) {
            throw new IllegalStateException("SF_SEARCH_URL");
        }
        var factory =
                new JdkClientHttpRequestFactory(
                        HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(1)).build());
        factory.setReadTimeout(Duration.ofSeconds(2));
        var builder = RestClient.builder().requestFactory(factory).baseUrl(url);
        String username = env.getProperty("scholarflow.search.username", "");
        String password = env.getProperty("scholarflow.search.password", "");
        if (username.isBlank() != password.isBlank() || (demo && username.isBlank())) {
            throw new IllegalStateException("SF_SEARCH_USERNAME / SF_SEARCH_PASSWORD");
        }
        if (!username.isBlank()) builder.defaultHeaders(h -> h.setBasicAuth(username, password));
        client = builder.build();
    }

    RestClient client() {
        if (client == null) throw unavailable();
        return client;
    }

    static RestClientException unavailable() {
        return new RestClientException("检索服务暂不可用");
    }

    static JsonNode send(RestClient.RequestHeadersSpec<?> request) {
        return send(request, false);
    }

    static JsonNode send(RestClient.RequestHeadersSpec<?> request, boolean deletion) {
        var body = receive(request, deletion);
        requireSuccessfulShards(body);
        return body;
    }

    // 滚动查询需要先保存最新的滚动编号，再对本页调用 requireSuccessfulShards。
    static JsonNode readScrollPage(RestClient.RequestHeadersSpec<?> request) {
        return receive(request, false);
    }

    static void requireSuccessfulShards(JsonNode body) {
        var failed = body.at("/_shards/failed");
        var successful = body.at("/_shards/successful");
        if (!failed.isIntegralNumber()
                || !failed.canConvertToInt()
                || failed.asInt() != 0
                || !successful.isIntegralNumber()
                || !successful.canConvertToInt()
                || successful.asInt() <= 0) throw unavailable();
    }

    // CSS 错误正文可能包含查询词或索引内容，不随异常向上传递。
    private static JsonNode receive(RestClient.RequestHeadersSpec<?> request, boolean deletion) {
        try {
            var response = request.retrieve();
            if (deletion) response.onStatus(status -> status.value() == 404, (req, res) -> {});
            var result = response.toEntity(JsonNode.class);
            var body = result.getBody();
            if (body != null
                    && !body.has("error")
                    && (result.getStatusCode().is2xxSuccessful()
                            || (deletion
                                    && result.getStatusCode().value() == 404
                                    && "not_found".equals(body.path("result").asString("")))))
                return body;
        } catch (RestClientException failed) {
            throw unavailable();
        }
        throw unavailable();
    }
}
