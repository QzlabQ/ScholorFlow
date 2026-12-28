package org.scholarflow.search.infrastructure;

import static java.nio.charset.StandardCharsets.UTF_8;
import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

import java.util.*;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.scholarflow.search.api.IndexKind;
import org.springframework.http.HttpRequest;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.mock.http.client.MockClientHttpResponse;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.RestClientException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

class IndexRebuilderTest {
    private static final UUID ID = UUID.randomUUID();
    private static final String EPOCH = "SELECT version FROM cache_epoch WHERE namespace='public'";
    private static final String IDS = "SELECT id FROM public_work";
    private final ObjectMapper json = new ObjectMapper();
    private final JdbcClient jdbc = mock(JdbcClient.class, RETURNS_DEEP_STUBS);
    private final SearchConnection connection = mock(SearchConnection.class);
    private final Map<String, JsonNode> mappings = new HashMap<>();
    private final List<JsonNode> switches = new ArrayList<>();
    private final List<JsonNode> writes = new ArrayList<>();
    private JsonNode stored;
    private boolean wrongId;
    private boolean partial;

    @BeforeEach
    void setup() {
        when(jdbc.sql(EPOCH).query(Long.class).single()).thenReturn(1L);
        when(jdbc.sql(IDS).query(UUID.class).list()).thenReturn(List.of(ID));
        when(jdbc.sql("SELECT id FROM scholar WHERE is_public").query(UUID.class).list())
                .thenReturn(List.of());
        when(jdbc.sql("SELECT id FROM institution WHERE is_public").query(UUID.class).list())
                .thenReturn(List.of());
        when(jdbc.sql(startsWith("WITH authors"))
                        .param("id", ID)
                        .query(org.mockito.ArgumentMatchers.<RowMapper<String>>any())
                        .optional())
                .thenReturn(
                        Optional.of(
                                """
                        {"achievement_id":"%s","record_version":7,"title":"同名成果"}
                        """
                                        .formatted(ID)
                                        .strip()));
        var client =
                RestClient.builder()
                        .baseUrl("http://localhost")
                        .requestInterceptor(
                                (request, data, chain) -> {
                                    var result = handle(request, new String(data, UTF_8));
                                    var response =
                                            new MockClientHttpResponse(
                                                    json.writeValueAsBytes(result), HttpStatus.OK);
                                    response.getHeaders()
                                            .setContentType(MediaType.APPLICATION_JSON);
                                    return response;
                                })
                        .build();
        when(connection.client()).thenReturn(client);
    }

    @Test
    void replacesAllAliasesTogetherAfterCheckingTheCurrentVersion() {
        new IndexRebuilder(connection, jdbc).rebuild();
        assertThat(writes).hasSize(1);
        assertThat(writes.getFirst().at("/index/version").asLong()).isEqualTo(7);
        assertThat(writes.getFirst().at("/index/version_type").asString())
                .isEqualTo("external_gte");
        assertThat(switches).hasSize(1);
        var actions = switches.getFirst().path("actions");
        assertThat(actions.size()).isEqualTo(6);
        for (var kind : IndexKind.values()) {
            int i = kind.ordinal() * 2;
            assertThat(actions.path(i).at("/remove/index").asString())
                    .isEqualTo(kind.alias() + "-v1");
            var add = actions.path(i + 1).path("add");
            assertThat(add.path("alias").asString()).isEqualTo(kind.alias());
            assertThat(add.path("index").asString()).matches(kind.alias() + "-v[1-9][0-9]+");
        }
    }

    @Test
    void catchesWithdrawalCommittedDuringTheCopyWithoutRelyingOnEventOrder() {
        when(jdbc.sql(EPOCH).query(Long.class).single()).thenReturn(1L, 2L, 2L);
        when(jdbc.sql(IDS).query(UUID.class).list()).thenReturn(List.of(ID), List.of());
        new IndexRebuilder(connection, jdbc).rebuild();
        assertThat(writes).hasSize(2);
        assertThat(writes.getLast().at("/delete/_id").asString()).isEqualTo(ID.toString());
        assertThat(stored).isNull();
        assertThat(switches).hasSize(1);
    }

    @Test
    void catchesWithdrawalCommittedWhileSwitchingWithoutSwitchingTwice() {
        when(jdbc.sql(EPOCH).query(Long.class).single()).thenReturn(1L, 1L, 2L);
        when(jdbc.sql(IDS).query(UUID.class).list()).thenReturn(List.of(ID), List.of());
        new IndexRebuilder(connection, jdbc).rebuild();
        assertThat(stored).isNull();
        assertThat(switches).hasSize(1);
        assertThat(writes.getLast().at("/delete/_id").asString()).isEqualTo(ID.toString());
    }

    @Test
    void catchesWithdrawalEvenWhenOnlyTheLastCopyPassWasStable() {
        when(jdbc.sql(EPOCH).query(Long.class).single()).thenReturn(1L, 2L, 3L, 4L, 5L, 5L, 6L);
        when(jdbc.sql(IDS).query(UUID.class).list())
                .thenReturn(List.of(ID), List.of(ID), List.of(ID), List.of());
        new IndexRebuilder(connection, jdbc).rebuild();
        assertThat(switches).hasSize(1);
        assertThat(writes).hasSize(2);
        assertThat(writes.getLast().at("/delete/_id").asString()).isEqualTo(ID.toString());
        assertThat(stored).isNull();
    }

    @Test
    void reportsTheActiveNewIndexWhenCatchUpCannotReadTheSource() {
        when(jdbc.sql(EPOCH).query(Long.class).single()).thenReturn(1L, 1L, 2L);
        when(jdbc.sql(IDS).query(UUID.class).list())
                .thenReturn(List.of(ID))
                .thenThrow(new IllegalStateException("private-document"));
        assertThatThrownBy(() -> new IndexRebuilder(connection, jdbc).rebuild())
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("别名已切换")
                .hasMessageNotContaining("private-document");
        assertThat(switches).hasSize(1);
    }

    @Test
    void boundsCatchUpAndKeepsTheNewAliasesWhenChangesContinue() {
        when(jdbc.sql(EPOCH).query(Long.class).single())
                .thenReturn(1L, 1L, 2L, 2L, 3L, 3L, 4L, 4L, 5L);
        assertThatThrownBy(() -> new IndexRebuilder(connection, jdbc).rebuild())
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("别名已切换");
        assertThat(switches).hasSize(1);
        assertThat(writes).hasSize(1);
    }

    @Test
    void rejectsAnUnexpectedIdEvenWhenTheCountAndVersionMatch() {
        wrongId = true;
        assertThatThrownBy(() -> new IndexRebuilder(connection, jdbc).rebuild())
                .isInstanceOf(RestClientException.class);
        assertThat(switches).isEmpty();
    }

    @Test
    void keepsOldTargetsWhenNoPassHasAStablePublicVersion() {
        when(jdbc.sql(EPOCH).query(Long.class).single()).thenReturn(1L, 2L, 3L, 4L, 5L, 6L);
        assertThatThrownBy(() -> new IndexRebuilder(connection, jdbc).rebuild())
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("未切换");
        assertThat(switches).isEmpty();
    }

    @Test
    void leavesAliasesAloneOnPartialBulkFailure() {
        partial = true;
        assertThatThrownBy(() -> new IndexRebuilder(connection, jdbc).rebuild())
                .isInstanceOf(RestClientException.class)
                .hasMessageNotContaining("private-document");
        assertThat(switches).isEmpty();
    }

    private Object handle(HttpRequest request, String body) {
        String path = request.getURI().getPath();
        if (path.equals("/_alias")) {
            var state = json.createObjectNode();
            for (var kind : IndexKind.values()) {
                var name =
                        switches.isEmpty()
                                ? kind.alias() + "-v1"
                                : switches.getFirst()
                                        .path("actions")
                                        .path(kind.ordinal() * 2 + 1)
                                        .at("/add/index")
                                        .asString();
                state.putObject(name).putObject("aliases").putObject(kind.alias());
            }
            return state;
        }
        if (path.equals("/_aliases")) {
            switches.add(json.readTree(body));
            return Map.of("acknowledged", true);
        }
        String name = path.split("/")[1];
        if (path.equals("/" + name)) {
            if (request.getMethod().matches("PUT")) {
                mappings.put(name, json.readTree(body));
                return Map.of("index", name, "acknowledged", true, "shards_acknowledged", true);
            }
            var spec = mappings.get(name);
            return Map.of(
                    name,
                    Map.of(
                            "settings",
                            Map.of("index", spec.path("settings")),
                            "mappings",
                            spec.path("mappings")));
        }
        if (path.endsWith("/_bulk")) {
            var lines = body.lines().toList();
            writes.add(json.readTree(lines.getFirst()));
            stored = lines.size() == 2 ? json.readTree(lines.getLast()) : null;
            return Map.of("errors", partial, "items", List.of(partial ? "private-document" : "ok"));
        }
        var shards = Map.of("failed", 0, "successful", 1);
        if (path.endsWith("/_refresh")) return Map.of("_shards", shards);
        assertThat(path).endsWith("/_search");
        var hits = json.createArrayNode();
        if (name.startsWith("sf-achievement-") && stored != null) {
            hits.addObject()
                    .put("_index", name)
                    .put("_id", wrongId ? "another" : ID.toString())
                    .put("_version", 7)
                    .set("_source", stored);
        }
        return Map.of(
                "_shards",
                shards,
                "timed_out",
                false,
                "hits",
                Map.of("hits", hits, "total", Map.of("value", hits.size(), "relation", "eq")));
    }
}
