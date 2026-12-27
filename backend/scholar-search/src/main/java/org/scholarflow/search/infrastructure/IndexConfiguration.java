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

    record Writer(SearchConnection connection, PublicDocuments documents) implements SearchWriter {
        private static final String PATH = "/{alias}/_doc/{id}";
        private static final String VERSION = "version_type=external_gte&version={version}";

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
            put(kind, id, data.get(), null);
            return true;
        }

        void put(IndexKind kind, UUID id, String document, Long version) {
            String path = PATH + "?require_alias=true";
            if (version != null) path += "&" + VERSION;
            var body =
                    SearchConnection.send(
                            connection
                                    .client()
                                    .put()
                                    .uri(path, kind.alias(), id, version)
                                    .contentType(MediaType.APPLICATION_JSON)
                                    .body(document));
            String result = body.path("result").asString("");
            if (!id.toString().equals(body.path("_id").asString(""))
                    || (version != null && body.path("_version").asLong(-1) != version)
                    || !("created".equals(result) || "updated".equals(result)))
                throw SearchConnection.unavailable();
        }

        @Override
        public void remove(IndexKind kind, UUID id) {
            requireOutsideTransaction();
            remove(kind, id, null);
        }

        void remove(IndexKind kind, UUID id, Long version) {
            String path = version == null ? PATH : PATH + "?" + VERSION;
            var body =
                    SearchConnection.send(
                            connection.client().delete().uri(path, kind.alias(), id, version),
                            true);
            if (!id.toString().equals(body.path("_id").asString(""))
                    || (version != null && body.path("_version").asLong(-1) != version)
                    || !java.util.Set.of("deleted", "not_found")
                            .contains(body.path("result").asString("")))
                throw SearchConnection.unavailable();
        }
    }
}
