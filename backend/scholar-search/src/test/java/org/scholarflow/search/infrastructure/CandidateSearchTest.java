package org.scholarflow.search.infrastructure;

import static org.assertj.core.api.Assertions.*;
import static org.scholarflow.search.api.IndexKind.*;
import static org.scholarflow.search.api.SearchRequest.Sort.*;

import com.sun.net.httpserver.HttpServer;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.*;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.scholarflow.search.api.*;
import org.scholarflow.search.infrastructure.CandidateRanking.Ranked;
import org.springframework.mock.env.MockEnvironment;
import org.springframework.web.client.RestClientException;

class CandidateSearchTest {
    private static final UUID A = UUID.fromString("00000000-0000-0000-0000-000000000001");
    private static final UUID B = UUID.fromString("80000000-0000-0000-0000-000000000001");
    private static final UUID C = UUID.fromString("ffffffff-ffff-ffff-ffff-ffffffffffff");

    @Test
    void t08ReproducesDocumentedScoresAndTwoSortOrders() {
        var a = new Ranked(CandidateRanking.score(A, 1, 2015, 0, true, false, false, 2026), "a");
        var b = new Ranked(CandidateRanking.score(B, 1, 2025, 4, false, false, false, 2026), "b");
        var c = new Ranked(CandidateRanking.score(C, 1, 2026, 1, false, false, true, 2026), "c");
        assertThat(a.hit().rank()).isEqualTo(0.25);
        assertThat(b.hit().rank()).isEqualTo(0.55);
        assertThat(c.hit().rank()).isEqualTo(0.38);
        var rows = List.of(c, b, a);
        assertThat(rows.stream().sorted(CandidateRanking.order(relevance)))
                .containsExactly(a, b, c);
        assertThat(rows.stream().sorted(CandidateRanking.order(year_desc)))
                .containsExactly(a, c, b);
    }

    @Test
    void t08UsesFullPrecisionThenYearNameAndUnsignedIdentifier() {
        var a =
                new Ranked(
                        CandidateRanking.score(A, 1, 2000, 1, false, true, false, 2026), "alpha");
        var b =
                new Ranked(
                        CandidateRanking.score(B, 1, 2000, 1, false, true, false, 2026), "alpha");
        var c = new Ranked(CandidateRanking.score(C, 1, 2000, 1, false, true, false, 2026), "beta");
        var unknown =
                new Ranked(CandidateRanking.score(A, 1, null, 1, false, true, false, 2026), "a");
        var recent =
                new Ranked(CandidateRanking.score(A, 1, 2001, 1, false, true, false, 2026), "z");
        var closer =
                new Ranked(
                        CandidateRanking.score(B, 1, 1999, 1.000001, false, true, false, 2026),
                        "z");
        assertThat(a.hit().rank()).isEqualTo(0.45);
        var rows = List.of(c, b, unknown, closer, a, recent);
        assertThat(rows.stream().sorted(CandidateRanking.order(relevance)))
                .containsExactly(closer, recent, a, b, c, unknown);
        assertThat(rows.stream().sorted(CandidateRanking.order(year_desc)))
                .containsExactly(recent, a, b, c, closer, unknown);
    }

    private SearchRequest request(String text) {
        return new SearchRequest(
                ACHIEVEMENT,
                text,
                Set.of(),
                null,
                null,
                Set.of(),
                Set.of(),
                Set.of(),
                relevance,
                1,
                20,
                null);
    }

    @Test
    void exactAndTextClausesAreSeparateAndEmptyKeywordsNeverScore() {
        var empty = new CandidateQuery(request(" \t ")).body();
        assertThat(empty.at("/query/bool/should").isMissingNode()).isTrue();
        var query = new CandidateQuery(request(" DOI:10.1234/ABC ")).body();
        var should = query.at("/query/bool/should");
        assertThat(should.at("/1/constant_score/boost").asInt()).isZero();
        assertThat(should.at("/1/constant_score/filter/term/identifiers/value").asString())
                .isEqualTo("10.1234/abc");
        assertThat(should.at("/0/multi_match/fields").toString())
                .isEqualTo("[\"title^3\",\"authors^2\",\"institutions^1.5\",\"domains\"]");
        assertThat(new CandidateQuery(request("林")).body().toString()).contains("authors.chars^2");
    }

    private final ConcurrentLinkedQueue<String> requests = new ConcurrentLinkedQueue<>();
    private final AtomicReference<String> reply = new AtomicReference<>();
    private final AtomicReference<String> nextPage = new AtomicReference<>();

    private HttpServer startServer() throws Exception {
        var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext(
                "/",
                exchange -> {
                    try (exchange) {
                        requests.add(
                                exchange.getRequestMethod()
                                        + " "
                                        + exchange.getRequestURI().getPath()
                                        + " "
                                        + new String(
                                                exchange.getRequestBody().readAllBytes(),
                                                StandardCharsets.UTF_8));
                        String page =
                                exchange.getRequestURI().getPath().equals("/_search/scroll")
                                                && exchange.getRequestMethod().equals("POST")
                                        ? nextPage.get()
                                        : reply.get();
                        byte[] bytes = page.getBytes(StandardCharsets.UTF_8);
                        exchange.getResponseHeaders().set("Content-Type", "application/json");
                        exchange.sendResponseHeaders(200, bytes.length);
                        exchange.getResponseBody().write(bytes);
                    }
                });
        server.start();
        return server;
    }

    private SearchReader reader(HttpServer server) {
        return new QueryConfiguration()
                .searchReader(
                        new MockEnvironment()
                                .withProperty(
                                        "scholarflow.search.url",
                                        "http://127.0.0.1:" + server.getAddress().getPort()));
    }

    private String page(String scroll, UUID id, int failed) {
        return """
                {"_scroll_id":"%s","timed_out":false,"_shards":{"successful":1,"failed":%d},
                 "hits":{"total":{"value":2,"relation":"eq"},"hits":[
                    {"_index":"works-v1","_score":1,"_id":"%s","_source":{"achievement_id":"%s",
                     "title_normalized":"test","quality_flags":[],"record_version":1}}]}}
                """
                .formatted(scroll, failed, id, id);
    }

    @ParameterizedTest
    @ValueSource(ints = {1, 2})
    void t07RejectsFailedShardsEvenWhenHttpAndHitCountsLookComplete(int failedPage)
            throws Exception {
        var server = startServer();
        try {
            var client = reader(server);
            reply.set(page("first", A, 0));
            nextPage.set(page("second", B, 0));
            assertThat(client.candidates(request("test")).hits()).hasSize(2);
            requests.clear();
            if (failedPage == 1) reply.set(page("first", A, 1));
            else nextPage.set(page("second", B, 1));
            assertThatThrownBy(() -> client.candidates(request("private query")))
                    .isInstanceOf(RestClientException.class)
                    .hasMessage("检索服务暂不可用")
                    .hasNoCause();
            assertThat(requests).hasSize(failedPage + 1);
            assertThat(requests.stream().toList().getLast())
                    .startsWith("DELETE /_search/scroll")
                    .contains(failedPage == 1 ? "first" : "second");
        } finally {
            server.stop(0);
        }
    }

    @Test
    void t07RejectsIncompleteSnapshotsAndReleasesTheLatestScroll() throws Exception {
        var server = startServer();
        try {
            var client = reader(server);
            String zero =
                    """
                    {"_scroll_id":"fixture","timed_out":false,"_shards":{"successful":1,"failed":0},
                     "hits":{"total":{"value":0,"relation":"eq"},"hits":[]}}
                    """;
            reply.set(zero);
            assertThat(client.candidates(request("")).hits()).isEmpty();
            for (String invalid :
                    List.of(
                            zero.replace("false", "true"),
                            zero.replace("\"failed\":0", "\"failed\":0.5"),
                            zero.replace("\"failed\":0", "\"failed\":null"),
                            zero.replace("\"successful\":1", "\"successful\":0"),
                            zero.replace("eq", "gte"),
                            zero.replace("\"value\":0", "\"value\":1"),
                            zero.replace("[]", "[{}]"))) {
                requests.clear();
                reply.set(invalid);
                assertThatThrownBy(() -> client.candidates(request("private query")))
                        .isInstanceOf(RestClientException.class)
                        .hasMessageNotContaining("private")
                        .hasMessageNotContaining("fixture");
                assertThat(requests).hasSize(2);
                assertThat(requests.stream().toList().getLast())
                        .startsWith("DELETE /_search/scroll")
                        .contains("fixture");
            }
            requests.clear();
            reply.set(page("first", A, 0));
            nextPage.set(zero.replace("fixture", "second").replace("\"value\":0", "\"value\":2"));
            assertThatThrownBy(() -> client.candidates(request("test")))
                    .isInstanceOf(RestClientException.class);
            assertThat(requests).hasSize(3);
            assertThat(requests.stream().toList().get(1))
                    .startsWith("POST /_search/scroll")
                    .contains("first");
            assertThat(requests.stream().toList().getLast())
                    .startsWith("DELETE /_search/scroll")
                    .contains("second");
        } finally {
            server.stop(0);
        }
    }
}
