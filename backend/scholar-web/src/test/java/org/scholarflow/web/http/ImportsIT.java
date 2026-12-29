package org.scholarflow.web.http;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.multipart;

import jakarta.servlet.http.Cookie;
import java.io.ByteArrayInputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Optional;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;
import org.scholarflow.auth.api.Accounts;
import org.scholarflow.auth.api.Sessions;
import org.scholarflow.collection.api.ImportFiles;
import org.scholarflow.common.api.Operator;
import org.scholarflow.common.api.RequestContext;
import org.scholarflow.common.testing.RoleDatabase;
import org.scholarflow.web.WebApplication;
import org.scholarflow.web.security.CsrfTokens;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.datasource.SingleConnectionDataSource;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.context.WebApplicationContext;
import tools.jackson.databind.ObjectMapper;

@Timeout(120)
class ImportsIT {
    private static final String BASE = "https://localhost:443";

    @Test
    void uploadReplaySourceOwnershipAndOriginalAccess(@TempDir Path storage) throws Exception {
        try (var db = new RoleDatabase();
                var app = db.start(WebApplication.class, storage, RoleDatabase.Role.WEB);
                var workerConnection = db.openConnection(RoleDatabase.Role.WORKER)) {
            MockMvc mvc =
                    MockMvcBuilders.webAppContextSetup((WebApplicationContext) app)
                            .alwaysDo(OperationEvidence::capture)
                            .addFilters(app.getBean(ApiFilter.class))
                            .build();
            ObjectMapper mapper = app.getBean(ObjectMapper.class);
            JdbcClient jdbc = app.getBean(JdbcClient.class);
            UUID source =
                    jdbc.sql(
                                    """
                    INSERT INTO data_source(source_name, endpoint, license_note, verified_at, enabled, min_interval_ms)
                    VALUES ('Import Source A', 'https://example.org/source-a', 'CC0', now(), true, 1000)
                    RETURNING id
                    """)
                            .query(UUID.class)
                            .single();
            UUID otherSource =
                    jdbc.sql(
                                    """
                    INSERT INTO data_source(source_name, endpoint, license_note, verified_at, enabled, min_interval_ms)
                    VALUES ('Import Source B', 'https://example.org/source-b', 'CC0', now(), true, 1000)
                    RETURNING id
                    """)
                            .query(UUID.class)
                            .single();

            Client collector =
                    client(
                            jdbc,
                            app.getBean(Accounts.class),
                            app.getBean(Sessions.class),
                            app.getBean(CsrfTokens.class),
                            "import_collector",
                            "collector");
            Client other =
                    client(
                            jdbc,
                            app.getBean(Accounts.class),
                            app.getBean(Sessions.class),
                            app.getBean(CsrfTokens.class),
                            "other_collector",
                            "collector");
            Client reviewer =
                    client(
                            jdbc,
                            app.getBean(Accounts.class),
                            app.getBean(Sessions.class),
                            app.getBean(CsrfTokens.class),
                            "import_reviewer",
                            "reviewer");
            Client admin =
                    client(
                            jdbc,
                            app.getBean(Accounts.class),
                            app.getBean(Sessions.class),
                            app.getBean(CsrfTokens.class),
                            "import_admin",
                            "admin");

            UUID key = UUID.randomUUID();
            byte[] content = "id,title\n1,论文\n".getBytes(StandardCharsets.UTF_8);
            MockHttpServletResponse created =
                    upload(mvc, source, collector, key, "works.csv", content);
            assertThat(created.getStatus()).isEqualTo(201);
            var receipt = mapper.readTree(created.getContentAsString());
            UUID importId = UUID.fromString(receipt.get("import_id").asString());
            assertThat(receipt.get("size_bytes").longValue()).isEqualTo(content.length);
            assertThat(created.getContentAsString())
                    .doesNotContain("raw_ref", "bucket", "credential");
            assertThat(created.getHeader("Location"))
                    .isEqualTo("/api/v1/sources/" + source + "/imports/" + importId);
            assertThat(upload(mvc, source, collector, key, "works.csv", content).getStatus())
                    .isEqualTo(201);
            assertThat(
                            jdbc.sql("SELECT count(*) FROM source_import WHERE source_id=?")
                                    .param(source)
                                    .query(Long.class)
                                    .single())
                    .isEqualTo(1L);
            assertThat(storedObjectCount(storage)).isEqualTo(1);
            var transactions =
                    new TransactionTemplate(app.getBean(PlatformTransactionManager.class));
            transactions.execute(
                    status -> {
                        try {
                            app.getBean(ImportFiles.class)
                                    .save(
                                            new RequestContext(
                                                    UUID.randomUUID(),
                                                    "1.0",
                                                    Optional.of(
                                                            new Operator.Human(
                                                                    collector.accountId()))),
                                            source,
                                            collector.accountId(),
                                            "csv",
                                            content.length,
                                            new ByteArrayInputStream(content));
                        } catch (java.io.IOException failure) {
                            throw new IllegalStateException(failure);
                        }
                        status.setRollbackOnly();
                        return null;
                    });
            assertThat(storedObjectCount(storage)).isEqualTo(1);
            assertThat(
                            jdbc.sql("SELECT count(*) FROM source_import WHERE source_id=?")
                                    .param(source)
                                    .query(Long.class)
                                    .single())
                    .isEqualTo(1L);
            assertThat(
                            upload(
                                            mvc,
                                            source,
                                            collector,
                                            key,
                                            "works.csv",
                                            "id,title\n2,different".getBytes())
                                    .getStatus())
                    .isEqualTo(409);

            String ownPath = "/api/v1/sources/" + source + "/imports/" + importId;
            assertThat(
                            mvc.perform(get(BASE + ownPath).secure(true).cookie(collector.cookie()))
                                    .andReturn()
                                    .getResponse()
                                    .getStatus())
                    .isEqualTo(200);
            assertThat(
                            mvc.perform(get(BASE + ownPath).secure(true).cookie(other.cookie()))
                                    .andReturn()
                                    .getResponse()
                                    .getStatus())
                    .isEqualTo(403);
            assertThat(
                            mvc.perform(
                                            get(BASE
                                                            + "/api/v1/sources/"
                                                            + otherSource
                                                            + "/imports/"
                                                            + importId)
                                                    .secure(true)
                                                    .cookie(collector.cookie()))
                                    .andReturn()
                                    .getResponse()
                                    .getStatus())
                    .isEqualTo(404);
            assertThat(
                            mvc.perform(get(BASE + ownPath).secure(true).cookie(admin.cookie()))
                                    .andReturn()
                                    .getResponse()
                                    .getStatus())
                    .isEqualTo(200);

            var worker = JdbcClient.create(new SingleConnectionDataSource(workerConnection, true));
            UUID recordId =
                    worker.sql(
                                    """
                    INSERT INTO source_record(source_id, source_record_id, source_url, collected_at,
                                              last_seen_at, license_note, raw_ref, digest)
                    VALUES (?, 'v1', 'https://user:pass@example.org/work?token=secret', now(), now(),
                            'CC0 at collection', 'source/private-ref', ?)
                    RETURNING id
                    """)
                            .params(source, "a".repeat(64))
                            .query(UUID.class)
                            .single();
            String originalPath = "/api/v1/source-records/" + recordId;
            var original =
                    mvc.perform(get(BASE + originalPath).secure(true).cookie(reviewer.cookie()))
                            .andReturn()
                            .getResponse();
            assertThat(original.getStatus()).isEqualTo(200);
            assertThat(original.getContentAsString())
                    .contains("\"record_id\":\"" + recordId + "\"")
                    .contains("\"digest\":\"" + "a".repeat(64) + "\"")
                    .doesNotContain("private-ref", "user:pass", "token=secret");
            assertThat(
                            mvc.perform(
                                            get(BASE + originalPath)
                                                    .secure(true)
                                                    .cookie(collector.cookie()))
                                    .andReturn()
                                    .getResponse()
                                    .getStatus())
                    .isEqualTo(200);
            jdbc.sql("UPDATE data_source SET enabled=false, config_version='2' WHERE id=?")
                    .param(source)
                    .update();
            assertThat(
                            mvc.perform(
                                            get(BASE + originalPath)
                                                    .secure(true)
                                                    .cookie(reviewer.cookie()))
                                    .andReturn()
                                    .getResponse()
                                    .getStatus())
                    .isEqualTo(403);
            assertThat(
                            mvc.perform(
                                            get(BASE + originalPath)
                                                    .secure(true)
                                                    .cookie(admin.cookie()))
                                    .andReturn()
                                    .getResponse()
                                    .getStatus())
                    .isEqualTo(200);
            assertThat(
                            upload(mvc, source, collector, UUID.randomUUID(), "works.csv", content)
                                    .getStatus())
                    .isEqualTo(409);
        }
    }

    private static MockHttpServletResponse upload(
            MockMvc mvc, UUID source, Client client, UUID key, String name, byte[] content)
            throws Exception {
        return mvc.perform(
                        multipart(BASE + "/api/v1/sources/" + source + "/imports")
                                .file(new MockMultipartFile("file", name, "text/csv", content))
                                .secure(true)
                                .header("Origin", "https://localhost")
                                .header("X-CSRF-Token", client.csrf())
                                .header("Idempotency-Key", key.toString())
                                .cookie(client.cookie()))
                .andReturn()
                .getResponse();
    }

    private static Client client(
            JdbcClient jdbc,
            Accounts accounts,
            Sessions sessions,
            CsrfTokens csrf,
            String name,
            String role) {
        var account = accounts.createResearcher(name, "CorrectHorse1!");
        jdbc.sql("UPDATE user_account SET roles=ARRAY[?]::text[] WHERE id=?")
                .params(role, account.id())
                .update();
        var grant = sessions.login(name, "CorrectHorse1!", false);
        return new Client(
                account.id(),
                new Cookie(CsrfTokens.SESSION_COOKIE, grant.token()),
                csrf.issue(CsrfTokens.sessionBinding(grant.token())));
    }

    private static long storedObjectCount(Path storage) throws java.io.IOException {
        try (var files = Files.list(storage.resolve("source"))) {
            return files.count();
        }
    }

    private record Client(UUID accountId, Cookie cookie, String csrf) {}
}
