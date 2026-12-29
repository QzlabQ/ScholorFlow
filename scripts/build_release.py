#!/usr/bin/env python3
"""验证主分支构建迁移兼容性，生成并核对发布报告与清单。"""

from __future__ import annotations

import argparse
import hashlib
import json
from pathlib import Path, PurePosixPath
import posixpath
import re
import shutil
import subprocess
import sys
import tarfile
import tempfile
from typing import Any

SCRIPT_DIR = Path(__file__).resolve().parent
if str(SCRIPT_DIR) not in sys.path:
    sys.path.insert(0, str(SCRIPT_DIR))

import release  # noqa: E402

ROOT = SCRIPT_DIR.parent

STATEMENT_DESTRUCTIVE_SQL_PATTERNS: tuple[tuple[str, re.Pattern[str]], ...] = (
    (
        "删除数据库对象",
        re.compile(
            r"\bDROP\s+(?:TABLE|COLUMN|VIEW|MATERIALIZED\s+VIEW|FUNCTION|PROCEDURE|TRIGGER|INDEX|CONSTRAINT|TYPE|DOMAIN|SCHEMA)\b",
            re.IGNORECASE,
        ),
    ),
    ("清空表数据", re.compile(r"\bTRUNCATE\b", re.IGNORECASE)),
    ("重命名表或列", re.compile(r"\bRENAME\s+(?:COLUMN|TO)\b", re.IGNORECASE)),
)

CLAUSE_DESTRUCTIVE_SQL_PATTERNS: tuple[tuple[str, re.Pattern[str]], ...] = (
    ("修改列类型", re.compile(r"\bALTER\s+COLUMN\b.*\bTYPE\b", re.IGNORECASE | re.S)),
    ("收紧列非空约束", re.compile(r"\bALTER\s+COLUMN\b.*\bSET\s+NOT\s+NULL\b", re.IGNORECASE | re.S)),
)

ADD_COLUMN_RE = re.compile(r"\bADD\s+COLUMN\b", re.IGNORECASE)
NOT_NULL_RE = re.compile(r"\bNOT\s+NULL\b", re.IGNORECASE)
DEFAULT_RE = re.compile(r"\bDEFAULT\b", re.IGNORECASE)
DOLLAR_TAG_RE = re.compile(r"\$(?:[A-Za-z_][A-Za-z0-9_]*)?\$")


class BuildReleaseError(Exception):
    """构建报告生成或校验失败。"""


def strip_sql_comments(sql: str) -> str:
    """移除 SQL 单行与块注释，避免注释说明触发误判。"""
    without_block = re.sub(r"/\*.*?\*/", " ", sql, flags=re.S)
    return re.sub(r"--[^\r\n]*", " ", without_block)


def split_sql_clauses(sql: str) -> list[str]:
    """按顶层分号和逗号拆分 SQL 子句，并将字符串字面量主体替换为占位引号。"""
    cleaned = strip_sql_comments(sql)
    clauses: list[str] = []
    buf: list[str] = []
    depth = 0
    i = 0
    length = len(cleaned)
    while i < length:
        ch = cleaned[i]
        if ch == "'":
            buf.append("''")
            i += 1
            while i < length:
                if cleaned[i] == "'":
                    if i + 1 < length and cleaned[i + 1] == "'":
                        i += 2
                        continue
                    i += 1
                    break
                i += 1
            continue
        if ch == '"':
            buf.append(ch)
            i += 1
            while i < length:
                buf.append(cleaned[i])
                if cleaned[i] == '"':
                    if i + 1 < length and cleaned[i + 1] == '"':
                        i += 1
                        buf.append(cleaned[i])
                        i += 1
                        continue
                    i += 1
                    break
                i += 1
            continue
        if ch == "$":
            tag_match = DOLLAR_TAG_RE.match(cleaned, i)
            if tag_match:
                tag = tag_match.group(0)
                end_pos = cleaned.find(tag, tag_match.end())
                buf.append("''")
                i = end_pos + len(tag) if end_pos != -1 else length
                continue
        if ch == "(":
            depth += 1
            buf.append(ch)
        elif ch == ")":
            depth = max(0, depth - 1)
            buf.append(ch)
        elif depth == 0 and ch in (";", ","):
            clause = "".join(buf).strip()
            if clause:
                clauses.append(clause)
            buf.clear()
        else:
            buf.append(ch)
        i += 1
    tail = "".join(buf).strip()
    if tail:
        clauses.append(tail)
    return clauses


def find_destructive_sql_labels(sql: str) -> list[str]:
    """按语句与子句级别识别破坏回退兼容性的 SQL 操作。"""
    clauses = split_sql_clauses(sql)
    masked_sql = "; ".join(clauses)
    labels: list[str] = []
    seen: set[str] = set()

    def record(label: str) -> None:
        if label not in seen:
            seen.add(label)
            labels.append(label)

    for label, pattern in STATEMENT_DESTRUCTIVE_SQL_PATTERNS:
        if pattern.search(masked_sql):
            record(label)

    for clause in clauses:
        for label, pattern in CLAUSE_DESTRUCTIVE_SQL_PATTERNS:
            if pattern.search(clause):
                record(label)
        if ADD_COLUMN_RE.search(clause) and NOT_NULL_RE.search(clause) and not DEFAULT_RE.search(clause):
            record("新增无默认值非空列")

    return labels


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


def resolve_baseline_commit(
    root: Path,
    *,
    repo: str = release.REPO,
    current_run_id: int | None = None,
    runner: Any = None,
) -> str:
    """查询主分支上最近一次成功完成的 build.yml 提交作为迁移对比基线。"""
    if not (root / ".git").exists():
        raise BuildReleaseError("缺少 Git 历史，无法确定迁移对比基线")
    run_cmd = runner or release.run_utf8
    try:
        proc = run_cmd(
            [
                "gh",
                "api",
                f"repos/{repo}/actions/workflows/build.yml/runs?branch=main&status=success&per_page=50",
            ],
            check=True,
            capture_output=True,
        )
        payload = json.loads(proc.stdout)
    except (OSError, UnicodeError, subprocess.CalledProcessError, json.JSONDecodeError) as error:
        raise BuildReleaseError("无法从 GitHub 查询上一可用发布版本，按失败关闭策略停止") from error

    if not isinstance(payload, dict) or not isinstance(payload.get("workflow_runs"), list):
        raise BuildReleaseError("GitHub Actions 运行列表格式无效，无法确定迁移对比基线")

    candidates: list[dict[str, Any]] = []
    for item in payload["workflow_runs"]:
        if not isinstance(item, dict):
            continue
        if current_run_id is not None and item.get("id") == current_run_id:
            continue
        if item.get("head_branch") != "main" or item.get("conclusion") != "success":
            continue
        if item.get("path") != ".github/workflows/build.yml":
            continue
        head_sha = str(item.get("head_sha", ""))
        if not release.HEX_40.fullmatch(head_sha):
            continue
        candidates.append(item)

    candidates.sort(
        key=lambda row: (int(row.get("run_number") or 0), int(row.get("id") or 0)),
        reverse=True,
    )
    if candidates:
        baseline_sha = str(candidates[0]["head_sha"])
        ancestor_check = subprocess.run(
            ["git", "merge-base", "--is-ancestor", baseline_sha, "HEAD"],
            cwd=root,
            capture_output=True,
            text=True,
            encoding="utf-8",
            check=False,
        )
        if ancestor_check.returncode != 0:
            raise BuildReleaseError(f"上一可用发布版本 {baseline_sha} 不在当前分支历史中，无法核对迁移")
        return baseline_sha

    first_workflow = subprocess.run(
        ["git", "log", "--reverse", "--format=%H", "--", ".github/workflows/build.yml"],
        cwd=root,
        capture_output=True,
        text=True,
        encoding="utf-8",
        check=False,
    )
    commits = [line.strip() for line in first_workflow.stdout.splitlines() if line.strip()]
    if first_workflow.returncode == 0 and commits:
        parent_check = subprocess.run(
            ["git", "rev-parse", "--verify", f"{commits[0]}^"],
            cwd=root,
            capture_output=True,
            text=True,
            encoding="utf-8",
            check=False,
        )
        if parent_check.returncode == 0:
            parent_sha = parent_check.stdout.strip()
            if release.HEX_40.fullmatch(parent_sha):
                return parent_sha
    raise BuildReleaseError("未找到上一可用发布版本且无前置主分支提交，按失败关闭策略停止")


def check_rollback_compatibility(root: Path, base_ref: str | None = "HEAD^") -> tuple[bool, list[str]]:
    """核对自基线以来的新增迁移对上一版本网站和采集程序的兼容性。"""
    _, reasons = check_migration_sequence(root)
    if reasons:
        return False, reasons
    if not (root / ".git").exists():
        return False, ["缺少 Git 仓库历史，无法核对迁移对比基线"]
    if not base_ref or not base_ref.strip():
        return False, ["缺少迁移对比基线提交"]

    base_check = subprocess.run(
        ["git", "rev-parse", "--verify", f"{base_ref}^{{commit}}"],
        cwd=root,
        capture_output=True,
        text=True,
        encoding="utf-8",
        check=False,
    )
    if base_check.returncode != 0:
        return False, [f"无法获取迁移对比基线提交：{base_ref}"]
    base_sha = base_check.stdout.strip()

    ancestor_check = subprocess.run(
        ["git", "merge-base", "--is-ancestor", base_sha, "HEAD"],
        cwd=root,
        capture_output=True,
        text=True,
        encoding="utf-8",
        check=False,
    )
    if ancestor_check.returncode != 0:
        return False, [f"迁移对比基线 {base_ref} 不是当前提交的祖先"]

    diff = release.run_utf8(
        ["git", "diff", "--name-status", base_sha, "HEAD", "--", "backend/db/migration/"],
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
        for label in find_destructive_sql_labels(sql_path.read_text(encoding="utf-8")):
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


def normalize_tar_member_name(name: str) -> str:
    """规范化归档成员路径，剔除前缀 ./ 并拒绝绝对或越界路径。"""
    cleaned = name.replace("\\", "/")
    if cleaned.startswith("/"):
        raise BuildReleaseError(f"镜像归档包含绝对路径：{name}")
    normalized = posixpath.normpath(cleaned)
    parts = PurePosixPath(normalized).parts
    if not parts or normalized == "." or ".." in parts:
        raise BuildReleaseError(f"镜像归档路径无效：{name}")
    return normalized


def verify_image_archive(image_archive: Path, images: dict[str, dict[str, str]]) -> None:
    """核实 images.tar 可读且包含五个预期标签、镜像配置摘要和镜像层文件。"""
    if not image_archive.is_file() or image_archive.stat().st_size == 0:
        raise BuildReleaseError("镜像归档 images.tar 缺失或为空")
    if set(images) != release.IMAGE_KEYS:
        raise BuildReleaseError("镜像清单缺少预期服务镜像")

    expected = {info["reference"]: info["image_id"] for info in images.values()}
    try:
        with tarfile.open(image_archive, "r:*") as archive:
            members = archive.getmembers()
            members_by_name: dict[str, tarfile.TarInfo] = {}
            for member in members:
                if member.isfile() or member.islnk():
                    members_by_name[normalize_tar_member_name(member.name)] = member

            manifest_member = members_by_name.get("manifest.json")
            if manifest_member is None:
                raise BuildReleaseError("镜像归档缺少 manifest.json")
            manifest_stream = archive.extractfile(manifest_member)
            if manifest_stream is None:
                raise BuildReleaseError("镜像归档 manifest.json 无法读取")
            try:
                entries = json.loads(manifest_stream.read().decode("utf-8"))
            except (UnicodeDecodeError, json.JSONDecodeError) as error:
                raise BuildReleaseError("镜像归档 manifest.json 格式无效") from error

            if not isinstance(entries, list) or not entries:
                raise BuildReleaseError("镜像归档 manifest.json 为空或格式无效")

            found_ids: dict[str, str] = {}
            verified_layers: set[str] = set()
            for entry in entries:
                if not isinstance(entry, dict):
                    continue
                repo_tags = entry.get("RepoTags")
                if not isinstance(repo_tags, list):
                    continue
                matched_tags = [tag for tag in repo_tags if isinstance(tag, str) and tag in expected]
                if not matched_tags:
                    continue

                config_raw = entry.get("Config")
                if not isinstance(config_raw, str) or not config_raw.strip():
                    raise BuildReleaseError("镜像归档缺少镜像配置路径")
                config_path = normalize_tar_member_name(config_raw)
                config_member = members_by_name.get(config_path)
                if config_member is None:
                    raise BuildReleaseError(f"镜像归档缺少配置文件：{config_path}")
                config_stream = archive.extractfile(config_member)
                if config_stream is None:
                    raise BuildReleaseError(f"镜像归档配置文件无法读取：{config_path}")
                config_bytes = config_stream.read()
                if config_member.isfile() and len(config_bytes) != config_member.size:
                    raise BuildReleaseError(f"镜像归档配置文件已截断：{config_path}")
                try:
                    json.loads(config_bytes.decode("utf-8"))
                except (UnicodeDecodeError, json.JSONDecodeError) as error:
                    raise BuildReleaseError(f"镜像归档配置文件损坏：{config_path}") from error
                actual_id = f"sha256:{hashlib.sha256(config_bytes).hexdigest()}"

                layers = entry.get("Layers")
                if not isinstance(layers, list) or not layers or any(not isinstance(item, str) or not item.strip() for item in layers):
                    raise BuildReleaseError(f"镜像归档缺少镜像层清单：{matched_tags[0]}")
                for layer_raw in layers:
                    layer_path = normalize_tar_member_name(layer_raw)
                    if layer_path in verified_layers:
                        continue
                    layer_member = members_by_name.get(layer_path)
                    if layer_member is None:
                        raise BuildReleaseError(f"镜像归档缺少镜像层：{layer_path}")
                    layer_stream = archive.extractfile(layer_member)
                    if layer_stream is None:
                        raise BuildReleaseError(f"镜像归档镜像层无法读取：{layer_path}")
                    read_size = 0
                    while chunk := layer_stream.read(1024 * 1024):
                        read_size += len(chunk)
                    if layer_member.isfile() and read_size != layer_member.size:
                        raise BuildReleaseError(f"镜像归档镜像层已截断：{layer_path}")
                    verified_layers.add(layer_path)

                for tag in matched_tags:
                    if tag in found_ids:
                        raise BuildReleaseError(f"镜像归档包含重复标签：{tag}")
                    found_ids[tag] = actual_id
    except (tarfile.TarError, EOFError, OSError) as error:
        raise BuildReleaseError("镜像归档 images.tar 无法读取或已损坏") from error

    missing = [ref for ref in sorted(expected) if ref not in found_ids]
    if missing:
        raise BuildReleaseError("镜像归档缺少预期镜像：" + ", ".join(missing))
    for ref, expected_id in sorted(expected.items()):
        if found_ids[ref] != expected_id:
            raise BuildReleaseError(f"镜像归档中的 {ref} 摘要与报告不符")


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
    verify_image_archive(image_archive, report["images"])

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


def resolve_effective_base_ref(args: argparse.Namespace) -> tuple[str | None, str | None]:
    """按参数确定迁移对比基线提交，无法取得时返回失败原因。"""
    if getattr(args, "resolve_baseline", False):
        run_id = args.run_id if getattr(args, "run_id", 0) and args.run_id > 0 else None
        try:
            return resolve_baseline_commit(ROOT, repo=args.repo, current_run_id=run_id), None
        except BuildReleaseError as error:
            return None, str(error)
    return args.base_ref or "HEAD^", None


def cmd_check_rollback(args: argparse.Namespace) -> int:
    base_ref, baseline_error = resolve_effective_base_ref(args)
    if baseline_error:
        compatible, reasons = False, [baseline_error]
    else:
        compatible, reasons = check_rollback_compatibility(ROOT, base_ref=base_ref)
    if compatible:
        print("迁移回退兼容性检查通过")
        return 0
    for reason in reasons:
        print(f"迁移回退兼容性检查失败：{reason}", file=sys.stderr)
    if args.report_out:
        args.report_out.parent.mkdir(parents=True, exist_ok=True)
        diagnostic = build_report(
            args.head_sha,
            args.run_id if args.run_id > 0 else 1,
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
    base_ref, baseline_error = resolve_effective_base_ref(args)
    if baseline_error:
        compatible, reasons = False, [baseline_error]
    else:
        compatible, reasons = check_rollback_compatibility(ROOT, base_ref=base_ref)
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
    rb_base = rb.add_mutually_exclusive_group()
    rb_base.add_argument("--base-ref")
    rb_base.add_argument("--resolve-baseline", action="store_true")
    rb.add_argument("--repo", default=release.REPO)
    rb.add_argument("--head-sha", default="0" * 40)
    rb.add_argument("--run-id", type=int, default=1)
    rb.add_argument("--report-out", type=Path)

    fin = sub.add_parser("finalize", help="生成 report.json 并预校验完整发布清单")
    fin.add_argument("--artifact-dir", type=Path, required=True)
    fin.add_argument("--head-sha", required=True)
    fin.add_argument("--run-id", type=int, required=True)
    fin.add_argument("--workflow-url", default="")
    fin_base = fin.add_mutually_exclusive_group()
    fin_base.add_argument("--base-ref")
    fin_base.add_argument("--resolve-baseline", action="store_true")
    fin.add_argument("--repo", default=release.REPO)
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
