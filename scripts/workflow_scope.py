"""Select CI checks from a pull request merge commit, failing open to all checks."""

from __future__ import annotations

import os
from pathlib import Path
import subprocess
import sys

GROUPS = ("frontend", "backend", "browser")
ALL = frozenset(GROUPS)


def select(paths: list[str] | None) -> tuple[frozenset[str], str]:
    if paths is None or not paths:
        return ALL, "无法可靠判定改动范围，运行全部常规检查"
    selected: set[str] = set()
    for path in paths:
        if path.startswith((".github/", "deploy/")) or path in (
            "AGENTS.md", "frontend/package.json", "frontend/package-lock.json",
            "scripts/workflow_scope.py",
        ):
            return ALL, "工作流、依赖或公共配置改动，运行全部常规检查"
        if path == "docs/构件设计/接口设计/openapi.yaml" or path.startswith("frontend/src/api/"):
            selected.update(ALL)
        elif path.startswith("frontend/"):
            selected.update(("frontend", "browser"))
        elif path.startswith("backend/"):
            selected.add("backend")
            if path.startswith(("backend/scholar-auth/", "backend/scholar-portal/",
                                "backend/scholar-web/")):
                selected.update(("frontend", "browser"))
        elif path.startswith(("scripts/", "tests/")):
            selected.add("backend")
        elif path.startswith(("docs/构件设计/数据库设计/",
                              "docs/构件设计/接口设计/",
                              "docs/构件设计/数据处理与查询/")):
            selected.add("backend")
        elif path.startswith("docs/") or path == "README.md":
            continue
        else:
            return ALL, "存在未分类改动，运行全部常规检查"
    return frozenset(selected), "按改动范围选择检查" if selected else "仅修改说明文档"


def changed_paths() -> list[str] | None:
    if os.environ.get("GITHUB_EVENT_NAME") != "pull_request":
        return None
    result = subprocess.run(["git", "diff", "--name-only", "HEAD^1", "HEAD"],
                            capture_output=True, text=True, check=False)
    if result.returncode:
        return None
    return [path for path in result.stdout.splitlines() if path]


def main() -> int:
    if len(sys.argv) != 2 or sys.argv[1] not in GROUPS:
        print("usage: workflow_scope.py frontend|backend|browser", file=sys.stderr)
        return 2
    selected, reason = select(changed_paths())
    group = sys.argv[1]
    run = group in selected
    output = os.environ.get("GITHUB_OUTPUT")
    if output:
        with Path(output).open("a", encoding="utf-8") as stream:
            stream.write(f"run={'true' if run else 'false'}\n")
            stream.write(f"reason={reason}\n")
    print(f"{group}: {'运行' if run else '跳过'}；{reason}")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
