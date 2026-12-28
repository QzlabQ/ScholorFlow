#!/usr/bin/env python3
"""验证主分支构建迁移兼容性，生成并核对发布报告与清单。"""

from __future__ import annotations

import argparse
import json
from pathlib import Path
import re
import shutil
import subprocess
import sys
import tempfile
from typing import Any

SCRIPT_DIR = Path(__file__).resolve().parent
if str(SCRIPT_DIR) not in sys.path:
    sys.path.insert(0, str(SCRIPT_DIR))

import release  # noqa: E402

ROOT = SCRIPT_DIR.parent

DESTRUCTIVE_SQL_PATTERNS: tuple[tuple[str, re.Pattern[str]], ...] = (
    (
        "删除数据库对象",
        re.compile(
            r"\bDROP\s+(?:TABLE|COLUMN|VIEW|MATERIALIZED\s+VIEW|FUNCTION|PROCEDURE|TRIGGER|INDEX|CONSTRAINT|TYPE|DOMAIN|SCHEMA)\b",
            re.IGNORECASE,
        ),
    ),
    ("清空表数据", re.compile(r"\bTRUNCATE\b", re.IGNORECASE)),
    ("重命名表或列", re.compile(r"\bRENAME\s+(?:COLUMN|TO)\b", re.IGNORECASE)),
    ("修改列类型", re.compile(r"\bALTER\s+COLUMN\b[^;]*\bTYPE\b", re.IGNORECASE)),
    ("收紧列非空约束", re.compile(r"\bALTER\s+COLUMN\b[^;]*\bSET\s+NOT\s+NULL\b", re.IGNORECASE)),
    (
        "新增无默认值非空列",
        re.compile(r"\bADD\s+COLUMN\b[^;]*\bNOT\s+NULL\b(?![^;]*\bDEFAULT\b)", re.IGNORECASE),
    ),
)


class BuildReleaseError(Exception):
    """构建报告生成或校验失败。"""


def strip_sql_comments(sql: str) -> str:
    """移除 SQL 单行与块注释，避免注释说明触发误判。"""
    without_block = re.sub(r"/\*.*?\*/", " ", sql, flags=re.S)
    return re.sub(r"--[^\r\n]*", " ", without_block)


def check_migration_sequence(root: Path) -> tuple[list[str], list[str]]:
    """检查 Flyway 迁移目录命名与版本号连续性。"""
    migration_dir = root / "backend/db/migration"
    if not migration_dir.is_dir():
        return [], ["缺少 backend/db/migration 目录"]
    files: list[tuple[int, str]] = []
    reasons: list[str] = []
    for path in sorted(migration_dir.iterdir()):
        if not path.is_file():
            continue
        rel = f"backend/db/migration/{path.name}"
        match = release.MIGRATION_NAME.fullmatch(rel)
        if not match:
            reasons.append(f"迁移文件名无效：{rel}")
            continue
        files.append((int(match.group(1)), rel))
    if not files:
        reasons.append("缺少 Flyway 迁移脚本")
        return [], reasons
    files.sort()
    versions = [version for version, _ in files]
    if versions != list(range(1, len(versions) + 1)):
        reasons.append("数据库迁移版本号不连续或存在重复")
    return [rel for _, rel in files], reasons


def check_rollback_compatibility(root: Path, base_ref: str = "HEAD^") -> tuple[bool, list[str]]:
    """核对新增迁移对上一版本网站和采集程序的兼容性。"""
    _, reasons = check_migration_sequence(root)
    if reasons:
        return False, reasons
    if not (root / ".git").exists():
        return True, []

    base_check = subprocess.run(
        ["git", "rev-parse", "--verify", f"{base_ref}^{{commit}}"],
        cwd=root,
        capture_output=True,
        text=True,
        encoding="utf-8",
        check=False,
    )
    if base_check.returncode != 0:
        return True, []

    diff = release.run_utf8(
        ["git", "diff", "--name-status", base_ref, "HEAD", "--", "backend/db/migration/"],
        cwd=root,
        capture_output=True,
        check=True,
    )
    for line in diff.stdout.splitlines():
        if not line.strip():
            continue
        parts = line.split("\t")
        status = parts[0]
        target = parts[-1]
        if status != "A":
            reasons.append(f"既有迁移被修改或移除，无法确认回退兼容：{target} ({status})")
            continue
        sql_path = root / target
        if not sql_path.is_file():
            reasons.append(f"新增迁移文件不存在：{target}")
            continue
        cleaned = strip_sql_comments(sql_path.read_text(encoding="utf-8"))
        for label, pattern in DESTRUCTIVE_SQL_PATTERNS:
            if pattern.search(cleaned):
                reasons.append(f"新增迁移 {target} 包含破坏回退兼容的操作（{label}）")
    return not reasons, reasons


def inspect_images(revision: str, runner: Any = None) -> dict[str, dict[str, str]]:
    """读取并校验同一次构建生成的五个 Docker 镜像。"""
    if not release.HEX_40.fullmatch(revision):
        raise BuildReleaseError("提交 SHA 无效")
    run_cmd = runner or release.run_utf8
    images: dict[str, dict[str, str]] = {}
    for name in sorted(release.IMAGE_KEYS):
        ref = f"scholarflow/{name}:{revision}"
        try:
            proc = run_cmd(
                ["docker", "image", "inspect", ref, "--format", "{{.Id}}"],
                check=True,
                capture_output=True,
            )
        except (OSError, UnicodeError, subprocess.CalledProcessError) as error:
            raise BuildReleaseError(f"无法检查构建镜像：{ref}") from error
        image_id = proc.stdout.strip()
        if not release.HEX_64.fullmatch(image_id):
            raise BuildReleaseError(f"镜像摘要格式无效：{ref}")
        images[name] = {"reference": ref, "image_id": image_id}
    return images


def parse_checks(raw_checks: list[str]) -> list[dict[str, str]]:
    """解析并校验上游验证作业结论，全部通过才允许继续打包。"""
    if not raw_checks:
        raise BuildReleaseError("缺少前置检查结果")
    checks: list[dict[str, str]] = []
    failed: list[str] = []
    for item in raw_checks:
        name, sep, conclusion = item.partition("=")
        name = name.strip()
        conclusion = conclusion.strip()
        if not sep or not name or not conclusion:
            raise BuildReleaseError(f"检查结果格式无效：{item}")
        if conclusion != "success":
            failed.append(f"{name}={conclusion}")
        checks.append({"name": name, "conclusion": conclusion})
    if failed:
        raise BuildReleaseError("前置复测未全部通过，停止发布打包：" + ", ".join(failed))
    return checks


def build_report(
    head_sha: str,
    run_id: int,
    rollback_compatible: bool,
    checks: list[dict[str, str]],
    images: dict[str, dict[str, str]],
) -> dict[str, Any]:
    """按 release.py 与发布文档约定的五项键生成 report.json 内容。"""
    if not release.HEX_40.fullmatch(head_sha):
        raise BuildReleaseError("head_sha 必须是 40 位十六进制提交 SHA")
    if run_id <= 0:
        raise BuildReleaseError("run_id 必须是正整数")
    return {
        "head_sha": head_sha,
        "run_id": run_id,
        "rollback_compatible": bool(rollback_compatible),
        "checks": checks,
        "images": images,
    }


def verify_staging_bundle(
    root: Path,
    artifact_dir: Path,
    report: dict[str, Any],
    *,
    workflow_url: str = "",
    require_repo_default: bool = True,
) -> dict[str, Any]:
    """在临时目录组装完整发布包目录并调用 release.validate_manifest 核验。"""
    image_archive = artifact_dir / "images.tar"
    if not image_archive.is_file() or image_archive.stat().st_size == 0:
        raise BuildReleaseError("镜像归档 images.tar 缺失或为空")

    commit = report["head_sha"]
    with tempfile.TemporaryDirectory(prefix="scholarflow-build-stage-") as temp:
        staging = Path(temp)
        shutil.copy2(image_archive, staging / "images.tar")
        (staging / "report.json").write_text(
            json.dumps(report, ensure_ascii=False, indent=2) + "\n",
            encoding="utf-8",
        )
        for relative in (
            "deploy/web/compose.yaml",
            "deploy/worker/compose.yaml",
            "backend/db/migration",
            "backend/db/permissions.sql",
            "scripts/release.py",
        ):
            src = root / relative
            if not src.exists():
                raise BuildReleaseError(f"缺少发布包必需文件：{relative}")
            dst = staging / relative
            if src.is_dir():
                shutil.copytree(src, dst)
            else:
                dst.parent.mkdir(parents=True, exist_ok=True)
                shutil.copy2(src, dst)

        manifest_files = {
            path.relative_to(staging).as_posix(): release.digest(path)
            for path in sorted(staging.rglob("*"))
            if path.is_file()
        }
        migrations = sorted(name for name in manifest_files if release.MIGRATION_NAME.fullmatch(name))
        manifest = {
            "schema_version": 1,
            "commit": commit,
            "run_id": report["run_id"],
            "source_branch": "main",
            "workflow_path": ".github/workflows/build.yml",
            "workflow_conclusion": "success",
            "workflow_url": workflow_url,
            "rollback_compatible": report["rollback_compatible"],
            "checks": report["checks"],
            "images": report["images"],
            "migrations": migrations,
            "files": manifest_files,
        }
        (staging / "release.json").write_text(
            json.dumps(manifest, ensure_ascii=False, indent=2) + "\n",
            encoding="utf-8",
        )
        old_root = release.ROOT
        try:
            release.ROOT = root
            release.validate_manifest(staging, require_repo_default=require_repo_default)
        except release.ReleaseError as error:
            raise BuildReleaseError(f"发布清单预校验失败：{error}") from error
        finally:
            release.ROOT = old_root

    return {
        "schema_version": 1,
        "head_sha": commit,
        "run_id": report["run_id"],
        "source_branch": "main",
        "workflow_path": ".github/workflows/build.yml",
        "workflow_url": workflow_url,
        "rollback_compatible": report["rollback_compatible"],
        "checks": report["checks"],
        "images": report["images"],
        "configs": [
            "deploy/web/compose.yaml",
            "deploy/worker/compose.yaml",
            "backend/db/permissions.sql",
        ],
        "migrations": migrations,
        "files": manifest_files,
    }


def render_summary(manifest: dict[str, Any]) -> str:
    """生成构建摘要 Markdown，汇总提交、校验项、镜像与关键文件摘要。"""
    lines = [
        "### 主分支构建与发布清单",
        "",
        f"- 提交 SHA：`{manifest['head_sha']}`",
        f"- 运行编号：`{manifest['run_id']}`",
        f"- 回退迁移兼容：`{manifest['rollback_compatible']}`",
        "",
        "| 检查项 | 结论 |",
        "| --- | --- |",
    ]
    for row in manifest["checks"]:
        lines.append(f"| {row['name']} | {row['conclusion']} |")
    lines.extend(["", "| 镜像 | 引用 | 镜像摘要 |", "| --- | --- | --- |"])
    for name, info in sorted(manifest["images"].items()):
        lines.append(f"| {name} | `{info['reference']}` | `{info['image_id']}` |")
    lines.extend(["", "| 发布关联文件 | SHA-256 |", "| --- | --- |"])
    for rel, sha in sorted(manifest["files"].items()):
        lines.append(f"| `{rel}` | `{sha}` |")
    return "\n".join(lines) + "\n"


def cmd_check_rollback(args: argparse.Namespace) -> int:
    compatible, reasons = check_rollback_compatibility(ROOT, base_ref=args.base_ref)
    if compatible:
        print("迁移回退兼容性检查通过")
        return 0
    for reason in reasons:
        print(f"迁移回退兼容性检查失败：{reason}", file=sys.stderr)
    if args.report_out:
        args.report_out.parent.mkdir(parents=True, exist_ok=True)
        diagnostic = build_report(
            args.head_sha,
            args.run_id,
            False,
            [{"name": "migration-rollback-compatibility", "conclusion": "failure"}],
            {},
        )
        args.report_out.write_text(
            json.dumps(diagnostic, ensure_ascii=False, indent=2) + "\n",
            encoding="utf-8",
        )
    return 1


def cmd_finalize(args: argparse.Namespace) -> int:
    artifact_dir = args.artifact_dir.resolve()
    artifact_dir.mkdir(parents=True, exist_ok=True)
    checks = parse_checks(args.check)
    compatible, reasons = check_rollback_compatibility(ROOT, base_ref=args.base_ref)
    if not compatible:
        diagnostic_checks = [*checks, {"name": "migration-rollback-compatibility", "conclusion": "failure"}]
        diagnostic = build_report(args.head_sha, args.run_id, False, diagnostic_checks, {})
        (artifact_dir / "report.json").write_text(
            json.dumps(diagnostic, ensure_ascii=False, indent=2) + "\n",
            encoding="utf-8",
        )
        for reason in reasons:
            print(f"迁移回退兼容性检查失败：{reason}", file=sys.stderr)
        return 1

    all_checks = [*checks, {"name": "migration-rollback-compatibility", "conclusion": "success"}]
    images = inspect_images(args.head_sha)
    report = build_report(args.head_sha, args.run_id, True, all_checks, images)
    (artifact_dir / "report.json").write_text(
        json.dumps(report, ensure_ascii=False, indent=2) + "\n",
        encoding="utf-8",
    )
    manifest = verify_staging_bundle(
        ROOT,
        artifact_dir,
        report,
        workflow_url=args.workflow_url,
    )
    (artifact_dir / "build-manifest.json").write_text(
        json.dumps(manifest, ensure_ascii=False, indent=2) + "\n",
        encoding="utf-8",
    )
    summary = render_summary(manifest)
    if args.summary_out:
        with Path(args.summary_out).open("a", encoding="utf-8") as stream:
            stream.write(summary)
    print(f"构建报告与发布清单校验通过：{artifact_dir / 'report.json'}")
    return 0


def build_parser() -> argparse.ArgumentParser:
    root = argparse.ArgumentParser(description="主分支构建校验与报告生成工具")
    sub = root.add_subparsers(dest="command", required=True)

    rb = sub.add_parser("check-rollback", help="检查迁移对上一版本的回退兼容性")
    rb.add_argument("--base-ref", default="HEAD^")
    rb.add_argument("--head-sha", default="0" * 40)
    rb.add_argument("--run-id", type=int, default=1)
    rb.add_argument("--report-out", type=Path)

    fin = sub.add_parser("finalize", help="生成 report.json 并预校验完整发布清单")
    fin.add_argument("--artifact-dir", type=Path, required=True)
    fin.add_argument("--head-sha", required=True)
    fin.add_argument("--run-id", type=int, required=True)
    fin.add_argument("--workflow-url", default="")
    fin.add_argument("--base-ref", default="HEAD^")
    fin.add_argument("--check", action="append", default=[])
    fin.add_argument("--summary-out", type=Path)
    return root


def main(argv: list[str] | None = None) -> int:
    args = build_parser().parse_args(argv)
    try:
        if args.command == "check-rollback":
            return cmd_check_rollback(args)
        if args.command == "finalize":
            return cmd_finalize(args)
    except BuildReleaseError as error:
        print(f"build_release: {error}", file=sys.stderr)
        return 2
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
