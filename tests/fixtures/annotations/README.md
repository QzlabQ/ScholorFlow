# DATA-04 匹配样本与独立标注

[任务 #31](https://github.com/QzlabQ/ScholorFlow/issues/31) · [MOD-02](../../../docs/specs/MOD-02.md) · [资料质量要求](../../../docs/测试与验证指南.md#数据处理和检索质量)

[模拟原件对](pairs.jsonl)含 200 对论文和 200 对学者。每类有 100 组，每组由三个目录分别提供一条记录，其中一条与其余两条分别配对，总计 600 条来源记录。样本覆盖相同与相近题名、跨来源重复、同名异人、跨单位任职、标识缺失和有效标识冲突，参见 [T-02、T-04、T-05、T-28](../../../docs/specs/验收场景.md#成果与身份核实)。

全部资料均为模拟数据。DOI 和 ORCID 仅供离线判断，模拟网址用于定位记录。按表内来源编号在 `pairs.jsonl` 查阅原始资料。[清单](manifest.json)记录版本、随机种子、数量和文件摘要。样本准备与人工标注分开记录，只有完成双人复核和复议后才能用于评估。

## 本轮验收记录

`sim-annotations-v1` 已完成 400 对模拟样本的双人独立标注。800 条原判均保留判断依据和来源位置。334 对直接达成一致，56 对有一方存疑，10 对意见相反。后两类共 66 对均已复议，未决 0 对。两条早期复议记录的结论与汇总表一致，另存早期依据，每对只计一次。

76 对可追溯至 A、B 表。另 324 对首轮表号缺失，组织者确认每对的两次判断由不同人员独立完成。这部分记录按首轮原表和独立补标表追溯。两组数据均已逐条核对样本编号、左右资料、原判及复议依据。

| 分组 | 成果对数 | 学者对数 | 来源记录数 | 导出文件 SHA-256 |
| --- | ---: | ---: | ---: | --- |
| 调参集 | 140 | 140 | 420 | `88b100f6ee5f5e39873e1b44ca831da8dfe66beb299fc8063398b3c47a5298d6` |
| 留出集 | 60 | 60 | 180 | `ac1ce691edcf35a7399ab81ac463b394d79843df10f62147a95c505b50965daf` |

两组的来源记录编号、规范 DOI 和 ORCID 均无交叉。两类对象在各组中都包含匹配和非匹配样本，覆盖跨来源重复、相近题名、同名异人和跨单位任职。逐条判断和依据已归档在 [`reviewed/`](reviewed/)；其中 `final/` 保存调参集、留出集与清单。

## 两人独立判断

在仓库根目录使用 Python 3.10 或更高版本运行以下命令，仅需标准库。

```powershell
python scripts/data/annotation_samples.py --check
python scripts/data/annotations.py prepare
```

将 `.local/annotations/review-A.csv` 和 `review-B.csv` 分别交给两位复核人，每人独立完成全部 400 对。两份表的行序不同。复核人只接收自己的表，提交前不交换判断。

- 用 UTF-8 打开 CSV，左右资料列开启自动换行。保留原始列，只填最后两列“判断”和“依据”。整行排序不影响比对，保存时仍使用 UTF-8 逗号分隔文件。
- 判断填写 `same`（同一对象）、`different`（不同对象）或 `unsure`（存疑）。依据写出可复核的事实。成果核对 DOI、题名、署名顺序、年份和刊物页码。学者核对原署名、ORCID、任职时间、教育经历、共同作者和研究领域。标识冲突或证据不足时说明需要核实的内容。
- 使用复核人代号，避免写入私人联系方式。把完成的表按原文件名放回本轮目录。脚本检查两份表的来源、完整性和代号，独立作答由组织者核实。

## 比对与复议

以下命令中的 `R01`、`R02` 分别替换为 A、B 两位复核人的实际代号。

```powershell
python scripts/data/annotations.py compare --reviewers R01 R02
```

`comparison/reviews.json` 保存双方原判和依据。`comparison/disagreements.csv` 列出判断不同或任一人存疑的样本。两人共同复核后填写最后两列“复议判断”和“复议依据”，结论选择 `same` 或 `different`。无法判断时保留空白并继续核实。复议表只有表头时可以直接导出。

```powershell
python scripts/data/annotations.py finalize
```

导出时再次核对两份标注表、比对记录和复议表。原判有变、复议未完成或任一分组缺少正例或反例时停止导出。按模拟对象组预先确定 70% 调参、30% 留出，分组与复核判断无关。同一对象的版本及与它配对的记录一起进入同一组。

| 本轮产物 | 用途 |
| --- | --- |
| `final/tuning.jsonl` | 成果和学者各 140 对，用于选择规则及阈值 |
| `final/holdout.jsonl` | 成果和学者各 60 对，由评估负责人保管，规则和阈值确定后再使用 |
| `final/manifest.json` | 记录复核人代号、各组数量、复议数和数据摘要 |

每条导出记录包含原始样本、两份判断及依据、复议记录和最终结论。交给算法的输入只取左右资料，评估时按样本编号核对结论。模拟评估结果单列，正式资料质量另行验证。

命令仅向新目录写入。另开一轮时，三个命令均加上相同的 `--directory .local/annotations-round2`。比对后若需订正原判，在新一轮放入订正后的两份表并重新比对，保留旧记录。本地标注目录由 Git 忽略，请按项目要求单独保管。

## 整理混排的人工标注

收到的表格如果混有 A、B 两份判断，或表号列已丢失，可以先按样本编号整理。保留原文件，指定所有已填写的 CSV。每行需有编号、类型、左右资料、判断和依据。表号可填 A、B 或留空，也可以整列省略。两份原表的样本内容完全相同，文件名和排序无法证明复核人身份。

```powershell
python scripts/data/annotations.py provisional --inputs .local/annotations/1.csv .local/annotations/2.csv
```

脚本校验样本编号和两端资料。每对至少需要一份意见，同一对中同一表号只允许出现一次。结果保存在本轮目录下的 `provisional/`。再次整理时用 `--directory` 指定新一轮目录。

| 文件 | 内容 |
| --- | --- |
| `summary.csv` | 每对一行，列出 A、B 空白原表中的行号、双方及未分表的原判和依据。表头为第 1 行。 |
| `review-A.csv`、`review-B.csv` | 按初始顺序恢复原表，只填写表号明确的记录。分发给复核人时每人只收自己的表。 |
| `unassigned.csv` | 仅在有未分表记录时生成，保留判断和依据，表号留空。核实后可在副本中填入表号，替换原来缺少表号的输入再整理。 |
| `tuning.jsonl`、`holdout.jsonl` | 沿用预定分组，收录已有明确判断且没有分歧的样本，包括只有一份判断的样本。 |
| `pending.jsonl` | 收录存疑或有分歧的样本，保留全部判断，结论为空。 |
| `manifest.json` | 输入和输出摘要、判断来源及各组数量。 |

JSON Lines 中的每条意见都保留原文件名和行号。暂定数据仅用于开发。两份表均由复核人独立完成后，按前述流程运行 `compare` 和 `finalize`，将 `--directory` 指向两份完整表所在的目录。

## 复现与检查

维护样本时运行 `python scripts/data/annotation_samples.py` 重新生成固定输入和清单。变更样本前更新版本并另开标注轮次。检查命令为 `python -m unittest discover -s scripts/data -p test_annotations.py -v`，测试中的临时判断随测试目录清理。

## 试标示例

下表使用 [minimal 模拟资料](../minimal/data.json)。论文编号取自原件的 `source_record_id`，署名位置从 1 开始。示例用于解释判断方法，单独保留在正式标注集之外。

| 对象 | 左侧记录 | 右侧记录 | 示例判断与依据 |
| --- | --- | --- | --- |
| 成果 | 目录 1 的 minimal-paper-0001 | 目录 2 的 minimal-paper-0001 | 同一成果。DOI 去除网址前缀并统一大小写后相同，题名、年份和两位作者的顺序一致。 |
| 成果 | minimal-paper-0002 | minimal-paper-0006 | 不同成果。题名相近，均涉及数据管理，但 DOI、年份、首位作者和署名人数不同。 |
| 学者 | minimal-paper-0002 的第 3 位 | minimal-paper-0006 的第 1 位 | 同一人。两处均署名穆飞，两家署名单位一致，任职记录分别见模拟理工大学 04 和 01。 |
| 学者 | minimal-paper-0002 的第 1 位 | minimal-paper-0002 的第 2 位 | 不同人。两处均署名王宁，分属模拟理工大学 02 和 03，[已核实的署名记录](../scenarios/matching/minimal.json)分别指向两位学者。 |

## 匹配质量评测

评测程序为 [`match_quality.py`](../../../scripts/data/match_quality.py)，预测由 `scholar-processing` 的显式入口 `AnnotationPredictionExport` 调用实际清洗和匹配实现生成；普通测试不会运行文件导出。先用调参集输出和已确定的[配置](quality-rules.json)生成冻结记录，再用留出集输出计算成果与学者各自的推荐准确率、召回率、每百对人工复核量，并列出错误推荐和遗漏的样本编号。冻结记录和报告放在本地 `.local/quality/` 中，保留不同评测轮次；程序不会覆盖已有文件。完成双人复核的 `reviewed/final/manifest.json`、`tuning.jsonl`、`holdout.jsonl` 是输入依据。

匹配程序为每一对输出一行 JSON，调参集与留出集分别保存。每行包含 `pair_id`、`kind`、布尔值 `candidate`、布尔值 `needs_review` 和 `algorithm_version`。`candidate` 表示推荐同一对象，`needs_review` 表示这一对进入人工复核工作量。`high` 和 `review` 等级既推荐又计复核；互斥标识的 `conflict` 等级只计复核，不推荐同一对象。输出需覆盖相应分组的全部样本，算法版本须与冻结记录一致。以下两行仅说明格式，编号须换成实际标注文件中的编号：

```jsonl
{"pair_id":"P-example-1","kind":"achievement","candidate":true,"needs_review":true,"algorithm_version":"match-v1"}
{"pair_id":"P-example-2","kind":"scholar","candidate":false,"needs_review":true,"algorithm_version":"match-v1"}
```

先用已确定的 `match-v1` 规则生成调参集预测，再登记配置及算法版本。以下命令从仓库根目录运行；实际使用时为每轮选择新的输出文件名：

```powershell
Push-Location backend
.\mvnw.cmd -B -ntp -pl scholar-processing -am -Dtest=AnnotationPredictionExport -Dsurefire.failIfNoSpecifiedTests=false -DforkCount=0 -Dquality.input=../tests/fixtures/annotations/reviewed/final/tuning.jsonl -Dquality.output=../.local/quality/tuning-predictions.jsonl test
Pop-Location
python scripts/data/match_quality.py freeze --annotations tests/fixtures/annotations/reviewed/final --predictions .local/quality/tuning-predictions.jsonl --config tests/fixtures/annotations/quality-rules.json --version match-v1 --output .local/quality/frozen.json
```

冻结后生成留出集预测，并运行：

```powershell
Push-Location backend
.\mvnw.cmd -B -ntp -pl scholar-processing -am -Dtest=AnnotationPredictionExport -Dsurefire.failIfNoSpecifiedTests=false -DforkCount=0 -Dquality.input=../tests/fixtures/annotations/reviewed/final/holdout.jsonl -Dquality.output=../.local/quality/holdout-predictions.jsonl test
Pop-Location
python scripts/data/match_quality.py evaluate --annotations tests/fixtures/annotations/reviewed/final --predictions .local/quality/holdout-predictions.jsonl --config tests/fixtures/annotations/quality-rules.json --frozen .local/quality/frozen.json --output .local/quality/report.json
```

报告记录样本数、正确推荐数与全部推荐数、找出的真实匹配数与全部真实匹配数、每百对人工复核量、未达到的目标以及错误样本编号。没有推荐时准确率为 `null`，不将其当作达标。`python -m unittest discover -s scripts/data -p test_match_quality.py -v` 使用独立的手算样例检查计算过程；其结果不代表算法在留出集上的表现。
