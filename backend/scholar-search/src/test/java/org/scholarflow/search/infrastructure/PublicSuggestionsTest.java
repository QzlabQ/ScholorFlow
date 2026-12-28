package org.scholarflow.search.infrastructure;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;
import static org.scholarflow.search.api.IndexKind.*;

import java.sql.ResultSet;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.mockito.ArgumentCaptor;
import org.scholarflow.search.api.IndexKind;
import org.scholarflow.search.api.PublicDetails.Suggestion;
import org.scholarflow.search.api.SearchReader;
import org.springframework.jdbc.core.RowCallbackHandler;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.web.client.RestClientException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

class PublicSuggestionsTest {
    private final ObjectMapper json = new ObjectMapper();
    private final SearchReader reader = mock(SearchReader.class);
    private final JdbcClient jdbc = mock(JdbcClient.class);
    private final PublicSuggestions suggestions = new PublicSuggestions(reader, jdbc);

    @ParameterizedTest
    @EnumSource(IndexKind.class)
    void prefixUsesTheMappedKeywordFieldAndKeepsPunctuation(IndexKind kind) {
        when(reader.search(eq(kind), any())).thenReturn(page());
        assertThat(suggestions.suggest(" C++ ", kind, 10)).isEmpty();
        var query = ArgumentCaptor.forClass(JsonNode.class);
        verify(reader).search(eq(kind), query.capture());
        var body = query.getValue();
        String field = kind == ACHIEVEMENT ? "title.exact" : "name.exact";
        var candidates = body.at("/query/bool/filter/2/bool/should");
        assertThat(candidates.at("/0/prefix/" + field + "/value").asString()).isEqualTo("c++");
        assertThat(candidates.at("/1/bool/must_not/exists/field").asString()).isEqualTo(field);
        assertThat(body.at("/sort/0/" + field).asString()).isEqualTo("asc");
        assertThat(body.path("_source").asBoolean()).isFalse();
        verifyNoInteractions(jdbc);
    }

    @Test
    void accentedPrefixAlsoUsesTheStandardAnalyzer() {
        when(reader.search(eq(SCHOLAR), any())).thenReturn(page());
        assertThat(suggestions.suggest("E\u0301co", SCHOLAR, 10)).isEmpty();
        var query = ArgumentCaptor.forClass(JsonNode.class);
        verify(reader).search(eq(SCHOLAR), query.capture());
        assertThat(
                        query.getValue()
                                .at(
                                        "/query/bool/filter/2/bool/should/1/match_bool_prefix/name.chars/query")
                                .asString())
                .isEqualTo("éco");
    }

    @Test
    void rejectsBrokenIdsWithoutEchoingIndexData() {
        var invalid = page(UUID.randomUUID());
        ((ObjectNode) invalid.at("/hits/hits/0")).put("_id", "not-public");
        when(reader.search(eq(SCHOLAR), any())).thenReturn(invalid);
        assertThatThrownBy(() -> suggestions.suggest("李", SCHOLAR, 2))
                .isInstanceOf(RestClientException.class)
                .hasMessageNotContaining("not-public")
                .hasNoCause();
        verifyNoInteractions(jdbc);
    }

    @Test
    void fillsLimitAfterStaleHitsAndKeepsWholeUnicodeCharacters() throws Exception {
        var ids = new UUID[100];
        java.util.Arrays.setAll(ids, i -> UUID.randomUUID());
        var first = page(ids);
        var sort = ((ObjectNode) first.at("/hits/hits/99")).putArray("sort");
        sort.add("C++ A").add(ids[99].toString());
        UUID current = UUID.randomUUID();
        when(reader.search(eq(ACHIEVEMENT), any()))
                .thenReturn(first, page(current, UUID.randomUUID()));

        var statement = mock(JdbcClient.StatementSpec.class, RETURNS_SELF);
        when(jdbc.sql(anyString())).thenReturn(statement);
        var row = mock(ResultSet.class);
        String label = "C++   B" + "𠮷".repeat(200);
        when(row.getString("source_url")).thenReturn("https://example.org/work");
        when(row.getObject("id", UUID.class)).thenReturn(ids[4], current);
        when(row.getString("label")).thenReturn("已改题名", label);
        doAnswer(
                        call -> {
                            call.getArgument(0, RowCallbackHandler.class).processRow(row);
                            return null;
                        })
                .when(statement)
                .query(any(RowCallbackHandler.class));

        var results = suggestions.suggest("c++  b", ACHIEVEMENT, 1);
        assertThat(results)
                .containsExactly(
                        new Suggestion(
                                "achievement",
                                current,
                                label.substring(0, label.offsetByCodePoints(0, 200))));
        var query = ArgumentCaptor.forClass(JsonNode.class);
        verify(reader, times(2)).search(eq(ACHIEVEMENT), query.capture());
        assertThat(query.getValue().path("search_after")).isEqualTo(sort);
    }

    private ObjectNode page(UUID... ids) {
        var result = json.createObjectNode();
        var hits = result.putObject("hits").putArray("hits");
        for (var id : ids) hits.addObject().put("_id", id.toString());
        return result;
    }
}
