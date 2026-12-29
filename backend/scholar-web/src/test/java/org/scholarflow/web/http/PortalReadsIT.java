package org.scholarflow.web.http;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;

import jakarta.servlet.http.Cookie;
import java.nio.file.Path;
import java.util.UUID;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.junit.jupiter.api.io.TempDir;
import org.scholarflow.auth.api.Accounts;
import org.scholarflow.auth.api.Sessions;
import org.scholarflow.common.testing.RoleDatabase;
import org.scholarflow.web.WebApplication;
import org.scholarflow.web.security.CsrfTokens;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.datasource.SingleConnectionDataSource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.context.WebApplicationContext;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

/** UI-06, T-21 and T-23: portal reads use the current public database scope. */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class PortalReadsIT {
    private static int orcidSuffix = 1000;
    private final RoleDatabase database = new RoleDatabase();
    private ConfigurableApplicationContext app;
    private JdbcClient web;
    private MockMvc mvc;
    private ObjectMapper mapper;
    private Cookie owner;
    private Cookie other;
    private UUID ownerId;
    private UUID otherId;
    private UUID source;

    @BeforeAll
    void start(@TempDir Path storage) throws Exception {
        app = database.start(WebApplication.class, storage, RoleDatabase.Role.WEB);
        web = app.getBean(JdbcClient.class);
        mvc =
                MockMvcBuilders.webAppContextSetup((WebApplicationContext) app)
                        .alwaysDo(OperationEvidence::capture)
                        .addFilters(app.getBean(ApiFilter.class))
                        .build();
        mapper = app.getBean(ObjectMapper.class);
        var first = app.getBean(Accounts.class).createResearcher("portal_owner", "CorrectHorse1!");
        var second = app.getBean(Accounts.class).createResearcher("portal_other", "CorrectHorse1!");
        ownerId = first.id();
        otherId = second.id();
        owner = cookie(first.loginName());
        other = cookie(second.loginName());
        web.sql(
                        "INSERT INTO data_source(source_name,endpoint,license_note,enabled,verified_at) "
                                + "VALUES ('portal_fixture','https://example.org','test',true,now()) RETURNING id")
                .query(UUID.class)
                .single();
        source =
                web.sql("SELECT id FROM data_source WHERE source_name='portal_fixture'")
                        .query(UUID.class)
                        .single();
    }

    @AfterAll
    void stop() {
        if (app != null) app.close();
        database.close();
    }

    private Cookie cookie(String login) {
        return new Cookie(
                CsrfTokens.SESSION_COOKIE,
                app.getBean(Sessions.class).login(login, "CorrectHorse1!", false).token());
    }

    private JsonNode read(MockHttpServletRequestBuilder request, Cookie cookie, int status)
            throws Exception {
        if (cookie != null) request.cookie(cookie);
        var response = mvc.perform(request.secure(true)).andReturn().getResponse();
        assertThat(response.getStatus()).isEqualTo(status);
        var json = mapper.readTree(response.getContentAsByteArray());
        assertThat(json.path("request_id").asString())
                .isEqualTo(response.getHeader("X-Request-Id"));
        assertThat(json.toString()).doesNotContain("private/raw", "private evidence");
        return json;
    }

    private UUID[] portal(boolean withSource) throws Exception {
        UUID scholar =
                web.sql(
                                "INSERT INTO scholar(name,orcid,research_area,is_public) "
                                        + "VALUES ('同名学者',?,'数据科学',true) RETURNING id")
                        .param("0000-0002-1825-" + orcidSuffix++)
                        .query(UUID.class)
                        .single();
        UUID portal =
                web.sql(
                                "INSERT INTO scholar_portal(scholar_id,field_policy) "
                                        + "VALUES (?,'{\"show_orcid\":false,\"show_research_area\":true}'::jsonb) RETURNING id")
                        .param(scholar)
                        .query(UUID.class)
                        .single();
        if (withSource) {
            UUID record = record();
            web.sql(
                            "INSERT INTO profile_source(scholar_id,record_id,display_allowed) VALUES (?,?,true)")
                    .params(scholar, record)
                    .update();
        }
        return new UUID[] {scholar, portal};
    }

    private UUID record() throws Exception {
        return record("https://example.org/work");
    }

    private UUID record(String url) throws Exception {
        try (var connection = database.openConnection(RoleDatabase.Role.WORKER)) {
            connection.setAutoCommit(false);
            var worker = JdbcClient.create(new SingleConnectionDataSource(connection, true));
            UUID id =
                    worker.sql(
                                    "INSERT INTO source_record(source_id,source_url,collected_at,last_seen_at,"
                                            + "license_note,raw_ref,digest) VALUES (?,?,now(),now(),"
                                            + "'test','private/raw',repeat(md5(gen_random_uuid()::text),2)) RETURNING id")
                            .params(source, url)
                            .query(UUID.class)
                            .single();
            connection.commit();
            return id;
        }
    }

    @Test
    void publicPortalRespectsVisibilityAndOwnerPermission() throws Exception {
        UUID[] ids = portal(true);
        String path = "https://localhost:443/api/v1/portals/" + ids[1];
        web.sql("UPDATE scholar_portal SET display_text='   ' WHERE id=?").param(ids[1]).update();
        var publicData = read(get(path), null, 200);
        assertThat(publicData.has("display_text")).isFalse();
        assertThat(publicData.path("scholar").path("name").asString()).isEqualTo("同名学者");
        assertThat(publicData.path("scholar").has("orcid")).isFalse();
        assertThat(publicData.path("orcid_display_status").asString()).isEqualTo("protected");
        assertThat(publicData.path("research_area_display_status").asString()).isEqualTo("public");
        assertThat(publicData.path("scholar").path("research_area").asString()).isEqualTo("数据科学");
        assertThat(publicData.path("scholar").path("sources").size()).isOne();
        web.sql(
                        "UPDATE scholar SET name='name@example.org',research_area='010-12345678' WHERE id=?")
                .param(ids[0])
                .update();
        UUID unsafeSource = record("https://example.org/010-12345678");
        web.sql(
                        "INSERT INTO profile_source(scholar_id,record_id,display_allowed) VALUES (?,?,true)")
                .params(ids[0], unsafeSource)
                .update();
        var sanitized = read(get(path), null, 200);
        assertThat(sanitized.path("scholar").path("name").asString()).isEqualTo("已隐藏");
        assertThat(sanitized.at("/scholar/research_area").isMissingNode()).isTrue();
        assertThat(sanitized.path("scholar").path("sources").size()).isOne();
        read(get(path + "/settings"), null, 401);
        read(get(path + "/settings"), other, 403);
        web.sql("UPDATE scholar_portal SET owner_id=? WHERE id=?").params(ownerId, ids[1]).update();
        assertThat(
                        read(get(path + "/settings"), owner, 200)
                                .path("field_policy")
                                .path("show_orcid")
                                .asBoolean())
                .isFalse();
        read(get(path + "?unknown=1"), null, 400);
        web.sql("UPDATE scholar SET is_public=false WHERE id=?").param(ids[0]).update();
        read(get(path), null, 404);
    }

    @Test
    void absentFieldsAreMissingAndVisibleFieldsArePublic() throws Exception {
        UUID[] ids = portal(true);
        String path = "https://localhost:443/api/v1/portals/" + ids[1];
        web.sql("UPDATE scholar SET orcid=NULL,research_area=NULL WHERE id=?")
                .param(ids[0])
                .update();
        var missing = read(get(path), null, 200);
        assertThat(missing.path("orcid_display_status").asString()).isEqualTo("missing");
        assertThat(missing.path("research_area_display_status").asString()).isEqualTo("missing");
        web.sql("UPDATE scholar SET orcid='0000-0002-1825-9999',research_area='物理' WHERE id=?")
                .param(ids[0])
                .update();
        web.sql(
                        "UPDATE scholar_portal SET field_policy='{"
                                + "\"show_orcid\":true,\"show_research_area\":false}'::jsonb WHERE id=?")
                .param(ids[1])
                .update();
        var visible = read(get(path), null, 200);
        assertThat(visible.path("orcid_display_status").asString()).isEqualTo("public");
        assertThat(visible.path("scholar").path("orcid").asString())
                .isEqualTo("0000-0002-1825-9999");
        assertThat(visible.path("research_area_display_status").asString()).isEqualTo("protected");
        assertThat(visible.path("scholar").has("research_area")).isFalse();
    }

    @Test
    void missingApprovedProfileSourceReturnsExplicitError() throws Exception {
        UUID[] ids = portal(false);
        String path = "https://localhost:443/api/v1/portals/" + ids[1];
        read(get(path), null, 503);
        assertThat(read(get(path + "/achievements"), null, 200).path("total").asInt()).isZero();
        web.sql("UPDATE scholar_portal SET owner_id=? WHERE id=?").params(otherId, ids[1]).update();
        assertThat(read(get(path + "/settings"), other, 200).path("portal_id").asString())
                .isEqualTo(ids[1].toString());
    }

    @Test
    void coauthorsAndVisibilityAreReadFromCurrentDatabase() throws Exception {
        UUID[] first = portal(true);
        UUID[] second = portal(true);
        UUID work;
        try (var connection = database.openConnection(RoleDatabase.Role.WORKER)) {
            connection.setAutoCommit(false);
            var worker = JdbcClient.create(new SingleConnectionDataSource(connection, true));
            worker.sql(
                            "SELECT set_config('sf.request_id',gen_random_uuid()::text,true),"
                                    + "set_config('sf.system_actor','fixture',true),"
                                    + "set_config('sf.reason','fixture',true)")
                    .query((rs, n) -> true)
                    .single();
            UUID record =
                    worker.sql(
                                    "INSERT INTO source_record(source_id,source_url,collected_at,"
                                            + "last_seen_at,license_note,raw_ref,digest) VALUES (?,"
                                            + "'https://example.org/paper',now(),now(),'test','private/raw',"
                                            + "repeat(md5(gen_random_uuid()::text),2)) RETURNING id")
                            .param(source)
                            .query(UUID.class)
                            .single();
            work =
                    worker.sql(
                                    "INSERT INTO achievement(type,title,title_normalized,year,"
                                            + "primary_source_id,review_status,visibility) VALUES ('paper','010-12345678',"
                                            + "'合著论文',2025,?,'reviewed','public') RETURNING id")
                            .param(record)
                            .query(UUID.class)
                            .single();
            worker.sql("INSERT INTO paper(achievement_id) VALUES (?)").param(work).update();
            worker.sql("INSERT INTO achievement_source(achievement_id,record_id) VALUES (?,?)")
                    .params(work, record)
                    .update();
            UUID unsafeRecord =
                    worker.sql(
                                    "INSERT INTO source_record(source_id,source_url,collected_at,last_seen_at,"
                                            + "license_note,raw_ref,digest) VALUES (?,"
                                            + "'https://example.org/010-12345678',now(),now(),'test','private/raw',"
                                            + "repeat(md5(gen_random_uuid()::text),2)) RETURNING id")
                            .param(source)
                            .query(UUID.class)
                            .single();
            worker.sql("INSERT INTO achievement_source(achievement_id,record_id) VALUES (?,?)")
                    .params(work, unsafeRecord)
                    .update();
            worker.sql(
                            "INSERT INTO contribution(achievement_id,raw_name,position_no,scholar_id,confirmed)"
                                    + " VALUES (?,'同名学者',1,?,true),(?,'同名学者',2,?,true)")
                    .params(work, first[0], work, second[0])
                    .update();
            worker.sql(
                            "INSERT INTO contribution(achievement_id,raw_name,position_no,roles,confirmed)"
                                    + " VALUES (?,'010-12345678',NULL,"
                                    + "ARRAY['第一作者','author@example.org','010-12345678'],false)")
                    .param(work)
                    .update();
            connection.commit();
        }
        for (UUID[] ids : new UUID[][] {first, second})
            web.sql(
                            "INSERT INTO portal_item(portal_id,achievement_id,visibility) VALUES (?,?,'public')")
                    .params(ids[1], work)
                    .update();
        String base = "https://localhost:443/api/v1/portals/";
        var firstWorks = read(get(base + first[1] + "/achievements?type=paper"), null, 200);
        assertThat(firstWorks.path("total").asInt()).isOne();
        assertThat(firstWorks.path("items").get(0).path("sources").size()).isOne();
        assertThat(firstWorks.path("items").get(0).path("title").asString()).isEqualTo("已隐藏");
        var unknownByline = firstWorks.path("items").get(0).path("authors").get(2);
        assertThat(unknownByline.has("position_no")).isTrue();
        assertThat(unknownByline.path("position_no").isNull()).isTrue();
        assertThat(unknownByline.path("raw_name").asString()).isEqualTo("署名已隐藏");
        assertThat(unknownByline.path("roles").size()).isOne();
        assertThat(unknownByline.path("roles").get(0).asString()).isEqualTo("第一作者");
        assertThat(firstWorks.toString()).doesNotContain("author@example.org", "010-12345678");
        assertThat(
                        firstWorks
                                .path("items")
                                .get(0)
                                .path("authors")
                                .get(1)
                                .path("portal_id")
                                .asString())
                .isEqualTo(second[1].toString());
        assertThat(
                        read(get(base + second[1] + "/achievements?type=project"), null, 200)
                                .path("total")
                                .asInt())
                .isZero();
        read(get(base + first[1] + "/achievements?type=unknown"), null, 400);
        web.sql(
                        "UPDATE portal_item SET visibility='private',version=version+1 "
                                + "WHERE portal_id=? AND achievement_id=?")
                .params(first[1], work)
                .update();
        assertThat(read(get(base + first[1] + "/achievements"), null, 200).path("total").asInt())
                .isZero();
        assertThat(read(get(base + second[1] + "/achievements"), null, 200).path("total").asInt())
                .isOne();
        try (var connection = database.openConnection(RoleDatabase.Role.WORKER)) {
            connection.setAutoCommit(false);
            var worker = JdbcClient.create(new SingleConnectionDataSource(connection, true));
            worker.sql(
                            "SELECT set_config('sf.request_id',gen_random_uuid()::text,true),"
                                    + "set_config('sf.system_actor','fixture',true),"
                                    + "set_config('sf.reason','withdraw',true)")
                    .query((rs, n) -> true)
                    .single();
            worker.sql(
                            "UPDATE achievement SET visibility='private',record_version=record_version+1 WHERE id=?")
                    .param(work)
                    .update();
            connection.commit();
        }
        assertThat(read(get(base + second[1] + "/achievements"), null, 200).path("total").asInt())
                .isZero();
    }

    @Test
    void projectIdentifierDoesNotExposePhoneNumber() throws Exception {
        UUID[] ids = portal(true);
        UUID sourceRecord = record();
        UUID project;
        try (var connection = database.openConnection(RoleDatabase.Role.WORKER)) {
            connection.setAutoCommit(false);
            var worker = JdbcClient.create(new SingleConnectionDataSource(connection, true));
            worker.sql(
                            "SELECT set_config('sf.request_id',gen_random_uuid()::text,true),"
                                    + "set_config('sf.system_actor','fixture',true),"
                                    + "set_config('sf.reason','fixture',true)")
                    .query((rs, n) -> true)
                    .single();
            project =
                    worker.sql(
                                    "INSERT INTO achievement(type,title,title_normalized,year,primary_source_id,"
                                            + "review_status,visibility) VALUES ('project','项目','项目',2025,?,"
                                            + "'reviewed','public') RETURNING id")
                            .param(sourceRecord)
                            .query(UUID.class)
                            .single();
            worker.sql(
                            "INSERT INTO research_project(achievement_id,funder,approval_no) "
                                    + "VALUES (?,'示例基金','010-12345678')")
                    .param(project)
                    .update();
            worker.sql("INSERT INTO achievement_source(achievement_id,record_id) VALUES (?,?)")
                    .params(project, sourceRecord)
                    .update();
            worker.sql(
                            "INSERT INTO contribution(achievement_id,raw_name,position_no,scholar_id,confirmed) "
                                    + "SELECT ?,s.name,1,s.id,true FROM scholar s WHERE s.id=?")
                    .params(project, ids[0])
                    .update();
            connection.commit();
        }
        web.sql(
                        "INSERT INTO portal_item(portal_id,achievement_id,visibility) VALUES (?,?,'public')")
                .params(ids[1], project)
                .update();
        JsonNode work =
                read(
                                get(
                                        "https://localhost:443/api/v1/portals/"
                                                + ids[1]
                                                + "/achievements"),
                                null,
                                200)
                        .path("items")
                        .get(0);
        assertThat(work.path("identifiers").size()).isZero();
        assertThat(work.toString()).doesNotContain("010-12345678");
    }

    @Test
    void standardDoiIdentifiersRemainPublic() throws Exception {
        UUID[] ids = portal(true);
        String[] dois = {
            "10.1145/3442188.3445922", "10.4230/dblp.xml.2024-11-04", "10.1038/s41586-024-01234-5"
        };
        UUID[] works = new UUID[dois.length];
        UUID[] sourceRecords = new UUID[dois.length];
        for (int i = 0; i < dois.length; i++) sourceRecords[i] = record();
        try (var connection = database.openConnection(RoleDatabase.Role.WORKER)) {
            connection.setAutoCommit(false);
            var worker = JdbcClient.create(new SingleConnectionDataSource(connection, true));
            worker.sql(
                            "SELECT set_config('sf.request_id',gen_random_uuid()::text,true),"
                                    + "set_config('sf.system_actor','fixture',true),"
                                    + "set_config('sf.reason','fixture',true)")
                    .query((rs, n) -> true)
                    .single();
            for (int i = 0; i < dois.length; i++) {
                String doi = dois[i];
                UUID work =
                        worker.sql(
                                        "INSERT INTO achievement(type,title,title_normalized,year,"
                                                + "primary_source_id,review_status,visibility) "
                                                + "VALUES ('paper',?,?,2025,?,'reviewed','public') RETURNING id")
                                .params(doi, doi, sourceRecords[i])
                                .query(UUID.class)
                                .single();
                worker.sql("INSERT INTO paper(achievement_id,doi) VALUES (?,?)")
                        .params(work, doi)
                        .update();
                worker.sql("INSERT INTO achievement_source(achievement_id,record_id) VALUES (?,?)")
                        .params(work, sourceRecords[i])
                        .update();
                worker.sql(
                                "INSERT INTO contribution(achievement_id,raw_name,position_no,scholar_id,confirmed) "
                                        + "SELECT ?,s.name,1,s.id,true FROM scholar s WHERE s.id=?")
                        .params(work, ids[0])
                        .update();
                works[i] = work;
            }
            connection.commit();
        }
        for (UUID work : works)
            web.sql(
                            "INSERT INTO portal_item(portal_id,achievement_id,visibility) "
                                    + "VALUES (?,?,'public')")
                    .params(ids[1], work)
                    .update();
        JsonNode items =
                read(
                                get(
                                        "https://localhost:443/api/v1/portals/"
                                                + ids[1]
                                                + "/achievements"),
                                null,
                                200)
                        .path("items");
        assertThat(items.size()).isEqualTo(dois.length);
        for (String doi : dois)
            assertThat(items.toString()).contains("\"identifiers\":[\"" + doi + "\"]");
    }
}
