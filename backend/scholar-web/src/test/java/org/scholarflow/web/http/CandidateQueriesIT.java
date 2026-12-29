package org.scholarflow.web.http;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;

import jakarta.servlet.http.Cookie;
import java.nio.file.Path;
import java.util.UUID;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.MethodOrderer;
import org.junit.jupiter.api.Order;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.junit.jupiter.api.TestMethodOrder;
import org.junit.jupiter.api.io.TempDir;
import org.scholarflow.auth.api.Accounts;
import org.scholarflow.auth.api.Sessions;
import org.scholarflow.common.testing.RoleDatabase;
import org.scholarflow.web.WebApplication;
import org.scholarflow.web.security.CsrfTokens;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.context.WebApplicationContext;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

@TestInstance(TestInstance.Lifecycle.PER_CLASS)
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
class CandidateQueriesIT {
    private final RoleDatabase db = new RoleDatabase();
    private ConfigurableApplicationContext app;
    private JdbcClient web;
    private MockMvc mvc;
    private Cookie reviewer, admin, researcher;

    @BeforeAll
    void start(@TempDir Path storage) throws Exception {
        app = db.start(WebApplication.class, storage, RoleDatabase.Role.WEB);
        web = app.getBean(JdbcClient.class);
        mvc =
                MockMvcBuilders.webAppContextSetup((WebApplicationContext) app)
                        .alwaysDo(OperationEvidence::capture)
                        .addFilters(app.getBean(ApiFilter.class))
                        .build();
        reviewer = login("reviewer");
        admin = login("admin");
        researcher = login("researcher");
    }

    @AfterAll
    void stop() {
        if (app != null) app.close();
        db.close();
    }

    private Cookie login(String role) {
        String name = role + "_candidate";
        var account = app.getBean(Accounts.class).createResearcher(name, "CorrectHorse1!");
        web.sql("UPDATE user_account SET roles=ARRAY[?]::text[] WHERE id=?")
                .params(role, account.id())
                .update();
        return new Cookie(
                CsrfTokens.SESSION_COOKIE,
                app.getBean(Sessions.class).login(name, "CorrectHorse1!", false).token());
    }

    private JsonNode read(String path, Cookie cookie, int status) throws Exception {
        var request = get("https://localhost:443/api/v1/match-candidates" + path).secure(true);
        if (cookie != null) request.cookie(cookie);
        var response = mvc.perform(request).andReturn().getResponse();
        JsonNode body = app.getBean(ObjectMapper.class).readTree(response.getContentAsByteArray());
        assertThat(response.getStatus()).as("%s %s", path, body).isEqualTo(status);
        assertThat(body.path("request_id").asString())
                .isEqualTo(response.getHeader("X-Request-Id"));
        assertThat(body.toString())
                .doesNotContain("private-marker", "rawRef", "evidenceRef", "licenseNote");
        return body;
    }

    private UUID scholar(String orcid) {
        return web.sql("INSERT INTO scholar(name,orcid) VALUES ('张明',?) RETURNING id")
                .param(orcid)
                .query(UUID.class)
                .single();
    }

    private UUID candidate(UUID left, UUID right, String decision, boolean evidence)
            throws Exception {
        UUID id = UUID.randomUUID();
        String snapshot =
                """
                {"left":{"id":"%s","version":1,"author":{"rawName":"张明","orcid":"0000-0002-1825-0097"},
                  "affiliations":[{"institutionId":"%s","start":"2020-01-01","end":null}]},
                 "right":{"id":"%s","version":1,"author":{"rawName":"张明","orcid":"0000-0001-5109-3700"},
                  "affiliations":[]},"missingLeft":["COAUTHOR"],"missingRight":[],
                 "conflicts":["ORCID"],"rawRef":"private-marker"}
                """
                        .formatted(left, UUID.randomUUID(), right);
        try (var connection = db.openConnection(RoleDatabase.Role.WORKER);
                var statement =
                        connection.prepareStatement(
                                """
                    INSERT INTO match_candidate(id,entity_type,left_id,right_id,feature_scores,score,
                      evidence_level,evidence_ref,algorithm_version,decision,evidence)
                    VALUES (?,'scholar',?,?,'{"name":1,"orcid":0}'::jsonb,0.85,
                      'conflict','private-marker','match-v1',?,?::jsonb)
                    """)) {
            statement.setObject(1, id);
            statement.setObject(2, left);
            statement.setObject(3, right);
            statement.setString(4, "pending");
            statement.setString(5, evidence ? snapshot : null);
            statement.executeUpdate();
        }
        if (!decision.equals("pending")) {
            UUID reviewerId =
                    web.sql("SELECT id FROM user_account WHERE login_name='reviewer_candidate'")
                            .query(UUID.class)
                            .single();
            web.sql("UPDATE match_candidate SET decision=?,reviewer_id=? WHERE id=?")
                    .params(decision, reviewerId, id)
                    .update();
        }
        return id;
    }

    @Test
    @Order(1)
    void rolesPaginationEvidenceAndVersions() throws Exception {
        UUID left = scholar("0000-0002-1825-0097");
        UUID right = scholar("0000-0001-5109-3700");
        UUID other = scholar("0000-0003-1234-5678");
        UUID pending = candidate(left, right, "pending", true);
        UUID rejected = candidate(left, other, "rejected", true);

        read("", null, 401);
        read("/" + pending, null, 401);
        read("", researcher, 403);
        read("/" + pending, researcher, 403);
        read("/" + UUID.randomUUID(), admin, 404);
        for (String invalid :
                new String[] {
                    "?page=0",
                    "?page_size=101",
                    "?decision=other",
                    "?page=1&page=2",
                    "?unexpected=x",
                    "/bad"
                }) read(invalid, reviewer, 400);

        JsonNode page = read("?decision=pending&page_size=1", reviewer, 200);
        assertThat(page.path("total").asInt()).isEqualTo(1);
        assertThat(page.at("/items/0/candidate_id").asString()).isEqualTo(pending.toString());
        assertThat(page.path("has_next").asBoolean()).isFalse();
        assertThat(read("?page_size=1", admin, 200).path("has_next").asBoolean()).isTrue();
        assertThat(read("?page=2&page_size=1", admin, 200).path("items").size()).isOne();
        assertThat(read("?decision=rejected", reviewer, 200).at("/items/0/candidate_id").asString())
                .isEqualTo(rejected.toString());

        web.sql("UPDATE scholar SET version=2 WHERE id=?").param(left).update();
        JsonNode detail = read("/" + pending, reviewer, 200);
        assertThat(detail.at("/left_original/label").asString()).isEqualTo("张明");
        assertThat(detail.at("/right_original/label").asString()).isEqualTo("张明");
        assertThat(detail.at("/left_original/identifiers/0/value").asString())
                .isEqualTo("0000-0002-1825-0097");
        assertThat(detail.at("/right_original/identifiers/0/value").asString())
                .isEqualTo("0000-0001-5109-3700");
        assertThat(detail.at("/left_original/affiliations/0/start").asString())
                .isEqualTo("2020-01-01");
        assertThat(detail.at("/left_original/version").asLong()).isEqualTo(1);
        assertThat(detail.path("left_version").asLong()).isEqualTo(2);
        assertThat(detail.at("/missing_left/0").asString()).isEqualTo("COAUTHOR");
        assertThat(detail.at("/conflicts/0").asString()).isEqualTo("ORCID");
        assertThat(detail.at("/feature_scores/0/feature").asString()).isNotBlank();
    }

    @Test
    @Order(2)
    void historicalCandidateWithoutSnapshotReturnsServiceUnavailable() throws Exception {
        UUID left = scholar("0000-0004-1111-2222");
        UUID right = scholar("0000-0005-3333-4444");
        UUID id = candidate(left, right, "pending", false);
        assertThat(read("/" + id, reviewer, 503).path("code").asString())
                .isEqualTo("SERVICE_UNAVAILABLE");
    }
}
