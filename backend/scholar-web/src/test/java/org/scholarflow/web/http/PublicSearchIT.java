package org.scholarflow.web.http;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;

import java.nio.file.Path;
import java.util.*;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.io.TempDir;
import org.scholarflow.common.testing.RoleDatabase;
import org.scholarflow.search.api.*;
import org.scholarflow.search.infrastructure.JdbcPublicSearch;
import org.scholarflow.web.WebApplication;
import org.scholarflow.web.infrastructure.SearchHealthIndicator;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.datasource.SingleConnectionDataSource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.*;

@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class PublicSearchIT {
    private final RoleDatabase db = new RoleDatabase();
    private final ObjectMapper json = new ObjectMapper();
    private ConfigurableApplicationContext app;
    private JdbcClient jdbc;
    private TransactionTemplate tx;
    private UUID origin;

    private UUID source() throws Exception {
        try (var connection = db.openConnection(RoleDatabase.Role.WORKER)) {
            return JdbcClient.create(new SingleConnectionDataSource(connection, true))
                    .sql(
                            """
 INSERT INTO source_record(source_id,source_record_id,source_url,collected_at,last_seen_at,license_note,raw_ref,digest)
 VALUES (?,gen_random_uuid()::text,'https://example.invalid/item',now(),now(),'private','private',repeat('a',64)) RETURNING id
 """)
                    .param(origin)
                    .query(UUID.class)
                    .single();
        }
    }

    private MockMvc mvc;
    private SearchReader reader;
    private List<UUID> ids;
    private int reads;

    @BeforeAll
    void start(@TempDir Path storage) throws Exception {
        app = db.start(WebApplication.class, storage, RoleDatabase.Role.WEB);
        jdbc = app.getBean(JdbcClient.class);
        var manager = app.getBean(PlatformTransactionManager.class);
        tx = new TransactionTemplate(manager);
        origin =
                insert(
                        "INSERT INTO data_source(source_name,endpoint,license_note,verified_at,enabled) VALUES ('catalog','https://example.invalid','private',now(),true) RETURNING id");
        reader =
                new SearchReader() {
                    public boolean available() {
                        return true;
                    }

                    public JsonNode search(IndexKind kind, JsonNode query) {
                        throw new AssertionError();
                    }

                    public SearchCandidates candidates(SearchRequest request) {
                        reads++;
                        if (ids == null) throw new IllegalStateException("private");
                        return new SearchCandidates(
                                ids.stream()
                                        .map(
                                                id ->
                                                        new SearchCandidates.Hit(
                                                                id, 1, 2024, 0, false, 0))
                                        .toList(),
                                Set.of("sf-test-v1"),
                                2026,
                                "rank-v1");
                    }
                };
        mvc =
                MockMvcBuilders.standaloneSetup(
                                new SearchController(new JdbcPublicSearch(reader, jdbc, manager)))
                        .setControllerAdvice(new ApiAdvice(json))
                        .alwaysDo(OperationEvidence::capture)
                        .addFilters(new ApiFilter(json, new SearchHealthIndicator(reader)))
                        .build();
    }

    @AfterAll
    void close() {
        if (app != null) app.close();
        db.close();
    }

    UUID insert(String sql, Object... args) {
        return jdbc.sql(sql).params(args).query(UUID.class).single();
    }

    void audit() {
        jdbc.sql(
                        "SELECT set_config('sf.request_id',gen_random_uuid()::text,true),set_config('sf.system_actor','test',true),set_config('sf.reason','private',true)")
                .query((row, n) -> row.getString(1))
                .single();
    }

    UUID paper(String title) throws Exception {
        return work(
                "paper",
                title,
                (id, source) ->
                        jdbc.sql("INSERT INTO paper(achievement_id,doi) VALUES (?,?)")
                                .params(id, "10.1234/" + id)
                                .update());
    }

    private UUID work(String type, String title, java.util.function.BiConsumer<UUID, UUID> details)
            throws Exception {
        UUID source = source();
        return tx.execute(
                status -> {
                    audit();
                    var id =
                            insert(
                                    """
 INSERT INTO achievement(type,title,title_normalized,primary_source_id,year,review_status,visibility)
 VALUES (?, ?,lower(?),?,2024,'reviewed','public') RETURNING id
 """,
                                    type,
                                    title,
                                    title,
                                    source);
                    jdbc.sql(
                                    "INSERT INTO achievement_source(achievement_id,record_id) VALUES (?,?)")
                            .params(id, source)
                            .update();
                    details.accept(id, source);
                    return id;
                });
    }

    @Test
    void filtersContactNumbersButKeepsPatentIdentifiers() throws Exception {
        UUID award =
                work(
                        "award",
                        "获奖",
                        (id, source) ->
                                jdbc.sql(
                                                "INSERT INTO award(achievement_id,issuer,award_year,award_no) VALUES (?,'学会',2024,'010-12345678')")
                                        .param(id)
                                        .update());
        UUID project =
                work(
                        "project",
                        "项目",
                        (id, source) ->
                                jdbc.sql(
                                                "INSERT INTO research_project(achievement_id,funder,approval_no) VALUES (?,'基金','13800138000')")
                                        .param(id)
                                        .update());
        UUID patent =
                work(
                        "patent",
                        "专利",
                        (id, source) -> {
                            jdbc.sql(
                                            "INSERT INTO patent(achievement_id,country_code,application_no) VALUES (?,'CN','202410123456.7')")
                                    .param(id)
                                    .update();
                            jdbc.sql(
                                            "INSERT INTO patent_document(patent_id,kind_code,publication_no,record_id) VALUES (?,'A','118123456',?),(?,'B','０１０－１２３４５６７８',?)")
                                    .params(id, source, id, source)
                                    .update();
                        });
        UUID invalid =
                work(
                        "patent",
                        "另一专利",
                        (id, source) ->
                                jdbc.sql(
                                                "INSERT INTO patent(achievement_id,country_code,application_no) VALUES (?,'CN','13800138001')")
                                        .param(id)
                                        .update());
        ids = List.of(award, project, patent, invalid);
        var page = fetch("", 200);
        assertThat(page.path("total").asInt()).isEqualTo(4);
        assertThat(page.toString())
                .doesNotContain("010-12345678", "13800138000", "０１０－１２３４５６７８", "13800138001");
        assertThat(page.at("/items/2/identifiers").toString())
                .isEqualTo("[\"118123456\",\"202410123456.7\"]");
        assertThat(fetch("q=13800138000", 200).path("total").asInt()).isZero();
        assertThat(fetch("q=118123456", 200).path("total").asInt()).isOne();
    }

    void withdraw(UUID id) {
        tx.executeWithoutResult(
                status -> {
                    audit();
                    jdbc.sql(
                                    "UPDATE achievement SET visibility='private',record_version=record_version+1 WHERE id=?")
                            .param(id)
                            .update();
                });
    }

    JsonNode fetch(String query, int status) throws Exception {
        return fetch(mvc, query, status);
    }

    JsonNode fetch(MockMvc client, String query, int status) throws Exception {
        var response = client.perform(get("/api/v1/search?" + query)).andReturn().getResponse();
        var body = json.readTree(response.getContentAsByteArray());
        assertThat(response.getStatus()).as(body.toString()).isEqualTo(status);
        assertThat(body.path("request_id").asString())
                .isEqualTo(response.getHeader("X-Request-Id"));
        assertThat(body.toString()).doesNotContain("private");
        return body;
    }

    @Test
    void unavailableDatabaseNeverExposesCandidates() throws Exception {
        ids = List.of(paper("private"));
        var token = fetch("q=unmatched", 200).path("snapshot_token").asString();
        SingleConnectionDataSource disconnected;
        try (var connection = db.openConnection(RoleDatabase.Role.WEB)) {
            disconnected = new SingleConnectionDataSource(connection, true);
        }
        var search =
                new JdbcPublicSearch(
                        reader,
                        JdbcClient.create(disconnected),
                        new org.springframework.jdbc.datasource.DataSourceTransactionManager(
                                disconnected));
        var offline =
                MockMvcBuilders.standaloneSetup(new SearchController(search))
                        .setControllerAdvice(new ApiAdvice(json))
                        .alwaysDo(OperationEvidence::capture)
                        .addFilters(new ApiFilter(json, new SearchHealthIndicator(reader)))
                        .build();
        for (String q : List.of("q=private", "q=unmatched&snapshot_token=" + token)) {
            var error = fetch(offline, q, 503);
            assertThat(error.path("code").asString()).isEqualTo("SERVICE_UNAVAILABLE");
            assertThat(error.has("items")).isFalse();
        }
    }

    @Test
    void originalPositionsAndCountsSurviveWithdrawals() throws Exception {
        UUID a = paper("A"), b = paper("B"), c = paper("C"), d = paper("D"), e = paper("E");
        ids = List.of(a, b, b, c, d, e);
        var first = fetch("page_size=2", 200);
        assertThat(first.path("total").asInt()).isEqualTo(5);
        var token = "page_size=2&snapshot_token=" + first.path("snapshot_token").asString();
        int initialReads = reads;
        withdraw(b);
        withdraw(e);
        var one = fetch(token, 200);
        assertThat(one.path("items").size()).isOne();
        assertThat(one.at("/items/0/title").asString()).isEqualTo("A");
        assertThat(one.at("/facets/year/0/count").asInt()).isEqualTo(3);
        assertThat(one.path("total").asInt()).isEqualTo(3);
        assertThat(one.path("visibility_changed").asBoolean()).isTrue();
        var two = fetch(token + "&page=2", 200);
        assertThat(two.at("/items/0/title").asString()).isEqualTo("C");
        assertThat(two.at("/items/1/title").asString()).isEqualTo("D");
        assertThat(two.path("has_next").asBoolean()).isFalse();
        withdraw(a);
        var empty = fetch(token, 200);
        assertThat(empty.path("items").size()).isZero();
        assertThat(empty.path("has_next").asBoolean()).isTrue();
        assertThat(reads).isEqualTo(initialReads);
    }

    @Test
    void rechecksProfilesAndCountsEachTargetOnlyOnce() throws Exception {
        var scholar = insert("INSERT INTO scholar(name,is_public) VALUES ('Li',true) RETURNING id");
        var org =
                insert("INSERT INTO institution(name,is_public) VALUES ('Lab',true) RETURNING id");
        jdbc.sql(
                        "INSERT INTO profile_source(scholar_id,record_id,display_allowed) VALUES (?,?,true)")
                .params(scholar, source())
                .update();
        jdbc.sql(
                        "INSERT INTO profile_source(institution_id,record_id,display_allowed) VALUES (?,?,true)")
                .params(org, source())
                .update();
        var works = List.of(paper("one"), paper("two"));
        for (var work : works) {
            jdbc.sql(
                            "INSERT INTO contribution(achievement_id,raw_name,scholar_id,confirmed) VALUES (?,'Li',?,true)")
                    .params(work, scholar)
                    .update();
            jdbc.sql("INSERT INTO achievement_institution VALUES (?,?)").params(work, org).update();
        }
        ids = works;
        var byline = fetch("q=li", 200);
        assertThat(byline.at("/items/0/authors/0/scholar_id").asString())
                .isEqualTo(scholar.toString());
        assertThat(byline.at("/items/0/authors/0/position_no").isNull()).isTrue();
        for (var entry : Map.of("scholar", scholar, "institution", org).entrySet()) {
            ids = List.of(entry.getValue(), entry.getValue());
            String q = "entity_type=" + entry.getKey() + "&type=paper&year_from=2024";
            var first = fetch(q, 200);
            assertThat(first.path("total").asInt()).isOne();
            assertThat(first.at("/facets/institution_id/0/count").asInt()).isOne();
            assertThat(first.at("/facets/institution_id/0/label").asString()).isEqualTo("Lab");
            assertThat(fetch(q.replace("2024", "2025"), 200).path("total").asInt()).isZero();
            jdbc.sql(
                            "UPDATE profile_source SET display_allowed=false WHERE scholar_id=? OR institution_id=?")
                    .params(entry.getValue(), entry.getValue())
                    .update();
            assertThat(
                            fetch(
                                            q
                                                    + "&snapshot_token="
                                                    + first.path("snapshot_token").asString(),
                                            200)
                                    .path("total")
                                    .asInt())
                    .isZero();
        }
    }

    @Test
    void rejectsInvalidChangedAndExpiredQueries() throws Exception {
        ids = List.of();
        fetch("page=2", 400);
        fetch("unknown=1", 400);
        var token = fetch("q=Foo", 200).path("snapshot_token").asString();
        fetch("q=foo&snapshot_token=" + token, 200);
        fetch("q=other&snapshot_token=" + token, 409);
        fetch("q=foo&page_size=3&snapshot_token=" + token, 409);
        fetch("q=foo&entity_type=scholar&snapshot_token=" + token, 409);
        fetch("q=foo&sort=year_desc&snapshot_token=" + token, 409);
        fetch("q=foo&snapshot_token=" + UUID.randomUUID(), 409);
        var expired =
                jdbc.sql(
                                """
 INSERT INTO search_snapshot(entity_type,query_hash,page_size,index_version,candidate_ids,visible_ids,created_at)
 SELECT entity_type,query_hash,page_size,index_version,candidate_ids,visible_ids,now()-interval '6 minutes'
 FROM search_snapshot WHERE id=? RETURNING id
 """)
                        .param(UUID.fromString(token))
                        .query(UUID.class)
                        .single();

        fetch("q=foo&snapshot_token=" + expired, 409);
        ids = null;
        assertThat(fetch("q=test", 503).has("items")).isFalse();
    }
}
