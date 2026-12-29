# 第一阶段本地验收记录

[REL-05 / #114](https://github.com/QzlabQ/ScholorFlow/issues/114) 的验收对象是主分支上的同一份代码。2026 年 12 月 29 日首次核查使用 [90797ab50265e2fd939ed79bf0c7e539e20180bc](https://github.com/QzlabQ/ScholorFlow/commit/90797ab50265e2fd939ed79bf0c7e539e20180bc)。这次构建生成了可校验的部署包，但完整回归和依赖检查都报告了问题，第一阶段仍待复测。

## 任务和复核记录

[项目看板](https://github.com/users/QzlabQ/projects/2)上有 112 项已完成记录。其中 #2、#4 至 #7 是导入时创建的测试单。其余 107 项正式任务包括 #8 至 #113 和后来增加的 #149。核查时，#114 的五项直接前置任务 #11、#105、#107、#109、#113 均已关闭，仓库中其余开放任务为 #115 至 #137，属于采购及后续阶段。

#8 至 #11 是开发版本、看板、任务导入和领取规则的准备工作。项目成员于 12 月 29 日确认，这四项已经其他成员线下复核。其余 103 项逐一核对了关闭任务的 PR、合并目标和审核提交。共查到 104 条关联记录，每份 PR 的最后一次提交都有作者以外的成员批准。其中 #113 对应 [#256](https://github.com/QzlabQ/ScholorFlow/pull/256) 和 [#257](https://github.com/QzlabQ/ScholorFlow/pull/257)。

## 主分支首次验证

| 核查内容 | 实际结果 |
| --- | --- |
| [常规检查](https://github.com/QzlabQ/ScholorFlow/actions/runs/52501731842)和[构建](https://github.com/QzlabQ/ScholorFlow/actions/runs/52501731893) | 两次运行均成功。构建报告列出的设计、敏感信息、前端、后端、浏览器和迁移兼容性检查均通过。 |
| [接口与模块覆盖率](https://github.com/QzlabQ/ScholorFlow/actions/runs/52501731842/job/162425077215) | `operations.md` 记录 74/74 个接口的正反例通过，响应码均符合定义。构建的 `coverage.md` 统计了 543 项 JUnit 测试，清洗、比对、检索和统计的行覆盖率依次为 88.30%、100%、95.33% 和 92.45%，其余设定了最低覆盖率的模块也全部达标。 |
| [完整回归](https://github.com/QzlabQ/ScholorFlow/actions/runs/52505116842) | 迁移兼容性测试读取不到父提交，后续步骤未执行。浏览器任务中 Chromium 桌面版和 Firefox 通过，WebKit 的注册与登录失败，移动 Chromium 的注册、登录和认领超时。 |
| [依赖检查](https://github.com/QzlabQ/ScholorFlow/actions/runs/52505122620) | npm 报告为 0 项。OSV 在 Bouncy Castle 1.83 和 Tomcat 11.0.27 上分别报告 6 项和 1 项通告。 |
| 本地发布包 | 下载同一次构建的 `release-images` 和 `release-manifest`，核对镜像归档摘要后执行 `scripts/release.py package` 和 `verify`。包内含前端、网站、后台、迁移和 PostgreSQL 五份镜像的归档，以及 V001 至 V009 迁移。校验返回同一提交和运行编号 52501731893。 |
| 发布与恢复 | `scripts/release.py mock` 的 11 个场景通过。在独立 PostgreSQL 16.16 和 Elasticsearch 7.10.2 容器中执行 `scripts/rehearse_recovery.py --search`，备份前公开 2 项，撤回后剩 1 项。恢复早期备份时先隔离 2 项记录，重新执行撤回和账号停用后，公开视图和重建后的检索入口只保留 1 项，旧会话失效。 |

本次镜像归档的 SHA-256 为 `dc1c04a9b9cc9693f37424dd1939cdf644acf136dbc9c274040bdd70d1f4b86e`。在本机打出的发布包摘要为 `73c4a7bf6b4ad4b240d81001955537652bb3e972cca5abd6ae050271a7a9c191`。这两个摘要只对应上表的首次构建。

## 万条数据预演

用 `90797ab` 构建的网站程序连接隔离的 PostgreSQL 16.16 和 Elasticsearch 7.10.2。数据集版本为 `1.0.0/epoch-12`。10,001 份来源记录去重后有 10,000 项公开成果，其中论文 7,000 项，专利和项目各 1,200 项，奖励 600 项。数据库、检索索引、公开查询和统计接口的总数相同，按每页 20 项抽查前两页，未发现重复项。

按 [T-18](验收场景.md#检索与统计) 使用 10 位虚拟用户，每轮预热 30 秒，再分别请求检索和统计各 200 次。下表的 P95 表示每 100 次请求中约有 95 次能在所列时间内完成，预热请求单独计数。

| 轮次 | 检索 P95（毫秒） | 统计 P95（毫秒） | 正式请求失败数 |
| --- | ---: | ---: | ---: |
| 第一轮 | 584.03 | 262.62 | 0 / 400 |
| 第二轮 | 502.45 | 7.81 | 0 / 400 |
| 第三轮 | 586.36 | 13.87 | 0 / 400 |

三轮都在检索 2 秒、统计 3 秒的目标以内。测试机同时在执行其他检查，首轮统计耗时明显高于随后两轮。这里保留三轮实测值，供本地排查时参考。汇总和每轮的原始记录在 `.local/test-runs/performance/20261229T121759Z-720a1ecf/`。

## 按场景查找测试证据

核查时按[验收场景](验收场景.md)中的输入和预期结果逐项查看测试。下表列出定位测试的入口，具体结果要和该次执行的报告一起看。浏览器模拟响应只验证页面操作，涉及正式写入、权限或并发时还要查相应的数据库测试。

| 场景 | 核对内容 | 测试入口 |
| --- | --- | --- |
| T-01、03、09、10、11、20、25、26 | 不合格资料如何处理，采集限流和中断后能否从已保存的位置继续，旧进程能否重复写入 | `CleaningServiceTest`、`RetryAfterTest`、`CollectionRunnerIT`、`BatchCommitsIT`、`TaskLeasesIT`、`IndexSyncIT` |
| T-02、04、05、06、13、14、17、28 | 比对 DOI、ORCID、发号机构和临界分数，复查合并、驳回和撤销后的正式资料 | `WorkNumberTest`、`WorkMatchingTest`、`ScholarMatchingTest`、`MatchDecisionsIT` |
| T-07、08、16、24、29 | 多条件筛选、编号排序、旧查询翻页和撤回后各入口是否仍显示原成果 | `PublicSearchIT`、`PublicDetailsIT`、`PublicIndexIT`、`withdrawal.spec.ts` |
| T-12、18、27 | 空年份与未知年份的区别、合作计数及万条数据查询耗时 | `JdbcStatisticsRepositoryPostgresTest`、`PublicRelationStatisticsTest`、[性能脚本](../../scripts/performance.py) |
| T-15、21、22、23 | 同时审批或撤回时的授权结果，共同作者能否独立调整各自门户 | `ClaimSubmissionIT`、`WorkReviewsIT`、`PortalManagementIT`、`claims.spec.ts` |
| T-19、30 | 纠错回执、补交材料、投递重试和越权读取 | `CorrectionsIT`、`NotificationRecordsIT`、`NotificationJobIT`、`corrections.spec.ts` |
| T-31 至 T-36 | 注册冲突、会话时限、多设备退出、账号停用、防伪检查与资料版本冲突 | `RegistrationIT`、`SessionServiceTest`、`AdminAccountsIT`、`ProfileIT`、`auth.spec.ts` |

## 在修复分支上复测

完整回归需要读取父提交才能判断迁移是否影响回退，因此让回归任务拉取完整历史，并按 `scripts/data/requirements.txt` 安装数据测试依赖。Windows 上另有一项测试会恢复整个进程的环境变量，导致 Git 无法读取值为空的配置。现在只为该测试提供独立的环境字典。开启真实恢复测试和 Gitleaks 后，148 项脚本测试、65 项数据测试全部通过。

依赖版本调整后，从 Maven 重新生成清单，用与工作流相同的 OSV Scanner 2.8.1 检查 81 个 Maven 依赖和 315 个 npm 依赖。清单中 Bouncy Castle 为 1.85，Tomcat 的核心、表达式和 WebSocket 组件均为 11.0.29。此次扫描未返回通告。

在手机宽度下，原有的固定最小宽度会使点击落在其他控件上。调整导航、表单和检索结果的排列后，重新用移动 Chromium 操作注册、登录和认领。WebKit 已保存会话，但拦截请求时还没有提供 Cookie 请求头，因此模拟服务在这种情况下读取浏览器对当前网址可用的 Cookie，并检查会话值和安全属性。实际登录接口仍由服务端检查。另一次复测发现，取消合并、停用账号或停止任务后，WebKit 有时无法把焦点交还给打开弹窗的按钮。这些按钮现在会在打开弹窗前取得焦点。

前端单元测试在与浏览器并行运行时中断，单独执行后 32 个文件中的 347 项全部通过，行覆盖率为 87.79%，分支覆盖率为 81.12%。四种浏览器分两组执行，防止将同一项重复计数。

| 浏览器 | 常规页面，共 8 项 | 固定统计样本 E2E-08 |
| --- | --- | --- |
| Chromium、Firefox、移动 Chromium | 各通过 8 项 | 各通过 1 项 |
| WebKit | 7 项首次通过。认领页最后一次刷新触及 30 秒超时，按原时限单独复跑 WebKit 时 8 项全部通过 | 通过 1 项 |

常规运行时有 4 项标记为跳过，分别是每个浏览器的统计样本。设置 `VITE_API_MOCK=success` 后单独执行这 4 项。以上结果覆盖 `frontend/tests/e2e` 中的 36 种浏览器与用例组合。需要连接专用数据库的 `frontend/tests/real` 另按[跨模块联调](../测试与验证指南.md#跨模块联调)核查，不能从页面模拟结果推断其通过情况。

首次在本机单独运行后端集成检查时，网站测试找不到部分已编译的内部类。通过 Maven 清理生成目录后串行复测，类加载错误没有再出现。另有一项存储权限测试原先只在 Linux 和 macOS 执行。Windows 现在会对临时对象及其父目录设置拒绝访问权限，验证查询和删除时均收到拒绝访问的错误，再恢复权限并读回原文件。测试仍按原标准检查所有用例是否执行。

本地运行 `python scripts/dev_env.py test all` 的 23 个步骤全部通过。最终的 JUnit 报告有 543 项通过，失败、错误和跳过均为 0。接口正反例覆盖 74/74，所有规定了行覆盖率下限的模块均达标。清洗、比对、检索和统计分别为 88.30%、100%、95.33% 和 92.31%。

报告 `.local/test-runs/20261229T123111Z-c68f2a21.json` 记录的是启动时的 `2c5109b`。运行期间增加了上面的 Windows 权限测试，后端验证步骤实际执行了它。提交为 `cbf7f78` 后又单独运行了公共模块的格式检查和 34 项单元测试，全部通过。本机保留的复核清单、接口与覆盖率报告、依赖检查结果和发布演练记录放在 `.local/test-runs/114-evidence/`。这些文件供本地复查，第一阶段结项仍要以合入后的主分支报告为准。

## 合入后的确认

审核人复核修复并合入后，重新检查开放任务和新增缺陷。在同一个 `main` 提交上执行 [Regression](https://github.com/QzlabQ/ScholorFlow/actions/workflows/regression.yml)、[Security](https://github.com/QzlabQ/ScholorFlow/actions/workflows/security.yml) 和 [Build](https://github.com/QzlabQ/ScholorFlow/actions/workflows/build.yml)，复跑[真实服务联调](../测试与验证指南.md#浏览器端到端测试)、[万条数据预演](issue107检查点.md)和[两版实包与网站复核](issue113检查点.md#两版实包与网站复核)。将提交编号、运行链接、各项报告和发布包摘要记入 #114。确认没有待复核的第一阶段任务、本地必验场景全部通过后，再结束本项。

华为云上的双机部署、RDS 恢复、OBS 权限、CSS 索引和实际访问性能由 #115 之后的任务验证。云端结果按[部署后快速验证](../测试与验证指南.md#部署后快速验证)另行登记。
