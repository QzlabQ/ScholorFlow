"""Print a safe Markdown summary from the local test entry's structured report."""

from __future__ import annotations

import json
from pathlib import Path
import sys


def summarize(directory: Path) -> str:
    reports = sorted(directory.glob("*.json"))
    if not reports:
        raise FileNotFoundError("测试报告缺失")
    report = json.loads(reports[-1].read_text(encoding="utf-8"))
    if not report.get("steps"):
        raise ValueError("测试步骤报告为空")
    if report.get("status") not in ("passed", "failed"):
        raise ValueError("测试整体结果缺失")
    rows = ["### 完整回归", "", "| 步骤 | 结果 |", "| --- | --- |"]
    for step in report["steps"]:
        name, status = step.get("name"), step.get("status")
        if not isinstance(name, str) or not isinstance(status, str):
            raise ValueError("测试步骤报告格式错误")
        # Step names and statuses are fixed identifiers from scripts/test_entry.py.
        if not name.replace("-", "").isalnum() or status not in ("passed", "failed", "not_run"):
            raise ValueError("测试步骤报告包含未知标识")
        rows.append(f"| {name} | {status} |")
    rows.extend(("", f"整体结果：{report['status']}"))
    return "\n".join(rows)


def main() -> int:
    if len(sys.argv) != 2:
        print("usage: workflow_report.py REPORT_DIRECTORY", file=sys.stderr)
        return 2
    try:
        print(summarize(Path(sys.argv[1])))
    except (OSError, ValueError, json.JSONDecodeError) as error:
        print(f"无法生成完整回归摘要：{error}", file=sys.stderr)
        return 1
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
