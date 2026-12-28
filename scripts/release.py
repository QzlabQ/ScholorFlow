#!/usr/bin/env python3
"""在授权电脑上校验发布包并按网站、采集顺序部署 ScholarFlow。"""

from __future__ import annotations

import argparse
import hashlib
import json
import os
from pathlib import Path, PurePosixPath
import re
import shlex
import shutil
import subprocess
import sys
import tarfile
import tempfile
from typing import Any


ROOT = Path(__file__).resolve().parents[1]
REPO = "QzlabQ/ScholorFlow"
RELEASE_ROOT = Path("/opt/scholarflow/releases")
INSTALL_ROOT = Path("/opt/scholarflow")
STATE_ROOT = Path("/etc/scholarflow")
IMAGE_KEYS = {"frontend", "web", "worker", "migration", "postgres"}
ROLE_CONFIG = {
    "web": ("deploy/web/compose.yaml", "web"),
    "worker": ("deploy/worker/compose.yaml", "worker"),
}
HEX_40 = re.compile(r"^[0-9a-f]{40}$")
HEX_64 = re.compile(r"^sha256:[0-9a-f]{64}$")
SHA_256 = re.compile(r"^[0-9a-f]{64}$")
HOST = re.compile(r"^[A-Za-z0-9_.@:-]+$")
MIGRATION_NAME = re.compile(r"^backend/db/migration/V([0-9]+)__[A-Za-z0-9_]+\.sql$")


class ReleaseError(Exception):
    """面向操作者的脱敏失败原因。"""


def run_utf8(command: list[str], **kwargs: Any) -> subprocess.CompletedProcess[str]:
    """统一以 UTF-8 解码子进程文本输出，避免受系统默认代码页影响。"""
    return subprocess.run(command, text=True, encoding="utf-8", **kwargs)


def digest(path: Path) -> str:
    sha = hashlib.sha256()
    with path.open("rb") as stream:
        for block in iter(lambda: stream.read(1024 * 1024), b""):
            sha.update(block)
    return sha.hexdigest()


def load_json(path: Path) -> dict[str, Any]:
    try:
        value = json.loads(path.read_text(encoding="utf-8"))
    except (OSError, UnicodeError, json.JSONDecodeError) as error:
        raise ReleaseError(f"无法读取 JSON 清单：{path.name}") from error
    if not isinstance(value, dict):
        raise ReleaseError(f"JSON 清单必须是对象：{path.name}")
    return value


def list_repo_migrations(commit: str | None = None, *, require_repo_default: bool = True) -> set[str] | None:
    """获取目标提交对应的完整 Flyway 迁移文件清单。"""
    if commit and (ROOT / ".git").exists():
        try:
            exists = subprocess.run(
                ["git", "cat-file", "-e", f"{commit}^{{commit}}"],
                cwd=ROOT, check=False, stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL,
            )
            if exists.returncode == 0:
                listed = run_utf8(
                    ["git", "ls-tree", "--name-only", commit, "backend/db/migration/"],
                    cwd=ROOT, check=True, capture_output=True,
                )
                migrations = {
                    line.strip() for line in listed.stdout.splitlines()
                    if MIGRATION_NAME.fullmatch(line.strip())
                }
                if migrations:
                    return migrations
        except (OSError, UnicodeError, subprocess.CalledProcessError):
            pass
    if not require_repo_default:
        return None
    migration_dir = ROOT / "backend/db/migration"
    if migration_dir.is_dir():
        migrations = {
            f"backend/db/migration/{path.name}"
            for path in migration_dir.iterdir()
            if path.is_file() and MIGRATION_NAME.fullmatch(f"backend/db/migration/{path.name}")
        }
        if migrations:
            return migrations
    return None


def validate_manifest(folder: Path, *, require_repo_default: bool = True) -> dict[str, Any]:
    manifest = load_json(folder / "release.json")
    if manifest.get("schema_version") != 1:
        raise ReleaseError("发布包版本不受支持")
    if not HEX_40.fullmatch(str(manifest.get("commit", ""))):
        raise ReleaseError("发布包提交 SHA 无效")
    if manifest.get("source_branch") != "main" or manifest.get("workflow_path") != ".github/workflows/build.yml":
        raise ReleaseError("发布包必须来自 main 分支的 build.yml")
    if manifest.get("workflow_conclusion") != "success" or not str(manifest.get("run_id", "")).isdigit():
        raise ReleaseError("GitHub Actions 构建未成功或运行编号无效")
    if manifest.get("rollback_compatible") is not True:
        raise ReleaseError("构建报告未证明迁移与上一版本兼容")

    checks = manifest.get("checks")
    if not isinstance(checks, list) or not checks:
        raise ReleaseError("发布包缺少检查结果")
    if any(
        not isinstance(row, dict)
        or set(row) != {"name", "conclusion"}
        or not isinstance(row.get("name"), str)
        or row.get("conclusion") != "success"
        for row in checks
    ):
        raise ReleaseError("构建报告包含未通过的检查")

    images = manifest.get("images")
    if not isinstance(images, dict) or set(images) != IMAGE_KEYS:
        raise ReleaseError("发布包必须包含前端、网站、采集和迁移镜像")
    for name, image in images.items():
        if not isinstance(image, dict) or set(image) != {"reference", "image_id"}:
            raise ReleaseError(f"镜像信息无效：{name}")
        if image.get("reference") != f"scholarflow/{name}:{manifest['commit']}":
            raise ReleaseError(f"镜像版本与提交不一致：{name}")
        if not HEX_64.fullmatch(str(image.get("image_id", ""))):
            raise ReleaseError(f"镜像摘要无效：{name}")

    files = manifest.get("files")
    required = {
        "images.tar", "report.json", "deploy/web/compose.yaml",
        "deploy/worker/compose.yaml", "backend/db/permissions.sql",
        "scripts/release.py",
    }
    if not isinstance(files, dict) or not required.issubset(files):
        raise ReleaseError("发布包缺少镜像、报告、Compose 文件或权限脚本")
    actual_files = {
        path.relative_to(folder).as_posix()
        for path in folder.rglob("*")
        if path.is_file() and path.relative_to(folder).as_posix() != "release.json"
    }
    if actual_files != set(files):
        raise ReleaseError("发布包文件与校验清单不一致")
    for name, expected in files.items():
        relative = PurePosixPath(name)
        if (relative.is_absolute() or ".." in relative.parts or "\\" in name
                or (relative.parts and ":" in relative.parts[0])
                or not SHA_256.fullmatch(str(expected))):
            raise ReleaseError("发布包文件清单无效")
        path = folder.joinpath(*relative.parts)
        if not path.is_file() or digest(path) != expected:
            raise ReleaseError(f"发布包文件摘要不符：{name}")

    bundled_migrations = sorted(name for name in files if name.startswith("backend/db/migration/"))
    if not bundled_migrations:
        raise ReleaseError("发布包缺少数据库迁移脚本")
    versions = []
    for name in bundled_migrations:
        match = MIGRATION_NAME.fullmatch(name)
        if not match:
            raise ReleaseError(f"数据库迁移文件名无效：{name}")
        versions.append(int(match.group(1)))
    versions.sort()
    if versions != list(range(1, len(versions) + 1)):
        raise ReleaseError("数据库迁移版本号不连续或存在重复")
    if "migrations" in manifest:
        declared = manifest["migrations"]
        if (not isinstance(declared, list)
                or any(not isinstance(item, str) for item in declared)
                or len(declared) != len(set(declared))
                or sorted(declared) != bundled_migrations):
            raise ReleaseError("发布包迁移清单与实际迁移文件不一致")
    expected_migrations = list_repo_migrations(manifest["commit"], require_repo_default=require_repo_default)
    if expected_migrations is not None and set(bundled_migrations) != expected_migrations:
        missing = sorted(expected_migrations - set(bundled_migrations))
        extra = sorted(set(bundled_migrations) - expected_migrations)
        details = []
        if missing:
            details.append("缺少 " + ", ".join(missing))
        if extra:
            details.append("多出 " + ", ".join(extra))
        raise ReleaseError("发布包数据库迁移与目标提交不一致：" + "；".join(details))

    report = load_json(folder / "report.json")
    if set(report) != {"head_sha", "run_id", "rollback_compatible", "checks", "images"}:
        raise ReleaseError("测试报告包含不受支持的内容")
    if report.get("head_sha") != manifest["commit"] or str(report.get("run_id")) != str(manifest["run_id"]):
        raise ReleaseError("测试报告与发布包提交或运行编号不一致")
    if report.get("rollback_compatible") is not True:
        raise ReleaseError("测试报告未证明迁移与上一版本兼容")
    if report.get("rollback_compatible") != manifest["rollback_compatible"]:
        raise ReleaseError("测试报告与发布包的迁移兼容性结论不一致")
    if report.get("checks") != manifest["checks"] or report.get("images") != images:
        raise ReleaseError("测试报告中的检查或镜像与发布包清单不一致")
    return manifest


def safe_extract(archive: Path, target: Path) -> None:
    try:
        with tarfile.open(archive, "r:gz") as package:
            members = package.getmembers()
            for member in members:
                relative = PurePosixPath(member.name)
                if (relative.is_absolute() or ".." in relative.parts or "\\" in member.name
                        or (relative.parts and ":" in relative.parts[0])
                        or not (member.isfile() or member.isdir())):
                    raise ReleaseError("发布包包含不安全的路径或文件类型")
            for member in members:
                destination = target.joinpath(*PurePosixPath(member.name).parts)
                if member.isdir():
                    destination.mkdir(parents=True, exist_ok=True)
                else:
                    source = package.extractfile(member)
                    if source is None:
                        raise ReleaseError("发布包文件无法读取")
                    destination.parent.mkdir(parents=True, exist_ok=True)
                    with source, destination.open("wb") as output:
                        shutil.copyfileobj(source, output)
    except (tarfile.TarError, OSError) as error:
        raise ReleaseError("无法读取发布包") from error


def pack(args: argparse.Namespace) -> None:
    try:
        run = run_utf8(
            ["gh", "api", f"repos/{REPO}/actions/runs/{args.run_id}"],
            check=True, capture_output=True,
        )
        metadata = json.loads(run.stdout)
    except (OSError, UnicodeError, subprocess.CalledProcessError, json.JSONDecodeError) as error:
        raise ReleaseError("无法从 GitHub 核验构建运行") from error
    if metadata.get("path") != ".github/workflows/build.yml" or metadata.get("head_branch") != "main" or metadata.get("conclusion") != "success":
        raise ReleaseError("指定运行不是 main 上成功完成的 build.yml")
    commit = str(metadata.get("head_sha", ""))
    if not HEX_40.fullmatch(commit):
        raise ReleaseError("GitHub 构建提交 SHA 无效")
    try:
        head = run_utf8(["git", "rev-parse", "HEAD"], cwd=ROOT, check=True, capture_output=True).stdout.strip()
        dirty = run_utf8(["git", "status", "--porcelain"], cwd=ROOT, check=True, capture_output=True).stdout
    except (OSError, UnicodeError, subprocess.CalledProcessError) as error:
        raise ReleaseError("无法核验当前源码") from error
    if head != commit or dirty:
        raise ReleaseError("工作区必须干净，且检出 GitHub 构建对应的提交")
    artifact = args.artifact_dir.resolve()
    report_path = artifact / "report.json"
    image_archive = artifact / "images.tar"
    if not report_path.is_file() or not image_archive.is_file():
        raise ReleaseError("构建产物目录需要 report.json 和 images.tar")
    report = load_json(report_path)
    if report.get("head_sha") != commit or str(report.get("run_id")) != str(args.run_id):
        raise ReleaseError("构建报告与 GitHub Actions 运行不一致")
    if report.get("rollback_compatible") is not True or not isinstance(report.get("checks"), list):
        raise ReleaseError("构建报告缺少迁移兼容性或检查结果")

    with tempfile.TemporaryDirectory(prefix="scholarflow-release-") as temp:
        package = Path(temp)
        shutil.copy2(image_archive, package / "images.tar")
        shutil.copy2(report_path, package / "report.json")
        for relative in (
            "deploy/web/compose.yaml", "deploy/worker/compose.yaml",
            "backend/db/migration", "backend/db/permissions.sql", "scripts/release.py",
        ):
            source = ROOT / relative
            destination = package / relative
            if source.is_dir():
                shutil.copytree(source, destination)
            else:
                destination.parent.mkdir(parents=True, exist_ok=True)
                shutil.copy2(source, destination)
        manifest_files = {
            path.relative_to(package).as_posix(): digest(path)
            for path in sorted(package.rglob("*")) if path.is_file()
        }
        migrations = sorted(name for name in manifest_files if MIGRATION_NAME.fullmatch(name))
        images = report.get("images", {})
        manifest = {
            "schema_version": 1,
            "commit": commit,
            "run_id": int(args.run_id),
            "source_branch": metadata["head_branch"],
            "workflow_path": metadata["path"],
            "workflow_conclusion": metadata["conclusion"],
            "workflow_url": metadata.get("html_url", ""),
            "rollback_compatible": True,
            "checks": report["checks"],
            "images": images,
            "migrations": migrations,
            "files": manifest_files,
        }
        (package / "release.json").write_text(json.dumps(manifest, ensure_ascii=False, indent=2) + "\n", encoding="utf-8")
        validate_manifest(package)
        args.output.parent.mkdir(parents=True, exist_ok=True)
        with tarfile.open(args.output, "w:gz") as archive:
            for path in sorted(package.rglob("*")):
                archive.add(path, arcname=path.relative_to(package).as_posix(), recursive=False)
    print(f"发布包已创建并校验：{args.output}")


def verify_archive(archive: Path) -> dict[str, Any]:
    with tempfile.TemporaryDirectory(prefix="scholarflow-verify-") as temp:
        folder = Path(temp)
        safe_extract(archive, folder)
        return validate_manifest(folder)


def ssh(host: str, command: str, *, capture: bool = False) -> subprocess.CompletedProcess[str]:
    if not HOST.fullmatch(host):
        raise ReleaseError("SSH 主机格式无效")
    try:
        return run_utf8(
            ["ssh", "-o", "BatchMode=yes", "-o", "StrictHostKeyChecking=yes", host, command],
            check=True, capture_output=capture,
        )
    except (OSError, UnicodeError, subprocess.CalledProcessError) as error:
        raise ReleaseError(f"SSH 操作失败：{host}") from error


def stage(host: str, archive: Path, commit: str) -> str:
    path = f"/tmp/scholarflow-release-{commit}.tar.gz"
    helper = Path(__file__).resolve()
    manifest = verify_archive(archive)
    if digest(helper) != manifest["files"].get("scripts/release.py"):
        raise ReleaseError("部署脚本与发布包版本不一致")
    try:
        run_utf8(
            ["scp", "-o", "BatchMode=yes", "-o", "StrictHostKeyChecking=yes", str(archive), f"{host}:{path}"],
            check=True, capture_output=True,
        )
        run_utf8(
            ["scp", "-o", "BatchMode=yes", "-o", "StrictHostKeyChecking=yes", str(helper), f"{host}:/tmp/scholarflow-release.py"],
            check=True, capture_output=True,
        )
    except (OSError, UnicodeError, subprocess.CalledProcessError) as error:
        raise ReleaseError(f"无法传送发布包到 {host}") from error
    release_dir = f"{RELEASE_ROOT.as_posix()}/{commit}"
    command = (
        f"sudo -n mkdir -p {shlex.quote(RELEASE_ROOT.as_posix())} && "
        f"sudo -n python3 /tmp/scholarflow-release.py unpack --bundle {shlex.quote(path)} --target {shlex.quote(release_dir)} && "
        f"sudo -n python3 {shlex.quote(release_dir + '/scripts/release.py')} "
        f"host-verify --release {shlex.quote(release_dir)} && "
        f"sudo -n rm -f {shlex.quote(path)} /tmp/scholarflow-release.py"
    )
    ssh(host, command)
    return release_dir


def remote_action(host: str, release_dir: str, action: str) -> str:
    command = (
        f"sudo -n python3 {shlex.quote(release_dir + '/scripts/release.py')} "
        f"host-{action} --release {shlex.quote(release_dir)}"
    )
    return ssh(host, command, capture=True).stdout.strip()


def deploy_sequence(
    web_host: str,
    worker_host: str | None,
    commit: str,
    stage_host: Any,
    action: Any,
) -> None:
    web_dir = stage_host(web_host, commit)
    web_before = action(web_host, web_dir, "version-web")
    if worker_host:
        worker_dir = stage_host(worker_host, commit)
        worker_before = action(worker_host, worker_dir, "version-worker")
        if not worker_before and web_before and web_before != commit:
            raise ReleaseError("首次开通采集主机必须使用网站当前发布包")
        action(worker_host, worker_dir, "stop-worker")

    updated: list[tuple[str, str, str]] = []
    try:
        if web_before != commit:
            updated.append((web_host, web_dir, "web"))
            try:
                action(web_host, web_dir, "deploy-web")
            except ReleaseError as failure:
                # SSH 断开后远端可能仍在执行，不凭旧版记录重启采集。
                try:
                    actual = action(web_host, web_dir, "check-web")
                except ReleaseError:
                    actual = None
                if actual and actual == web_before:
                    updated.clear()
                raise ReleaseError(f"{failure}，网站复核结果为 {actual or '未确认'}") from failure
        if action(web_host, web_dir, "check-web") != commit:
            raise ReleaseError("网站主机已部署版本与发布包不一致")
        if worker_host:
            if worker_before != commit:
                updated.append((worker_host, worker_dir, "worker"))
            action(worker_host, worker_dir, "deploy-worker")
            if action(worker_host, worker_dir, "check-worker") != commit:
                raise ReleaseError("采集主机已部署版本与发布包不一致")
    except ReleaseError as failure:
        failed = []
        for host, folder, role in reversed(updated):
            try:
                action(host, folder, "rollback-" + role)
            except ReleaseError:
                failed.append(role)
        result = "已执行回退" if updated else "未执行回退"
        if failed:
            result = f"{'、'.join(failed)} 回退未确认"
        raise ReleaseError(f"{failure}。{result}，请核对主机状态后再恢复任务领取") from failure


def deploy(args: argparse.Namespace) -> None:
    if not args.web_only and not args.worker_host:
        raise ReleaseError("采集主机地址不能为空")
    if args.worker_host and not args.worker_drained:
        raise ReleaseError("请先暂停任务领取并确认当前批次已提交或回滚，再传入 --worker-drained")
    manifest = verify_archive(args.bundle)
    commit = manifest["commit"]
    bundle = args.bundle.resolve()
    deploy_sequence(args.web_host, args.worker_host, commit,
                    lambda host, tag: stage(host, bundle, tag), remote_action)
    scope = "网站与采集均" if args.worker_host else "仅网站"
    print(f"{scope}已验证，版本 {commit}")


def quick_check(args: argparse.Namespace) -> None:
    if args.web_host and args.worker_host and not (args.host or args.role):
        hosts = {"web": args.web_host, "worker": args.worker_host}
    elif args.role and args.host and not (args.web_host or args.worker_host):
        hosts = {args.role: args.host}
    else:
        raise ReleaseError("请同时指定 --web-host 和 --worker-host，或用 --role 和 --host 核验单机")
    versions = {}
    for role, host in hosts.items():
        result = remote_action(host, f"/opt/scholarflow/current-{role}", "inspect-" + role)
        tag, _, run_id = result.partition(" ")
        if not HEX_40.fullmatch(tag) or not run_id.isdigit():
            raise ReleaseError(f"{role} 版本或构建编号无效")
        versions[role] = (tag, run_id)
        print(f"{role} 健康检查通过，版本 {tag}，Actions 运行 {run_id}")
    if len(set(versions.values())) != 1:
        raise ReleaseError("网站与采集版本或构建编号不一致")
    print("双机版本一致" if len(hosts) == 2 else "仅核验单机，未比较双机版本")


def env_tag(path: Path) -> str:
    if not path.is_file():
        raise ReleaseError(f"主机环境文件不存在：{path}")
    matches = re.findall(r"(?m)^SF_IMAGE_TAG=(.*)$", path.read_text(encoding="utf-8"))
    if len(matches) != 1:
        raise ReleaseError("主机环境文件必须且只能包含一个 SF_IMAGE_TAG")
    return matches[0].strip()


def write_private_file(path: Path, content: str) -> None:
    temp = path.with_name(path.name + ".release-tmp")
    try:
        temp.write_text(content, encoding="utf-8")
        temp.chmod(0o600)
        temp.replace(path)
    except OSError:
        temp.unlink(missing_ok=True)
        raise


def replace_symlink(link_path: Path, target: Path) -> None:
    temp = link_path.with_name(link_path.name + ".new")
    try:
        temp.unlink(missing_ok=True)
        temp.symlink_to(target, target_is_directory=True)
        temp.replace(link_path)
    except OSError:
        temp.unlink(missing_ok=True)
        raise


def snapshot_file(path: Path) -> tuple[bool, bytes, int]:
    if not path.is_file():
        return (False, b"", 0o600)
    return (True, path.read_bytes(), path.stat().st_mode & 0o777)


def restore_file(path: Path, snapshot: tuple[bool, bytes, int]) -> None:
    existed, content, mode = snapshot
    if not existed:
        path.unlink(missing_ok=True)
        return
    temp = path.with_name(path.name + ".release-tmp")
    try:
        temp.write_bytes(content)
        temp.chmod(mode)
        temp.replace(path)
    except OSError:
        temp.unlink(missing_ok=True)
        raise


def snapshot_link(path: Path) -> tuple[str, Path | bytes | None]:
    if path.is_symlink():
        return ("symlink", path.readlink())
    if path.is_file():
        return ("file", path.read_bytes())
    return ("missing", None)


def restore_link(path: Path, snapshot: tuple[str, Path | bytes | None]) -> None:
    kind, value = snapshot
    if kind == "missing":
        path.unlink(missing_ok=True)
        return
    if kind == "symlink" and isinstance(value, Path):
        replace_symlink(path, value)
        return
    if kind == "file" and isinstance(value, bytes):
        temp = path.with_name(path.name + ".new")
        try:
            temp.write_bytes(value)
            temp.replace(path)
        except OSError:
            temp.unlink(missing_ok=True)
            raise


def update_env_tag(path: Path, commit: str) -> str:
    previous = env_tag(path)
    content = path.read_text(encoding="utf-8")
    updated = re.sub(r"(?m)^SF_IMAGE_TAG=.*$", f"SF_IMAGE_TAG={commit}", content)
    temp = path.with_name(path.name + ".release-tmp")
    try:
        temp.write_text(updated, encoding="utf-8")
        temp.chmod(path.stat().st_mode & 0o777)
        temp.replace(path)
    except OSError:
        temp.unlink(missing_ok=True)
        raise
    return previous


def docker_compose(role: str, tag: str, action: list[str]) -> subprocess.CompletedProcess[str]:
    compose, env_name = ROLE_CONFIG[role]
    if tag == "unused":
        # 首次部署尚无 current-worker，此时只查询容器状态。
        current = INSTALL_ROOT / f"current-{role}"
        folder = current.resolve() if current.is_symlink() else ROOT
    elif HEX_40.fullmatch(tag):
        folder = RELEASE_ROOT / tag
    else:
        raise ReleaseError(f"{role} 镜像版本无效")
    if not (folder / compose).is_file():
        raise ReleaseError(f"缺少 {role} 对应版本的 Compose 配置")
    env_file = STATE_ROOT / f"{env_name}.env"
    if not env_file.is_file():
        raise ReleaseError(f"缺少主机配置：{env_file}")
    environment = dict(os.environ, SF_IMAGE_TAG=tag)
    command = ["docker", "compose", "--env-file", str(env_file), "-f", str(folder / compose), *action]
    try:
        return run_utf8(command, cwd=folder, env=environment, capture_output=True, check=True)
    except (OSError, UnicodeError, subprocess.CalledProcessError) as error:
        raise ReleaseError(f"{role} Compose 操作失败") from error


def verify_host_images(manifest: dict[str, Any]) -> None:
    try:
        for image in manifest["images"].values():
            inspect = run_utf8(
                ["docker", "image", "inspect", image["reference"], "--format", "{{.Id}}"],
                check=True, capture_output=True,
            )
            if inspect.stdout.strip() != image["image_id"]:
                raise ReleaseError("主机上的镜像摘要与发布清单不符")
    except (OSError, UnicodeError, subprocess.CalledProcessError) as error:
        raise ReleaseError("主机无法核对发布镜像") from error


def host_verify(args: argparse.Namespace) -> None:
    manifest = validate_manifest(args.release)
    try:
        subprocess.run(["docker", "load", "-i", str(args.release / "images.tar")], check=True, stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL)
    except (OSError, subprocess.CalledProcessError) as error:
        raise ReleaseError("主机无法加载发布镜像") from error
    verify_host_images(manifest)
    print("发布包和五个镜像均已核验")


def host_migrate(release: Path, manifest: dict[str, Any]) -> None:
    env_file = STATE_ROOT / "migration.env"
    if not env_file.is_file() or env_file.stat().st_mode & 0o077:
        raise ReleaseError("迁移配置缺失或权限过宽，要求仅授权账号可读写")
    if not (STATE_ROOT / "rds-ca.crt").is_file():
        raise ReleaseError("RDS TLS CA 证书不存在")
    image = manifest["images"]["migration"]["reference"]
    sql = release / "backend/db/migration"
    command = [
        "docker", "run", "--rm", "--network", "host", "--env-file", str(env_file),
        "-v", "/etc/scholarflow/rds-ca.crt:/rds-ca.crt:ro",
        "-v", f"{sql}:/flyway/sql:ro", image, "migrate",
    ]
    try:
        subprocess.run(command, check=True, stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL)
        subprocess.run([
            "docker", "run", "--rm", "--network", "host", "--env-file", str(env_file),
            "-v", "/etc/scholarflow/rds-ca.crt:/rds-ca.crt:ro",
            "-v", f"{sql}:/flyway/sql:ro", image, "validate",
        ], check=True, stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL)
        subprocess.run([
            "docker", "run", "--rm", "--network", "host", "--env-file", str(env_file),
            "-v", "/etc/scholarflow/rds-ca.crt:/rds-ca.crt:ro",
            "-v", f"{release / 'backend/db/permissions.sql'}:/migrations/permissions.sql:ro",
            manifest["images"]["postgres"]["reference"],
            "psql", "-XqwAt", "-v", "ON_ERROR_STOP=1", "-f", "/migrations/permissions.sql",
        ], check=True, stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL)
    except (OSError, subprocess.CalledProcessError) as error:
        raise ReleaseError("数据库迁移或校验失败，网站与采集均保持旧版本") from error


def validate_release_target(tag: str) -> tuple[Path, dict[str, Any]]:
    if not HEX_40.fullmatch(tag):
        raise ReleaseError("先前版本标记无效")
    target = RELEASE_ROOT / tag
    if not target.is_dir():
        raise ReleaseError("先前版本的发布包已不存在")
    target_manifest = validate_manifest(target, require_repo_default=False)
    if target_manifest["commit"] != tag:
        raise ReleaseError("先前版本的发布清单与目录提交不一致")
    verify_host_images(target_manifest)
    return target, target_manifest


def unpack_bundle(bundle: Path, target: Path) -> None:
    incoming = verify_archive(bundle)
    if target.exists():
        if any(target.iterdir()):
            if (target / "release.json").exists():
                if validate_manifest(target) != incoming:
                    raise ReleaseError("同一提交已存在不同的发布包，拒绝覆盖")
                return
            raise ReleaseError("目标发布目录已存在不完整或未知内容，请清理后重试")
        target.rmdir()
    staging: Path | None = None
    try:
        target.parent.mkdir(parents=True, exist_ok=True)
        staging = Path(tempfile.mkdtemp(prefix=f".{target.name}.unpack-", dir=target.parent))
        staging.chmod(0o755)
        safe_extract(bundle, staging)
        extracted = validate_manifest(staging)
        if extracted != incoming:
            raise ReleaseError("解压后的发布包与原校验清单不一致")
        staging.rename(target)
        staging = None
    except OSError as error:
        raise ReleaseError("发布包解压或切换正式目录失败，请确认磁盘空间和权限后重试") from error
    finally:
        if staging is not None:
            shutil.rmtree(staging, ignore_errors=True)


def host_deploy(args: argparse.Namespace, role: str) -> None:
    manifest = validate_manifest(args.release)
    commit = manifest["commit"]
    active = STATE_ROOT / f"active-{role}-sha"
    previous_file = STATE_ROOT / f"previous-{role}-tag"
    current = INSTALL_ROOT / f"current-{role}"
    env_file = STATE_ROOT / f"{role}.env"
    prior_tag = env_tag(env_file)
    if prior_tag:
        validate_release_target(prior_tag)
        docker_compose(role, prior_tag, ["config", "--quiet"])
    docker_compose(role, commit, ["config", "--quiet"])
    if role == "web":
        host_migrate(args.release, manifest)
    previous_snapshot = snapshot_file(previous_file)
    active_snapshot = snapshot_file(active)
    current_snapshot = snapshot_link(current)
    try:
        prior_tag = update_env_tag(env_file, commit)
    except OSError as error:
        raise ReleaseError(f"{role} 更新环境配置失败，未改动运行中的服务") from error
    try:
        docker_compose(role, commit, ["up", "-d", "--wait", "--wait-timeout", "180"])
        docker_compose(role, commit, ["ps", "--format", "json"])
        if prior_tag != commit:
            write_private_file(previous_file, prior_tag + "\n")
        replace_symlink(current, args.release)
        write_private_file(active, commit + "\n")
    except (ReleaseError, OSError) as failure:
        restored = True
        try:
            if prior_tag:
                validate_release_target(prior_tag)
                update_env_tag(env_file, prior_tag)
                docker_compose(role, prior_tag, ["up", "-d", "--wait", "--wait-timeout", "180"])
            else:
                update_env_tag(env_file, "")
                docker_compose(role, commit, ["down"])
        except (ReleaseError, OSError):
            restored = False
        for restore_fn, path, snap in (
            (restore_file, previous_file, previous_snapshot),
            (restore_link, current, current_snapshot),
            (restore_file, active, active_snapshot),
        ):
            try:
                restore_fn(path, snap)
            except OSError:
                restored = False
        reason = "版本记录或发布目录更新失败" if isinstance(failure, OSError) else "健康验证失败"
        if restored:
            raise ReleaseError(f"{role} {reason}，已恢复原镜像配置、版本记录或停止未验证服务") from failure
        raise ReleaseError(f"{role} {reason}，未能确认旧版恢复状态") from failure
    print(f"{role} 已验证并记录版本 {commit}")


def host_rollback(args: argparse.Namespace, role: str) -> None:
    active_file = STATE_ROOT / f"active-{role}-sha"
    current = INSTALL_ROOT / f"current-{role}"
    env_file = STATE_ROOT / f"{role}.env"
    # SHA 记录本身可能就是核验失败的原因，优先核对实际发布目录。
    if current.is_symlink():
        installed = current.resolve()
        if installed.parent != RELEASE_ROOT or not HEX_40.fullmatch(installed.name):
            raise ReleaseError(f"{role} 当前发布目录无效")
        active_tag = installed.name
    else:
        active_tag = active_file.read_text(encoding="utf-8").strip() if active_file.is_file() else ""
    # 人工回退从 current-* 调用，自动回退只撤销本次发布。
    automatic = args.release != current
    if automatic and (not HEX_40.fullmatch(args.release.name) or args.release.parent != RELEASE_ROOT):
        raise ReleaseError("自动回退的发布目录无效")
    if automatic and args.release.name != active_tag:
        raise ReleaseError(f"{role} 当前版本与本次发布不符，停止回退")
    previous = STATE_ROOT / f"previous-{role}-tag"
    if not previous.is_file():
        raise ReleaseError(f"没有可恢复的 {role} 版本记录")
    tag = previous.read_text(encoding="utf-8").strip()
    if not tag and automatic:
        docker_compose(role, active_tag, ["down"])
        update_env_tag(env_file, "")
        current.unlink(missing_ok=True)
        active_file.unlink(missing_ok=True)
        previous.unlink()
        print(f"{role} 首次部署已撤销")
        return
    if not HEX_40.fullmatch(tag):
        raise ReleaseError("先前版本标记无效")
    if tag == active_tag:
        raise ReleaseError("上一版本与当前版本相同，拒绝回退")
    target, _ = validate_release_target(tag)
    previous_snapshot = snapshot_file(previous)
    active_snapshot = snapshot_file(active_file)
    current_snapshot = snapshot_link(current)
    try:
        update_env_tag(env_file, tag)
    except OSError as error:
        raise ReleaseError(f"{role} 回退环境配置更新失败，未改动运行中的服务") from error
    try:
        docker_compose(role, tag, ["config", "--quiet"])
        docker_compose(role, tag, ["up", "-d", "--wait", "--wait-timeout", "180"])
        replace_symlink(current, target)
        write_private_file(active_file, tag + "\n")
        previous.unlink()
    except (ReleaseError, OSError) as failure:
        if active_tag and HEX_40.fullmatch(active_tag):
            try:
                validate_release_target(active_tag)
                update_env_tag(env_file, active_tag)
                docker_compose(role, active_tag, ["up", "-d", "--wait", "--wait-timeout", "180"])
            except (ReleaseError, OSError):
                pass
        for restore_fn, path, snap in (
            (restore_link, current, current_snapshot),
            (restore_file, active_file, active_snapshot),
            (restore_file, previous, previous_snapshot),
        ):
            try:
                restore_fn(path, snap)
            except OSError:
                pass
        reason = "回退版本记录更新失败" if isinstance(failure, OSError) else "回退健康检查失败"
        raise ReleaseError(f"{role} {reason}，已尝试恢复当前版本") from failure
    print(f"{role} 已恢复到 {tag}。数据库迁移不会自动降级")


def installed_version(role: str) -> str:
    path = STATE_ROOT / f"active-{role}-sha"
    current = INSTALL_ROOT / f"current-{role}"
    tag = env_tag(STATE_ROOT / f"{role}.env")
    if not path.exists() and not current.is_symlink() and not current.exists() and not tag:
        return ""
    if (not HEX_40.fullmatch(tag) or not path.is_file()
            or path.read_text(encoding="utf-8").strip() != tag
            or not current.is_symlink() or current.resolve() != RELEASE_ROOT / tag):
        raise ReleaseError(f"{role} 版本记录、配置或发布目录不一致")
    return tag


def check_running(role: str) -> str:
    tag = installed_version(role)
    if not tag:
        raise ReleaseError(f"{role} 尚未部署")
    result = docker_compose(role, tag, ["ps", "--format", "json"])
    try:
        rows = [json.loads(line) for line in result.stdout.splitlines() if line.strip()]
    except json.JSONDecodeError as error:
        raise ReleaseError("远端 Compose 状态格式无效") from error
    remaining = {"frontend", "web"} if role == "web" else {"worker"}
    for row in rows:
        service = row.get("Service") if isinstance(row, dict) else None
        if (not isinstance(service, str) or service not in remaining
                or row.get("State") != "running" or row.get("Health") != "healthy"
                or row.get("Image") != f"scholarflow/{service}:{tag}"):
            raise ReleaseError(f"{role} 容器状态或镜像版本不符")
        remaining.remove(service)
    if remaining:
        raise ReleaseError(f"{role} 缺少运行中的服务")
    return tag


class MockHost:
    def __init__(self, role: str, version: str) -> None:
        self.role = role
        self.version = version
        self.running = bool(version)
        self.previous = version


def run_mock() -> dict[str, Any]:
    old = "a" * 40
    new = "b" * 40
    report: dict[str, Any] = {"scenarios": []}

    invalid_events: list[str] = []
    with tempfile.TemporaryDirectory(prefix="scholarflow-mock-invalid-") as temp:
        Path(temp, "release.json").write_text('{"schema_version":0}\n', encoding="utf-8")
        try:
            validate_manifest(Path(temp))
        except ReleaseError:
            report["scenarios"].append({"name": "manifest-mismatch", "passed": not invalid_events, "events": invalid_events})

    for name in (
        "web-failure-keeps-worker-old", "web-version-mismatch-keeps-worker-stopped",
        "staged-open-and-match-version", "worker-failure-rolls-back-both",
        "web-version-read-failure", "worker-reply-lost", "web-reply-lost",
        "web-reply-and-check-lost", "dual-update", "late-worker-failure",
    ):
        staged = name in ("staged-open-and-match-version", "late-worker-failure")
        initial = "" if staged else old
        web, worker = MockHost("web", initial), MockHost("worker", initial)
        events: list[str] = []

        def mock_stage(host: str, tag: str) -> str:
            events.append("stage-" + host)
            return "mock/" + host + "/" + tag

        def mock_action(host: str, folder: str, action_name: str) -> str:
            del folder
            events.append(action_name)
            target = web if host == "web" else worker
            if action_name.startswith("version-"):
                return target.version
            if action_name.startswith("check-"):
                if name in ("web-version-read-failure", "web-reply-and-check-lost"):
                    raise ReleaseError("simulated version read failure")
                if name == "web-version-mismatch-keeps-worker-stopped":
                    return old
                return target.version if target.running else ""
            if action_name == "stop-worker":
                target.running = False
            elif action_name == "deploy-web":
                if name == "web-failure-keeps-worker-old":
                    raise ReleaseError("simulated web health failure")
                target.previous = target.version
                target.version = new
                target.running = True
                if name in ("web-reply-lost", "web-reply-and-check-lost"):
                    raise ReleaseError("simulated lost web response")
            elif action_name in ("rollback-web", "rollback-worker"):
                if target.version == new:
                    target.version = target.previous
                    target.running = bool(target.version)
            elif action_name == "deploy-worker":
                target.previous = target.version
                target.version = new
                target.running = True
                if name in ("worker-reply-lost", "late-worker-failure"):
                    raise ReleaseError("simulated lost worker response")
                if name == "worker-failure-rolls-back-both":
                    target.version = old
                    raise ReleaseError("simulated worker update failure and rollback")
            else:
                raise AssertionError(action_name)
            return ""

        failed = False
        try:
            if staged:
                deploy_sequence("web", None, new, mock_stage, mock_action)
                if worker.running or worker.version or any("worker" in event for event in events):
                    raise AssertionError("网站单独部署时不应访问采集主机")
            deploy_sequence("web", "worker", new, mock_stage, mock_action)
        except ReleaseError:
            failed = True
        if name == "web-failure-keeps-worker-old":
            passed = web.version == worker.version == old and not worker.running and events[-1] == "check-web"
        elif name.startswith("web-"):
            passed = (web.version == worker.version == old and not worker.running
                      and events[-2:] == ["check-web", "rollback-web"] and "deploy-worker" not in events)
        elif name in ("staged-open-and-match-version", "dual-update"):
            passed = (web.version == worker.version == new and worker.running and web.running
                      and events.count("deploy-web") == 1 and events[-1] == "check-worker")
        elif name == "late-worker-failure":
            passed = (web.version == new and web.running and not worker.version and not worker.running
                      and "rollback-web" not in events and events.count("deploy-web") == 1)
        else:
            passed = (web.version == worker.version == old and worker.running
                      and events[-3:] == ["deploy-worker", "rollback-worker", "rollback-web"])
        passed = passed and failed == (name not in ("staged-open-and-match-version", "dual-update"))
        report["scenarios"].append({"name": name, "passed": passed, "events": events})
    report["passed"] = all(row["passed"] for row in report["scenarios"])
    return report


def parser() -> argparse.ArgumentParser:
    root = argparse.ArgumentParser(description="核验与分阶段发布 ScholarFlow，不在 GitHub Actions 保存部署密钥")
    commands = root.add_subparsers(dest="command", required=True)
    verify = commands.add_parser("verify", help="核验发布包及其 SHA-256 清单")
    verify.add_argument("bundle", type=Path)
    package = commands.add_parser("package", help="从 main 上成功的 build.yml 运行生成发布包")
    package.add_argument("--run-id", required=True)
    package.add_argument("--artifact-dir", required=True, type=Path)
    package.add_argument("--output", required=True, type=Path)
    deploy_parser = commands.add_parser("deploy", help="停止采集、迁移、部署网站并验证后部署采集")
    deploy_parser.add_argument("--bundle", required=True, type=Path)
    deploy_parser.add_argument("--web-host", required=True)
    scope = deploy_parser.add_mutually_exclusive_group(required=True)
    scope.add_argument("--worker-host")
    scope.add_argument("--web-only", action="store_true", help="采集主机尚未开通时只发布网站")
    deploy_parser.add_argument("--worker-drained", action="store_true")
    unpack_parser = commands.add_parser("unpack", help=argparse.SUPPRESS)
    unpack_parser.add_argument("--bundle", required=True, type=Path)
    unpack_parser.add_argument("--target", required=True, type=Path)
    check = commands.add_parser("quick-check", help="核对容器健康状态与运行版本")
    check.add_argument("--role", choices=("web", "worker"))
    check.add_argument("--host")
    check.add_argument("--web-host")
    check.add_argument("--worker-host")
    rollback = commands.add_parser("rollback", help="恢复指定主机的上一软件版本")
    rollback.add_argument("--role", choices=("web", "worker"), required=True)
    rollback.add_argument("--host", required=True)
    mock = commands.add_parser("mock", help="运行本地双机发布与失败恢复模拟")
    mock.add_argument("--output", type=Path)
    for name in ("host-verify", "host-stop-worker", "host-version-web", "host-version-worker",
                 "host-check-web", "host-check-worker", "host-inspect-web", "host-inspect-worker",
                 "host-deploy-web", "host-deploy-worker", "host-rollback-web", "host-rollback-worker"):
        host = commands.add_parser(name, help=argparse.SUPPRESS)
        host.add_argument("--release", type=Path, required=True)
    return root


def main(argv: list[str] | None = None) -> int:
    args = parser().parse_args(argv)
    try:
        if args.command == "verify":
            manifest = verify_archive(args.bundle)
            print(f"发布包校验通过：提交 {manifest['commit']}，Actions 运行 {manifest['run_id']}")
        elif args.command == "package":
            pack(args)
        elif args.command == "unpack":
            unpack_bundle(args.bundle, args.target)
        elif args.command == "deploy":
            deploy(args)
        elif args.command == "quick-check":
            quick_check(args)
        elif args.command == "rollback":
            manifest_dir = "/opt/scholarflow/current-" + args.role
            remote_action(args.host, manifest_dir, "rollback-" + args.role)
        elif args.command == "mock":
            report = run_mock()
            rendered = json.dumps(report, ensure_ascii=False, indent=2) + "\n"
            if args.output:
                args.output.parent.mkdir(parents=True, exist_ok=True)
                args.output.write_text(rendered, encoding="utf-8")
            print(rendered, end="")
            if not report["passed"]:
                return 1
        elif args.command == "host-verify":
            host_verify(args)
        elif args.command == "host-stop-worker":
            result = docker_compose("worker", "unused", ["ps", "--status", "running", "--services"])
            if "worker" in result.stdout.splitlines():
                docker_compose("worker", "unused", ["stop", "--timeout", "90", "worker"])
        elif args.command.startswith("host-version-"):
            role = args.command.removeprefix("host-version-")
            tag = installed_version(role)
            if tag:
                validate_release_target(tag)
                docker_compose(role, tag, ["config", "--quiet"])
            new_manifest = validate_manifest(args.release)
            docker_compose(role, new_manifest["commit"], ["config", "--quiet"])
            print(tag)
        elif args.command.startswith("host-check-"):
            print(check_running(args.command.removeprefix("host-check-")))
        elif args.command.startswith("host-inspect-"):
            tag = check_running(args.command.removeprefix("host-inspect-"))
            _, manifest = validate_release_target(tag)
            print(tag, manifest["run_id"])
        elif args.command == "host-deploy-web":
            host_deploy(args, "web")
        elif args.command == "host-deploy-worker":
            host_deploy(args, "worker")
        elif args.command.startswith("host-rollback-"):
            host_rollback(args, args.command.removeprefix("host-rollback-"))
    except ReleaseError as error:
        print(f"release: {error}", file=sys.stderr)
        return 2
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
