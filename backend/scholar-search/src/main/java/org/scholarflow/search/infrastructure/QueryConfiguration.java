package org.scholarflow.search.infrastructure;

import org.scholarflow.search.api.IndexKind;
import org.scholarflow.search.api.SearchCandidates;
import org.scholarflow.search.api.SearchReader;
import org.scholarflow.search.api.SearchRequest;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.env.Environment;
import org.springframework.http.MediaType;
import org.springframework.web.client.RestClientException;
import tools.jackson.databind.JsonNode;

@Configuration(proxyBeanMethods = false)
public class QueryConfiguration {
    @Bean
    public SearchReader searchReader(Environment env) {
        return new Reader(new SearchConnection(env));
    }

    private record Reader(SearchConnection connection) implements SearchReader {
        @Override
        public SearchCandidates candidates(SearchRequest request) {
            return new CandidateSearch(connection).find(request);
        }

        @Override
        public boolean available() {
            try {
                var body =
                        SearchConnection.send(
                                connection
                                        .client()
                                        .get()
                                        .uri(
                                                "/sf-achievement,sf-scholar,sf-institution/_search?size=0&track_total_hits=false&allow_partial_search_results=false&filter_path=timed_out,_shards.failed,_shards.successful"));
                return !body.path("timed_out").asBoolean(true);
            } catch (RestClientException unavailable) {
                return false;
            }
        }

        @Override
        public JsonNode search(IndexKind kind, JsonNode query) {
            if (!query.isObject()) throw new IllegalArgumentException("query");
            var body =
                    SearchConnection.send(
                            connection
                                    .client()
                                    .post()
                                    .uri(
                                            "/{alias}/_search?allow_partial_search_results=false",
                                            kind.alias())
                                    .contentType(MediaType.APPLICATION_JSON)
                                    .body(query));
            if (body.path("timed_out").asBoolean(true)
                    || body.path("terminated_early").asBoolean(false)
                    || !body.at("/hits/hits").isArray()) throw SearchConnection.unavailable();
            return body;
        }
    }
}
