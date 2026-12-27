package org.scholarflow.worker;

import static org.assertj.core.api.Assertions.*;

import java.net.URI;
import java.net.http.*;
import java.nio.file.Path;
import java.sql.Connection;
import java.util.*;
import javax.sql.DataSource;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.io.TempDir;
import org.scholarflow.common.testing.RoleDatabase;
import org.scholarflow.search.api.*;
import org.scholarflow.search.infrastructure.IndexConfiguration;
import org.scholarflow.search.infrastructure.IndexSyncConfiguration;
import org.scholarflow.search.infrastructure.QueryConfiguration;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.mock.env.MockEnvironment;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.wait.strategy.Wait;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

@TestInstance(TestInstance.Lifecycle.PER_CLASS)
abstract class IndexFixture {
    final RoleDatabase database = new RoleDatabase();
    private final GenericContainer<?> node =
            new GenericContainer<>("docker.elastic.co/elasticsearch/elasticsearch:7.10.2")
                    .withEnv("discovery.type", "single-node")
                    .withEnv("xpack.security.enabled", "false")
                    .withEnv("ES_JAVA_OPTS", "-Xms512m -Xmx512m")
                    .withExposedPorts(9200)
                    .waitingFor(Wait.forHttp("/_cluster/health?wait_for_status=yellow"));
    private final HttpClient http = HttpClient.newHttpClient();
    private final ObjectMapper json = new ObjectMapper();
    private final AnnotationConfigApplicationContext clients =
            new AnnotationConfigApplicationContext();
    ConfigurableApplicationContext worker;
    private String url;
    private SearchReader reader;
    SearchWriter writer;
    IndexSync sync;
    JdbcClient jdbc;
    UUID origin;
    UUID reviewer;

    @BeforeAll
    void start(@TempDir Path storage) throws Exception {
        worker = database.start(WorkerApplication.class, storage, RoleDatabase.Role.WORKER);
        jdbc = worker.getBean(JdbcClient.class);
        try (Connection web = database.openConnection(RoleDatabase.Role.WEB);
                var setup = web.createStatement()) {
            try (var r =
                    setup.executeQuery(
                            """
                INSERT INTO data_source(source_name,endpoint,license_note,verified_at,enabled)
                VALUES ('catalog','https://example.invalid','private-license',now(),true) RETURNING id
                """)) {
                assertThat(r.next()).isTrue();
                origin = r.getObject(1, UUID.class);
            }
            try (var r =
                    setup.executeQuery(
                            """
                INSERT INTO user_account(login_name,credential_ref,email,roles)
                VALUES ('fixture','private-credential','private@example.invalid','{reviewer}') RETURNING id
                """)) {
                assertThat(r.next()).isTrue();
                reviewer = r.getObject(1, UUID.class);
            }
        }
        node.start();
        url = "http://127.0.0.1:" + node.getMappedPort(9200);
        for (IndexKind kind : IndexKind.values()) {
            String resource = "/css/" + kind.alias().substring(3) + ".json";
            try (var in = getClass().getResourceAsStream(resource)) {
                var spec = json.readTree(in).deepCopy();
                ((tools.jackson.databind.node.ObjectNode) spec)
                        .putObject("aliases")
                        .putObject(kind.alias());
                request("PUT", "/" + kind.alias() + "-v1", spec.toString());
            }
        }
        clients.setEnvironment(new MockEnvironment().withProperty("scholarflow.search.url", url));
        clients.registerBean(JdbcClient.class, () -> jdbc);
        clients.getBeanFactory().registerSingleton("dataSource", worker.getBean(DataSource.class));
        clients.register(
                IndexConfiguration.class, QueryConfiguration.class, IndexSyncConfiguration.class);
        clients.refresh();
        reader = clients.getBean(SearchReader.class);
        writer = clients.getBean(SearchWriter.class);
        sync = clients.getBean(IndexSync.class);
        assertThat(reader.available()).isTrue();
    }

    @AfterAll
    void stop() {
        try (database;
                node;
                http;
                clients) {
            if (worker != null) worker.close();
        }
    }

    JsonNode request(String method, String path, String body) throws Exception {
        var response =
                http.send(
                        HttpRequest.newBuilder(URI.create(url + path))
                                .header("Content-Type", "application/json")
                                .method(method, HttpRequest.BodyPublishers.ofString(body))
                                .build(),
                        HttpResponse.BodyHandlers.ofString());
        assertThat(response.statusCode()).as(response.body()).isEqualTo(200);
        return json.readTree(response.body());
    }

    JsonNode hits(IndexKind kind, UUID id) throws Exception {
        request("POST", "/" + kind.alias() + "/_refresh", "");
        var query = json.createObjectNode();
        query.putObject("query").putObject("ids").putArray("values").add(id.toString());
        return reader.search(kind, query).at("/hits/hits");
    }

    UUID insert(String sql, Object... args) {
        return jdbc.sql(sql).params(args).query(UUID.class).single();
    }

    UUID source() {
        return source("https://example.invalid/item?id=1");
    }

    UUID source(String url) {
        return insert(
                """
                INSERT INTO source_record(source_id,source_record_id,source_url,collected_at,last_seen_at,license_note,raw_ref,digest)
                VALUES (?,?,?,now(),now(),'private-license','private-key',repeat('b',64)) RETURNING id
                """,
                origin,
                UUID.randomUUID().toString(),
                url);
    }

    void audit() {
        jdbc.sql(
                        """
                SELECT set_config('sf.request_id',gen_random_uuid()::text,true),
                set_config('sf.system_actor','test',true),set_config('sf.reason','private',true)
                """)
                .query((r, n) -> r.getString(1))
                .single();
    }

    UUID paper(Integer year) {
        return paper(year, "https://example.invalid/item?id=1", "C++");
    }

    UUID paper(Integer year, String sourceUrl) {
        return paper(year, sourceUrl, "C++");
    }

    UUID paper(Integer year, String sourceUrl, String title) {
        UUID source = source(sourceUrl);
        return new TransactionTemplate(worker.getBean(PlatformTransactionManager.class))
                .execute(
                        status -> {
                            audit();
                            UUID id =
                                    insert(
                                            """
                    INSERT INTO achievement(type,title,title_normalized,primary_source_id,year,review_status,visibility,quality_flags)
                    VALUES ('paper',?,lower(?),?,?,'reviewed','public',ARRAY['DOMAIN_CONFLICT','private@example.invalid',NULL]) RETURNING id
                    """,
                                            title,
                                            title,
                                            source,
                                            year);
                            jdbc.sql(
                                            "INSERT INTO achievement_source(achievement_id,record_id) VALUES (?,?)")
                                    .params(id, source)
                                    .update();
                            jdbc.sql("INSERT INTO paper(achievement_id,doi) VALUES (?,?)")
                                    .params(id, "10.1234/a.b-" + id)
                                    .update();
                            return id;
                        });
    }

    UUID scholar(String orcid) {
        UUID id =
                insert(
                        "INSERT INTO scholar(name,orcid,is_public) VALUES ('王宁',?,true) RETURNING id",
                        (Object) orcid);
        jdbc.sql(
                        "INSERT INTO profile_source(scholar_id,record_id,display_allowed) VALUES (?,?,true)")
                .params(id, source())
                .update();
        return id;
    }
}
