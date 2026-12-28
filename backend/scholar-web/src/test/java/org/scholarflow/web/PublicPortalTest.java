package org.scholarflow.web;

import static org.assertj.core.api.Assertions.assertThat;

import java.net.URI;
import java.net.http.*;
import java.nio.file.Path;
import java.util.UUID;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.io.TempDir;
import org.scholarflow.common.testing.RoleDatabase;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class PublicPortalTest {
    private final RoleDatabase database = new RoleDatabase();
    private final HttpClient client = HttpClient.newHttpClient();
    private ConfigurableApplicationContext app;
    private JdbcClient jdbc;
    private TransactionTemplate tx;
    private UUID origin;
    private String base;

    @BeforeAll
    void start(@TempDir Path storage) throws Exception {
        app = database.start(WebApplication.class, storage, RoleDatabase.Role.WEB);
        jdbc = app.getBean(JdbcClient.class);
        tx = new TransactionTemplate(app.getBean(PlatformTransactionManager.class));
        base =
                "http://127.0.0.1:"
                        + app.getEnvironment().getRequiredProperty("local.server.port")
                        + "/api/v1/portals/";
        origin =
                jdbc.sql(
                                """
                INSERT INTO data_source(source_name,endpoint,license_note,verified_at,enabled)
                VALUES ('fixture','https://example.invalid','sample',now(),true) RETURNING id
                """)
                        .query(UUID.class)
                        .single();
    }

    @AfterAll
    void stop() {
        try (database;
                client) {
            if (app != null) app.close();
        }
    }

    private UUID source() throws Exception {
        return source("https://example.invalid/public");
    }

    private UUID source(String url) throws Exception {
        try (var worker = database.openConnection(RoleDatabase.Role.WORKER);
                var insert =
                        worker.prepareStatement(
                                """
                INSERT INTO source_record(source_id,source_record_id,source_url,collected_at,last_seen_at,license_note,raw_ref,digest)
                VALUES (?,?,?,now(),now(),'allowed','private-key',repeat('b',64)) RETURNING id
                """)) {
            insert.setObject(1, origin);
            insert.setString(2, UUID.randomUUID().toString());
            insert.setString(3, url);
            try (var rows = insert.executeQuery()) {
                assertThat(rows.next()).isTrue();
                return rows.getObject(1, UUID.class);
            }
        }
    }

    private UUID portal(String name) throws Exception {
        UUID scholar =
                jdbc.sql(
                                """
                INSERT INTO scholar(name,research_area,is_public) VALUES (?,'Computing',true) RETURNING id
                """)
                        .param(name)
                        .query(UUID.class)
                        .single();
        jdbc.sql(
                        "INSERT INTO profile_source(scholar_id,record_id,display_allowed) VALUES (?,?,true)")
                .params(scholar, source())
                .update();
        return jdbc.sql("INSERT INTO scholar_portal(scholar_id) VALUES (?) RETURNING id")
                .param(scholar)
                .query(UUID.class)
                .single();
    }

    private void identity() {
        jdbc.sql(
                        """
                SELECT set_config('sf.request_id',gen_random_uuid()::text,true),
                    set_config('sf.system_actor','test',true),set_config('sf.reason','fixture',true)
                """)
                .query((r, n) -> r.getString(1))
                .single();
    }

    private UUID publish(String type, Integer year, UUID... portals) throws Exception {
        return publishFrom(source(), type, year, portals);
    }

    private UUID publishFrom(UUID source, String type, Integer year, UUID... portals) {
        return tx.execute(
                status -> {
                    identity();
                    UUID work =
                            jdbc.sql(
                                            """
                    INSERT INTO achievement(type,title,title_normalized,primary_source_id,year,review_status,visibility)
                    VALUES (?,'Joint work','joint work',?,?,'reviewed','public') RETURNING id
                    """)
                                    .params(type, source, year)
                                    .query(UUID.class)
                                    .single();
                    jdbc.sql(
                                    "INSERT INTO achievement_source(achievement_id,record_id) VALUES (?,?)")
                            .params(work, source)
                            .update();
                    if (type.equals("paper")) {
                        jdbc.sql("INSERT INTO paper(achievement_id,doi) VALUES (?,?)")
                                .params(work, "10.1234/" + work)
                                .update();
                    } else {
                        jdbc.sql("INSERT INTO award(achievement_id,issuer) VALUES (?,'fixture')")
                                .param(work)
                                .update();
                    }
                    int position = 1;
                    for (UUID portal : portals) {
                        jdbc.sql(
                                        """
                        INSERT INTO contribution(achievement_id,raw_name,position_no,scholar_id,confirmed)
                        SELECT ?,s.name,?,s.id,true FROM scholar s JOIN scholar_portal p ON p.scholar_id=s.id WHERE p.id=?
                        """)
                                .params(work, position++, portal)
                                .update();
                        jdbc.sql(
                                        "INSERT INTO portal_item(portal_id,achievement_id,visibility) VALUES (?,?,'public')")
                                .params(portal, work)
                                .update();
                    }
                    return work;
                });
    }

    private JsonNode get(String path, int status) throws Exception {
        var response =
                client.send(
                        HttpRequest.newBuilder(URI.create(base + path)).build(),
                        HttpResponse.BodyHandlers.ofString());
        assertThat(response.statusCode()).as(path).isEqualTo(status);
        var body = app.getBean(ObjectMapper.class).readTree(response.body());
        assertThat(body.path("schema_version").asString()).isEqualTo("1.0");
        assertThat(body.path("request_id").asString())
                .isEqualTo(response.headers().firstValue("X-Request-Id").orElseThrow());
        assertThat(response.body())
                .doesNotContain("owner_id", "credential_ref", "private-key", "field_policy");
        return body;
    }

    @Test
    void unclaimedProfileRespectsPolicyAndSourcePermission() throws Exception {
        UUID p = portal("Li");
        JsonNode profile = get(p.toString(), 200);
        assertThat(profile.path("claimed").asBoolean()).isFalse();
        assertThat(profile.path("orcid_display_status").asString()).isEqualTo("missing");
        assertThat(profile.path("research_area_display_status").asString()).isEqualTo("protected");
        assertThat(profile.at("/scholar/name").asString()).isEqualTo("Li");
        assertThat(profile.at("/scholar/research_area").isMissingNode()).isTrue();
        assertThat(profile.at("/scholar/sources").size()).isOne();
        assertThat(profile.path("display_text").isMissingNode()).isTrue();
        UUID owner =
                jdbc.sql(
                                "INSERT INTO user_account(login_name,credential_ref) VALUES ('li_test','sample') RETURNING id")
                        .query(UUID.class)
                        .single();
        jdbc.sql(
                        """
                UPDATE scholar_portal SET owner_id=?,display_text='Hello',field_policy='{"show_research_area":true}' WHERE id=?
                """)
                .params(owner, p)
                .update();
        profile = get(p.toString(), 200);
        assertThat(profile.path("claimed").asBoolean()).isTrue();
        assertThat(profile.path("research_area_display_status").asString()).isEqualTo("public");
        assertThat(profile.toString()).doesNotContain(owner.toString());
        assertThat(profile.at("/scholar/research_area").asString()).isEqualTo("Computing");
        jdbc.sql(
                        "UPDATE profile_source SET display_allowed=false WHERE scholar_id=(SELECT scholar_id FROM scholar_portal WHERE id=?)")
                .param(p)
                .update();
        get(p.toString(), 404);
        get(p + "/achievements", 404);
    }

    @Test
    void personalHidingAndPlatformWithdrawalHaveDifferentScope() throws Exception {
        // T-21、T-23：两名已确认的合著者分别控制自己的展示项。
        UUID first = portal("Chen"), second = portal("Li"), outsider = portal("Li");
        UUID work = publish("paper", 2024, first, second);
        jdbc.sql(
                        "INSERT INTO portal_item(portal_id,achievement_id,visibility) VALUES (?,?,'public')")
                .params(outsider, work)
                .update();
        assertThat(get(outsider.toString(), 200).path("visible_count").asLong()).isZero();
        assertThat(get(first + "/achievements", 200).at("/items/0/authors").size()).isEqualTo(2);
        jdbc.sql("UPDATE portal_item SET visibility='private' WHERE portal_id=?")
                .param(first)
                .update();
        assertThat(get(first + "/achievements", 200).path("total").asLong()).isZero();
        var visible = get(second + "/achievements", 200);
        assertThat(visible.at("/items/0/achievement_id").asString()).isEqualTo(work.toString());
        assertThat(visible.at("/items/0/identifiers/0").asString()).isEqualTo("10.1234/" + work);
        jdbc.sql(
                        "UPDATE scholar SET is_public=false WHERE id=(SELECT scholar_id FROM scholar_portal WHERE id=?)")
                .param(first)
                .update();
        get(first.toString(), 404);
        assertThat(
                        get(second + "/achievements", 200)
                                .at("/items/0/authors/0/scholar_id")
                                .isMissingNode())
                .isTrue();
        tx.executeWithoutResult(
                status -> {
                    identity();
                    jdbc.sql(
                                    "UPDATE achievement SET visibility='private',record_version=record_version+1 WHERE id=?")
                            .param(work)
                            .update();
                });
        assertThat(get(second.toString(), 200).path("visible_count").asLong()).isZero();
        assertThat(get(second + "/achievements", 200).path("items").size()).isZero();
    }

    @Test
    void malformedArrayElementsDoNotDiscardValidLabelsOrWorks() throws Exception {
        UUID p = portal("Chen");
        UUID work = publish("paper", 2025, p);
        tx.executeWithoutResult(
                status -> {
                    identity();
                    jdbc.sql(
                                    "UPDATE contribution SET roles=ARRAY[NULL,'first','',repeat('x',201),'last'] WHERE achievement_id=?")
                            .param(work)
                            .update();
                    jdbc.sql(
                                    "UPDATE achievement SET quality_flags=ARRAY['reviewed',NULL,'',repeat('x',201)], record_version=record_version+1 WHERE id=?")
                            .param(work)
                            .update();
                });
        var page = get(p + "/achievements", 200);
        var roles = page.at("/items/0/authors/0/roles");
        assertThat(roles.size()).isEqualTo(2);
        assertThat(roles.get(0).asString()).isEqualTo("first");
        assertThat(roles.get(1).asString()).isEqualTo("last");
        assertThat(page.at("/items/0/quality_flags").size()).isOne();
        assertThat(page.at("/items/0/quality_flags/0").asString()).isEqualTo("reviewed");
    }

    @Test
    void omitsOverlongInstitutionsAndIdentifiersWithoutTruncatingOrChangingTotals()
            throws Exception {
        UUID p = portal("Li");
        UUID work = publish("paper", 2025, p);
        String boundary = "𠮷".repeat(200);
        for (String name : new String[] {boundary, boundary + "a"}) {
            UUID org =
                    jdbc.sql("INSERT INTO institution(name,is_public) VALUES (?,true) RETURNING id")
                            .param(name)
                            .query(UUID.class)
                            .single();
            jdbc.sql(
                            "INSERT INTO affiliation(scholar_id,institution_id,evidence_ref) SELECT scholar_id,?,'fixture' FROM scholar_portal WHERE id=?")
                    .params(org, p)
                    .update();
            jdbc.sql(
                            "INSERT INTO achievement_institution(achievement_id,institution_id) VALUES (?,?)")
                    .params(work, org)
                    .update();
            jdbc.sql(
                            "INSERT INTO contribution_institution(contribution_id,institution_id) SELECT id,? FROM contribution WHERE achievement_id=?")
                    .params(org, work)
                    .update();
        }
        jdbc.sql("UPDATE paper SET doi='10.1234/'||repeat('x',193) WHERE achievement_id=?")
                .param(work)
                .update();
        var profile = get(p.toString(), 200);
        var page = get(p + "/achievements", 200);
        assertThat(profile.path("visible_count").asLong()).isOne();
        assertThat(page.path("total").asLong()).isOne();
        for (var items :
                new JsonNode[] {
                    profile.at("/scholar/institutions"),
                    page.at("/items/0/institutions"),
                    page.at("/items/0/authors/0/institutions")
                }) {
            assertThat(items.size()).isOne();
            assertThat(items.get(0).path("name").asString()).isEqualTo(boundary);
        }
        assertThat(page.at("/items/0/identifiers").size()).isZero();
    }

    @Test
    void authorLinksRequirePublicVerifiedIdentityAndPreserveRawNames() throws Exception {
        UUID portal = portal("Li");
        UUID work = publish("paper", 2025, portal);
        jdbc.sql("INSERT INTO contribution(achievement_id,raw_name) VALUES (?,'Unverified')")
                .param(work)
                .update();
        UUID institution =
                jdbc.sql(
                                "INSERT INTO institution(name,is_public) VALUES ('University',true) RETURNING id")
                        .query(UUID.class)
                        .single();
        jdbc.sql("INSERT INTO achievement_institution(achievement_id,institution_id) VALUES (?,?)")
                .params(work, institution)
                .update();
        jdbc.sql(
                        "INSERT INTO contribution_institution(contribution_id,institution_id) SELECT id,? FROM contribution WHERE achievement_id=? AND confirmed")
                .params(institution, work)
                .update();
        var page = get(portal + "/achievements", 200);
        assertThat(page.at("/items/0/authors/0/institutions/0/name").asString())
                .isEqualTo("University");
        assertThat(page.at("/items/0/authors/1/raw_name").asString()).isEqualTo("Unverified");
        assertThat(page.at("/items/0/authors/1/position_no").isNull()).isTrue();
        assertThat(page.at("/items/0/authors/1/scholar_id").isMissingNode()).isTrue();
        jdbc.sql("UPDATE institution SET is_public=false WHERE id=?").param(institution).update();
        var redacted = get(portal + "/achievements", 200);
        assertThat(redacted.toString()).doesNotContain("University", institution.toString());
    }

    @Test
    void filtersTypesAndPaginatesWithUnknownYearLast() throws Exception {
        UUID p = portal("Zhang");
        publish("award", null, p);
        publish("paper", 2021, p);
        UUID latest = publish("paper", 2025, p);
        String path = p + "/achievements";
        var page = get(path + "?page_size=1&type=paper", 200);
        assertThat(page.path("total").asLong()).isEqualTo(2);
        assertThat(page.path("has_next").asBoolean()).isTrue();
        assertThat(page.at("/items/0/achievement_id").asString()).isEqualTo(latest.toString());
        var last = get(path + "?page_size=2&page=2&type=paper&type=award", 200);
        assertThat(last.path("total").asLong()).isEqualTo(3);
        assertThat(last.path("has_next").asBoolean()).isFalse();
        assertThat(last.at("/items/0/year").isNull()).isTrue();
        assertThat(get(path + "?page=5", 200).path("total").asLong()).isEqualTo(3);
        for (String bad :
                new String[] {
                    "type=paper&type=paper",
                    "page=0",
                    "page_size=101",
                    "page=1&page=2",
                    "type=bad",
                    "unknown=1"
                }) {
            assertThat(get(path + "?" + bad, 400).path("code").asString())
                    .isEqualTo("INVALID_INPUT");
        }
        get("invalid", 400);
        get(UUID.randomUUID().toString(), 404);
    }

    @Test
    void privateSourcesAreOmittedAndCountsRequireOnePublicSource() throws Exception {
        var p = portal("Test");
        var work = publish("paper", 2025, p);
        var record = source("https://example.invalid/item?contact=reader%40example.invalid");
        jdbc.sql("INSERT INTO achievement_source(achievement_id,record_id) VALUES (?,?)")
                .params(work, record)
                .update();
        var page = get(p + "/achievements", 200);
        assertThat(page.at("/items/0/sources").size()).isOne();
        assertThat(page.toString()).doesNotContain("reader");
        var scholar =
                jdbc.sql("SELECT scholar_id FROM scholar_portal WHERE id=?")
                        .param(p)
                        .query(UUID.class)
                        .single();
        jdbc.sql("UPDATE profile_source SET display_allowed=false WHERE scholar_id=?")
                .param(scholar)
                .update();
        for (String url :
                java.util.List.of(
                        "https://example.invalid/item?token=private",
                        "https://example.invalid/item#reader@example.invalid",
                        "https://example.invalid/reader%40example.invalid")) {
            jdbc.sql(
                            "INSERT INTO profile_source(scholar_id,record_id,display_allowed) VALUES (?,?,true)")
                    .params(scholar, source(url))
                    .update();
        }
        get(p.toString(), 404);
        get(p + "/achievements", 404);
    }

    @Test
    void malformedRequiredNamesCannotBreakSchemaOrPagination() throws Exception {
        var invalid = portal("名".repeat(201));
        get(invalid.toString(), 404);
        get(invalid + "/achievements", 404);
        var p = portal("Test");
        var work = publish("paper", 2025, p);
        jdbc.sql("UPDATE contribution SET raw_name=repeat('x',201) WHERE achievement_id=?")
                .param(work)
                .update();
        assertThat(get(p + "/achievements", 200).path("total").asLong()).isZero();
        assertThat(get(p.toString(), 200).path("visible_count").asLong()).isZero();
        try {
            jdbc.sql(
                            "UPDATE data_source SET config_version=gen_random_uuid()::text,source_name=repeat('x',201) WHERE id=?")
                    .param(origin)
                    .update();
            get(p.toString(), 404);
            get(p + "/achievements", 404);
        } finally {
            jdbc.sql(
                            "UPDATE data_source SET config_version=gen_random_uuid()::text,source_name='fixture' WHERE id=?")
                    .param(origin)
                    .update();
        }
    }

    @Test
    void openAlexFixtureCountsOnceAndOnlySafeSourcesAreReturned() throws Exception {
        var p = portal("Li");
        var sample =
                app.getBean(ObjectMapper.class)
                        .readTree(Path.of("../../tests/fixtures/sources/public.json").toFile())
                        .path("D01");
        String url = sample.path("source_url").asString();
        var work = publishFrom(source(url), "paper", 2025, p);
        for (String unsafe :
                new String[] {
                    url + "&token=private",
                    url + ",private_key",
                    url.replace("api.openalex.org", "example.invalid")
                }) {
            jdbc.sql("INSERT INTO achievement_source(achievement_id,record_id) VALUES (?,?)")
                    .params(work, source(unsafe))
                    .update();
        }
        assertThat(get(p.toString(), 200).path("visible_count").asLong()).isOne();
        var page = get(p + "/achievements?type=paper&page_size=1", 200);
        assertThat(page.path("total").asLong()).isOne();
        assertThat(page.at("/items/0/sources").size()).isOne();
        assertThat(page.at("/items/0/sources/0/source_url").asString()).isEqualTo(url);

        // OpenAlex 作品编号含十位数字，公开链接仍应保留。
        String canonical = sample.at("/raw/id").asString();
        publishFrom(source(canonical), "paper", 2024, p);
        publishFrom(source(canonical + "?token=private"), "paper", 2026, p);
        var second = get(p + "/achievements?page_size=1&page=2", 200);
        assertThat(second.path("total").asLong()).isEqualTo(2);
        assertThat(second.at("/items/0/sources/0/source_url").asString()).isEqualTo(canonical);
    }

    @Test
    void legalDoiSourceUrlsStayVisibleWhileShortPhonePathsAreExcluded() throws Exception {
        var p = portal("Li");
        String doi = "10.1038/s41586-024-01234-5";
        String openAlex =
                "https://api.openalex.org/works/https://doi.org/"
                        + doi
                        + "?select=id,doi,title,publication_year,publication_date";
        publishFrom(source(openAlex), "paper", 2024, p);
        publishFrom(source("https://api.crossref.org/works/" + doi), "paper", 2024, p);
        var resolvers =
                java.util.List.of(
                        "https://doi.org/",
                        "http://doi.org/",
                        "https://dx.doi.org/",
                        "http://dx.doi.org/");
        for (String resolver : resolvers) {
            publishFrom(source(resolver + doi), "paper", 2024, p);
        }

        for (String unsafe :
                new String[] {
                    openAlex + "&token=private",
                    "http://dx.doi.org/" + doi + "?token=private",
                    "https://dx.doi.org.example.invalid/" + doi,
                    "https://example.invalid/10.1038/1234-5678",
                    "https://doi.org/" + doi + "/12345678",
                    "https://api.crossref.org/works/" + doi + "?contact=12345678"
                }) {
            publishFrom(source(unsafe), "paper", 2025, p);
        }

        var profile = get(p.toString(), 200);
        assertThat(profile.path("visible_count").asLong()).isEqualTo(6);
        var page = get(p + "/achievements", 200);
        assertThat(page.path("total").asLong()).isEqualTo(6);
        for (String resolver : resolvers) {
            assertThat(page.toString()).contains(resolver + doi);
        }
        assertThat(page.toString())
                .contains(
                        openAlex, "https://api.crossref.org/works/" + doi, "https://doi.org/" + doi)
                .doesNotContain("1234-5678", "12345678", "token");
    }

    @Test
    void privatePhonePathsAreExcludedBeforeCountingAndPaging() throws Exception {
        var p = portal("Li");
        var safe = publish("paper", 2023, p);
        for (String path :
                new String[] {
                    "13800000000", "+86-138-0000-0000", "tel:010-12345678", "1234-5678", "5551234"
                }) {
            var record = source("https://example.invalid/people/" + path + "/work");
            publishFrom(record, "paper", 2025, p);
            jdbc.sql(
                            "INSERT INTO profile_source(scholar_id,record_id,display_allowed) SELECT scholar_id,?,true FROM scholar_portal WHERE id=?")
                    .params(record, p)
                    .update();
        }
        var profile = get(p.toString(), 200);
        assertThat(profile.at("/scholar/sources").size()).isOne();
        assertThat(profile.path("visible_count").asLong()).isOne();
        var page = get(p + "/achievements?page_size=1", 200);
        assertThat(page.path("total").asLong()).isOne();
        assertThat(page.path("has_next").asBoolean()).isFalse();
        assertThat(page.at("/items/0/achievement_id").asString()).isEqualTo(safe.toString());
    }

    @Test
    void privateBylinesKeepPositionsWithoutPublishingContactDetails() throws Exception {
        var p = portal("Li");
        var work = publish("paper", 2025, p);
        String email = "Chen <reader@example.invalid>";
        String phone = "李 +86 138 0000 0000";
        String shortPhone = "Contact 1234-5678";
        for (String name : new String[] {email, phone, shortPhone}) {
            jdbc.sql("INSERT INTO contribution(achievement_id,raw_name) VALUES (?,?)")
                    .params(work, name)
                    .update();
        }
        var page = get(p + "/achievements", 200);
        assertThat(page.toString()).doesNotContain("reader", "138 0000 0000", "1234-5678");
        var authors = page.at("/items/0/authors");
        assertThat(authors.size()).isEqualTo(4);
        assertThat(authors.at("/0/raw_name").asString()).isEqualTo("Li");
        assertThat(authors.at("/1/raw_name").asString()).isEqualTo("署名已隐藏");
        assertThat(authors.at("/2/raw_name").asString()).isEqualTo("署名已隐藏");
        assertThat(authors.at("/3/raw_name").asString()).isEqualTo("署名已隐藏");
        assertThat(
                        jdbc.sql("SELECT raw_name FROM contribution WHERE achievement_id=?")
                                .param(work)
                                .query(String.class)
                                .list())
                .containsExactlyInAnyOrder("Li", email, phone, shortPhone);
    }

    @Test
    void coauthorPortalLinkRequiresTheSamePublicProfileAsDetail() throws Exception {
        var p = portal("Li");
        var other = portal("Chen");
        publish("paper", 2025, p, other);
        String link = "/items/0/authors/1/portal_id";
        String works = p + "/achievements";
        assertThat(get(works, 200).at(link).asString()).isEqualTo(other.toString());
        jdbc.sql(
                        "UPDATE profile_source SET display_allowed=false WHERE scholar_id=(SELECT scholar_id FROM scholar_portal WHERE id=?)")
                .param(other)
                .update();
        jdbc.sql(
                        "INSERT INTO profile_source(scholar_id,record_id,display_allowed) SELECT scholar_id,?,true FROM scholar_portal WHERE id=?")
                .params(source("https://example.invalid/?token=private"), other)
                .update();
        get(other.toString(), 404);
        assertThat(get(works, 200).at(link).isMissingNode()).isTrue();
        jdbc.sql(
                        "UPDATE profile_source SET display_allowed=true WHERE scholar_id=(SELECT scholar_id FROM scholar_portal WHERE id=?)")
                .param(other)
                .update();
        get(other.toString(), 200);
        assertThat(get(works, 200).at(link).asString()).isEqualTo(other.toString());
        jdbc.sql(
                        "UPDATE scholar SET name=repeat('x',201) WHERE id=(SELECT scholar_id FROM scholar_portal WHERE id=?)")
                .param(other)
                .update();
        get(other.toString(), 404);
        var page = get(works, 200);
        assertThat(page.at(link).isMissingNode()).isTrue();
        assertThat(page.at("/items/0/authors/1/raw_name").asString()).isEqualTo("Chen");
    }

    @Test
    void protectsFreeTextEvenWhenPortalFieldsAreEnabled() throws Exception {
        var p = portal("Li");
        var work = publish("paper", 2025, p);
        jdbc.sql(
                        "UPDATE scholar_portal SET display_text='mail li@example.invalid', field_policy=jsonb_build_object('show_research_area',true) WHERE id=?")
                .param(p)
                .update();
        jdbc.sql(
                        "UPDATE scholar SET research_area='电话 １２３４-５６７８' WHERE id=(SELECT scholar_id FROM scholar_portal WHERE id=?)")
                .param(p)
                .update();
        var org =
                jdbc.sql(
                                "INSERT INTO institution(name,is_public) VALUES ('联系 13800138000',true) RETURNING id")
                        .query(UUID.class)
                        .single();
        jdbc.sql("INSERT INTO achievement_institution VALUES (?,?)").params(work, org).update();
        var profile = get(p.toString(), 200);
        assertThat(profile.path("display_text").isMissingNode()).isTrue();
        assertThat(profile.at("/scholar/research_area").isMissingNode()).isTrue();
        var page = get(p + "/achievements", 200);
        assertThat(page.at("/items/0/institutions/0/name").asString()).isEqualTo("已隐藏");
        assertThat(page.path("total").asLong()).isOne();
    }

    @Test
    void filtersContactsFromIndividualRolesAndFlagsWithoutDroppingSafeLabels() throws Exception {
        var p = portal("Li");
        var work = publish("paper", 2025, p);
        tx.executeWithoutResult(
                status -> {
                    identity();
                    jdbc.sql(
                                    """
                UPDATE contribution SET raw_name='Li 13800138000',
                  roles=ARRAY[['first','li@example.invalid','138 0013 8000'],
                              ['联系 １２３４-５６７８','li＠example.invalid','last']]
                WHERE achievement_id=?
                """)
                            .param(work)
                            .update();
                    jdbc.sql(
                                    """
                UPDATE achievement SET quality_flags=ARRAY['ok','li@example.invalid','12345678'],
                record_version=record_version+1 WHERE id=?
                """)
                            .param(work)
                            .update();
                });
        var page = get(p + "/achievements", 200);
        assertThat(page.path("total").asLong()).isOne();
        var author = page.at("/items/0/authors/0");
        assertThat(author.path("raw_name").asString()).isEqualTo("署名已隐藏");
        assertThat(author.path("roles").size()).isEqualTo(2);
        assertThat(author.at("/roles/0").asString()).isEqualTo("first");
        assertThat(author.at("/roles/1").asString()).isEqualTo("last");
        assertThat(page.at("/items/0/quality_flags").size()).isOne();
        assertThat(page.at("/items/0/quality_flags/0").asString()).isEqualTo("ok");
        assertThat(page.toString())
                .doesNotContain(
                        "li@example.invalid",
                        "li＠example.invalid",
                        "13800138000",
                        "１２３４",
                        "12345678");
    }

    @Test
    void filtersContactLikeIdentifiersButKeepsYearRangeTitles() throws Exception {
        var p = portal("Li");
        var award = publish("award", 2025, p);
        jdbc.sql("UPDATE award SET award_no='reader@example.invalid' WHERE achievement_id=?")
                .param(award)
                .update();
        var paper = publish("paper", 2024, p);
        tx.executeWithoutResult(
                status -> {
                    identity();
                    jdbc.sql(
                                    "UPDATE achievement SET title='Research trends (2015-2024)', record_version=record_version+1 WHERE id=?")
                            .param(paper)
                            .update();
                });

        var page = get(p + "/achievements", 200);
        assertThat(page.path("total").asLong()).isEqualTo(2);
        var items = page.path("items");
        assertThat(items.toString()).doesNotContain("reader@example.invalid");
        assertThat(items.toString()).contains("Research trends (2015-2024)");
        for (JsonNode item : items) {
            if (item.path("achievement_id").asText().equals(award.toString())) {
                assertThat(item.path("identifiers")).isEmpty();
            }
        }
    }

    @Test
    void flattensNestedArraysWithoutLosingValidLabels() throws Exception {
        var p = portal("Test");
        var work = publish("paper", 2025, p);
        tx.executeWithoutResult(
                status -> {
                    identity();
                    jdbc.sql(
                                    "UPDATE contribution SET roles=ARRAY[['first',NULL],['','last']] WHERE achievement_id=?")
                            .param(work)
                            .update();
                    jdbc.sql(
                                    "UPDATE achievement SET quality_flags=ARRAY[['ok',NULL]],record_version=record_version+1 WHERE id=?")
                            .param(work)
                            .update();
                });
        var page = get(p + "/achievements", 200);
        assertThat(page.at("/items/0/authors/0/roles/1").asString()).isEqualTo("last");
        assertThat(page.at("/items/0/quality_flags/0").asString()).isEqualTo("ok");
    }
}
