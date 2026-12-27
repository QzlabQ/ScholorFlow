# Issue #54 候选查询开发检查点

[Issue #54](https://github.com/QzlabQ/ScholorFlow/issues/54) 对应 [MOD-02](MOD-02.md) 的 `candidates` 和 `matchDetail`。本任务预计超过一小时，按项目约定分段请人工确认。每次确认后在下表追加日期、决定与依据；尚未确认的阶段保持待确认状态。

| 日期 | 事项 | 状态 | 人工决定与依据 |
| --- | --- | --- | --- |
| 2026-12-27 | 接口是否扩展为结构化两端原件 | 已确认 | 用户在本次会话明确选择“扩展接口”。因此修改 OpenAPI，保留原有标签并新增两端原件和各端缺项。 |
| 2026-12-27 | 检查点一：接口定义、权限规则、首批正反例 | 已确认 | 用户在本次会话回复“通过”；OpenAPI 和前端类型已更新，同名异人样例及两项反例通过接口检查。运行记录见下文。 |
| 2026-12-27 | 检查点二：数据库查询与 HTTP 实现 | 已确认 | 用户在本次会话回复“通过”；隔离 PostgreSQL 回归测试结果见下文。 |
| 2026-12-27 | 检查点三：完整验证与 PR | 待人工确认 | 相关后端、前端、设计检查及 PR 内容已核对；[PR #204](https://github.com/QzlabQ/ScholorFlow/pull/204) 已建立。待用户确认，不以检查通过代替人工决定。 |

检查点一的权限约定：`candidates` 和 `matchDetail` 只允许审核人或管理员；未登录返回 401，已登录但无权限返回 403，找不到候选返回 404。两端原件取比对时保存的摘要，展示编号、标签、标识、作者、任职及可用来源信息；当前版本另由 `left_version`、`right_version` 返回。响应不得带出私有存储引用、证明正文或令牌。成果及学者同名时，标识、缺项、冲突与分项得分须能使审核人分别判断。

检查点一通过后才开始数据库查询与 HTTP 实现。后续阶段的人工确认须写入本表，不能以检查通过代替人工确认。

检查点一运行记录（2026-12-27）：`python docs/构件设计/接口设计/check.py`、`python scripts/check_design.py`、`npm run api:check` 均通过。真实数据库权限与版本测试须在检查点二实现后运行。

检查点二运行记录（2026-12-27）：Docker Desktop 29.10.2 中启动隔离 PostgreSQL 16.16；`CandidateQueriesIT` 通过，覆盖未登录 401、无权限 403、审核人和管理员查询、非法参数 400、缺失候选 404、按决定筛选及分页、同名异人 ORCID 冲突、快照版本与当前版本分别读取、旧候选缺少快照时返回 503。`CandidateProjectionTest` 通过，核对实际匹配结果快照中的作者、成果、任职、来源与私有字段排除。测试使用本机 JDK 24 编译为 Java 21，并跳过 JDK 21 版本强制检查；正式 JDK 21 环境仍待检查点三复核。

检查点三运行记录（2026-12-27）：分支已更新至当时的 `origin/main`。在纯英文路径的临时副本上，使用 JDK 24、隔离 PostgreSQL 16 和本地依赖仓库运行 `mvn -pl :scholar-web -am verify`，相关后端模块通过；回到更新后的分支，`CandidateProjectionTest` 与 `CandidateQueriesIT` 再次通过。`npm ci` 后运行 `npm run check`，前端 103 项测试、类型检查、代码规范检查和生产构建通过。`python scripts/check_design.py`、`python docs/构件设计/接口设计/check.py` 与 `python docs/构件设计/数据处理与查询/check_examples.py` 通过。

同一临时副本运行全后端 `mvn verify` 时，未修改的 `scholar-worker` 中 `SourceHttpClientTest.keepsRateLimitHeadersWhenResponseBodyBreaks` 失败：预期 `RATE_LIMITED`，实得 `NETWORK`；其余模块报告未见失败。该问题与本次候选查询改动分开记录。由于本机未找到 JDK 21，本地 Maven 检查跳过了 JDK 版本强制规则；正式 Temurin 21 验证以 PR 检查为准。[PR #204](https://github.com/QzlabQ/ScholorFlow/pull/204) 已建立，检查点三的人工决定仍待记录。
