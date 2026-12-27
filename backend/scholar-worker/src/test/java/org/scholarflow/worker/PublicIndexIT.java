package org.scholarflow.worker;

import static org.assertj.core.api.Assertions.*;
import static org.scholarflow.search.api.IndexKind.*;

import java.net.URI;
import java.net.http.*;
import java.nio.file.Path;
import java.sql.Connection;
import java.util.*;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.io.TempDir;
import org.scholarflow.common.testing.RoleDatabase;
import org.scholarflow.search.api.*;
import org.scholarflow.search.api.SearchRequest.Sort;
import org.scholarflow.search.api.SearchRequest.WorkType;
import org.scholarflow.search.infrastructure.IndexConfiguration;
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
class PublicIndexIT {
    private final RoleDatabase database = new RoleDatabase();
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
    private ConfigurableApplicationContext worker;
    private String url;
    private SearchReader reader;
    private SearchWriter writer;
    private JdbcClient jdbc;
    private UUID origin;
    private UUID reviewer;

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
        clients.register(IndexConfiguration.class, QueryConfiguration.class);
        clients.refresh();
        reader = clients.getBean(SearchReader.class);
        writer = clients.getBean(SearchWriter.class);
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

    private void request(String method, String path, String body) throws Exception {
        var response =
                http.send(
                        HttpRequest.newBuilder(URI.create(url + path))
                                .header("Content-Type", "application/json")
                                .method(method, HttpRequest.BodyPublishers.ofString(body))
                                .build(),
                        HttpResponse.BodyHandlers.ofString());
        assertThat(response.statusCode()).as(response.body()).isEqualTo(200);
    }

    private JsonNode hits(IndexKind kind, UUID id) throws Exception {
        request("POST", "/" + kind.alias() + "/_refresh", "");
        var query = json.createObjectNode();
        query.putObject("query").putObject("ids").putArray("values").add(id.toString());
        return reader.search(kind, query).at("/hits/hits");
    }

    private SearchRequest query(IndexKind kind, String q, Sort sort) {
        return new SearchRequest(
                kind, q, Set.of(), null, null, Set.of(), Set.of(), Set.of(), sort, 1, 20, null);
    }

    @Test
    void punctuationAndSingleChineseCharactersKeepTheirMeaning() throws Exception {
        UUID cpp = paper(2023, "https://example.invalid/item?id=6", "Modern C++");
        UUID c = paper(2023, "https://example.invalid/item?id=7", "Modern C");
        UUID person = scholar(null);
        indexed(ACHIEVEMENT, cpp);
        indexed(ACHIEVEMENT, c);
        indexed(SCHOLAR, person);
        assertThat(reader.candidates(query(ACHIEVEMENT, "C++", Sort.relevance)).hits())
                .extracting(SearchCandidates.Hit::id)
                .contains(cpp)
                .doesNotContain(c);
        assertThat(reader.candidates(query(SCHOLAR, "宁", Sort.relevance)).hits())
                .extracting(SearchCandidates.Hit::id)
                .contains(person);
    }

    @Test
    void t08ExactIdentifierAlwaysPrecedesTextEvenWhenThePaperIsOlder() throws Exception {
        UUID old = paper(2015);
        String doi = "10.1234/quantum-example";
        jdbc.sql("UPDATE paper SET doi=? WHERE achievement_id=?").params(doi, old).update();
        UUID recent = paper(2025, "https://example.invalid/item?id=8", "Survey " + doi);
        indexed(ACHIEVEMENT, old);
        assertThat(indexed(ACHIEVEMENT, recent).path("title").asString())
                .isEqualTo("Survey " + doi);
        for (Sort sort : Sort.values()) {
            var hits =
                    reader.candidates(query(ACHIEVEMENT, doi.toUpperCase(Locale.ROOT), sort))
                            .hits();
            assertThat(hits).extracting(SearchCandidates.Hit::id).containsSubsequence(old, recent);
            assertThat(hits.getFirst().id()).isEqualTo(old);
            assertThat(hits.getFirst().exact()).isTrue();
            assertThat(hits.getFirst().bm25()).isZero();
            assertThat(hits)
                    .anyMatch(row -> row.id().equals(recent) && !row.exact() && row.bm25() > 0);
        }
        var prefixed =
                reader.candidates(query(ACHIEVEMENT, "https://doi.org/" + doi, Sort.year_desc));
        assertThat(prefixed.hits().getFirst().id()).isEqualTo(old);
    }

    @Test
    void t07AllConditionsMustHoldForOneWorkEvenForProfiles() throws Exception {
        UUID person = scholar("0000-0001-5109-3700"), namesake = scholar(null);
        UUID school =
                insert(
                        "INSERT INTO institution(name,is_public,authority_key) VALUES ('组合大学',true,'TEST-SCHOOL-07') RETURNING id");
        jdbc.sql(
                        "INSERT INTO profile_source(institution_id,record_id,display_allowed) VALUES (?,?,true)")
                .params(school, source())
                .update();
        UUID domain = insert("INSERT INTO domain(code,name) VALUES ('test07','超导研究') RETURNING id");
        UUID older = paper(2021), newer = project("PROC-2025-SEARCH"), unknown = paper(null);
        for (UUID id : List.of(older, newer, unknown)) {
            jdbc.sql(
                            "INSERT INTO contribution(achievement_id,raw_name,scholar_id,confirmed) VALUES (?,'王宁',?,true)")
                    .params(id, person)
                    .update();
            jdbc.sql("INSERT INTO achievement_institution VALUES (?,?)")
                    .params(id, school)
                    .update();
            jdbc.sql(
                            "INSERT INTO domain_assignment(achievement_id,domain_id,is_primary,reviewer_id,evidence) VALUES (?,?,true,?,'private')")
                    .params(id, domain, reviewer)
                    .update();
            indexed(ACHIEVEMENT, id);
        }
        indexed(SCHOLAR, person);
        indexed(SCHOLAR, namesake);
        indexed(INSTITUTION, school);
        var combined =
                new SearchRequest(
                        ACHIEVEMENT,
                        "  王宁  ",
                        Set.of(WorkType.paper, WorkType.project),
                        2021,
                        2025,
                        Set.of(domain),
                        Set.of(school, UUID.randomUUID()),
                        Set.of(person),
                        Sort.year_desc,
                        1,
                        1,
                        null);
        assertThat(reader.candidates(combined).hits())
                .extracting(SearchCandidates.Hit::id)
                .containsExactly(newer, older);
        // 去掉关键词、只提供一端年份，也要按当前作者筛选并排除年份未知的论文。
        var after =
                new SearchRequest(
                        ACHIEVEMENT,
                        "",
                        Set.of(),
                        2025,
                        null,
                        Set.of(),
                        Set.of(),
                        Set.of(person),
                        Sort.relevance,
                        1,
                        20,
                        null);
        var byYear = reader.candidates(after).hits();
        assertThat(byYear).extracting(SearchCandidates.Hit::id).containsExactly(newer);
        assertThat(byYear.getFirst().bm25()).isZero();
        var before =
                new SearchRequest(
                        ACHIEVEMENT,
                        "",
                        Set.of(),
                        null,
                        2021,
                        Set.of(),
                        Set.of(school),
                        Set.of(),
                        Sort.relevance,
                        1,
                        20,
                        null);
        assertThat(reader.candidates(before).hits())
                .extracting(SearchCandidates.Hit::id)
                .containsExactly(older);
        var otherAuthor =
                new SearchRequest(
                        ACHIEVEMENT,
                        "王宁",
                        Set.of(),
                        null,
                        null,
                        Set.of(domain),
                        Set.of(school),
                        Set.of(namesake),
                        Sort.relevance,
                        1,
                        20,
                        null);
        assertThat(reader.candidates(otherAuthor).hits()).isEmpty();
        for (var kind : List.of(SCHOLAR, INSTITUTION)) {
            UUID expected = kind == SCHOLAR ? person : school;
            var match =
                    new SearchRequest(
                            kind,
                            "超导",
                            Set.of(WorkType.paper),
                            2021,
                            2021,
                            Set.of(domain),
                            Set.of(school),
                            Set.of(person),
                            Sort.relevance,
                            1,
                            20,
                            null);
            var hits = reader.candidates(match).hits();
            assertThat(hits).extracting(SearchCandidates.Hit::id).containsExactly(expected);
            assertThat(hits.getFirst().year()).isEqualTo(2025);
            var split =
                    new SearchRequest(
                            kind,
                            "",
                            Set.of(WorkType.project),
                            2021,
                            2021,
                            Set.of(domain),
                            Set.of(school),
                            Set.of(person),
                            Sort.relevance,
                            1,
                            20,
                            null);
            assertThat(reader.candidates(split).hits()).isEmpty();
        }
        var byAuthor = reader.candidates(query(SCHOLAR, "0000-0001-5109-3700", Sort.relevance));
        assertThat(byAuthor.hits().getFirst().id()).isEqualTo(person);
        assertThat(byAuthor.hits().getFirst().exact()).isTrue();
        var bySchool = reader.candidates(query(INSTITUTION, "test-school-07", Sort.relevance));
        assertThat(bySchool.hits().getFirst().id()).isEqualTo(school);
        assertThat(bySchool.hits().getFirst().exact()).isTrue();
    }

    @Test
    void t07ReadsTheEntireSnapshotAndBreaksTiesByCanonicalId() throws Exception {
        var bulk = new StringBuilder();
        var ids = new TreeSet<String>();
        for (int n = 0; n < 205; n++) {
            String id = UUID.randomUUID().toString();
            ids.add(id);
            bulk.append(json.writeValueAsString(Map.of("index", Map.of("_id", id)))).append('\n');
            bulk.append(
                            json.writeValueAsString(
                                    Map.of(
                                            "achievement_id",
                                            id,
                                            "title",
                                            "SnapshotFixture",
                                            "title_normalized",
                                            "snapshotfixture",
                                            "record_version",
                                            1,
                                            "visibility",
                                            "public",
                                            "review_status",
                                            "reviewed",
                                            "quality_flags",
                                            List.of(),
                                            "type",
                                            "paper")))
                    .append('\n');
        }
        request("POST", "/sf-achievement/_bulk?refresh=true", bulk.toString());
        var result = reader.candidates(query(ACHIEVEMENT, "snapshotfixture", Sort.relevance));
        assertThat(result.indices()).containsExactly("sf-achievement-v1");
        assertThat(result.hits())
                .extracting(hit -> hit.id().toString())
                .containsExactlyElementsOf(ids);
    }

    private JsonNode indexed(IndexKind kind, UUID id) throws Exception {
        assertThat(writer.index(kind, id)).isTrue();
        var hits = hits(kind, id);
        assertThat(hits.size()).isOne();
        var doc = hits.get(0).path("_source");
        assertThat(doc.toString())
                .doesNotContain(
                        "private", "raw_ref", "credential_ref", "evidence", "owner_id", "email");
        assertThat(doc.path("source_name").asString()).isEqualTo("catalog");
        assertThat(doc.path("record_version").asLong()).isPositive();
        assertThat(doc.path("updated_at").isString()).isTrue();
        return doc;
    }

    private UUID insert(String sql, Object... args) {
        return jdbc.sql(sql).params(args).query(UUID.class).single();
    }

    private UUID source() {
        return source("https://example.invalid/item?id=1");
    }

    private UUID source(String url) {
        return insert(
                """
                INSERT INTO source_record(source_id,source_record_id,source_url,collected_at,last_seen_at,license_note,raw_ref,digest)
                VALUES (?,?,?,now(),now(),'private-license','private-key',repeat('b',64)) RETURNING id
                """,
                origin,
                UUID.randomUUID().toString(),
                url);
    }

    private void audit() {
        jdbc.sql(
                        """
                SELECT set_config('sf.request_id',gen_random_uuid()::text,true),
                set_config('sf.system_actor','test',true),set_config('sf.reason','private',true)
                """)
                .query((r, n) -> r.getString(1))
                .single();
    }

    private UUID paper(Integer year) {
        return paper(year, "https://example.invalid/item?id=1", "C++");
    }

    private UUID paper(Integer year, String sourceUrl) {
        return paper(year, sourceUrl, "C++");
    }

    private UUID paper(Integer year, String sourceUrl, String title) {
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

    private UUID project(String approvalNo) {
        UUID source = source();
        return new TransactionTemplate(worker.getBean(PlatformTransactionManager.class))
                .execute(
                        status -> {
                            audit();
                            UUID id =
                                    insert(
                                            "INSERT INTO achievement(type,title,title_normalized,primary_source_id,year,review_status,visibility) VALUES ('project','公开项目','公开项目',?,2025,'reviewed','public') RETURNING id",
                                            source);
                            jdbc.sql(
                                            "INSERT INTO achievement_source(achievement_id,record_id) VALUES (?,?)")
                                    .params(id, source)
                                    .update();
                            jdbc.sql(
                                            "INSERT INTO research_project(achievement_id,funder,approval_no) VALUES (?,'公开基金',?)")
                                    .params(id, approvalNo)
                                    .update();
                            return id;
                        });
    }

    private UUID scholar(String orcid) {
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

    @Test
    void refusesCredentialBearingSourcesBeforeSendingToSearch() throws Exception {
        for (String url :
                List.of(
                        "https://private@example.invalid/item",
                        "https://example.invalid/item?id=1&access_%74oken=private",
                        "https://example.invalid/item?contact=reader%40example.invalid",
                        "https://example.invalid/item?email_address=reader%40example.invalid",
                        "https://example.invalid/item#contact=reader@example.invalid",
                        "https://example.invalid/item?id=reader%2540example.invalid",
                        "https://example.invalid/item/reader%40example.invalid",
                        "https://example.invalid/item/13800138000",
                        "https://example.invalid/10.1234/1234-5678",
                        "https://doi.org/10.1234/paper/13800138000",
                        "http://dx.doi.org/10.1234/paper/13800138000",
                        "https://dx.doi.org.example.invalid/10.1038/s41586-024-01234-5",
                        "https://dx.doi.org/10.1038/s41586-024-01234-5?token=private",
                        "https://example.invalid/item?select=id,doi,title,publication_year,publication_date",
                        "https://example.invalid/item#signature=private")) {
            UUID id = insert("INSERT INTO scholar(name,is_public) VALUES ('王宁',true) RETURNING id");
            jdbc.sql(
                            "INSERT INTO profile_source(scholar_id,record_id,display_allowed) VALUES (?,?,true)")
                    .params(id, source(url))
                    .update();
            assertThatThrownBy(() -> writer.index(SCHOLAR, id))
                    .isInstanceOf(IllegalStateException.class)
                    .hasNoCause()
                    .hasMessageNotContaining("private");
            assertThat(hits(SCHOLAR, id).size()).isZero();
        }
    }

    @Test
    void acceptsApprovedOpenAlexSourceAndRedactsEmailFromOriginalByline() throws Exception {
        UUID work =
                paper(
                        2021,
                        "https://api.openalex.org/works/https://doi.org/10.1145/3442188.3445922?select=id,doi,title,publication_year,publication_date");
        jdbc.sql(
                        "INSERT INTO contribution(achievement_id,raw_name,position_no) VALUES (?, 'Alice alice@example.invalid',1), (?, '李 1234-5678',2)")
                .params(work, work)
                .update();

        JsonNode document = indexed(ACHIEVEMENT, work);

        assertThat(document.path("source_url").asString())
                .isEqualTo(
                        "https://api.openalex.org/works/https://doi.org/10.1145/3442188.3445922?select=id,doi,title,publication_year,publication_date");
        assertThat(document.at("/authors/0").asString()).isEqualTo("Alice");
        assertThat(document.at("/authors/1").asString()).isEqualTo("署名已隐藏");
        assertThat(document.toString()).doesNotContain("alice@example.invalid", "1234-5678");
    }

    @Test
    void filtersContactDetailsAcrossAllPublicDocuments() throws Exception {
        UUID work = paper(2025);
        UUID person = scholar(null);
        jdbc.sql("UPDATE scholar SET name='Li li@example.invalid' WHERE id=?")
                .param(person)
                .update();
        UUID org =
                insert(
                        "INSERT INTO institution(name,is_public) VALUES ('School １２３４-５６７８',true) RETURNING id");
        jdbc.sql(
                        "INSERT INTO profile_source(institution_id,record_id,display_allowed) VALUES (?,?,true)")
                .params(org, source())
                .update();
        jdbc.sql("INSERT INTO achievement_institution VALUES (?,?)").params(work, org).update();
        jdbc.sql(
                        "INSERT INTO institution_alias VALUES (?,'旧校名 13800138000','https://example.invalid',?)")
                .params(org, reviewer)
                .update();
        try (Connection web = database.openConnection(RoleDatabase.Role.WEB);
                var change =
                        web.prepareStatement(
                                "UPDATE data_source SET source_name=?,config_version=gen_random_uuid()::text WHERE id=?")) {
            change.setObject(2, origin);
            change.setString(1, "catalog 13800138000");
            change.executeUpdate();
            try {
                for (var entry :
                        Map.of(ACHIEVEMENT, work, SCHOLAR, person, INSTITUTION, org).entrySet()) {
                    assertThat(writer.index(entry.getKey(), entry.getValue())).isTrue();
                    var doc = hits(entry.getKey(), entry.getValue()).at("/0/_source");
                    assertThat(doc.path("source_name").asString()).isEqualTo("已隐藏");
                    assertThat(doc.toString())
                            .doesNotContain(
                                    "13800138000", "li@example.invalid", "１２３４", "1234-5678");
                    if (entry.getKey() == SCHOLAR)
                        assertThat(doc.path("name").asString()).isEqualTo("Li");
                }
            } finally {
                change.setString(1, "catalog");
                change.executeUpdate();
            }
        }
        assertThat(
                        jdbc.sql("SELECT name FROM scholar WHERE id=?")
                                .param(person)
                                .query(String.class)
                                .single())
                .isEqualTo("Li li@example.invalid");
    }

    @Test
    void filtersContactsFromTypedIdentifiersAndPreservesYearRanges() throws Exception {
        UUID project = project("project-owner@example.invalid");
        assertThat(indexed(ACHIEVEMENT, project).path("identifiers").toString())
                .doesNotContain("project-owner@example.invalid");
        for (String phone : List.of("13800138000", "138–0013—8000", "138−0013−8000")) {
            assertThat(indexed(ACHIEVEMENT, project(phone)).path("identifiers").size()).isZero();
        }
        assertThat(indexed(ACHIEVEMENT, project("Grant-2025")).at("/identifiers/0").asString())
                .isEqualTo("Grant-2025");

        UUID institution =
                insert(
                        "INSERT INTO institution(name,is_public,authority_key) VALUES ('公开机构','true','catalog admin@example.invalid') RETURNING id");
        jdbc.sql(
                        "INSERT INTO profile_source(institution_id,record_id,display_allowed) VALUES (?,?,true)")
                .params(institution, source())
                .update();
        assertThat(indexed(INSTITUTION, institution).path("identifiers").toString())
                .doesNotContain("admin@example.invalid");

        UUID work =
                paper(
                        2023,
                        "https://example.invalid/item?id=1",
                        "Urban development in China, 2019-2023");
        JsonNode document = indexed(ACHIEVEMENT, work);
        assertThat(document.path("title").asString())
                .isEqualTo("Urban development in China, 2019-2023");
        assertThat(document.path("title_normalized").asString())
                .isEqualTo("urban development in china, 2019-2023");
    }

    @Test
    void keepsPublicWorkIdentifiersThatResemblePhoneNumbers() throws Exception {
        for (String url :
                List.of(
                        "https://openalex.org/W3133702157",
                        "https://api.crossref.org/works/10.1038/s41586-024-01234-5",
                        "http://dx.doi.org/10.1038/s41586-024-01234-5",
                        "https://dx.doi.org/10.1038/s41586-024-01234-5",
                        "http://doi.org/10.1038/s41586-024-01234-5",
                        "https://doi.org/10.1038/s41586-024-01234-5")) {
            assertThat(indexed(ACHIEVEMENT, paper(2024, url)).path("source_url").asString())
                    .isEqualTo(url);
        }
    }

    @Test
    void missingAliasCannotCreateAnUnmappedIndex() throws Exception {
        UUID work = paper(2024);
        request("DELETE", "/sf-achievement-v1/_alias/sf-achievement", "");
        try {
            assertThatThrownBy(() -> writer.remove(ACHIEVEMENT, work))
                    .isInstanceOf(org.springframework.web.client.RestClientException.class);
            assertThatThrownBy(() -> writer.index(ACHIEVEMENT, work))
                    .isInstanceOf(org.springframework.web.client.RestClientException.class);
        } finally {
            request("PUT", "/sf-achievement-v1/_alias/sf-achievement", "{}");
        }
        assertThat(hits(ACHIEVEMENT, work).size()).isZero();
    }

    // T-07、T-08、T-28：保留原始署名次序，候选身份、原件单位和已确认成果归属分别核对。
    @Test
    void mapsVerifiedIdsAndKeepsOriginalAffiliationsSeparate() throws Exception {
        UUID work = paper(null);
        UUID a = scholar(null), b = scholar(null);
        UUID first =
                insert(
                        "INSERT INTO contribution(achievement_id,raw_name,position_no,scholar_id,confirmed) VALUES (?,'王宁',1,?,true) RETURNING id",
                        work,
                        a);
        jdbc.sql("INSERT INTO contribution(achievement_id,raw_name,position_no) VALUES (?,'王宁',2)")
                .param(work)
                .update();
        UUID byline =
                insert("INSERT INTO institution(name,is_public) VALUES ('署名学校',true) RETURNING id");
        UUID owner =
                insert("INSERT INTO institution(name,is_public) VALUES ('确认学校',true) RETURNING id");
        UUID hidden =
                insert("INSERT INTO institution(name) VALUES ('private-school') RETURNING id");
        jdbc.sql("INSERT INTO contribution_institution VALUES (?,?),(?,?)")
                .params(first, byline, first, hidden)
                .update();
        jdbc.sql("INSERT INTO achievement_institution VALUES (?,?),(?,?)")
                .params(work, owner, work, hidden)
                .update();
        UUID domain = insert("INSERT INTO domain(code,name) VALUES ('test','计算机') RETURNING id");
        jdbc.sql(
                        "INSERT INTO domain_assignment(achievement_id,domain_id,is_primary,reviewer_id,evidence) VALUES (?,?,true,?,'private')")
                .params(work, domain, reviewer)
                .update();
        var doc = indexed(ACHIEVEMENT, work);
        assertThat(doc.path("authors").size()).isEqualTo(2);
        assertThat(doc.path("author_ids").size()).isOne();
        assertThat(doc.at("/author_ids/0").asString()).isEqualTo(a.toString());
        assertThat(doc.toString()).doesNotContain(b.toString(), hidden.toString());
        assertThat(doc.path("institutions").toString()).contains("署名学校", "确认学校");
        assertThat(doc.path("institution_ids").size()).isOne();
        assertThat(doc.at("/institution_ids/0").asString()).isEqualTo(owner.toString());
        assertThat(doc.path("primary_domain_id").asString()).isEqualTo(domain.toString());
        assertThat(doc.path("year").isMissingNode()).isTrue();
        assertThat(doc.at("/identifiers/0").asString()).isEqualTo("10.1234/a.b-" + work);
        assertThat(doc.path("quality_flags").size()).isOne();
        assertThat(doc.at("/quality_flags/0").asString()).isEqualTo("DOMAIN_CONFLICT");
        assertThat(indexed(SCHOLAR, b).path("achievement_ids").size()).isZero();
        jdbc.sql("UPDATE scholar SET is_public=false WHERE id=?").param(a).update();
        assertThat(indexed(ACHIEVEMENT, work).path("author_ids").size()).isZero();
        assertThat(writer.index(SCHOLAR, a)).isFalse();
    }

    // T-16、T-23：正式撤回后重新生成的文档不能再引用这项成果。
    @Test
    void onlyPublishesApprovedProfilesAliasesAndVisibleWorks() throws Exception {
        UUID author = scholar("0000-0002-1825-0097");
        UUID org =
                insert(
                        "INSERT INTO institution(name,is_public,authority_key) VALUES ('大学',true,'example-org') RETURNING id");
        assertThat(writer.index(INSTITUTION, org)).isFalse();
        jdbc.sql(
                        "INSERT INTO profile_source(institution_id,record_id,display_allowed) VALUES (?,?,true)")
                .params(org, source())
                .update();
        jdbc.sql(
                        "INSERT INTO institution_alias VALUES (?,'旧校名','https://example.invalid',?),(?,'private-alias','https://example.invalid',NULL)")
                .params(org, reviewer, org)
                .update();
        jdbc.sql(
                        "INSERT INTO affiliation(scholar_id,institution_id,evidence_ref) VALUES (?,?,'private')")
                .params(author, org)
                .update();
        UUID work = paper(2025);
        jdbc.sql("INSERT INTO achievement_institution VALUES (?,?)").params(work, org).update();
        jdbc.sql(
                        "INSERT INTO contribution(achievement_id,raw_name,scholar_id,confirmed) VALUES (?,'王宁',?,true)")
                .params(work, author)
                .update();
        var institution = indexed(INSTITUTION, org);
        assertThat(institution.at("/aliases/0").asString()).isEqualTo("旧校名");
        assertThat(institution.at("/identifiers/0").asString()).isEqualTo("example-org");
        assertThat(institution.at("/achievement_ids/0").asString()).isEqualTo(work.toString());
        var person = indexed(SCHOLAR, author);
        assertThat(person.at("/identifiers/0").asString()).isEqualTo("0000-0002-1825-0097");
        assertThat(person.at("/institution_ids/0").asString()).isEqualTo(org.toString());
        assertThat(person.path("year").asInt()).isEqualTo(2025);
        indexed(ACHIEVEMENT, work);
        new TransactionTemplate(worker.getBean(PlatformTransactionManager.class))
                .executeWithoutResult(
                        status -> {
                            audit();
                            jdbc.sql(
                                            "UPDATE achievement SET visibility='private',record_version=record_version+1 WHERE id=?")
                                    .param(work)
                                    .update();
                            assertThatThrownBy(() -> writer.index(ACHIEVEMENT, work))
                                    .isInstanceOf(IllegalStateException.class);
                        });
        assertThat(writer.index(ACHIEVEMENT, work)).isFalse();
        writer.remove(ACHIEVEMENT, work);
        writer.remove(ACHIEVEMENT, work);
        assertThat(hits(ACHIEVEMENT, work).size()).isZero();
        assertThat(indexed(SCHOLAR, author).path("year").isMissingNode()).isTrue();
        assertThat(indexed(INSTITUTION, org).path("achievement_ids").size()).isZero();
        jdbc.sql("UPDATE profile_source SET display_allowed=false WHERE scholar_id=?")
                .param(author)
                .update();
        assertThat(writer.index(SCHOLAR, author)).isFalse();
    }
}
