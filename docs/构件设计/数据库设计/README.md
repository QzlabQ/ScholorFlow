# 学术成果分享平台数据库

## 初始化

本目录用于 PostgreSQL 16。以下命令供独立测试库验证设计。应用工程接入 Flyway 后按[数据库迁移约定](../../开发约定/技术栈与开发环境.md#数据库迁移)管理版本，同一数据库只初始化一次。

手动验证时使用迁移账号连接空白数据库，进入 `docs/构件设计/数据库设计` 后按顺序执行以下命令。脚本会在当前库创建 `scholar` 模式。已有数据时先读[结构变更说明](结构变更说明.md#已有数据库)，避免直接重放脚本。

```sh
psql -X -v ON_ERROR_STOP=1 -f sql/01_schema.sql
psql -X -v ON_ERROR_STOP=1 -f sql/02_rules.sql
psql -X -v ON_ERROR_STOP=1 -f sql/03_query.sql
psql -X -v ON_ERROR_STOP=1 -f sql/04_contract.sql
psql -X -v ON_ERROR_STOP=1 -f sql/05_accounts.sql
psql -X -v ON_ERROR_STOP=1 -f sql/06_cache_epoch.sql
psql -X -v ON_ERROR_STOP=1 -f sql/08_match_evidence.sql
psql -X -v ON_ERROR_STOP=1 -f sql/09_task_notice.sql
```

连接参数通过本地 PostgreSQL 客户端配置提供。云上使用 RDS 实例的内网连接信息与 SSL 证书，后台和在线应用分别授权。数据库账号由部署环境创建。业务连接使用带模式名的对象名，或在事务中设置 `SET LOCAL search_path=scholar,pg_catalog`。

各脚本的用途和迁移文件名见[数据库迁移](../../开发约定/技术栈与开发环境.md#数据库迁移)。[模型与清单](数据库设计.md#模型和清单)提供概念图、DBML、数据字典、约束和索引。

## 写入约定

写入前由服务核实登录会话和对象权限，事务内只设置一种操作身份。批次确认、审核、撤回与查询的参数和失败处理见[服务写入和并发控制](数据库设计.md#服务写入和并发控制)，按业务操作定位表和版本时查阅[接口写入与数据保存](数据库设计.md#接口写入与数据保存)。

写入上下文示例使用数据库参数绑定，避免把业务输入拼接到 SQL 中。下例针对后台自动导入。人工修改时将系统身份换为 `sf.actor_id` 并传入已登录账号的 UUID。

```sql
BEGIN;
SET LOCAL search_path=scholar,pg_catalog;
SELECT set_config('sf.request_id',gen_random_uuid()::text,true),
       set_config('sf.system_actor','collector',true),
       set_config('sf.reason','导入本批已核实资料',true);
-- 保存批次后使用 set_config('sf.batch_id', 批次编号::text, true)。
-- 在同一事务中完成本批正式变更和进度确认。
COMMIT;
```

## 检索与缓存

课程环境使用单节点 CSS。建索引账号按三个请求体创建成果、学者和机构索引，逐个确认只有 1 个主分片，副本数为 0。网站 ECS 用只读账号查询候选，采集 ECS 用更新账号写入或移除文档。排序和公开资格仍由在线应用核实。

分词与同步见[公开检索与分面统计](数据库设计.md#公开检索与分面统计)，网站进程中的缓存按[热点缓存](数据库设计.md#热点缓存)核对版本。初始化后在独立环境运行[数据库和检索测试](../../测试与验证指南.md#数据库和检索测试)。
