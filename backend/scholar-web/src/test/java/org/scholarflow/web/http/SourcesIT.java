package org.scholarflow.web.http;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;

import jakarta.servlet.http.Cookie;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;
import org.scholarflow.auth.api.Account;
import org.scholarflow.auth.api.Accounts;
import org.scholarflow.auth.api.SessionGrant;
import org.scholarflow.auth.api.Sessions;
import org.scholarflow.collection.api.TaskLeases;
import org.scholarflow.collection.infrastructure.JdbcTaskLeases;
import org.scholarflow.common.api.AuditTrail;
import org.scholarflow.common.testing.RoleDatabase;
import org.scholarflow.web.WebApplication;
import org.scholarflow.web.security.CsrfTokens;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.SingleConnectionDataSource;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.context.WebApplicationContext;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

@Timeout(90)
class SourcesIT {
    private static final String BASE = "https://localhost:443";
    private static final String ORIGIN = "https://localhost";

    private record ClientSession(Cookie cookie, String csrfToken) {}

    private MockMvc mvc;
    private ObjectMapper mapper;

    @Test
    void managesSourcesVersionsPermissionsAndRevocation(@TempDir Path storage) throws Exception {
        try (var db = new RoleDatabase();
                var app = db.start(WebApplication.class, storage, RoleDatabase.Role.WEB);
                var workerConn = db.openConnection(RoleDatabase.Role.WORKER)) {
            mvc =
                    MockMvcBuilders.webAppContextSetup((WebApplicationContext) app)
                            .alwaysDo(OperationEvidence::capture)
                            .addFilters(app.getBean(ApiFilter.class))
                            .build();
            mapper = app.getBean(ObjectMapper.class);
            var accounts = app.getBean(Accounts.class);
            var sessions = app.getBean(Sessions.class);
            var csrf = app.getBean(CsrfTokens.class);
            var jdbc = app.getBean(JdbcClient.class);

            ClientSession researcher =
                    createAccountSession(
                            jdbc, accounts, sessions, csrf, "researcher_src", "researcher");
            ClientSession collector =
                    createAccountSession(
                            jdbc, accounts, sessions, csrf, "collector_src", "collector");
            ClientSession admin =
                    createAccountSession(jdbc, accounts, sessions, csrf, "admin_src", "admin");

            Map<String, Object> d01 =
                    sourcePayload(
                            "D01 OpenAlex",
                            "https://api.openalex.org/works",
                            "CC0 书目元数据",
                            true,
                            1000,
                            "2026-12-26T00:00:00Z");
            Map<String, Object> d02 =
                    sourcePayload(
                            "D02 DBLP",
                            "文件导入，快照 DOI 10.4230/dblp.xml.2024-11-04",
                            "仅核实该快照的 CC0 书目",
                            false,
                            1500,
                            null);

            // 未登录 401，普通科研人员 403，采集员仅可读不可写
            assertThat(performGet("/api/v1/sources", null).getStatus()).isEqualTo(401);
            assertThat(performGet("/api/v1/sources", researcher).getStatus()).isEqualTo(403);
            assertThat(
                            performWrite(
                                            "POST",
                                            "/api/v1/sources",
                                            researcher,
                                            UUID.randomUUID(),
                                            d01)
                                    .getStatus())
                    .isEqualTo(403);
            assertThat(
                            performWrite(
                                            "POST",
                                            "/api/v1/sources",
                                            collector,
                                            UUID.randomUUID(),
                                            d01)
                                    .getStatus())
                    .isEqualTo(403);

            // 管理员新增 D01（启用）与 D02（文件导入、停用）
            UUID addKey = UUID.randomUUID();
            var createdResp = performWrite("POST", "/api/v1/sources", admin, addKey, d01);
            assertThat(createdResp.getStatus()).isEqualTo(201);
            JsonNode created = readJson(createdResp);
            String sourceId = created.at("/source/source_id").asString();
            assertThat(createdResp.getHeader("Location")).isEqualTo("/api/v1/sources/" + sourceId);
            assertThat(created.at("/source/config_version").asString()).isEqualTo("1");
            assertThat(created.at("/source/enabled").booleanValue()).isTrue();
            assertThat(created.at("/source/verified_at").asString()).isNotBlank();

            var createdD02Resp =
                    performWrite("POST", "/api/v1/sources", admin, UUID.randomUUID(), d02);
            assertThat(createdD02Resp.getStatus()).isEqualTo(201);
            JsonNode createdD02 = readJson(createdD02Resp);
            assertThat(createdD02.at("/source/enabled").booleanValue()).isFalse();
            assertThat(createdD02.get("source").has("verified_at")).isFalse();

            // D02 合规文件导入在填写核验时间后允许启用，支持带时区偏移与小数秒的 RFC 3339 时间
            var d02Enabled =
                    sourcePayload(
                            "D02 DBLP Enabled",
                            "文件导入，快照 DOI 10.4230/dblp.xml.2024-11-04 转换为 CSV 或 JSON Lines",
                            "仅核实该快照的 CC0 书目",
                            true,
                            1000,
                            "2026-12-24T18:00:00.250+08:00");
            var createdD02EnabledResp =
                    performWrite("POST", "/api/v1/sources", admin, UUID.randomUUID(), d02Enabled);
            assertThat(createdD02EnabledResp.getStatus()).isEqualTo(201);
            assertThat(readJson(createdD02EnabledResp).at("/source/enabled").booleanValue())
                    .isTrue();

            // 人工核验来源：D04 启用新增被拒绝；停用登记后换成 https://orcid.org/ 并同时启用仍被拒绝
            assertBadRequest(
                    admin,
                    sourcePayload(
                            "D04 ORCID 公开档案",
                            "人工核验申请人提供的 ORCID iD",
                            "仅审核人按申请查看 Everyone 公开资料，核实本人关系。停用采集。",
                            true,
                            1000,
                            "2026-12-24T10:00:00Z"));
            var d04Draft =
                    sourcePayload(
                            "D04 ORCID 公开档案",
                            "人工核验申请人提供的 ORCID iD",
                            "仅审核人按申请查看 Everyone 公开资料，核实本人关系。停用采集。",
                            false,
                            1000,
                            null);
            var createdD04Resp =
                    performWrite("POST", "/api/v1/sources", admin, UUID.randomUUID(), d04Draft);
            assertThat(createdD04Resp.getStatus()).isEqualTo(201);
            String d04Id = readJson(createdD04Resp).at("/source/source_id").asString();
            var d04SwitchAndEnable =
                    editPayload(
                            "1",
                            "D04 ORCID 公开档案",
                            "https://orcid.org/",
                            "仅审核人按申请查看 Everyone 公开资料，核实本人关系。停用采集。",
                            true,
                            1000,
                            "2026-12-24T10:00:00Z");
            var d04SwitchResp =
                    performWrite(
                            "PUT",
                            "/api/v1/sources/" + d04Id,
                            admin,
                            UUID.randomUUID(),
                            d04SwitchAndEnable);
            assertThat(d04SwitchResp.getStatus()).isEqualTo(400);
            assertThat(readJson(d04SwitchResp).get("code").asString()).isEqualTo("INVALID_INPUT");
            var d04After = readJson(performGet("/api/v1/sources/" + d04Id, admin));
            assertThat(d04After.at("/source/config_version").asString()).isEqualTo("1");
            assertThat(d04After.at("/source/enabled").booleanValue()).isFalse();
            assertThat(
                            jdbc.sql("SELECT count(*) FROM source_config WHERE source_id=?")
                                    .param(UUID.fromString(d04Id))
                                    .query(Long.class)
                                    .single())
                    .isEqualTo(1L);

            // D08 停用登记后：直接启用被拒绝；先在停用状态换成具体主页，再单独启用仍被拒绝
            var d08Draft =
                    sourcePayload(
                            "D08 高校与科研机构公开主页",
                            "人工核验申请人提供的机构主页",
                            "停用，缺少具体网址和站点条款。",
                            false,
                            1000,
                            null);
            var createdD08Resp =
                    performWrite("POST", "/api/v1/sources", admin, UUID.randomUUID(), d08Draft);
            assertThat(createdD08Resp.getStatus()).isEqualTo(201);
            String d08Id = readJson(createdD08Resp).at("/source/source_id").asString();
            var d08EnableAttempt =
                    editPayload(
                            "1",
                            "D08 高校与科研机构公开主页",
                            "人工核验申请人提供的机构主页",
                            "尝试启用人工核验来源",
                            true,
                            1000,
                            "2026-12-24T10:00:00Z");
            var d08EnableResp =
                    performWrite(
                            "PUT",
                            "/api/v1/sources/" + d08Id,
                            admin,
                            UUID.randomUUID(),
                            d08EnableAttempt);
            assertThat(d08EnableResp.getStatus()).isEqualTo(400);
            assertThat(readJson(d08EnableResp).get("code").asString()).isEqualTo("INVALID_INPUT");
            var d08After = readJson(performGet("/api/v1/sources/" + d08Id, admin));
            assertThat(d08After.at("/source/config_version").asString()).isEqualTo("1");
            assertThat(d08After.at("/source/enabled").booleanValue()).isFalse();
            assertThat(
                            jdbc.sql("SELECT count(*) FROM source_config WHERE source_id=?")
                                    .param(UUID.fromString(d08Id))
                                    .query(Long.class)
                                    .single())
                    .isEqualTo(1L);

            var d08UpdateEndpointDisabled =
                    editPayload(
                            "1",
                            "D08 高校与科研机构公开主页",
                            "https://faculty.example.org/",
                            "停用，缺少具体网址和站点条款。",
                            false,
                            1000,
                            null);
            var d08V2Resp =
                    performWrite(
                            "PUT",
                            "/api/v1/sources/" + d08Id,
                            admin,
                            UUID.randomUUID(),
                            d08UpdateEndpointDisabled);
            assertThat(d08V2Resp.getStatus()).isEqualTo(200);
            assertThat(readJson(d08V2Resp).at("/source/config_version").asString()).isEqualTo("2");
            assertThat(readJson(d08V2Resp).at("/source/enabled").booleanValue()).isFalse();

            var d08StepTwoEnable =
                    editPayload(
                            "2",
                            "D08 高校与科研机构公开主页",
                            "https://faculty.example.org/",
                            "停用，缺少具体网址和站点条款。",
                            true,
                            1000,
                            "2026-12-24T10:00:00Z");
            var d08StepTwoResp =
                    performWrite(
                            "PUT",
                            "/api/v1/sources/" + d08Id,
                            admin,
                            UUID.randomUUID(),
                            d08StepTwoEnable);
            assertThat(d08StepTwoResp.getStatus()).isEqualTo(400);
            assertThat(readJson(d08StepTwoResp).get("code").asString()).isEqualTo("INVALID_INPUT");
            var d08AfterStepTwo = readJson(performGet("/api/v1/sources/" + d08Id, admin));
            assertThat(d08AfterStepTwo.at("/source/config_version").asString()).isEqualTo("2");
            assertThat(d08AfterStepTwo.at("/source/enabled").booleanValue()).isFalse();
            assertThat(
                            jdbc.sql("SELECT count(*) FROM source_config WHERE source_id=?")
                                    .param(UUID.fromString(d08Id))
                                    .query(Long.class)
                                    .single())
                    .isEqualTo(2L);

            // 非 D04/D08 编号的人工核验来源，即使后续分步改名、改入口和改许可，仍不得启用
            var customManualResp =
                    performWrite(
                            "POST",
                            "/api/v1/sources",
                            admin,
                            UUID.randomUUID(),
                            sourcePayload(
                                    "Manual-Custom", "人工核验申请人提供的主页", "仅审核人核对", false, 1000, null));
            assertThat(customManualResp.getStatus()).isEqualTo(201);
            String customManualId = readJson(customManualResp).at("/source/source_id").asString();
            var customV2Resp =
                    performWrite(
                            "PUT",
                            "/api/v1/sources/" + customManualId,
                            admin,
                            UUID.randomUUID(),
                            editPayload(
                                    "1",
                                    "Manual-Renamed",
                                    "https://custom.example.org/",
                                    "公开主页",
                                    false,
                                    1000,
                                    null));
            assertThat(customV2Resp.getStatus()).isEqualTo(200);
            var customEnableResp =
                    performWrite(
                            "PUT",
                            "/api/v1/sources/" + customManualId,
                            admin,
                            UUID.randomUUID(),
                            editPayload(
                                    "2",
                                    "Manual-Renamed",
                                    "https://custom.example.org/",
                                    "公开主页",
                                    true,
                                    1000,
                                    "2026-12-24T10:00:00Z"));
            assertThat(customEnableResp.getStatus()).isEqualTo(400);
            var customAfter = readJson(performGet("/api/v1/sources/" + customManualId, admin));
            assertThat(customAfter.at("/source/config_version").asString()).isEqualTo("2");
            assertThat(customAfter.at("/source/enabled").booleanValue()).isFalse();
            assertThat(
                            jdbc.sql("SELECT count(*) FROM source_config WHERE source_id=?")
                                    .param(UUID.fromString(customManualId))
                                    .query(Long.class)
                                    .single())
                    .isEqualTo(2L);

            // 格式错误的入口与占位文本在启用时被拒绝
            assertBadRequest(
                    admin,
                    sourcePayload(
                            "BadSlash",
                            "https:/api.example.org/works",
                            "CC0",
                            true,
                            1000,
                            "2026-12-24T10:00:00Z"));
            assertBadRequest(
                    admin,
                    sourcePayload("BadPending", "待定", "CC0", true, 1000, "2026-12-24T10:00:00Z"));

            // 核验时间必须符合 OpenAPI date-time 格式（要求秒数、T 分隔、时区与有效日历日期）
            for (String badTime :
                    List.of(
                            "2026-12-24T10:00Z",
                            "2026-12-24T10:00:00+0800",
                            "2026-12-24 10:00:00Z",
                            "2026-12-24T10:00:00",
                            "2026-02-30T10:00:00Z")) {
                assertBadRequest(
                        admin,
                        sourcePayload(
                                "BadTime-" + badTime,
                                "https://api.example.org/works",
                                "CC0",
                                true,
                                1000,
                                badTime));
            }

            // 重复名称返回 409
            assertThat(
                            performWrite("POST", "/api/v1/sources", admin, UUID.randomUUID(), d01)
                                    .getStatus())
                    .isEqualTo(409);

            // 参数校验：非法协议、内嵌密钥、启用缺核验时间、间隔不足、未知属性、类型错误
            assertBadRequest(
                    admin,
                    sourcePayload("Bad1", "http://api.example.com", "CC0", false, 1000, null));
            assertBadRequest(
                    admin,
                    sourcePayload("Bad2", "https://u:p@api.example.com", "CC0", false, 1000, null));
            assertBadRequest(
                    admin,
                    sourcePayload(
                            "Bad3",
                            "https://api.example.com?api_key=xyz",
                            "CC0",
                            false,
                            1000,
                            null));
            assertBadRequest(
                    admin,
                    sourcePayload("Bad4", "https://api.example.com", "CC0", true, 1000, null));
            assertBadRequest(
                    admin,
                    sourcePayload("Bad5", "https://api.example.com", "CC0", false, 999, null));
            assertBadRequest(
                    admin,
                    sourcePayload("Bad6", "https://api.example.com", "  ", false, 1000, null));
            var withExtra = new LinkedHashMap<>(d02);
            withExtra.put("source_name", "BadExtra");
            withExtra.put("extra", "nope");
            assertBadRequest(admin, withExtra);
            var badType = new LinkedHashMap<>(d02);
            badType.put("source_name", "BadType");
            badType.put("min_interval_ms", "1000");
            assertBadRequest(admin, badType);
            var nullVerified = new LinkedHashMap<>(d02);
            nullVerified.put("source_name", "BadNull");
            nullVerified.put("verified_at", null);
            assertBadRequest(admin, nullVerified);

            // 采集员可以查询列表、筛选和详情，但不能替换
            var listAll = readJson(performGet("/api/v1/sources?page=1&page_size=1", collector));
            assertThat(listAll.get("total").longValue()).isEqualTo(6);
            assertThat(listAll.get("has_next").booleanValue()).isTrue();
            assertThat(listAll.at("/items/0/source_name").asString()).isEqualTo("D01 OpenAlex");

            var listEnabled = readJson(performGet("/api/v1/sources?enabled=true", collector));
            assertThat(listEnabled.get("total").longValue()).isEqualTo(2);
            assertThat(listEnabled.at("/items/0/source_id").asString()).isEqualTo(sourceId);

            var beyondEnd = readJson(performGet("/api/v1/sources?page=5&page_size=20", collector));
            assertThat(beyondEnd.get("items").size()).isZero();
            assertThat(beyondEnd.get("has_next").booleanValue()).isFalse();

            for (String invalidQuery :
                    List.of(
                            "/api/v1/sources?enabled=yes",
                            "/api/v1/sources?page=0",
                            "/api/v1/sources?page_size=101",
                            "/api/v1/sources?unknown=1",
                            "/api/v1/sources?enabled=true&enabled=false",
                            "/api/v1/sources/not-a-uuid")) {
                assertThat(performGet(invalidQuery, collector).getStatus())
                        .as(invalidQuery)
                        .isEqualTo(400);
            }
            assertThat(performGet("/api/v1/sources/" + UUID.randomUUID(), collector).getStatus())
                    .isEqualTo(404);

            // 模拟历史遗留含凭据地址，getSource 必须隐藏凭据
            UUID legacyId =
                    jdbc.sql(
                                    """
                                    INSERT INTO data_source(source_name, endpoint, license_note, enabled, min_interval_ms, config_version)
                                    VALUES ('Legacy', 'https://u:p@legacy.example.com/works?token=secretValue', 'legacy', false, 1000, '1')
                                    RETURNING id
                                    """)
                            .query(UUID.class)
                            .single();
            var legacy = readJson(performGet("/api/v1/sources/" + legacyId, collector));
            assertThat(legacy.at("/source/endpoint").asString())
                    .isEqualTo("https://legacy.example.com/works?token=***");

            // T-25：基于 D01 v1 创建运行中任务，再由管理员通过 replaceSource 停用（v2）
            var workerDs = new SingleConnectionDataSource(workerConn, true);
            var workerJdbc = JdbcClient.create(workerDs);
            var workerLeases =
                    new JdbcTaskLeases(
                            workerJdbc,
                            new DataSourceTransactionManager(workerDs),
                            new NoOpAudit(),
                            2);
            UUID taskId =
                    jdbc.sql(
                                    """
                                    INSERT INTO collection_task(source_id, name, mode, scope, config_version, request_key, state, scheduled_at)
                                    VALUES (?, 't25-task', 'full', '{"year_from":2024}'::jsonb, '1', ?, 'queued', clock_timestamp()-interval '1 second')
                                    RETURNING id
                                    """)
                            .params(UUID.fromString(sourceId), UUID.randomUUID().toString())
                            .query(UUID.class)
                            .single();
            TaskLeases.Lease lease = workerLeases.claim().orElseThrow();
            assertThat(lease.taskId()).isEqualTo(taskId);
            assertThat(workerLeases.active(lease)).isTrue();

            var revokeBody =
                    editPayload(
                            "1",
                            "D01 OpenAlex",
                            "https://api.openalex.org/works",
                            "许可撤回，暂停采集",
                            false,
                            2000,
                            "2026-12-26T00:00:00Z");
            assertThat(
                            performWrite(
                                            "PUT",
                                            "/api/v1/sources/" + sourceId,
                                            collector,
                                            UUID.randomUUID(),
                                            revokeBody)
                                    .getStatus())
                    .isEqualTo(403);
            UUID replaceKey = UUID.randomUUID();
            var revokedResp =
                    performWrite(
                            "PUT", "/api/v1/sources/" + sourceId, admin, replaceKey, revokeBody);
            assertThat(revokedResp.getStatus()).isEqualTo(200);
            JsonNode revoked = readJson(revokedResp);
            assertThat(revoked.at("/source/config_version").asString()).isEqualTo("2");
            assertThat(revoked.at("/source/enabled").booleanValue()).isFalse();
            assertThat(revoked.at("/source/min_interval_ms").intValue()).isEqualTo(2000);

            // 旧版本冲突 409、不存在来源 404
            assertThat(
                            performWrite(
                                            "PUT",
                                            "/api/v1/sources/" + sourceId,
                                            admin,
                                            UUID.randomUUID(),
                                            revokeBody)
                                    .getStatus())
                    .isEqualTo(409);
            assertThat(
                            performWrite(
                                            "PUT",
                                            "/api/v1/sources/" + UUID.randomUUID(),
                                            admin,
                                            UUID.randomUUID(),
                                            revokeBody)
                                    .getStatus())
                    .isEqualTo(404);

            // 后台续期与活动检查必须立刻停用该任务，记录 SOURCE_NOT_APPROVED
            assertThat(workerLeases.active(lease)).isFalse();
            assertThat(workerLeases.renew(lease)).isFalse();
            assertThat(
                            workerJdbc
                                    .sql("SELECT state FROM collection_task WHERE id=?")
                                    .param(taskId)
                                    .query(String.class)
                                    .single())
                    .isEqualTo("stopped");
            assertThat(
                            workerJdbc
                                    .sql("SELECT error_code FROM task_attempt WHERE task_id=?")
                                    .param(taskId)
                                    .query(String.class)
                                    .single())
                    .isEqualTo("SOURCE_NOT_APPROVED");

            // 幂等重放：addSource 返回最初的 v1，replaceSource 返回最初的 v2，同键异体返回 409
            var reAdd = performWrite("POST", "/api/v1/sources", admin, addKey, d01);
            assertThat(reAdd.getStatus()).isEqualTo(201);
            assertThat(readJson(reAdd).at("/source/config_version").asString()).isEqualTo("1");
            assertThat(readJson(reAdd).at("/source/enabled").booleanValue()).isTrue();

            var reReplace =
                    performWrite(
                            "PUT", "/api/v1/sources/" + sourceId, admin, replaceKey, revokeBody);
            assertThat(reReplace.getStatus()).isEqualTo(200);
            assertThat(readJson(reReplace).at("/source/config_version").asString()).isEqualTo("2");

            assertThat(performWrite("POST", "/api/v1/sources", admin, addKey, d02).getStatus())
                    .isEqualTo(409);

            // 再次替换产生 v3，旧版本 v1 与 v2 在 source_config 中保持不可变
            var reEnable =
                    editPayload(
                            "2",
                            "D01 OpenAlex",
                            "https://api.openalex.org/works",
                            "重新核实 CC0 许可",
                            true,
                            1000,
                            "2026-12-26T08:00:00Z");
            var v3 =
                    readJson(
                            performWrite(
                                    "PUT",
                                    "/api/v1/sources/" + sourceId,
                                    admin,
                                    UUID.randomUUID(),
                                    reEnable));
            assertThat(v3.at("/source/config_version").asString()).isEqualTo("3");
            assertThat(
                            jdbc.sql(
                                            "SELECT config_version FROM source_config WHERE source_id=? ORDER BY config_version")
                                    .param(UUID.fromString(sourceId))
                                    .query(String.class)
                                    .list())
                    .containsExactly("1", "2", "3");
            assertThatThrownBy(
                            () ->
                                    jdbc.sql(
                                                    "UPDATE source_config SET config_version='x' WHERE source_id=?")
                                            .param(UUID.fromString(sourceId))
                                            .update())
                    .isInstanceOf(RuntimeException.class);
            assertThat(
                            jdbc.sql(
                                            "SELECT action FROM audit_log WHERE object_type='data_source' AND object_id=? ORDER BY created_at")
                                    .param(UUID.fromString(sourceId))
                                    .query(String.class)
                                    .list())
                    .containsExactly("source_created", "source_disabled", "source_replaced");
            workerDs.destroy();
        }
    }

    private void assertBadRequest(ClientSession admin, Map<String, Object> payload)
            throws Exception {
        var response = performWrite("POST", "/api/v1/sources", admin, UUID.randomUUID(), payload);
        assertThat(response.getStatus()).as(payload.toString()).isEqualTo(400);
        assertThat(readJson(response).get("code").asString()).isEqualTo("INVALID_INPUT");
    }

    private ClientSession createAccountSession(
            JdbcClient jdbc,
            Accounts accounts,
            Sessions sessions,
            CsrfTokens csrf,
            String loginName,
            String role) {
        Account created = accounts.createResearcher(loginName, "CorrectHorse1!");
        if (!"researcher".equals(role)) {
            jdbc.sql("UPDATE user_account SET roles=ARRAY[?]::text[] WHERE id=?")
                    .params(role, created.id())
                    .update();
        }
        SessionGrant grant = sessions.login(loginName, "CorrectHorse1!", false);
        assertThat(grant.account().roles()).contains(Account.Role.valueOf(role));
        String csrfToken = csrf.issue(CsrfTokens.sessionBinding(grant.token()));
        return new ClientSession(new Cookie(CsrfTokens.SESSION_COOKIE, grant.token()), csrfToken);
    }

    private MockHttpServletResponse performGet(String path, ClientSession session)
            throws Exception {
        MockHttpServletRequestBuilder request = get(BASE + path).secure(true);
        if (session != null) request.cookie(session.cookie());
        return mvc.perform(request).andReturn().getResponse();
    }

    private MockHttpServletResponse performWrite(
            String method, String path, ClientSession session, UUID key, Map<String, Object> body)
            throws Exception {
        String json = mapper.writeValueAsString(body);
        MockHttpServletRequestBuilder request =
                ("PUT".equals(method) ? put(BASE + path) : post(BASE + path))
                        .secure(true)
                        .contentType(MediaType.APPLICATION_JSON)
                        .header("Origin", ORIGIN)
                        .header("X-CSRF-Token", session.csrfToken())
                        .header("Idempotency-Key", key.toString())
                        .cookie(session.cookie())
                        .content(json);
        return mvc.perform(request).andReturn().getResponse();
    }

    private JsonNode readJson(MockHttpServletResponse response) throws Exception {
        assertThat(response.getHeader("X-Schema-Version")).isEqualTo("1.0");
        assertThat(response.getHeader("Cache-Control")).isEqualTo("no-store");
        var node = mapper.readTree(response.getContentAsString());
        assertThat(node.get("request_id").asString()).isEqualTo(response.getHeader("X-Request-Id"));
        return node;
    }

    private static Map<String, Object> sourcePayload(
            String name,
            String endpoint,
            String licenseNote,
            boolean enabled,
            int intervalMs,
            String verifiedAt) {
        Map<String, Object> map = new LinkedHashMap<>();
        map.put("source_name", name);
        map.put("endpoint", endpoint);
        map.put("license_note", licenseNote);
        map.put("enabled", enabled);
        map.put("min_interval_ms", intervalMs);
        if (verifiedAt != null) map.put("verified_at", verifiedAt);
        return map;
    }

    private static Map<String, Object> editPayload(
            String expectedVersion,
            String name,
            String endpoint,
            String licenseNote,
            boolean enabled,
            int intervalMs,
            String verifiedAt) {
        Map<String, Object> map =
                sourcePayload(name, endpoint, licenseNote, enabled, intervalMs, verifiedAt);
        map.put("expected_config_version", expectedVersion);
        return map;
    }

    private static final class NoOpAudit implements AuditTrail {
        @Override
        public void prepareAchievement(Context context) {}

        @Override
        public UUID record(Context context, Action action) {
            return UUID.randomUUID();
        }

        @Override
        public UUID recordChange(Context context, Action action, Change change) {
            return UUID.randomUUID();
        }
    }
}
