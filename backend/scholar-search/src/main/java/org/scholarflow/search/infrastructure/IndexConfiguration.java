package org.scholarflow.search.infrastructure;

import java.util.UUID;
import org.scholarflow.search.api.IndexKind;
import org.scholarflow.search.api.SearchWriter;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.env.Environment;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.transaction.support.TransactionSynchronizationManager;

@Configuration(proxyBeanMethods = false)
public class IndexConfiguration {
    @Bean
    SearchWriter searchWriter(Environment env, JdbcClient jdbc) {
        return new Writer(new SearchConnection(env), new PublicDocuments(jdbc));
    }

    private record Writer(SearchConnection connection, PublicDocuments documents)
            implements SearchWriter {
        private static final String PATH = "/{alias}/_doc/{id}";

        private static void requireOutsideTransaction() {
            if (TransactionSynchronizationManager.isActualTransactionActive()) {
                throw new IllegalStateException("CSS 写入须在数据库事务外执行");
            }
        }

        @Override
        public boolean index(IndexKind kind, UUID id) {
            requireOutsideTransaction();
            var data = documents.load(kind, id);
            if (data.isEmpty()) return false;
            var body =
                    SearchConnection.send(
                            connection
                                    .client()
                                    .put()
                                    .uri(PATH + "?require_alias=true", kind.alias(), id)
                                    .contentType(MediaType.APPLICATION_JSON)
                                    .body(data.get()));
            String result = body.path("result").asString("");
            if (!id.toString().equals(body.path("_id").asString(""))
                    || !("created".equals(result) || "updated".equals(result)))
                throw SearchConnection.unavailable();
            return true;
        }

        @Override
        public void remove(IndexKind kind, UUID id) {
            requireOutsideTransaction();
            var body =
                    SearchConnection.send(
                            connection.client().delete().uri(PATH, kind.alias(), id), true);
            if (!id.toString().equals(body.path("_id").asString(""))
                    || !java.util.Set.of("deleted", "not_found")
                            .contains(body.path("result").asString("")))
                throw SearchConnection.unavailable();
        }
    }
}
