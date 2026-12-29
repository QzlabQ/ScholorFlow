"""Run repository checks with a small, credential-free result record."""

from __future__ import annotations

from datetime import datetime, timezone
import json
import os
from pathlib import Path
import re
import shutil
import subprocess
import sys
import uuid

from dev_env import ROOT, project_python
from dev_runtime import check_docker

REPORTS = ROOT / ".local/test-runs"
FRONTEND = ROOT / "frontend"
BACKEND = ROOT / "backend"


def _python() -> str:
    local = project_python(ROOT)
    return str(local) if local.is_file() else sys.executable


def _tool(name: str) -> str:
    resolved = shutil.which(name + (".cmd" if os.name == "nt" else ""))
    if not resolved:
        raise RuntimeError(f"缺少 {name}，请先按本地环境文档安装依赖")
    return resolved


def _maven() -> str:
    return str(BACKEND / ("mvnw.cmd" if os.name == "nt" else "mvnw"))


def _safe_environment() -> dict[str, str]:
    # Test processes supply their own database and search endpoints.
    forbidden = ("SF_", "PG", "SPRING_", "FLYWAY_", "COMPOSE_", "DOCKER_")
    return {name: value for name, value in os.environ.items()
            if not name.upper().startswith(forbidden)}


def steps(command: str, kind: str | None = None) -> list[tuple[str, list[str], Path]]:
    python = _python()
    npm = _tool("npm") if command == "check" or kind in ("unit", "e2e", "all") else "npm"
    check = [
        ("design", [python, "scripts/check_design.py"], ROOT),
        ("openapi", [python, "docs/构件设计/接口设计/check.py"], ROOT),
        ("examples", [python, "docs/构件设计/数据处理与查询/check_examples.py"], ROOT),
        ("frontend-static", [npm, "run", "api:check"], FRONTEND),
        ("frontend-lint", [npm, "run", "lint"], FRONTEND),
        ("frontend-format", [npm, "run", "format:check"], FRONTEND),
        ("frontend-typecheck", [npm, "run", "typecheck"], FRONTEND),
        ("backend-format", [_maven(), "-B", "-ntp", "-DskipTests", "spotless:check"], BACKEND),
        ("backend-compile", [_maven(), "-B", "-ntp", "-DskipTests", "test-compile"], BACKEND),
    ]
    unit = [
        ("python-unit", [python, "-X", "utf8", "-m", "unittest", "discover", "-s", "scripts", "-p", "test_*.py", "-v"], ROOT),
        ("data-unit", [python, "-X", "utf8", "-m", "unittest", "discover", "-s", "scripts/data", "-p", "test_*.py", "-v"], ROOT),
        ("frontend-unit", [npm, "run", "test:coverage"], FRONTEND),
        ("backend-unit", [_maven(), "-B", "-ntp", "test"], BACKEND),
    ]
    integration = [
        ("backend-package", [_maven(), "-B", "-ntp", "-DskipTests", "package"], BACKEND),
        ("migration", [python, "scripts/check_migrations.py"], ROOT),
        ("backend-integration", [_maven(), "-B", "-ntp", "-fae", "verify"], BACKEND),
        ("search", [python, "tests/integration/test_local_search.py", "-v"], ROOT),
    ]
    e2e_command = [npm, "exec", "--", "playwright", "test", "--config", "playwright.config.ts",
                   "--project", "chromium"]
    e2e = [
        ("chromium", e2e_command, FRONTEND),
        ("chromium-mock", [*e2e_command, "--grep", "E2E-08"], FRONTEND),
    ]
    coverage = [
        ("jacoco-merge", [_maven(), "-B", "-ntp", "-N", "jacoco:merge"], BACKEND),
        ("jacoco-report", [_maven(), "-B", "-ntp", f"-Djacoco.dataFile={BACKEND / 'target/jacoco.exec'}", "jacoco:report"], BACKEND),
        ("backend-coverage", [python, "scripts/check_backend_coverage.py"], ROOT),
        ("operation-coverage", [python, "scripts/check_operations.py"], ROOT),
    ]
    if command == "check":
        return check
    if command == "test" and kind == "unit":
        return unit
    if command == "test" and kind == "integration":
        return integration
    if command == "test" and kind == "e2e":
        return e2e
    if command == "test" and kind == "all":
        return check + unit + integration + e2e + coverage
    raise ValueError("未知的测试命令")


def _integration_guard() -> None:
    if not shutil.which("docker"):
        raise RuntimeError("缺少本机 Docker，集成测试尚未启动")
    check_docker(os.environ)
    for name in ("initdb", "pg_ctl", "psql", "pg_dump"):
        if not shutil.which(name):
            raise RuntimeError(f"缺少 PostgreSQL 16 工具 {name}，集成测试尚未启动")


def _jdk_guard() -> None:
    for tool in ("java", "javac"):
        result = subprocess.run([tool, "-version"], capture_output=True, text=True, check=False)
        if result.returncode or not re.search(r"\b21(?:\.|\s|$)", result.stdout + result.stderr):
            raise RuntimeError(f"后端检查需要 JDK 21；当前 {tool} 版本不符")


def _failure_summary(output: str) -> list[str]:
    """Keep failure identifiers only; command output can contain credentials and private data."""
    patterns = (
        r"(?:FAIL|ERROR): ([A-Za-z_][A-Za-z_0-9.]*)",
        r"(?:^|\n)\s*\d+\) ([^\r\n]{1,100})",
        r"(?:^|\n)\s*\d+ failed(?:,|$)",
    )
    names: list[str] = []
    for pattern in patterns:
        for match in re.finditer(pattern, output):
            candidate = match.group(1) if match.lastindex else "test failure"
            if re.fullmatch(r"[A-Za-z_][A-Za-z_0-9.]*", candidate) and candidate not in names:
                names.append(candidate)
    return names[:20]


def run(command: str, kind: str | None = None) -> int:
    selected = steps(command, kind)
    REPORTS.mkdir(parents=True, exist_ok=True)
    run_id = datetime.now(timezone.utc).strftime("%Y%m%dT%H%M%SZ") + "-" + uuid.uuid4().hex[:8]
    target = REPORTS / (run_id + ".json")
    head = subprocess.run(["git", "rev-parse", "HEAD"], cwd=ROOT, capture_output=True, text=True, check=False)
    report = {"run_id": run_id, "commit": head.stdout.strip() if head.returncode == 0 else "unknown",
              "environment": "isolated-local", "command": [command, *([kind] if kind else [])],
              "started_at": datetime.now(timezone.utc).isoformat(), "steps": [], "status": "failed"}
    env = _safe_environment()
    env["PYTHONUTF8"] = "1"
    failed = False
    for name, args, cwd in selected:
        if failed:
            report["steps"].append({"name": name, "status": "not_run"})
            continue
        try:
            if name in ("migration", "backend-integration", "search"):
                _integration_guard()
            if name.startswith("backend-") or name == "migration":
                _jdk_guard()
            if name.startswith("chromium"):
                env["SF_E2E_RUN_ID"] = run_id + ("-mock" if name == "chromium-mock" else "")
                if name == "chromium-mock":
                    env["VITE_API_MOCK"] = "success"
                else:
                    env.pop("VITE_API_MOCK", None)
            started = datetime.now(timezone.utc).isoformat()
            result = subprocess.run(args, cwd=cwd, env=env, capture_output=True,
                                    text=True, encoding="utf-8", errors="replace", check=False)
            code = result.returncode
            entry = {"name": name, "status": "passed" if code == 0 else "failed",
                     "exit_code": code, "started_at": started,
                     "finished_at": datetime.now(timezone.utc).isoformat()}
            if code:
                entry["failed_tests"] = _failure_summary(result.stdout + "\n" + result.stderr)
                entry["reproduce"] = [str(part) for part in args]
                entry["cwd"] = str(cwd)
                failed = True
        except (OSError, RuntimeError, ValueError) as error:
            entry = {"name": name, "status": "failed", "exit_code": 1,
                     "reason": str(error), "reproduce": [str(part) for part in args], "cwd": str(cwd)}
            failed = True
        report["steps"].append(entry)
        print(f"{entry['status']}: {name}")
    coverage_paths = {"frontend-unit": FRONTEND / "coverage/index.html",
                      "backend-coverage": BACKEND / "target/coverage.md",
                      "operation-coverage": BACKEND / "target/operations.md"}
    passed_steps = {step["name"] for step in report["steps"] if step["status"] == "passed"}
    report["coverage_reports"] = [str(path) for name, path in coverage_paths.items()
                                  if name in passed_steps and path.is_file()]
    report["status"] = "failed" if failed else "passed"
    report["finished_at"] = datetime.now(timezone.utc).isoformat()
    target.write_text(json.dumps(report, ensure_ascii=False, indent=2) + "\n", encoding="utf-8")
    print(f"报告：{target}")
    return 1 if failed else 0
