package org.scholarflow.web.http;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;

import jakarta.servlet.http.Cookie;
import java.nio.file.Path;
import java.util.UUID;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.io.TempDir;
import org.scholarflow.auth.api.Accounts;
import org.scholarflow.auth.api.Sessions;
import org.scholarflow.common.testing.RoleDatabase;
import org.scholarflow.web.WebApplication;
import org.scholarflow.web.security.CsrfTokens;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.datasource.SingleConnectionDataSource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.context.WebApplicationContext;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

/** PORT-05 / UC-06: owner settings, managed items, receipts and public scope on PostgreSQL. */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class PortalManagementIT {
    private final RoleDatabase database = new RoleDatabase();
    private ConfigurableApplicationContext app;
    private JdbcClient jdbc;
    private MockMvc mvc;
    private ObjectMapper mapper;
    private User owner;
    private User other;

    private record User(UUID id, Cookie cookie, String csrf) {}

    @BeforeAll
    void start(@TempDir Path storage) throws Exception {
        app = database.start(WebApplication.class, storage, RoleDatabase.Role.WEB);
        jdbc = app.getBean(JdbcClient.class);
        mapper = app.getBean(ObjectMapper.class);
        mvc =
                MockMvcBuilders.webAppContextSetup((WebApplicationContext) app)
                        .alwaysDo(OperationEvidence::capture)
                        .addFilters(app.getBean(ApiFilter.class))
                        .build();
    }

    @BeforeEach
    void users() throws Exception {
        owner = user();
        other = user();
    }

    @AfterAll
    void stop() {
        if (app != null) app.close();
        database.close();
    }

    private User user() throws Exception {
        String name = "portal_" + UUID.randomUUID().toString().substring(0, 8);
        var account = app.getBean(Accounts.class).createResearcher(name, "CorrectHorse1!");
        String token = app.getBean(Sessions.class).login(name, "CorrectHorse1!", false).token();
        var cookie = new Cookie(CsrfTokens.SESSION_COOKIE, token);
        String csrf =
                read(get("https://localhost:443/api/v1/sessions/csrf").cookie(cookie), 200)
                        .path("csrf_token")
                        .asString();
        return new User(account.id(), cookie, csrf);
    }

    private JsonNode read(MockHttpServletRequestBuilder builder, int status) throws Exception {
        var response = mvc.perform(builder.secure(true)).andReturn().getResponse();
        assertThat(response.getStatus()).isEqualTo(status);
        JsonNode json = mapper.readTree(response.getContentAsByteArray());
        assertThat(json.path("request_id").asString())
                .isEqualTo(response.getHeader("X-Request-Id"));
        return json;
    }

    private JsonNode write(
            User actor, MockHttpServletRequestBuilder builder, UUID key, String body, int status)
            throws Exception {
        return read(
                builder.cookie(actor.cookie())
                        .header("Origin", "https://localhost")
                        .header("X-CSRF-Token", actor.csrf())
                        .header("Idempotency-Key", key.toString())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(body),
                status);
    }

    private UUID[] portal(User actor) {
        UUID scholar =
                jdbc.sql("INSERT INTO scholar(name,is_public) VALUES ('管理测试',true) RETURNING id")
                        .query(UUID.class)
                        .single();
        UUID portal =
                jdbc.sql(
                                "INSERT INTO scholar_portal(scholar_id,owner_id) VALUES (?,?) RETURNING id")
                        .params(scholar, actor.id())
                        .query(UUID.class)
                        .single();
        return new UUID[] {scholar, portal};
    }

    private UUID work(UUID scholar, boolean confirmed) throws Exception {
        UUID source =
                jdbc.sql(
                                "INSERT INTO data_source(source_name,endpoint,license_note,enabled,verified_at) "
                                        + "VALUES (?, 'https://example.org','test',true,now()) RETURNING id")
                        .param("portal_" + UUID.randomUUID().toString().replaceAll("[0-9-]", "x"))
                        .query(UUID.class)
                        .single();
        UUID record;
        try (var connection = database.openConnection(RoleDatabase.Role.WORKER)) {
            connection.setAutoCommit(false);
            var worker = JdbcClient.create(new SingleConnectionDataSource(connection, true));
            record =
                    worker.sql(
                                    "INSERT INTO source_record(source_id,source_url,collected_at,last_seen_at,"
                                            + "license_note,raw_ref,digest) VALUES (?, 'https://example.org/work',now(),now(),"
                                            + "'test','private/raw',repeat(md5(gen_random_uuid()::text),2)) RETURNING id")
                            .param(source)
                            .query(UUID.class)
                            .single();
            connection.commit();
        }
        jdbc.sql(
                        "INSERT INTO profile_source(scholar_id,record_id,display_allowed) VALUES (?,?,true) "
                                + "ON CONFLICT DO NOTHING")
                .params(scholar, record)
                .update();
        UUID work;
        try (var connection = database.openConnection(RoleDatabase.Role.WORKER)) {
            connection.setAutoCommit(false);
            var worker = JdbcClient.create(new SingleConnectionDataSource(connection, true));
            worker.sql(
                            "SELECT set_config('sf.request_id',gen_random_uuid()::text,true),"
                                    + "set_config('sf.system_actor','fixture',true),set_config('sf.reason','fixture',true)")
                    .query((rs, n) -> true)
                    .single();
            work =
                    worker.sql(
                                    "INSERT INTO achievement(type,title,title_normalized,year,primary_source_id,"
                                            + "review_status,visibility) VALUES ('paper',? ,?,2025,?,'reviewed','public') RETURNING id")
                            .params(
                                    "测试成果 " + UUID.randomUUID(),
                                    "测试成果 " + UUID.randomUUID(),
                                    record)
                            .query(UUID.class)
                            .single();
            worker.sql("INSERT INTO paper(achievement_id) VALUES (?)").param(work).update();
            worker.sql("INSERT INTO achievement_source(achievement_id,record_id) VALUES (?,?)")
                    .params(work, record)
                    .update();
            if (confirmed) {
                worker.sql(
                                "INSERT INTO contribution(achievement_id,raw_name,position_no,scholar_id,confirmed) "
                                        + "VALUES (?,'管理测试',1,?,true)")
                        .params(work, scholar)
                        .update();
            } else {
                worker.sql(
                                "INSERT INTO contribution(achievement_id,raw_name,position_no,confirmed) "
                                        + "VALUES (?,'管理测试',1,false)")
                        .param(work)
                        .update();
            }
            connection.commit();
        }
        return work;
    }

    @Test
    void settingsEnforceOwnerVersionAndReplay() throws Exception {
        UUID[] ids = portal(owner);
        String path = "https://localhost:443/api/v1/portals/" + ids[1] + "/settings";
        JsonNode initial = read(get(path).cookie(owner.cookie()), 200);
        assertThat(initial.at("/field_policy/show_orcid").asBoolean()).isFalse();
        assertThat(initial.at("/field_policy/show_research_area").asBoolean()).isFalse();
        long version = initial.path("version").asLong();
        String body =
                "{\"expected_version\":"
                        + version
                        + ",\"field_policy\":{"
                        + "\"show_orcid\":true,\"show_research_area\":false},\"display_text\":\"简介\"}";
        UUID key = UUID.randomUUID();
        read(get(path).cookie(other.cookie()), 403);
        write(other, patch(path), UUID.randomUUID(), body, 403);
        JsonNode saved = write(owner, patch(path), key, body, 200);
        assertThat(saved.path("version").asLong()).isEqualTo(version + 1);
        assertThat(saved.at("/field_policy/show_orcid").asBoolean()).isTrue();
        assertThat(
                        jdbc.sql("SELECT result_ref FROM request_receipt WHERE request_key=?")
                                .param(key)
                                .query(String.class)
                                .single())
                .doesNotContain("简介");
        assertThat(write(owner, patch(path), key, body, 200).path("version").asLong())
                .isEqualTo(version + 1);
        assertThat(
                        jdbc.sql("SELECT version FROM scholar_portal WHERE id=?")
                                .param(ids[1])
                                .query(Long.class)
                                .single())
                .isEqualTo(version + 1);
        write(owner, patch(path), UUID.randomUUID(), body, 409);
    }

    @Test
    void itemsRequireConfirmedWorkAndHideOnlyThisPortal() throws Exception {
        UUID[] first = portal(owner);
        UUID[] second = portal(other);
        UUID work = work(first[0], true);
        UUID unconfirmed = work(first[0], false);
        try (var connection = database.openConnection(RoleDatabase.Role.WORKER)) {
            var worker = JdbcClient.create(new SingleConnectionDataSource(connection, true));
            worker.sql(
                            "INSERT INTO contribution(achievement_id,raw_name,position_no,scholar_id,confirmed) "
                                    + "VALUES (?,'共同作者',2,?,true)")
                    .params(work, second[0])
                    .update();
        }
        UUID record =
                jdbc.sql("SELECT primary_source_id FROM achievement WHERE id=?")
                        .param(work)
                        .query(UUID.class)
                        .single();
        jdbc.sql(
                        "INSERT INTO profile_source(scholar_id,record_id,display_allowed) VALUES (?,?,true)")
                .params(second[0], record)
                .update();
        String root = "https://localhost:443/api/v1/portals/";
        String path = root + first[1] + "/items/" + work;
        String add = "{\"expected_version\":0,\"visibility\":\"public\",\"display_text\":\"说明\"}";
        write(owner, put(path), UUID.randomUUID(), add, 200);
        write(other, put(root + second[1] + "/items/" + work), UUID.randomUUID(), add, 200);
        String items = root + first[1] + "/items";
        assertThat(read(get(items), 401).has("items")).isFalse();
        assertThat(read(get(items).cookie(other.cookie()), 403).has("items")).isFalse();
        assertThat(
                        read(get(root + first[1] + "/items").cookie(owner.cookie()), 200)
                                .path("total")
                                .asInt())
                .isEqualTo(1);
        assertThat(read(get(root + first[1] + "/achievements"), 200).path("total").asInt())
                .isEqualTo(1);
        String hidden = "{\"expected_version\":1,\"visibility\":\"private\",\"display_text\":\"\"}";
        UUID hideKey = UUID.randomUUID();
        JsonNode savedHidden = write(owner, put(path), hideKey, hidden, 200);
        assertThat(write(owner, put(path), hideKey, hidden, 200).path("item"))
                .isEqualTo(savedHidden.path("item"));
        write(owner, put(path), hideKey, add, 409);
        assertThat(read(get(root + first[1] + "/achievements"), 200).path("total").asInt())
                .isZero();
        assertThat(read(get(root + second[1] + "/achievements"), 200).path("total").asInt())
                .isEqualTo(1);
        assertThat(
                        read(get(root + first[1] + "/items").cookie(owner.cookie()), 200)
                                .path("total")
                                .asInt())
                .isEqualTo(1);
        assertThat(
                        jdbc.sql("SELECT visibility FROM achievement WHERE id=?")
                                .param(work)
                                .query(String.class)
                                .single())
                .isEqualTo("public");
        write(owner, put(root + second[1] + "/items/" + work), UUID.randomUUID(), add, 403);
        write(owner, put(root + first[1] + "/items/" + unconfirmed), UUID.randomUUID(), add, 403);
        write(owner, put(path), UUID.randomUUID(), hidden, 409);
        try (var connection = database.openConnection(RoleDatabase.Role.WORKER)) {
            connection.setAutoCommit(false);
            var worker = JdbcClient.create(new SingleConnectionDataSource(connection, true));
            worker.sql(
                            "SELECT set_config('sf.request_id',gen_random_uuid()::text,true),"
                                    + "set_config('sf.system_actor','fixture',true),set_config('sf.reason','withdraw',true)")
                    .query((rs, n) -> true)
                    .single();
            worker.sql(
                            "UPDATE achievement SET visibility='private',record_version=record_version+1 WHERE id=?")
                    .param(work)
                    .update();
            connection.commit();
        }
        assertThat(read(get(root + second[1] + "/achievements"), 200).path("total").asInt())
                .isZero();
        assertThat(
                        read(get(root + second[1] + "/items").cookie(other.cookie()), 200)
                                .path("total")
                                .asInt())
                .isZero();
    }
}
