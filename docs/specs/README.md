# 模块开发规范

版本 1.2

从要修改的功能进入相应规范，按文中列出的操作名在 [OpenAPI](../构件设计/接口设计/openapi.yaml) 查找 `operationId`。例如，处理翻页时撤回论文的问题，先读 MOD-03 的 T-24，再看它引用的分页规则。涉及整项撤回时，还要核对 MOD-02 的发布操作和 MOD-04 的统计结果。

## 规范与代码对应表

[服务划分](../架构设计/服务划分与通信.md#用例与服务协作)说明各用例的调用方。管理后台按办理事项使用相应模块，登录与授权共用 UC-07。表中已有的 SQL 用于核对设计，业务代码和测试两栏留给实际的实现文件、测试入口及对应提交。

| 规范 | 负责的功能 | 已有设计或验证入口 | 业务代码及提交 | 业务测试 |
| --- | --- | --- | --- | --- |
| [MOD-01 数据清洗](MOD-01.md) | 来源记录转为可比对的资料 | [原件与行明细](../构件设计/数据库设计/sql/01_schema.sql) · `processing_entry` | [PROC-02 / #51](https://github.com/QzlabQ/ScholorFlow/issues/51)：`scholar-processing` 的 `RecordCleaner`、`CleaningService`、`RawRecord`，其余待实现 | `backend/scholar-processing/src/test/java/org/scholarflow/processing/cleaning/` 下的清洗测试；T-02、T-03、T-13 |
| [MOD-02 去重与消歧](MOD-02.md) | 匹配、署名确认、合并与公开审核 | [合并约束](../构件设计/数据库设计/sql/02_rules.sql) · `validate_merge` | [PROC-03 / #52](https://github.com/QzlabQ/ScholorFlow/issues/52) · [PR #177](https://github.com/QzlabQ/ScholorFlow/pull/177) · 在 `scholar-processing` 提供 `RecordMatcher` 和 `MatchingService`。人工决定另行实现 | `backend/scholar-processing/src/test/java/org/scholarflow/processing/matching/` 下的 `WorkMatchingTest` 和 `ScholarMatchingTest` 覆盖 T-02、T-04、T-05、T-06、T-13、T-14、T-28 的候选计算 |
| [MOD-02 正式成果与待核候选](MOD-02.md#批次写入) | 保存成果、署名、分类、原件关联和比对结果 | [成果类型与来源](../构件设计/数据库设计/数据库设计.md#一项成果的保存过程) | [PROC-04 / #53](https://github.com/QzlabQ/ScholorFlow/issues/53) · `scholar-processing` 的 `WorkWriter`、`JdbcWorkWriter`、`JdbcWorkRelations` 和 `JdbcMatchPool` | `scholar-processing` 的 `matching/WorkNumberTest` 与 `scholar-web` 的 `WorkWriterIT` 核对 T-01、T-02、T-04、T-05、T-06、T-13、T-20、T-25、T-26 的写入结果 |
| [MOD-02 成果审核](MOD-02.md#成果审核与公开范围) | 审核队列、批量通过、单项审核和撤回公开 | [人工复核与通知](../构件设计/接口设计/接口设计说明.md#纠错与通知) · [版本和索引待办](../构件设计/数据库设计/sql/02_rules.sql) | [PROC-07 / #56](https://github.com/QzlabQ/ScholorFlow/issues/56) · `scholar-processing` 的 `WorkReviews` 和 `JdbcWorkReviews`，`scholar-web` 的 `WorkReviewsController` 与 `ReviewDecisions` | `scholar-web` 的 `http/WorkReviewsIT` 验证 T-20、T-23、权限、版本冲突与请求重试 |
| [MOD-03 公开检索](MOD-03.md) | 索引同步、查询、详情与分页 | [成果分页](../构件设计/数据库设计/sql/03_query.sql) · `verify_work_page` | [FIND-01 / #58](https://github.com/QzlabQ/ScholorFlow/issues/58) · [PR #173](https://github.com/QzlabQ/ScholorFlow/pull/173) · `scholar-search` 的 `PublicDocuments`、`SearchReader` 和 `SearchWriter` 负责公开文档及检索连接 | `scholar-search` 的 `SearchConnectionTest` 和 `scholar-worker` 的 `PublicIndexIT` 核对 T-11、T-17、T-23 的索引写入、删除和撤回 |
| [MOD-04 统计分析](MOD-04.md) | 年度统计、机构排名与合作网络 | [统计视图](../构件设计/数据库设计/sql/02_rules.sql) · `institution_ranking`、`collaboration` · [公开版本更新时间](../构件设计/数据库设计/sql/06_cache_epoch.sql) | [STAT-01 / #63](https://github.com/QzlabQ/ScholorFlow/issues/63)（[PR #163](https://github.com/QzlabQ/ScholorFlow/pull/163)） · [STAT-02 / #64](https://github.com/QzlabQ/ScholorFlow/issues/64) · `scholar-statistics` 的 `PublicStatisticsService` 和 `PublicRelationStatistics` | `PublicStatisticsServiceTest`、`JdbcStatisticsRepositoryPostgresTest`、`PublicRelationStatisticsTest`、`RelationsIT` |
| [MOD-05 采集与更新](MOD-05.md) | 来源、导入、调度与恢复 | [任务控制](../构件设计/数据库设计/sql/04_contract.sql) · `control_task`、`task_progress` | [COL-08 / #47](https://github.com/QzlabQ/ScholorFlow/issues/47) 文件解析 · [PR #170](https://github.com/QzlabQ/ScholorFlow/pull/170) · `SourceFileReader` | `SourceFileReaderTest` |
| [MOD-05 采集与更新](MOD-05.md) | 来源、导入、调度与恢复 | [任务控制](../构件设计/数据库设计/sql/04_contract.sql) · `control_task`、`task_progress` | [COL-04 / #43](https://github.com/QzlabQ/ScholorFlow/issues/43) · `scholar-collection` 的 `TaskQueries`、`JdbcTaskQueries` 与网站 `TaskQueriesController` | `TaskQueriesIT` 覆盖任务筛选、今日统计、提交快照、批次与行明细、权限和错误脱敏 |
| [MOD-06 门户与认领](MOD-06.md#申请与授权) | 创建和保存认领草稿、查询进度与审核队列 | [申请与草稿版本](../构件设计/数据库设计/sql/04_contract.sql) · [门户认领与审核](../构件设计/接口设计/接口设计说明.md#门户认领与审核) | [PORT-03 / #68](https://github.com/QzlabQ/ScholorFlow/issues/68) · `scholar-portal` 的 `JdbcClaims`、`ClaimQueries` 和 `scholar-web` 的 `ClaimController`、`ClaimWrites` | `scholar-web` 的 `http/ClaimDraftIT` 检查重发、并行编辑、同门户冲突、账号切换和审核材料的可见范围 |
| [会话与权限](会话与权限.md) · [MOD-06](MOD-06.md) | 写入请求去重、回执重放与版本冲突 | [请求重试](../构件设计/接口设计/接口设计说明.md#restful-接口规范) · [回执约束](../构件设计/数据库设计/sql/04_contract.sql) | [DEV-11 / #23](https://github.com/QzlabQ/ScholorFlow/issues/23) · [PR #165](https://github.com/QzlabQ/ScholorFlow/pull/165) · `scholar-web` 的 `WriteReceipts`、`RequestFingerprint` 和 `JdbcReceipts` | `backend/scholar-web/src/test/java/org/scholarflow/web/` 下的 `WriteReceiptsTest` 验证 T-15 的版本竞争和 T-31 的注册重试，`http/ApiTest` 验证 HTTP 409 映射 |
| [MOD-07 纠错与通知](MOD-07.md) | 纠错、申诉、通知与办理记录 | [修订与投递](../构件设计/数据库设计/sql/04_contract.sql) · `revision_guard`、`check_delivery` | [MSG-02 / #73](https://github.com/QzlabQ/ScholorFlow/issues/73) · `scholar-web` 的 `NotificationController`、`ReadNotice` 与 `scholar-notification` 的 `JdbcNotificationRecords` | `scholar-web` 的 `NotificationRecordsIT` 核对本人消息、首次阅读时间、管理员权限及投递历史（T-19、T-20、T-30） |
| [MOD-07 纠错与通知](MOD-07.md) | 外部投递、自动重试和人工重发 | [投递规则](../构件设计/数据库设计/sql/04_contract.sql) · `check_delivery` | [MSG-03 / #74](https://github.com/QzlabQ/ScholorFlow/issues/74) · `NotificationJob`、`JdbcDeliveryQueue`、`NotificationController` 与 `ResendNotice` | `NotificationJobIT`、`NotificationRecordsIT` 核对渠道失败、超时、并发领取和人工重发（T-19、T-30） |
| [会话与权限](会话与权限.md#公开注册与自动登录) | 公开注册、首个会话与注册重试 | [注册和恢复登录](../构件设计/接口设计/调用示例.md#注册和恢复登录) · [账号与凭据](../构件设计/数据库设计/sql/05_accounts.sql) | [AUTH-04 / #37](https://github.com/QzlabQ/ScholorFlow/issues/37) · `SessionController`、`WriteReceipts`、`SessionService`、`JdbcAccountStore` | `scholar-web` 的 `http/RegistrationIT` 核对 T-31、T-35 的权限、防伪、重试、并发与事务回滚 |
| [会话与权限](会话与权限.md) | 会话、账号管理与对象权限 | [账号规则](../构件设计/数据库设计/sql/05_accounts.sql) · [有效会话](../构件设计/数据库设计/sql/04_contract.sql) · `valid_session` | [AUTH-01 / #34](https://github.com/QzlabQ/ScholorFlow/issues/34)：`scholar-auth` 的 `Accounts`、`AccountService`、`JdbcAccountStore` · [AUTH-02 / #35](https://github.com/QzlabQ/ScholorFlow/pull/176) 的 `SessionService`、`ApiFilter`、`CsrfTokens` 和 `SessionController` | `backend/scholar-auth/src/test/java/org/scholarflow/auth/` 下的账号单元与持久化测试；UC-07、T-31、T-36 的账号部分，`scholar-web` 的 `ApiContractTest`、`DependencyTest` 覆盖 T-33、T-35 与数据库不可用 |
| [MOD-05 提交批次](MOD-05.md#提交批次与恢复进度) | 原件核对、批次提交与进度恢复 | [增量范围与批次恢复](../构件设计/数据处理与查询/采集与更新.md#增量范围与批次恢复) · [正式成果写入](MOD-02.md) | [COL-09 / #48](https://github.com/QzlabQ/ScholorFlow/issues/48) · `scholar-collection` 的 `BatchCommits`、`BatchOriginals` 和 `JdbcBatchCommits` | `scholar-collection` 的 `BatchOriginalsTest` 与 `scholar-worker` 的 `BatchCommitsIT` 验证 T-01、T-03、T-11、T-20、T-25 |
| [MOD-05 后台任务调度](MOD-05.md#后台任务调度) | 领取、续期、停止与过期接手 | [调度规则](../构件设计/数据处理与查询/采集与更新.md#采集任务与来源限制) | [COL-05 / #44](https://github.com/QzlabQ/ScholorFlow/issues/44) · [PR #172](https://github.com/QzlabQ/ScholorFlow/pull/172) · `scholar-collection` 的 `JdbcTaskLeases` 和 `scholar-worker` 的 `CollectionJob` | `backend/scholar-worker/src/test/java/org/scholarflow/worker/jobs/` 下的 `TaskLeasesIT` 和 `CollectionJobTest`，覆盖 T-20、T-25 的调度部分 |
| [MOD-05 外部请求与重试](MOD-05.md#外部请求限流与失败重试) | 同源访问间隔、HTTP 超时与失败接手 | [访问限制](../构件设计/数据处理与查询/采集与更新.md#采集任务与来源限制) | [COL-06 / #45](https://github.com/QzlabQ/ScholorFlow/issues/45) · `scholar-collection` 的 `SourceRequests`、`SourceHttpClient` 和 `JdbcTaskLeases` | `backend/scholar-worker/src/test/java/org/scholarflow/worker/jobs/` 下的 `TaskLeasesIT`、`RetryAfterTest`、`SourceHttpClientTest` 和 `CollectionJobTest`，覆盖 T-09、T-10 的调度部分 |
| [MOD-05 来源管理与许可版本](MOD-05.md#任务与批次) | 来源登记、详情、配置替换、停用与版本留存 | [来源登记](../开发约定/来源登记.json) · [配置版本](../构件设计/数据库设计/sql/04_contract.sql) | [COL-01 / #40](https://github.com/QzlabQ/ScholorFlow/issues/40) · `scholar-collection` 的 `Sources`、`SourceRules`、`JdbcSources` 和 `scholar-web` 的 `SourcesController` | `backend/scholar-collection/src/test/java/org/scholarflow/collection/domain/SourceRulesTest.java` 与 `backend/scholar-web/src/test/java/org/scholarflow/web/http/SourcesIT.java`，覆盖 `sources`、`addSource`、`getSource`、`replaceSource` 与 T-25 许可撤回 |

跨模块测试可使用[模拟资料](../开发约定/数据来源、测试数据与账号.md#数据集规模与用途)。[DATA-02 / #29](https://github.com/QzlabQ/Platform-for-Sharing-Academic-Achievements/issues/29) 提供[生成脚本](../../scripts/data/generate.py)和[场景测试](../../scripts/data/test_generate.py)。[DATA-03 / #30](https://github.com/QzlabQ/Platform-for-Sharing-Academic-Achievements/issues/30) 为同一脚本增加性能集和独立异常样本，提供[校验脚本](../../scripts/data/validate.py)和[校验测试](../../scripts/data/test_validate.py)。[DATA-05 / #32](https://github.com/QzlabQ/ScholorFlow/issues/32) 提供[导入准备脚本](../../scripts/data/import_preparation.py)和[准备测试](../../scripts/data/test_import_preparation.py)，用于筛选获准 DBLP 书目并分别生成模拟项目、专利和奖励文件。样本检查只验证输入和预期，不计入上表的业务测试。

[DATA-06 / #33](https://github.com/QzlabQ/ScholorFlow/issues/33) 的[本机导入入口](../../scripts/data/seed.py)调用[数据库写入](../../scripts/data/seed_db.py)和[初始索引同步](../../scripts/data/seed_index.py)。[离线检查](../../scripts/data/test_seed.py)与 `tests/integration/test_seed.py` 覆盖三套模拟资料、预置账号、门户认领、重复导入和失败恢复。

[PROC-01 / #50](https://github.com/QzlabQ/ScholorFlow/issues/50) 已在 `backend/scholar-processing` 的 `org.scholarflow.processing.api` 包提供批次、规范记录、匹配候选与处理结果，以及四类成果示例。公开类型测试位于 `backend/scholar-processing/src/test/java/org/scholarflow/processing/api/`；具体清洗和匹配业务仍按 MOD-01、MOD-02 继续实现。
[PROC-02 / #51](https://github.com/QzlabQ/ScholorFlow/issues/51) 已在 `backend/scholar-processing` 的 `org.scholarflow.processing.cleaning` 包提供逐行清洗服务，支持题名、日期、标识号、署名和机构的规范化，区分接收、拒绝、重复和暂存结果，并覆盖 T-02、T-03、T-13。
[PROC-08 / #57](https://github.com/QzlabQ/ScholorFlow/issues/57) 使用 `scholar-processing` 的显式入口 `AnnotationPredictionExport` 运行 `CleaningService` 和 `MatchingService`，常规测试 `AnnotationPredictionTest` 核对推荐等级映射；`scripts/data/match_quality.py` 核对归档标注、冻结配置并计算调参集与留出集指标。手算与归档数据检查位于 `scripts/data/test_match_quality.py`；评测结果保存在本地 `.local/quality/`。
[DEV-13 / #25](https://github.com/QzlabQ/ScholorFlow/issues/25) 为各模块提供前端接口类型。`frontend/scripts/api-types.ts` 从 [OpenAPI](../构件设计/接口设计/openapi.yaml) 生成 `frontend/src/api/generated/schema.ts`。`frontend/scripts/api-types.test.ts` 检查生成文件过期、可选项、文件传输和组合条件。[工作流测试](../../scripts/test_workflows.py)核对 `.github/workflows/ci.yml` 的前端检查入口。

[DEV-14 / #26](https://github.com/QzlabQ/ScholorFlow/issues/26) 为各模块提供[前端请求客户端](../开发约定/技术栈与开发环境.md#react-前端)和[本地 HTTPS 联调](../开发约定/本地开发环境与配置管理.md#前端-https-联调)。`frontend/src/api/` 下的 `client.ts`、`response.ts` 和 `mock.ts` 处理请求、响应校验与模拟数据。`frontend/scripts/` 下的 `dev-server.ts` 配置代理，`api-responses.ts` 根据 OpenAPI 生成校验函数。同目录的单元测试和 `frontend/src/routes/ApiPreview.test.tsx` 验证防伪、重复提交、取消后重试、响应结构和错误提示，覆盖[注册与会话](验收场景.md#注册与会话)中 T-31 至 T-36 的部分前端行为。

`frontend/scripts/dev-server.test.ts` 和 `backend/scholar-web/src/test/java/org/scholarflow/web/http/LocalProxyTest.java` 核对 T-35 的来源与防伪校验。网站在 `application-local.yml` 中启用本机代理转发。`scripts/test_workflows.py` 检查 `scripts/build-images.sh` 的发布归档含有构建所需的接口定义和检索映射。

[DEV-05 / #17](https://github.com/QzlabQ/Platform-for-Sharing-Academic-Achievements/issues/17) 提供[本地迁移命令](../../scripts/migrate.py)。迁移文件位于 `backend/db/migration/`，可通过[命令测试](../../scripts/test_migrate.py)和[数据库迁移验证](../测试与验证指南.md#数据库迁移验证)复查账号权限、升级和重复启动。

COL-08 的实现和测试分别位于 `backend/scholar-collection/src/main/java/org/scholarflow/collection/infrastructure/` 和 `backend/scholar-collection/src/test/java/org/scholarflow/collection/infrastructure/`。测试使用 D02、D05、D06、D07 模拟文件，核对 T-03 的单行拒绝和 T-01、T-26 的输入保留。原件复用、修订审核和批次提交由后续任务验证。

在 `backend/scholar-statistics/src/test/java/org/scholarflow/statistics/` 下可以找到年度覆盖、并列名次和合作次数的测试（T-12、T-27）。网站的 `RelationsController` 提供机构榜与合作网络，`backend/scholar-web/src/test/java/org/scholarflow/web/http/RelationsIT.java` 用两个来源收录的同一篇论文，核对同名作者、发表后换校和论文撤回对结果的影响（T-27、T-28）。缓存由 STAT-03 实现。

[DEV-12 / #24](https://github.com/QzlabQ/ScholorFlow/issues/24) 的[后端检查](../测试与验证指南.md#后端检查与报告)包含 T-20 事务回滚（`backend/scholar-web/src/test/java/org/scholarflow/web/TransactionIT.java`）、T-22 [并发验证](../构件设计/数据库设计/tests/concurrency.py)和 MOD-03 检索测试（`tests/integration/test_local_search.py`）。[覆盖率测试](../../scripts/test_backend_coverage.py)核对各模块的最低要求与报告缺失时的处理。

[DATA-04 / #31](https://github.com/QzlabQ/ScholorFlow/issues/31) 为 [MOD-02](MOD-02.md) 提供模拟配对样本。复核说明见 `tests/fixtures/annotations/README.md`。[生成脚本](../../scripts/data/annotation_samples.py)准备成果与学者各 200 对，[标注工具](../../scripts/data/annotations.py)保存双人判断及复议依据，按对象分开调参集和留出集。[流程测试](../../scripts/data/test_annotations.py)核对 T-02、T-04、T-28 相关输入及分组隔离。

人工标注保存在 `tests/fixtures/annotations/reviewed/`，共 400 对，包含 800 条独立判断和 66 对复议结果。`final/tuning.jsonl` 含 280 对，规则和阈值确定后再用 `final/holdout.jsonl` 的 120 对进行评估。`final/manifest.json` 记录各组数量及文件摘要。每条判断中的 `file` 以 `reviewed/` 为起点，`line` 指向原表中的行号。首轮缺少表号的 324 对沿用 `original` 和 `independent` 区分原表与独立补标表。

## 共同约定

- [SRS](../需求/SRS.md) 规定用例和权限，[批次数据类型](../构件设计/数据处理与查询/清洗与匹配.md#批次数据类型)定义清洗和比对程序交换的内容。[验收场景](验收场景.md)按 T 编号记录输入与预期结果。请求与响应按 OpenAPI 声明的类型、必填项、可空性和枚举校验。数据库约束按 [SQL 初始化顺序](../构件设计/数据库设计/README.md#初始化)核对。设计相互冲突时列出具体差异，交负责人确认受影响的行为。
- 受保护操作先检查身份和对象权限。重复提交、请求防伪和版本检查见[接口规范](../构件设计/接口设计/接口设计说明.md#restful-接口规范)。操作记录随正式变更一起提交，保留操作人或后台身份、动作、时间、对象与请求编号、变更前后的内容或受限引用及原因。批处理和算法还需记录批次与规则版本。
- 开始生成业务代码前，确认对应规范已纳入版本管理。给 Agent 提供当前模块、相关类型、允许修改的文件及验收场景。来源正文、附件和日志只作输入数据。预计超过一小时的工作，在确认接口和首批正反例后暂停，取得人工确认再继续。涉及归属、授权或覆盖已有资料的决定由人复核。调整匹配权重、阈值或重试策略时，记录配置版本、调整依据及需要复验的场景。

## 验证与评审

验收时，MOD-01 至 MOD-04 中至少三个模块的业务代码行覆盖率需分别达到 80%。日常合并采用更严格的[分模块覆盖率要求](../测试与验证指南.md#分模块覆盖率)，逐项检查所有已实现模块。

开发者在对应模块的测试中注明相关的验收场景，按[业务与接口测试](../测试与验证指南.md#业务与接口测试)检查已实现的操作。涉及用户连续操作的功能还需核对[浏览器流程](../测试与验证指南.md#浏览器端到端测试)。检索与基础统计按[性能测量条件](../测试与验证指南.md#查询性能与资料质量)分别记录，清洗和匹配模块按同一节的资料质量要求核对固定样本与独立标注样本。

[评审记录](评审记录.md)按规范版本保存。为减少并行 PR 冲突，日常功能 PR 只需在正文中注明对应的 Issue、模块规范、代码路径、测试入口、验收场景和检查结果；对应表在阶段末或批量整理时统一更新。
