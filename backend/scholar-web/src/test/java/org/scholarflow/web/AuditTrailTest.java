package org.scholarflow.web;

import static org.assertj.core.api.Assertions.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

import jakarta.servlet.Filter;
import jakarta.servlet.http.Cookie;
import java.nio.file.Path;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.api.io.TempDir;
import org.scholarflow.common.api.*;
import org.scholarflow.common.api.AuditTrail.*;
import org.scholarflow.common.testing.RoleDatabase;
import org.scholarflow.web.security.CsrfTokens;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.context.annotation.Profile;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.transaction.IllegalTransactionStateException;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RestController;

@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class AuditTrailTest {
    private final RoleDatabase database = new RoleDatabase();
    private ConfigurableApplicationContext app;
    private JdbcClient jdbc;
    private AuditTrail trail;
    private TransactionTemplate tx;
    private UUID human;
    private UUID source;

    @BeforeAll
    void start(@TempDir Path root) throws Exception {
        app = database.start(WebApplication.class, root, RoleDatabase.Role.WEB);
        jdbc = app.getBean(JdbcClient.class);
        trail = app.getBean(AuditTrail.class);
        tx = new TransactionTemplate(app.getBean(PlatformTransactionManager.class));
        human =
                jdbc.sql(
                                """
                INSERT INTO user_account(login_name,credential_ref,roles)
                VALUES ('audit-test','sample','{reviewer}') RETURNING id
                """)
                        .query(UUID.class)
                        .single();
        UUID origin =
                jdbc.sql(
                                """
                INSERT INTO data_source(source_name,endpoint,license_note,verified_at,enabled)
                VALUES ('fixture','https://example.invalid','sample',now(),true) RETURNING id
                """)
                        .query(UUID.class)
                        .single();
        try (var worker = database.openConnection(RoleDatabase.Role.WORKER);
                var insert =
                        worker.prepareStatement(
                                """
                INSERT INTO source_record(source_id,source_url,collected_at,last_seen_at,license_note,raw_ref,digest)
                VALUES (?,'https://example.invalid',now(),now(),'sample','test',repeat('a',64)) RETURNING id
                """)) {
            insert.setObject(1, origin);
            try (var rows = insert.executeQuery()) {
                assertThat(rows.next()).isTrue();
                source = rows.getObject(1, UUID.class);
            }
        }
    }

    @AfterAll
    void stop() {
        try (database) {
            if (app != null) app.close();
        }
    }

    private Context context(Operator actor) {
        return new Context(
                new RequestContext(UUID.randomUUID(), "1.0", Optional.of(actor)),
                "verified",
                UUID.randomUUID(),
                null,
                "v1");
    }

    @Test
    void linksHistoryToActorRequestAndSources() {
        var context = context(new Operator.Human(human));
        var action = new Action("institution", UUID.randomUUID(), "correct");
        UUID id =
                tx.execute(
                        status -> {
                            trail.recordChange(context, action, new Change(null, 1, Set.of()));
                            return trail.recordChange(
                                    context, action, new Change(1L, 2, Set.of(source)));
                        });
        assertThat(
                        jdbc.sql(
                                        """
                SELECT count(*) FROM audit_log a JOIN update_record u ON a.id=u.audit_id
                JOIN update_source s ON s.update_id=u.id
                WHERE a.id=? AND a.operator_id=? AND a.system_actor IS NULL AND a.request_id=?
                    AND a.object_id=? AND a.object_type='institution' AND a.action='correct'
                    AND a.reason=? AND a.algorithm_version='v1' AND u.from_version=1 AND u.to_version=2
                    AND a.before_ref->>'version'='1' AND a.after_ref->>'version'='2' AND s.record_id=?
                """)
                                .params(
                                        id,
                                        human,
                                        context.request().requestId(),
                                        action.objectId(),
                                        context.reason(),
                                        source)
                                .query(Integer.class)
                                .single())
                .isOne();
    }

    @Test
    void recordsUnversionedActionWithNoSyntheticHistory() {
        var actor = context(new Operator.SystemActor("collector"));
        var action = new Action("data_source", UUID.randomUUID(), "reserve");
        UUID id = tx.execute(status -> trail.record(actor, action));
        assertThat(
                        jdbc.sql(
                                        """
            SELECT count(*) FROM audit_log a LEFT JOIN update_record u ON u.audit_id=a.id
            WHERE a.id=? AND a.operator_id IS NULL AND a.system_actor='collector'
              AND a.before_ref IS NULL AND a.after_ref IS NULL AND u.id IS NULL
            """)
                                .param(id)
                                .query(Integer.class)
                                .single())
                .isOne();
    }

    @Test
    void triggerUsesOnlyCurrentIdentityAndCreatesHistoryOnce() {
        var context = context(new Operator.SystemActor("collector"));
        UUID work =
                tx.execute(
                        status -> {
                            trail.prepareAchievement(context(new Operator.Human(human)));
                            trail.prepareAchievement(context);
                            UUID id =
                                    jdbc.sql(
                                                    """
                    INSERT INTO achievement(type,title,title_normalized,primary_source_id)
                    VALUES ('paper','example','example',?) RETURNING id
                    """)
                                            .param(source)
                                            .query(UUID.class)
                                            .single();
                            jdbc.sql(
                                            "INSERT INTO achievement_source(achievement_id,record_id) VALUES (?,?)")
                                    .params(id, source)
                                    .update();
                            jdbc.sql("INSERT INTO paper(achievement_id) VALUES (?)")
                                    .param(id)
                                    .update();
                            return id;
                        });
        assertThat(
                        jdbc.sql(
                                        """
                SELECT count(*) FROM audit_log a JOIN update_record u ON u.audit_id=a.id
                WHERE a.object_id=? AND a.system_actor='collector' AND a.operator_id IS NULL AND a.request_id=?
                """)
                                .params(work, context.request().requestId())
                                .query(Integer.class)
                                .single())
                .isOne();
        assertThat(
                        jdbc.sql("SELECT coalesce(current_setting('sf.system_actor',true),'')")
                                .query(String.class)
                                .single())
                .isEmpty();
        assertThatThrownBy(
                        () ->
                                tx.execute(
                                        status ->
                                                trail.recordChange(
                                                        context,
                                                        new Action("achievement", work, "insert"),
                                                        new Change(null, 1, Set.of()))))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    @ExtendWith(OutputCaptureExtension.class)
    void auditFailureRollsBackBusinessAndDoesNotLeakPrivateInput(CapturedOutput output) {
        // T-20：不存在的操作人触发审计外键失败，先前写入必须回滚。
        var action = new Action("institution", UUID.randomUUID(), "create");
        var context = context(new Operator.Human(UUID.randomUUID()));
        assertThatThrownBy(
                        () ->
                                tx.executeWithoutResult(
                                        status -> {
                                            jdbc.sql(
                                                            "INSERT INTO institution(id,name) VALUES (?,?)")
                                                    .params(
                                                            action.objectId(),
                                                            "private-proof sample@example.invalid")
                                                    .update();
                                            trail.record(context, action);
                                        }))
                .isInstanceOf(AuditWriteException.class)
                .hasMessage("AUDIT_WRITE_FAILED")
                .hasNoCause();
        assertThat(
                        jdbc.sql("SELECT count(*) FROM institution WHERE id=?")
                                .param(action.objectId())
                                .query(Integer.class)
                                .single())
                .isZero();
        assertThatThrownBy(
                        () ->
                                new Context(
                                        context.request(),
                                        "private-proof sample@example.invalid",
                                        null,
                                        null,
                                        null))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageNotContaining("private-proof");
        assertThat(output.getAll()).doesNotContain("private-proof", "sample@example.invalid");
    }

    @Test
    void rejectsSeparatedContactNumbersInAuditCodes() {
        var request = context(new Operator.Human(human)).request();
        for (String reason :
                Set.of("138-0000-0000", "138.0000.0000", "call_138_0000_0000", "13800000000")) {
            assertThatThrownBy(() -> new Context(request, reason, null, null, null))
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessage("audit code");
        }
    }

    @RestController
    @Profile("mock-api-only")
    record TriggerFixture(Runnable write) {
        @PostMapping("/api/v1/test-achievement")
        void insert() {
            write.run();
        }
    }

    // T-20：让 publish_change 的操作人外键失败，检查真实 JDBC 异常的 HTTP 映射及回滚。
    @Test
    void triggerFailureReturnsAuditProblemAndRollsBackAchievement() throws Exception {
        UUID work = UUID.randomUUID();
        var actor = context(new Operator.Human(UUID.randomUUID()));
        var fixture =
                new TriggerFixture(
                        () ->
                                tx.executeWithoutResult(
                                        status -> {
                                            trail.prepareAchievement(actor);
                                            jdbc.sql(
                                                            """
                    INSERT INTO achievement(id,type,title,title_normalized,primary_source_id)
                    VALUES (?,'paper','example','example',?)
                    """)
                                                    .params(work, source)
                                                    .update();
                                        }));
        var mvc =
                MockMvcBuilders.standaloneSetup(fixture)
                        .setControllerAdvice(app.getBean("apiAdvice"))
                        .addFilters(app.getBean("apiFilter", Filter.class))
                        .build();
        mvc.perform(
                        post("https://localhost:443/api/v1/test-achievement")
                                .secure(true)
                                .header("Origin", "https://localhost")
                                .cookie(new Cookie(CsrfTokens.GUEST_COOKIE, "a".repeat(43)))
                                .header(
                                        "X-CSRF-Token",
                                        app.getBean(CsrfTokens.class)
                                                .issue(CsrfTokens.guestBinding("a".repeat(43))))
                                .header("Idempotency-Key", UUID.randomUUID().toString())
                                .header("X-Request-Id", actor.request().requestId().toString())
                                .contentType("application/json")
                                .content("{}"))
                .andExpect(status().isInternalServerError())
                .andExpect(jsonPath("$.request_id").value(actor.request().requestId().toString()))
                .andExpect(jsonPath("$.code").value("AUDIT_WRITE_FAILED"));
        assertThat(
                        jdbc.sql("SELECT count(*) FROM achievement WHERE id=?")
                                .param(work)
                                .query(Integer.class)
                                .single())
                .isZero();
    }

    @Test
    void missingSourceRollsBackHistoryAndAudit() {
        var context = context(new Operator.SystemActor("collector"));
        var action = new Action("scholar", UUID.randomUUID(), "correct");
        assertThatThrownBy(() -> trail.record(context, action))
                .isInstanceOf(IllegalTransactionStateException.class);
        assertThatThrownBy(
                        () ->
                                tx.execute(
                                        status ->
                                                trail.recordChange(
                                                        context,
                                                        action,
                                                        new Change(
                                                                1L, 2, Set.of(UUID.randomUUID())))))
                .isInstanceOf(AuditWriteException.class);
        assertThat(
                        jdbc.sql("SELECT count(*) FROM audit_log WHERE object_id=?")
                                .param(action.objectId())
                                .query(Integer.class)
                                .single())
                .isZero();
        assertThatThrownBy(() -> new Change(1L, 3, Set.of()))
                .isInstanceOf(IllegalArgumentException.class);
    }
}
