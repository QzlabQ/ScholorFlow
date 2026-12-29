package org.scholarflow.web.http;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.*;
import static org.scholarflow.search.api.IndexKind.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

import java.nio.file.Path;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.api.io.TempDir;
import org.scholarflow.common.testing.RoleDatabase;
import org.scholarflow.search.api.IndexKind;
import org.scholarflow.search.api.SearchCandidates;
import org.scholarflow.search.api.SearchReader;
import org.scholarflow.web.WebApplication;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.context.annotation.Primary;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.client.RestClientException;
import org.springframework.web.context.WebApplicationContext;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

/** FIND-05，T-16、T-23。固定索引候选，网站通过自己的数据库角色复核当前公开范围。 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class PublicDetailsIT {
    private final RoleDatabase database = new RoleDatabase();
    private ConfigurableApplicationContext context;
    private SearchReader reader;
    private MockMvc mvc;
    private ObjectMapper mapper;
    private JdbcClient jdbc;
    private UUID catalog;

    @TestConfiguration(proxyBeanMethods = false)
    @Import(WebApplication.class)
    static class Fixture {
        @Bean
        @Primary
        SearchReader staleIndex() {
            var index = mock(SearchReader.class);
            when(index.available()).thenReturn(true);
            return index;
        }
    }

    @BeforeAll
    void start(@TempDir Path storage) throws Exception {
        context = database.start(Fixture.class, storage, RoleDatabase.Role.WEB);
        reader = context.getBean(SearchReader.class);
        jdbc = context.getBean(JdbcClient.class);
        mapper = context.getBean(ObjectMapper.class);
        mvc =
                MockMvcBuilders.webAppContextSetup((WebApplicationContext) context)
                        .alwaysDo(OperationEvidence::capture)
                        .addFilters(context.getBean(ApiFilter.class))
                        .build();
        catalog =
                insert(
                        """
                        INSERT INTO data_source(source_name,endpoint,license_note,verified_at,enabled)
                        VALUES ('公开书目','https://example.invalid','可展示',now(),true) RETURNING id
                        """);
    }

    @AfterAll
    void stop() {
        try (database) {
            if (context != null) context.close();
        }
    }

    private UUID insert(String sql, Object... args) {
        return jdbc.sql(sql).params(args).query(UUID.class).single();
    }

    private UUID source() throws Exception {
        return source("https://example.invalid/item?id=1");
    }

    private UUID source(String url) throws Exception {
        UUID id = UUID.randomUUID();
        try (var connection = database.openConnection(RoleDatabase.Role.WORKER);
                var statement =
                        connection.prepareStatement(
                                """
                                INSERT INTO source_record(id,source_id,source_record_id,source_url,
                                    collected_at,last_seen_at,license_note,raw_ref,digest)
                                VALUES (?,?,?,?,now(),now(),
                                    '可展示','private-original',repeat('b',64))
                                """)) {
            statement.setObject(1, id);
            statement.setObject(2, catalog);
            statement.setString(3, id.toString());
            statement.setString(4, url);
            statement.executeUpdate();
        }
        return id;
    }

    private void write(Runnable change) {
        new TransactionTemplate(context.getBean(PlatformTransactionManager.class))
                .executeWithoutResult(
                        ignored -> {
                            jdbc.sql(
                                            """
                                            SELECT set_config('sf.request_id',gen_random_uuid()::text,true),
                                            set_config('sf.system_actor','test',true),set_config('sf.reason','test',true)
                                            """)
                                    .query((row, n) -> row.getString(1))
                                    .single();
                            change.run();
                        });
    }

    private UUID work(String type, String title, String detail) throws Exception {
        UUID origin = source();
        UUID id = UUID.randomUUID();
        write(
                () -> {
                    jdbc.sql(
                                    """
                                    INSERT INTO achievement(id,type,title,title_normalized,primary_source_id,
                                        year,review_status,visibility)
                                    VALUES (?,?,?,?,?,2024,'reviewed','public')
                                    """)
                            .params(id, type, title, title, origin)
                            .update();
                    jdbc.sql(
                                    "INSERT INTO achievement_source(achievement_id,record_id)"
                                            + " VALUES (?,?)")
                            .params(id, origin)
                            .update();
                    jdbc.sql(detail).param(id).update();
                });
        return id;
    }

    private void hits(IndexKind kind, UUID... ids) {
        var result = mapper.createObjectNode();
        var entries = result.putObject("hits").putArray("hits");
        for (var id : ids) {
            entries.addObject().put("_id", id.toString()).putObject("_source").put("title", "旧标题");
        }
        doReturn(result).when(reader).search(eq(kind), any());
    }

    private JsonNode read(String path, int statusCode) throws Exception {
        String request = UUID.randomUUID().toString();
        var response =
                mvc.perform(get("/api/v1" + path).header("X-Request-Id", request))
                        .andExpect(status().is(statusCode))
                        .andExpect(header().string("Cache-Control", "no-store"))
                        .andExpect(header().string("X-Schema-Version", "1.0"))
                        .andExpect(header().string("X-Request-Id", request))
                        .andReturn()
                        .getResponse();
        var body = mapper.readTree(response.getContentAsByteArray());
        assertThat(body.path("request_id").asString()).isEqualTo(request);
        assertThat(body.path("schema_version").asString()).isEqualTo("1.0");
        assertThat(body.toString())
                .doesNotContain(
                        "raw_ref",
                        "private-original",
                        "private-evidence",
                        "private-origin-canary",
                        "private-contact",
                        "旧标题");
        return body;
    }

    @Test
    void hidingOnOnePortalKeepsPublicDetailsButWithdrawalAlsoRemovesStaleSuggestions()
            throws Exception {
        UUID first =
                work(
                        "paper",
                        "算法分析",
                        "INSERT INTO paper(achievement_id,doi) VALUES (?,'10.1234/abc')");
        UUID next = work("paper", "算法应用", "INSERT INTO paper(achievement_id) VALUES (?)");
        UUID author = insert("INSERT INTO scholar(name,is_public) VALUES ('王宁',true) RETURNING id");
        jdbc.sql(
                        "INSERT INTO profile_source(scholar_id,record_id,display_allowed) VALUES"
                                + " (?,?,true)")
                .params(author, source())
                .update();
        jdbc.sql(
                        """
                        INSERT INTO contribution(achievement_id,raw_name,position_no,scholar_id,confirmed)
                        VALUES (?,'王宁',1,?,true),(?,'另一作者',NULL,NULL,false)
                        """)
                .params(first, author, first)
                .update();
        UUID portal =
                insert("INSERT INTO scholar_portal(scholar_id) VALUES (?) RETURNING id", author);
        jdbc.sql(
                        "INSERT INTO portal_item(portal_id,achievement_id,visibility) VALUES"
                                + " (?,?,'public')")
                .params(portal, first)
                .update();
        hits(ACHIEVEMENT, first, next);
        // 只固定检索服务给出的候选，快照、公开复核和原页重读走实际接口。
        when(reader.candidates(any()))
                .thenReturn(
                        new SearchCandidates(
                                List.of(
                                        new SearchCandidates.Hit(first, 1, 2024, 2, false, 2),
                                        new SearchCandidates.Hit(next, 1, 2024, 1, false, 1)),
                                Set.of("sf-achievement-v1"),
                                2026,
                                "rank-v1"));
        String search = "/search?q=算法&page_size=2";
        String detail = "/achievements/" + first;
        String suggest = "/suggestions?q=算法&limit=1";
        assertThat(read(detail, 200).at("/detail/doi").asString()).isEqualTo("10.1234/abc");
        jdbc.sql("UPDATE portal_item SET visibility='private' WHERE portal_id=?")
                .param(portal)
                .update();
        var paper = read(detail, 200).path("work");
        assertThat(paper.at("/authors/0/scholar_id").asString()).isEqualTo(author.toString());
        assertThat(paper.at("/authors/1/position_no").isNull()).isTrue();
        assertThat(paper.at("/authors/1").has("scholar_id")).isFalse();
        assertThat(paper.at("/sources/0/source_name").asString()).isEqualTo("公开书目");
        var before = read(search, 200);
        assertThat(before.path("total").asInt()).isEqualTo(2);
        assertThat(before.at("/items/0/achievement_id")).isEqualTo(paper.path("achievement_id"));
        var firstHint = read(suggest, 200).at("/items/0");
        assertThat(firstHint.path("label").asString()).isEqualTo("算法分析");
        assertThat(firstHint.path("id")).isEqualTo(before.at("/items/0/achievement_id"));

        jdbc.sql("UPDATE scholar SET is_public=false WHERE id=?").param(author).update();
        var byline = read(detail, 200).at("/work/authors/0");
        assertThat(byline.path("raw_name").asString()).isEqualTo("王宁");
        assertThat(byline.has("scholar_id")).isFalse();
        assertThat(byline.has("portal_id")).isFalse();

        withdraw(first);
        assertThat(read(detail, 404).path("code").asString()).isEqualTo("NOT_FOUND");
        var visible = read(suggest, 200).path("items");
        assertThat(visible.size()).isOne();
        assertThat(visible.get(0).path("id").asString()).isEqualTo(next.toString());
        var after =
                read(search + "&snapshot_token=" + before.path("snapshot_token").asString(), 200);
        assertThat(after.path("total").asInt()).isOne();
        assertThat(after.path("visibility_changed").asBoolean()).isTrue();
        assertThat(after.at("/items/0/achievement_id")).isEqualTo(visible.get(0).path("id"));
        assertThat(read("/achievements/" + next, 200).at("/work/achievement_id"))
                .isEqualTo(after.at("/items/0/achievement_id"));
    }

    @Test
    void withdrawalDuringTheNextBatchRemovesAnEarlierSuggestion() throws Exception {
        UUID id = work("paper", "检索研究", "INSERT INTO paper(achievement_id) VALUES (?)");
        var first = mapper.createObjectNode();
        var hits = first.putObject("hits").putArray("hits");
        hits.addObject().put("_id", id.toString());
        for (int i = 1; i < 100; i++) {
            String stale = UUID.randomUUID().toString();
            hits.addObject().put("_id", stale).putArray("sort").add("检索研究").add(stale);
        }
        doReturn(first)
                .doAnswer(
                        call -> {
                            withdraw(id);
                            var last = mapper.createObjectNode();
                            last.putObject("hits").putArray("hits");
                            return last;
                        })
                .when(reader)
                .search(eq(ACHIEVEMENT), any());
        assertThat(read("/suggestions?q=检索&limit=2", 200).path("items").size()).isZero();
        read("/achievements/" + id, 404);
    }

    private void withdraw(UUID id) {
        write(
                () ->
                        jdbc.sql(
                                        """
                                        UPDATE achievement SET visibility='private',record_version=record_version+1 WHERE id=?
                                        """)
                                .param(id)
                                .update());
    }

    @Test
    void bylineWorkAndCurrentAffiliationUseTheirOwnInstitutions() throws Exception {
        UUID paper = work("paper", "合著论文", "INSERT INTO paper(achievement_id) VALUES (?)");
        UUID scholar =
                insert("INSERT INTO scholar(name,is_public) VALUES ('李青',true) RETURNING id");
        jdbc.sql(
                        "INSERT INTO profile_source(scholar_id,record_id,display_allowed) VALUES"
                                + " (?,?,true)")
                .params(scholar, source())
                .update();
        UUID contribution =
                insert(
                        """
                        INSERT INTO contribution(achievement_id,raw_name,position_no,scholar_id,confirmed)
                        VALUES (?,'李青',1,?,true) RETURNING id
                        """,
                        paper,
                        scholar);
        String school = "INSERT INTO institution(name,is_public) VALUES (?,true) RETURNING id";
        UUID byline = insert(school, "署名单位");
        UUID owner = insert(school, "归属单位");
        UUID employer = insert(school, "现任单位");
        jdbc.sql(
                        "INSERT INTO contribution_institution(contribution_id,institution_id)"
                                + " VALUES (?,?)")
                .params(contribution, byline)
                .update();
        jdbc.sql("INSERT INTO achievement_institution(achievement_id,institution_id) VALUES (?,?)")
                .params(paper, owner)
                .update();
        jdbc.sql(
                        "INSERT INTO affiliation(scholar_id,institution_id,evidence_ref) VALUES"
                                + " (?,?,'private-evidence')")
                .params(scholar, employer)
                .update();

        String path = "/achievements/" + paper;
        var result = read(path, 200).path("work");
        assertThat(result.at("/authors/0/institutions/0/id").asString())
                .isEqualTo(byline.toString());
        assertThat(result.at("/institutions/0/id").asString()).isEqualTo(owner.toString());
        assertThat(result.toString()).doesNotContain(employer.toString());
        assertThat(read("/scholars/" + scholar, 200).at("/scholar/institutions/0/id").asString())
                .isEqualTo(employer.toString());
        jdbc.sql("UPDATE institution SET is_public=false WHERE id=?").param(byline).update();
        var updated = read(path, 200).path("work");
        assertThat(updated.at("/authors/0/institutions").size()).isZero();
        assertThat(updated.at("/institutions/0/id").asString()).isEqualTo(owner.toString());
    }

    @Test
    void multidimensionalRolesAndKeywordsKeepTheirOrderAndApplyTheSamePrivacyChecks()
            throws Exception {
        UUID id = work("paper", "合著论文", "INSERT INTO paper(achievement_id) VALUES (?)");
        write(
                () ->
                        jdbc.sql(
                                        """
                                        UPDATE achievement SET keywords=ARRAY[['模型',NULL],['检索','private-contact@example.invalid']],
                                            record_version=record_version+1 WHERE id=?
                                        """)
                                .param(id)
                                .update());
        jdbc.sql(
                        """
                        INSERT INTO contribution(achievement_id,raw_name,position_no,roles)
                        VALUES (?,'作者',1,ARRAY[['author'],['editor']]),
                               (?,'合作者',2,ARRAY['138-2020-2024','校对','138·0013·8000'])
                        """)
                .params(id, id)
                .update();

        var result = read("/achievements/" + id, 200).path("work");
        assertThat(result.path("keywords")).isEqualTo(mapper.readTree("[\"模型\",\"检索\"]"));
        assertThat(result.at("/authors/0/roles"))
                .isEqualTo(mapper.readTree("[\"author\",\"editor\"]"));
        assertThat(result.at("/authors/1/roles")).isEqualTo(mapper.readTree("[\"校对\"]"));
    }

    @Test
    void contactNumbersNeverReachDetailsIdentifiersOrCitation() throws Exception {
        UUID award =
                work(
                        "award",
                        "科技奖",
                        """
                        INSERT INTO award(achievement_id,issuer,award_no) VALUES (?,'学会','13800138000')
                        """);
        UUID unicodeAward =
                work(
                        "award",
                        "研究奖",
                        """
                        INSERT INTO award(achievement_id,issuer,award_no) VALUES (?,'学会','١٣٨٠٠١٣٨٠٠٠')
                        """);
        UUID project =
                work(
                        "project",
                        "研究项目",
                        """
                        INSERT INTO research_project(achievement_id,funder,approval_no)
                        VALUES (?,'基金','+86 138-0013-8000')
                        """);
        UUID patent =
                work(
                        "patent",
                        "公开专利",
                        """
                        INSERT INTO patent(achievement_id,country_code,application_no)
                        VALUES (?,'CN','１３８００１３８０００')
                        """);
        jdbc.sql(
                        """
                        INSERT INTO patent_document(patent_id,kind_code,publication_no,record_id)
                        SELECT id,'A','010-12345678',primary_source_id FROM achievement WHERE id=?
                        """)
                .param(patent)
                .update();
        UUID landline =
                work(
                        "patent",
                        "其他专利",
                        """
                        INSERT INTO patent(achievement_id,country_code,application_no)
                        VALUES (?,'CN','057112345678')
                        """);
        for (var id : List.of(award, unicodeAward, project, patent, landline)) {
            var result = read("/achievements/" + id, 200);
            assertThat(result.at("/work/identifiers").isEmpty()).isTrue();
            assertThat(result.toString())
                    .doesNotContain(
                            "13800138000",
                            "١٣٨٠٠١٣٨٠٠٠",
                            "138-0013-8000",
                            "１３８００１３８０００",
                            "010-12345678",
                            "057112345678");
            assertThat(result.path("detail").has("award_no")).isFalse();
            assertThat(result.path("detail").has("approval_no")).isFalse();
            assertThat(result.path("detail").has("application_no")).isFalse();
            if (id.equals(patent)) assertThat(result.at("/detail/documents").size()).isZero();
        }
    }

    @Test
    void patentDetailsFilterPhonesWithUnicodeDashesButKeepYearRanges() throws Exception {
        UUID patent =
                work(
                        "patent",
                        "专利研究 2019−2023",
                        """
                        INSERT INTO patent(achievement_id,country_code,application_no)
                        VALUES (?,'CN','138–0013—8000')
                        """);
        var result = read("/achievements/" + patent, 200);
        assertThat(result.at("/work/title").asString()).isEqualTo("专利研究 2019−2023");
        assertThat(result.at("/work/identifiers").isEmpty()).isTrue();
        assertThat(result.path("detail").has("application_no")).isFalse();
        assertThat(result.toString()).doesNotContain("138–0013—8000");
    }

    @Test
    void workDetailMatchesTheDeclaredSubtype() throws Exception {
        UUID patent =
                work(
                        "patent",
                        "公开专利",
                        "INSERT INTO patent(achievement_id,country_code,application_no) VALUES"
                                + " (?,'CN','202410123456')");
        jdbc.sql(
                        """
                        INSERT INTO patent_document(patent_id,kind_code,publication_no,record_id)
                        SELECT id,'A','CN123456789A',primary_source_id FROM achievement WHERE id=?
                        """)
                .param(patent)
                .update();
        UUID project =
                work(
                        "project",
                        "公开项目",
                        "INSERT INTO research_project(achievement_id,funder) VALUES (?,'基金')");
        UUID award =
                work("award", "公开奖励", "INSERT INTO award(achievement_id,issuer) VALUES (?,'学会')");
        var result = read("/achievements/" + patent, 200);
        assertThat(result.at("/detail/application_no").asString()).isEqualTo("202410123456");
        assertThat(result.at("/work/identifiers/0").asString()).isEqualTo("202410123456");
        var document = result.at("/detail/documents/0");
        assertThat(document.path("publication_no").asString()).isEqualTo("CN123456789A");
        assertThat(result.path("citation").asString()).contains("202410123456");
        assertThat(document.path("published_on").isNull()).isTrue();
        assertThat(read("/achievements/" + project, 200).at("/detail/funder").asString())
                .isEqualTo("基金");
        assertThat(read("/achievements/" + award, 200).at("/detail/issuer").asString())
                .isEqualTo("学会");
    }

    @Test
    void detailsKeepOnlyPermittedFieldsWithinTheResponseSchema() throws Exception {
        UUID id =
                work(
                        "project",
                        "项目研究",
                        """
                        INSERT INTO research_project(achievement_id,funder,approval_no,start_year,end_year)
                        VALUES (?,'基金','private-contact＠example.invalid',1700,2025)
                        """);
        write(
                () ->
                        jdbc.sql(
                                        """
                                        UPDATE achievement SET abstract=repeat('文',10001),year=NULL,
                                            keywords=ARRAY['分类',repeat('词',201),'private-contact@example.invalid'],
                                            quality_flags=ARRAY['MISSING_YEAR','private-contact'],record_version=record_version+1
                                        WHERE id=?
                                        """)
                                .param(id)
                                .update());
        var result = read("/achievements/" + id, 200);
        assertThat(result.path("detail").has("approval_no")).isFalse();
        assertThat(result.path("detail").has("start_year")).isFalse();
        assertThat(result.at("/detail/end_year").asInt()).isEqualTo(2025);
        var value = result.path("work");
        assertThat(value.get("year").isNull()).isTrue();
        assertThat(value.has("abstract")).isFalse();
        assertThat(value.path("keywords").size()).isOne();
        assertThat(value.at("/keywords/0").asString()).isEqualTo("分类");
        assertThat(value.at("/quality_flags/0").asString()).isEqualTo("MISSING_YEAR");
        assertThat(value.path("identifiers").size()).isZero();
    }

    @Test
    void profileAndSuggestionBothRequirePublicStatusAndAnAllowedSource() throws Exception {
        UUID scholar =
                insert("INSERT INTO scholar(name,is_public) VALUES ('陈敏',true) RETURNING id");
        UUID school =
                insert("INSERT INTO institution(name,is_public) VALUES ('北方学校',true) RETURNING id");
        jdbc.sql(
                        "INSERT INTO profile_source(scholar_id,record_id,display_allowed) VALUES"
                                + " (?,?,true)")
                .params(scholar, source())
                .update();
        jdbc.sql(
                        "INSERT INTO profile_source(institution_id,record_id,display_allowed)"
                                + " VALUES (?,?,true)")
                .params(school, source())
                .update();
        jdbc.sql(
                        "INSERT INTO affiliation(scholar_id,institution_id,evidence_ref) VALUES"
                                + " (?,?,'private-evidence')")
                .params(scholar, school)
                .update();
        jdbc.sql("INSERT INTO institution_alias VALUES (?,'未核准校名','https://example.invalid',NULL)")
                .param(school)
                .update();
        hits(SCHOLAR, scholar);
        hits(INSTITUTION, school);
        String names = "/suggestions?q=陈&entity_type=scholar";
        String schools = "/suggestions?q=北方&entity_type=institution";
        assertThat(read(names, 200).at("/items/0/label").asString()).isEqualTo("陈敏");
        assertThat(read(schools, 200).at("/items/0/label").asString()).isEqualTo("北方学校");
        assertThat(read("/institutions/" + school, 200).at("/institution/aliases").size()).isZero();
        assertThat(read("/scholars/" + scholar, 200).at("/scholar/institutions/0/id").asString())
                .isEqualTo(school.toString());
        jdbc.sql("UPDATE institution SET is_public=false WHERE id=?").param(school).update();
        read("/institutions/" + school, 404);
        assertThat(read(schools, 200).path("items").size()).isZero();
        assertThat(read("/scholars/" + scholar, 200).at("/scholar/institutions").size()).isZero();
        jdbc.sql("UPDATE profile_source SET display_allowed=false WHERE scholar_id=?")
                .param(scholar)
                .update();
        read("/scholars/" + scholar, 404);
        assertThat(read(names, 200).path("items").size()).isZero();
    }

    @Test
    @ExtendWith(OutputCaptureExtension.class)
    void unsafeOnlySourceIsOmittedFromDetailsSuggestionsAndLogs(CapturedOutput output)
            throws Exception {
        UUID scholar =
                insert("INSERT INTO scholar(name,is_public) VALUES ('陈安',true) RETURNING id");
        UUID origin = source("https://example.invalid/item?token=private-origin-canary");
        jdbc.sql(
                        "INSERT INTO profile_source(scholar_id,record_id,display_allowed) VALUES"
                                + " (?,?,true)")
                .params(scholar, origin)
                .update();
        hits(SCHOLAR, scholar);

        read("/scholars/" + scholar, 404);
        var items = read("/suggestions?q=陈&entity_type=scholar", 200).path("items");
        assertThat(items.isArray()).isTrue();
        assertThat(items.size()).isZero();
        assertThat(output.getAll()).doesNotContain("private-origin-canary");
    }

    @Test
    void domainsReflectTheCurrentTreeAndOmitDisabledEntries() throws Exception {
        UUID root = insert("INSERT INTO domain(code,name) VALUES ('a','理学') RETURNING id");
        UUID child =
                insert(
                        "INSERT INTO domain(code,name,parent_id) VALUES ('a.1','数学',?) RETURNING"
                                + " id",
                        root);
        var before = read("/domains", 200);
        assertThat(before.path("items").size()).isEqualTo(2);
        assertThat(before.at("/items/0/parent_id").isNull()).isTrue();
        assertThat(before.at("/items/1/parent_id").asString()).isEqualTo(root.toString());
        jdbc.sql("UPDATE domain SET enabled=false WHERE id=?").param(child).update();
        var after = read("/domains", 200);
        assertThat(after.path("items").size()).isOne();
        assertThat(after.at("/items/0/domain_id").asString()).isEqualTo(root.toString());
        assertThat(after.path("tree_version").asLong())
                .isGreaterThan(before.path("tree_version").asLong());
    }

    @Test
    void invalidRequestsAndUnavailableSearchNeverReturnUnverifiedCandidates() throws Exception {
        read("/domains?unknown=true", 400);
        read("/suggestions", 400);
        read("/suggestions?q=a&limit=101", 400);
        read("/achievements/bad-id", 400);
        read("/scholars/" + UUID.randomUUID(), 404);
        doThrow(new RestClientException("private-evidence"))
                .when(reader)
                .search(eq(ACHIEVEMENT), any());
        assertThat(read("/suggestions?q=a", 503).path("code").asString())
                .isEqualTo("SERVICE_UNAVAILABLE");
    }
}
