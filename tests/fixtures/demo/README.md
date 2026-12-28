# QA-05 真实来源试读与云端演示清单

本目录保存 [QA-05 / #109](https://github.com/QzlabQ/ScholorFlow/issues/109) 核验后的 OpenAlex 首批试读样本与可在云端重建的 `demo` 演示清单。

## 文件说明

- `openalex-trial-100.json`：2026-12-28 匿名试读 OpenAlex（`D01`）首批 100 条去重后的计算机领域论文（2020 至 2025 年），覆盖清华大学、北京大学、浙江大学、南京大学、上海交通大学、MIT、Stanford、CMU 与 UC Berkeley，涵盖人工智能、软件工程、数据库、计算机网络、计算机安全与人机交互六个方向，并包含多作者、多机构、缺失 DOI 与缺失 ORCID 的记录。保存时排除摘要、全文、附件与联系方式，并登记规范化 SHA-256 摘要。
- `manifest.json`：记录已验证来源（`D01`、`D02`、`D03`）与待验证或人工核验专用来源（`D04` 至 `D08`）、首批 100 条的二次重读比对结果、与 `tests/fixtures/sources/public.json` 及 `tests/fixtures/imports/approved/D02-dblp.csv` 的核对结果、依赖文件的 SHA-256 摘要，以及 `demo` 环境的重建步骤与数量规划（10,100 篇论文、500 项专利、500 项项目、200 项奖励，合计 11,300 项）。

## 来源分类与模拟流程

| 编号 | 来源 | 当前结论 | 云端演示方式 |
| --- | --- | --- | --- |
| D01 | OpenAlex 作品 | 已验证 | 使用 `openalex-trial-100.json` 作为首批 100 篇真实论文基线；配置 `SF_OPENALEX_API_KEY` 后可按 `next_cursor` 扩展并按限定范围执行 `full` 重读 |
| D02 | DBLP 计算机书目 | 已验证 | 以 `tests/fixtures/imports/approved/D02-dblp.csv` 为基准；云端准备 2024-11-04 完整快照后运行 `import_preparation.py dblp` 提取与 D01 交集（目标 2,000 至 5,000 条） |
| D03 | Crossref 出版登记 | 已验证 | 按 DOI 单条公开核对题名与出版日期精度，遵守每秒 5 次与并发 1 限制 |
| D04 | ORCID 公开档案 | 人工核验专用 | 仅审核人按申请核查，演练使用 `tests/fixtures/sources/mock/manual.json`，停用采集 |
| D05 至 D07 | 项目、专利与奖励目录 | 待验证，停用 | 缺少导入与展示许可，走模拟流程：使用 `tests/fixtures/imports/simulated/` 与模拟 `demo` 集（500 项专利、500 项项目、200 项奖励） |
| D08 | 高校与科研机构主页 | 待验证，停用 | 缺少具体站点与条款，仅在取得申请网址并核实条款后人工核对 |

真实成果与模拟学者在云端严格分开，验收时分别统计真实与模拟数量，两类数据各自关联对应的成果与学者。

## 重建模拟成果

先安装 `python -m pip install -r scripts/data/requirements.txt`，再从仓库根目录运行 `python scripts/data/generate_demo.py`。脚本复用性能集的种子和生成逻辑，按演示配比独立生成 `.local/demo/fixtures/demo/data.json`，核验关联、摘要、去重总数和各类实数。本地实测为论文 10,000、专利 500、项目 500、奖励 200，共 11,200 项。性能集与 D05 至 D07 的导入练习文件均不叠加。

首批 100 篇论文仅有 98 个不同 DOI。第 2 步需要另备 DBLP 快照和 DTD，仅用于小样本核对。要获得 2,000 至 5,000 条交集，需先扩大真实论文样本，替换 `--papers` 的输入后重新提取并统计。11,300 项是首批论文与模拟成果合计的计划值，云端仍需分开导入、去重和验收。

## 离线校验与在线复测

在仓库根目录运行离线校验（无需联网，只需 Python 3.10 或更高版本）：

```powershell
python scripts/data/demo_plan.py check
python -m unittest discover -s scripts/data -p "test_demo_plan.py" -v
```

需要重新向 OpenAlex 与 Crossref 联网执行首批 100 条试读、二次重读与核对时，确认额度充足后运行：

```powershell
python scripts/data/demo_plan.py live
```
