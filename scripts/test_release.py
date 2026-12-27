"""发布包核验及部署失败保护的离线检查。"""

import hashlib
import io
import json
from pathlib import Path
import sys
import tarfile
import tempfile
from types import SimpleNamespace
import unittest
from unittest.mock import patch

from scripts import release


def put(path: Path, content: bytes) -> None:
    path.parent.mkdir(parents=True, exist_ok=True)
    path.write_bytes(content)


def make_release(
    folder: Path,
    commit: str = "b" * 40,
    compose_override: dict[str, bytes] | None = None,
    migrations: list[str] | None = None,
    include_declared_migrations: bool = False,
) -> dict:
    contents = {
        "images.tar": b"test image archive",
        "deploy/web/compose.yaml": b"web compose",
        "deploy/worker/compose.yaml": b"worker compose",
        "scripts/release.py": b"release tool",
        "backend/db/permissions.sql": b"select 1;",
    }
    if compose_override:
        contents.update(compose_override)
    migration_paths = sorted(migrations if migrations is not None else (release.list_repo_migrations(commit) or set()))
    for version, name in enumerate(migration_paths, 1):
        contents[name] = f"-- migration {version}".encode()
    for name, content in contents.items():
        put(folder / name, content)
    report = {
        "head_sha": commit,
        "run_id": 12345,
        "rollback_compatible": True,
        "checks": [{"name": "isolated-deploy", "conclusion": "success"}],
    }
    images = {
        name: {
            "reference": f"scholarflow/{name}:{commit}",
            "image_id": "sha256:" + f"{index:064x}",
        }
        for index, name in enumerate(sorted(release.IMAGE_KEYS), 1)
    }
    report["images"] = images
    put(folder / "report.json", (json.dumps(report) + "\n").encode())
    manifest = {
        "schema_version": 1,
        "commit": commit,
        "run_id": 12345,
        "source_branch": "main",
        "workflow_path": ".github/workflows/build.yml",
        "workflow_conclusion": "success",
        "rollback_compatible": True,
        "checks": report["checks"],
        "images": images,
        "files": {
            name: hashlib.sha256((folder / name).read_bytes()).hexdigest()
            for name in contents | {"report.json": b""}
        },
    }
    if include_declared_migrations:
        manifest["migrations"] = migration_paths
    put(folder / "release.json", (json.dumps(manifest) + "\n").encode())
    return manifest


class ReleaseTests(unittest.TestCase):
    def test_ssh_decodes_chinese_remote_output_as_utf8(self):
        remote = SimpleNamespace(stdout="网站已恢复\n", returncode=0)
        with patch.object(release.subprocess, "run", return_value=remote) as run:
            result = release.ssh("web.example", "rollback", capture=True)

        self.assertEqual(result.stdout, "网站已恢复\n")
        self.assertEqual(run.call_args.kwargs["encoding"], "utf-8")
        self.assertTrue(run.call_args.kwargs["text"])

    def test_run_utf8_decodes_chinese_bytes_without_locale_failure(self):
        result = release.run_utf8(
            [
                sys.executable,
                "-c",
                "import sys; sys.stdout.buffer.write('修复中文提交解码\\n'.encode('utf-8'))",
            ],
            check=True,
            capture_output=True,
        )
        self.assertEqual(result.stdout, "修复中文提交解码\n")

    def test_pack_decodes_chinese_gh_api_output_and_all_text_subprocesses_use_utf8(self):
        commit = "b" * 40
        with tempfile.TemporaryDirectory() as temp:
            root = Path(temp)
            repo = root / "repo"
            artifact_dir = root / "artifact"
            bundle = root / "out" / "release.tar.gz"
            (repo / ".git").mkdir(parents=True)
            put(repo / "deploy/web/compose.yaml", b"web compose")
            put(repo / "deploy/worker/compose.yaml", b"worker compose")
            put(repo / "backend/db/permissions.sql", b"select 1;")
            put(repo / "backend/db/migration/V001__initial_schema.sql", b"-- m1")
            put(repo / "scripts/release.py", b"release tool")
            artifact_dir.mkdir(parents=True)
            put(artifact_dir / "images.tar", b"image archive")
            images = {
                name: {
                    "reference": f"scholarflow/{name}:{commit}",
                    "image_id": "sha256:" + f"{index:064x}",
                }
                for index, name in enumerate(sorted(release.IMAGE_KEYS), 1)
            }
            report = {
                "head_sha": commit,
                "run_id": 12345,
                "rollback_compatible": True,
                "checks": [{"name": "isolated-deploy", "conclusion": "success"}],
                "images": images,
            }
            put(artifact_dir / "report.json", json.dumps(report).encode("utf-8"))

            gh_payload = json.dumps(
                {
                    "path": ".github/workflows/build.yml",
                    "head_branch": "main",
                    "conclusion": "success",
                    "head_sha": commit,
                    "display_title": "feat: 支持中文发布日志",
                    "html_url": "https://github.com/QzlabQ/ScholorFlow/actions/runs/12345",
                },
                ensure_ascii=False,
            )

            recorded_calls = []

            def fake_run(command, **kwargs):
                recorded_calls.append((command, kwargs))
                if command[:2] == ["gh", "api"]:
                    return SimpleNamespace(returncode=0, stdout=gh_payload, stderr="")
                if command[:3] == ["git", "rev-parse", "HEAD"]:
                    return SimpleNamespace(returncode=0, stdout=commit + "\n", stderr="")
                if command[:3] == ["git", "status", "--porcelain"]:
                    return SimpleNamespace(returncode=0, stdout="", stderr="")
                if command[:2] == ["git", "cat-file"]:
                    return SimpleNamespace(returncode=0, stdout="", stderr="")
                if command[:3] == ["git", "ls-tree", "--name-only"]:
                    return SimpleNamespace(
                        returncode=0,
                        stdout="backend/db/migration/V001__initial_schema.sql\n",
                        stderr="",
                    )
                raise AssertionError(f"unexpected command: {command}")

            args = SimpleNamespace(run_id="12345", artifact_dir=artifact_dir, output=bundle)
            with patch.object(release, "ROOT", repo), \
                 patch.object(release.subprocess, "run", side_effect=fake_run):
                release.pack(args)

            self.assertTrue(bundle.is_file())
            text_calls = [(cmd, kw) for cmd, kw in recorded_calls if kw.get("text")]
            self.assertTrue(any(cmd[:2] == ["gh", "api"] for cmd, _ in text_calls))
            for cmd, kw in text_calls:
                self.assertEqual(kw.get("encoding"), "utf-8", msg=f"missing utf-8 for {cmd}")

    def test_stage_and_docker_commands_force_utf8_encoding(self):
        commit = "b" * 40
        with tempfile.TemporaryDirectory() as temp:
            root = Path(temp)
            releases = root / "releases"
            bundle = root / "release.tar.gz"
            source = root / "source"
            manifest = make_release(source, commit=commit)
            helper_bytes = Path(release.__file__).read_bytes()
            put(source / "scripts/release.py", helper_bytes)
            manifest["files"]["scripts/release.py"] = release.digest(source / "scripts/release.py")
            put(source / "release.json", (json.dumps(manifest) + "\n").encode("utf-8"))
            with tarfile.open(bundle, "w:gz") as archive:
                for path in sorted(source.rglob("*")):
                    archive.add(path, arcname=path.relative_to(source).as_posix(), recursive=False)

            put(root / "etc/web.env", f"SF_IMAGE_TAG={commit}\n".encode("utf-8"))
            put(releases / commit / "deploy/web/compose.yaml", b"web compose")

            recorded_calls = []

            def fake_run(command, **kwargs):
                recorded_calls.append((command, kwargs))
                if command[0] in ("scp", "ssh"):
                    return SimpleNamespace(returncode=0, stdout="", stderr="")
                if command[:2] == ["docker", "compose"]:
                    return SimpleNamespace(returncode=0, stdout="ok\n", stderr="")
                if command[:3] == ["docker", "image", "inspect"]:
                    ref = command[3]
                    name = ref.removeprefix("scholarflow/").removesuffix(f":{commit}")
                    return SimpleNamespace(returncode=0, stdout=manifest["images"][name]["image_id"] + "\n", stderr="")
                if command[:2] == ["git", "cat-file"]:
                    return SimpleNamespace(returncode=1, stdout="", stderr="")
                raise AssertionError(f"unexpected command: {command}")

            with patch.object(release, "STATE_ROOT", root / "etc"), \
                 patch.object(release, "RELEASE_ROOT", releases), \
                 patch.object(release.subprocess, "run", side_effect=fake_run):
                release.stage("web.example", bundle, commit)
                release.docker_compose("web", commit, ["config", "--quiet"])
                release.verify_host_images(manifest)

            text_calls = [(cmd, kw) for cmd, kw in recorded_calls if kw.get("text")]
            self.assertEqual(len(text_calls), 9)  # 2 scp + 1 ssh + 1 docker compose + 5 docker image inspect
            for cmd, kw in text_calls:
                self.assertEqual(kw.get("encoding"), "utf-8", msg=f"missing utf-8 for {cmd}")

    def test_manifest_accepts_complete_successful_release(self):
        with tempfile.TemporaryDirectory() as temp:
            folder = Path(temp)
            make_release(folder)
            manifest = release.validate_manifest(folder)
            self.assertEqual(manifest["commit"], "b" * 40)
            self.assertEqual(set(manifest["images"]), release.IMAGE_KEYS)

    def test_release_archive_round_trip(self):
        with tempfile.TemporaryDirectory() as temp:
            folder = Path(temp) / "tree"
            archive = Path(temp) / "release.tar.gz"
            make_release(folder)
            with tarfile.open(archive, "w:gz") as package:
                for path in sorted(folder.rglob("*")):
                    package.add(path, arcname=path.relative_to(folder).as_posix(), recursive=False)
            self.assertEqual(release.verify_archive(archive)["commit"], "b" * 40)

    def test_changed_migration_is_rejected_before_deployment(self):
        with tempfile.TemporaryDirectory() as temp:
            folder = Path(temp)
            make_release(folder)
            (folder / "backend/db/migration/V002__business_rules.sql").write_text("changed")
            with self.assertRaisesRegex(release.ReleaseError, "摘要不符"):
                release.validate_manifest(folder)

    def test_unknown_file_is_rejected(self):
        with tempfile.TemporaryDirectory() as temp:
            folder = Path(temp)
            make_release(folder)
            put(folder / "operator-secret.txt", b"private")
            with self.assertRaisesRegex(release.ReleaseError, "文件与校验清单不一致"):
                release.validate_manifest(folder)

    def test_archive_path_traversal_is_rejected(self):
        with tempfile.TemporaryDirectory() as temp:
            archive = Path(temp) / "unsafe.tar.gz"
            with tarfile.open(archive, "w:gz") as package:
                info = tarfile.TarInfo("../outside")
                info.size = 1
                package.addfile(info, io.BytesIO(b"x"))
            with self.assertRaisesRegex(release.ReleaseError, "不安全"):
                release.safe_extract(archive, Path(temp) / "out")

    def test_failed_web_health_restores_old_tag_and_keeps_worker_out_of_scope(self):
        with tempfile.TemporaryDirectory() as temp:
            root = Path(temp)
            package = root / "release"
            manifest = make_release(package)
            make_release(root / "opt/scholarflow/releases" / ("a" * 40), commit="a" * 40)
            state = root / "etc/scholarflow"
            state.mkdir(parents=True)
            (state / "web.env").write_text("SF_IMAGE_TAG=" + "a" * 40 + "\nSECRET=not-read\n")
            args = type("Args", (), {"release": package})()
            actions = []

            def fake_compose(role, tag, action):
                actions.append((role, tag, action[0]))
                if tag == manifest["commit"] and action[0] == "up":
                    raise release.ReleaseError("simulated health failure")

            with patch.object(release, "STATE_ROOT", state), \
                 patch.object(release, "INSTALL_ROOT", root / "opt/scholarflow"), \
                 patch.object(release, "RELEASE_ROOT", root / "opt/scholarflow/releases"), \
                 patch.object(release, "verify_host_images"), \
                 patch.object(release, "host_migrate") as migrate, \
                 patch.object(release, "docker_compose", side_effect=fake_compose):
                with self.assertRaisesRegex(release.ReleaseError, "已恢复"):
                    release.host_deploy(args, "web")
            migrate.assert_called_once()
            self.assertEqual((state / "web.env").read_text().splitlines()[0], "SF_IMAGE_TAG=" + "a" * 40)
            self.assertFalse((state / "active-web-sha").exists())
            self.assertEqual(actions, [
                ("web", "a" * 40, "config"),
                ("web", "b" * 40, "config"),
                ("web", "b" * 40, "up"),
                ("web", "a" * 40, "up"),
            ])

    def test_migration_failure_leaves_web_config_untouched(self):
        with tempfile.TemporaryDirectory() as temp:
            root = Path(temp)
            package = root / "release"
            make_release(package)
            make_release(root / "opt/scholarflow/releases" / ("a" * 40), commit="a" * 40)
            state = root / "etc/scholarflow"
            state.mkdir(parents=True)
            (state / "web.env").write_text("SF_IMAGE_TAG=" + "a" * 40 + "\n")
            args = type("Args", (), {"release": package})()
            with patch.object(release, "STATE_ROOT", state), \
                 patch.object(release, "RELEASE_ROOT", root / "opt/scholarflow/releases"), \
                 patch.object(release, "verify_host_images"), \
                 patch.object(release, "host_migrate", side_effect=release.ReleaseError("migration failed")), \
                 patch.object(release, "docker_compose") as compose:
                with self.assertRaisesRegex(release.ReleaseError, "migration failed"):
                    release.host_deploy(args, "web")
            self.assertEqual(
                [call.args for call in compose.call_args_list],
                [("web", "a" * 40, ["config", "--quiet"]), ("web", "b" * 40, ["config", "--quiet"])],
            )
            self.assertEqual((state / "web.env").read_text(), "SF_IMAGE_TAG=" + "a" * 40 + "\n")

    def test_failed_first_deploy_clears_tag_and_stops_unverified_service(self):
        with tempfile.TemporaryDirectory() as temp:
            root = Path(temp)
            package = root / "release"
            make_release(package)
            state = root / "etc/scholarflow"
            state.mkdir(parents=True)
            env_file = state / "worker.env"
            env_file.write_text("SF_IMAGE_TAG=\n")
            args = type("Args", (), {"release": package})()
            operations = []

            def fail_new_version(role, tag, action):
                operations.append((tag, action[0]))
                if tag != "b" * 40 or action[0] not in ("config", "down"):
                    raise release.ReleaseError("simulated failed deployment")

            with patch.object(release, "STATE_ROOT", state), \
                 patch.object(release, "INSTALL_ROOT", root / "opt/scholarflow"), \
                 patch.object(release, "RELEASE_ROOT", root / "opt/scholarflow/releases"), \
                 patch.object(release, "docker_compose", side_effect=fail_new_version):
                with self.assertRaisesRegex(release.ReleaseError, "已恢复"):
                    release.host_deploy(args, "worker")
            self.assertEqual(env_file.read_text(), "SF_IMAGE_TAG=\n")
            self.assertEqual(operations[-1], ("b" * 40, "down"))
            self.assertFalse((state / "active-worker-sha").exists())

    def test_failed_rollback_restores_active_version_configuration(self):
        with tempfile.TemporaryDirectory() as temp:
            root = Path(temp)
            state = root / "etc/scholarflow"
            release_root = root / "opt/scholarflow/releases"
            state.mkdir(parents=True)
            make_release(release_root / ("a" * 40), commit="a" * 40)
            make_release(release_root / ("b" * 40), commit="b" * 40)
            (state / "worker.env").write_text("SF_IMAGE_TAG=" + "b" * 40 + "\n")
            (state / "previous-worker-tag").write_text("a" * 40 + "\n")
            (state / "active-worker-sha").write_text("b" * 40 + "\n")
            args = SimpleNamespace(release=root / "opt/scholarflow/current-worker")
            operations = []

            def fail_old(role, tag, action):
                operations.append((tag, action[0]))
                if tag == "a" * 40 and action[0] == "up":
                    raise release.ReleaseError("simulated health failure")

            with patch.object(release, "STATE_ROOT", state), \
                 patch.object(release, "INSTALL_ROOT", root / "opt/scholarflow"), \
                 patch.object(release, "RELEASE_ROOT", release_root), \
                 patch.object(release, "verify_host_images"), \
                 patch.object(release, "docker_compose", side_effect=fail_old):
                with self.assertRaisesRegex(release.ReleaseError, "恢复当前版本"):
                    release.host_rollback(args, "worker")
            self.assertEqual((state / "worker.env").read_text(), "SF_IMAGE_TAG=" + "b" * 40 + "\n")
            self.assertEqual(operations[-1], ("b" * 40, "up"))
            self.assertEqual((state / "active-worker-sha").read_text(), "b" * 40 + "\n")

    def test_rollback_runs_previous_compose_and_updates_version(self):
        with tempfile.TemporaryDirectory() as temp:
            root = Path(temp)
            state, releases = root / "etc", root / "releases"
            old, new = "a" * 40, "b" * 40
            for tag in (old, new):
                make_release(releases / tag, commit=tag,
                             compose_override={"deploy/web/compose.yaml": f"name: web-{tag}".encode()})
            put(state / "web.env", f"SF_IMAGE_TAG={new}\n".encode())
            put(state / "previous-web-tag", old.encode())
            put(state / "active-web-sha", new.encode())
            current = root / "current-web"
            with patch.object(release, "STATE_ROOT", state), \
                 patch.object(release, "INSTALL_ROOT", root), \
                 patch.object(release, "RELEASE_ROOT", releases), \
                 patch.object(release, "ROOT", releases / new), \
                 patch.object(release, "verify_host_images"), \
                 patch.object(release.subprocess, "run") as run, \
                 patch.object(Path, "symlink_to", autospec=True) as link:
                # Windows 普通用户可能没有创建符号链接的权限。
                link.side_effect = lambda path, target, **kw: path.write_text(str(target))
                release.host_rollback(SimpleNamespace(release=current), "web")
                self.assertEqual(run.call_count, 2)
                for call in run.call_args_list:
                    command = call.args[0]
                    self.assertEqual(Path(command[command.index("-f") + 1]),
                                     releases / old / "deploy/web/compose.yaml")
                    self.assertEqual(call.kwargs["cwd"], releases / old)
                    self.assertEqual(call.kwargs["env"]["SF_IMAGE_TAG"], old)
                self.assertEqual(current.read_text(), str(releases / old))
                self.assertEqual((state / "active-web-sha").read_text().strip(), old)
                self.assertEqual((state / "web.env").read_text().strip(), f"SF_IMAGE_TAG={old}")

    def test_automatic_rollback_never_reverts_an_already_restored_worker(self):
        with tempfile.TemporaryDirectory() as temp:
            root = Path(temp)
            put(root / "active-worker-sha", b"a" * 40)
            put(root / "previous-worker-tag", b"c" * 40)
            args = SimpleNamespace(release=root / ("b" * 40))
            with patch.object(release, "STATE_ROOT", root), \
                 patch.object(release, "RELEASE_ROOT", root), \
                 patch.object(release, "docker_compose") as compose:
                with self.assertRaisesRegex(release.ReleaseError, "当前版本"):
                    release.host_rollback(args, "worker")
                compose.assert_not_called()

    def test_mismatched_web_sha_uses_actual_release_link_for_recovery(self):
        with tempfile.TemporaryDirectory() as temp:
            root = Path(temp)
            tag = "b" * 40
            package = root / "releases" / tag
            put(root / "active-web-sha", b"wrong")
            put(root / "previous-web-tag", b"\n")
            put(root / "web.env", f"SF_IMAGE_TAG={tag}\n".encode())
            with patch.object(release, "STATE_ROOT", root), \
                 patch.object(release, "INSTALL_ROOT", root), \
                 patch.object(release, "RELEASE_ROOT", root / "releases"), \
                 patch.object(Path, "is_symlink", return_value=True), \
                 patch.object(Path, "resolve", return_value=package), \
                 patch.object(release, "docker_compose") as compose:
                release.host_rollback(SimpleNamespace(release=package), "web")
                compose.assert_called_once_with("web", tag, ["down"])

    def test_first_release_is_stopped_only_by_automatic_rollback(self):
        with tempfile.TemporaryDirectory() as temp:
            root = Path(temp)
            tag = "b" * 40
            put(root / "web.env", f"SF_IMAGE_TAG={tag}\n".encode())
            put(root / "previous-web-tag", b"\n")
            put(root / "active-web-sha", tag.encode())
            put(root / "current-web", b"placeholder")
            with patch.object(release, "STATE_ROOT", root), \
                 patch.object(release, "INSTALL_ROOT", root), \
                 patch.object(release, "RELEASE_ROOT", root / "releases"), \
                 patch.object(release, "docker_compose") as compose:
                with self.assertRaises(release.ReleaseError):
                    release.host_rollback(SimpleNamespace(release=root / "current-web"), "web")
                compose.assert_not_called()
                release.host_rollback(SimpleNamespace(release=root / "releases" / tag), "web")
                compose.assert_called_once_with("web", tag, ["down"])
            self.assertFalse((root / "active-web-sha").exists())
            self.assertFalse((root / "current-web").exists())
            self.assertEqual((root / "web.env").read_text(), "SF_IMAGE_TAG=\n")

    def test_worker_rollback_error_does_not_skip_web_rollback(self):
        events = []

        def action(host, folder, name):
            events.append(name)
            if name == "check-web":
                return folder
            if name.startswith("version-"):
                return "a" * 40
            if name in ("deploy-worker", "rollback-worker"):
                raise release.ReleaseError("worker unreachable")

        with self.assertRaisesRegex(release.ReleaseError, "worker unreachable.*worker 回退未确认"):
            release.deploy_sequence("web", "worker", "b" * 40, lambda host, tag: tag,
                                    action)
        self.assertEqual(events[-2:], ["rollback-worker", "rollback-web"])

    def test_redeploy_preserves_previous_for_manual_rollback(self):
        old, new = "a" * 40, "b" * 40
        for role in ("web", "worker"):
            with self.subTest(role=role), tempfile.TemporaryDirectory() as temp:
                root = Path(temp)
                packages = root / "releases"
                make_release(packages / old, commit=old)
                make_release(packages / new, commit=new)
                put(root / f"{role}.env", f"SF_IMAGE_TAG={old}\n".encode())
                previous = root / f"previous-{role}-tag"
                with patch.object(release, "STATE_ROOT", root), \
                     patch.object(release, "INSTALL_ROOT", root), \
                     patch.object(release, "RELEASE_ROOT", packages), \
                     patch.object(release, "verify_host_images"), \
                     patch.object(release, "docker_compose"), patch.object(release, "host_migrate"), \
                     patch.object(Path, "symlink_to", autospec=True) as link:
                    link.side_effect = lambda path, target, **kw: path.write_text(str(target))
                    for _ in range(2):
                        release.host_deploy(SimpleNamespace(release=packages / new), role)
                        self.assertEqual(previous.read_text().strip(), old)
                    current = root / f"current-{role}"
                    release.host_rollback(SimpleNamespace(release=current), role)
                    self.assertEqual((root / f"active-{role}-sha").read_text().strip(), old)
                    self.assertEqual(current.read_text(), str(packages / old))
                    self.assertFalse(previous.exists())

    def test_manual_rollback_rejects_same_version(self):
        with tempfile.TemporaryDirectory() as temp:
            root = Path(temp)
            put(root / "active-web-sha", b"a" * 40)
            put(root / "previous-web-tag", b"a" * 40)
            with patch.object(release, "STATE_ROOT", root), patch.object(release, "INSTALL_ROOT", root), \
                 patch.object(release, "docker_compose") as compose:
                with self.assertRaisesRegex(release.ReleaseError, "相同"):
                    release.host_rollback(SimpleNamespace(release=root / "current-web"), "web")
                compose.assert_not_called()

    def test_web_only_command_never_contacts_worker(self):
        tag = "b" * 40
        with patch.object(release, "verify_archive", return_value={"commit": tag}), \
             patch.object(release, "stage", return_value="folder") as stage, \
             patch.object(release, "remote_action", side_effect=["", "", tag]) as action:
            cmd = ["deploy", "--bundle", "test.tar.gz", "--web-host", "web"]
            self.assertEqual(release.main(cmd + ["--web-only"]), 0)
            stage.assert_called_once()
            self.assertEqual(stage.call_args.args[0], "web")
            self.assertEqual([c.args[2] for c in action.call_args_list],
                             ["version-web", "deploy-web", "check-web"])
            self.assertEqual(release.main(cmd + ["--worker-host", "worker"]), 2)
            stage.assert_called_once()

    def test_late_worker_requires_current_web_release(self):
        with patch.object(release, "remote_action", side_effect=["a" * 40, ""]) as action:
            with self.assertRaisesRegex(release.ReleaseError, "网站当前发布包"):
                release.deploy_sequence("web", "worker", "b" * 40, lambda host, tag: tag, action)
            self.assertEqual(action.call_count, 2)

    def test_quick_check_compares_healthy_hosts(self):
        cmd = ["quick-check", "--web-host", "site", "--worker-host", "jobs"]
        web = "a" * 40 + " 12345"
        for worker, code in ((web, 0), ("b" * 40 + " 12345", 2), ("a" * 40 + " 12346", 2), ("", 2)):
            with self.subTest(worker=worker), \
                 patch.object(release, "remote_action", side_effect=[web, worker]) as action:
                self.assertEqual(release.main(cmd), code)
                self.assertEqual([c.args[2] for c in action.call_args_list], ["inspect-web", "inspect-worker"])

    def test_quick_check_reads_build_and_checks_current_link(self):
        tag = "b" * 40
        with tempfile.TemporaryDirectory() as temp:
            root = Path(temp)
            package = root / "releases" / tag
            put(root / "worker.env", f"SF_IMAGE_TAG={tag}\n".encode())
            put(root / "active-worker-sha", tag.encode())
            make_release(package, commit=tag)
            cmd = ["host-inspect-worker", "--release", str(root / "current-worker")]
            with patch.object(release, "STATE_ROOT", root), patch.object(release, "INSTALL_ROOT", root), \
                 patch.object(release, "RELEASE_ROOT", root / "releases"), \
                 patch.object(release, "verify_host_images"), \
                 patch.object(Path, "is_symlink", return_value=True), \
                 patch.object(Path, "resolve", return_value=package) as resolve, \
                 patch.object(release, "docker_compose") as compose, patch("sys.stdout", new=io.StringIO()) as out:
                compose.return_value.stdout = json.dumps({"Service": "worker", "State": "running",
                    "Health": "healthy", "Image": f"scholarflow/worker:{tag}"})
                self.assertEqual(release.main(cmd), 0)
                self.assertEqual(out.getvalue().strip(), f"{tag} 12345")
                resolve.return_value = root / "releases" / ("a" * 40)
                self.assertEqual(release.main(cmd), 2)

    def test_same_commit_different_package_cannot_overwrite_installed_files(self):
        with tempfile.TemporaryDirectory() as temp:
            folder = Path(temp)
            manifest = make_release(folder)
            cmd = ["unpack", "--bundle", "test.tar.gz", "--target", temp]
            with patch.object(release, "safe_extract") as extract, \
                 patch.object(release, "verify_archive", return_value=manifest) as verify:
                self.assertEqual(release.main(cmd), 0)
                verify.return_value = dict(manifest, run_id=12346)
                self.assertEqual(release.main(cmd), 2)
                extract.assert_not_called()

    def test_running_images_must_match_recorded_commit(self):
        tag = "a" * 40
        rows = [{"Service": name, "Image": f"scholarflow/{name}:{tag}",
                 "State": "running", "Health": "healthy"} for name in ("web", "frontend")]
        with patch.object(release, "installed_version", return_value=tag), \
             patch.object(release, "docker_compose") as compose:
            compose.return_value.stdout = "\n".join(map(json.dumps, rows))
            self.assertEqual(release.check_running("web"), tag)
            for bad in ([rows[0]], rows + rows, [rows[0], dict(rows[1], Health="unhealthy")],
                        [rows[0], dict(rows[1], Image="scholarflow/frontend:" + "b" * 40)]):
                compose.return_value.stdout = "\n".join(map(json.dumps, bad))
                with self.assertRaises(release.ReleaseError):
                    release.check_running("web")

    def test_mock_exercises_staging_and_failure_cases(self):
        report = release.run_mock()
        self.assertTrue(report["passed"])
        cases = {row["name"]: row["events"] for row in report["scenarios"]}
        for name in ("web-reply-lost", "web-reply-and-check-lost"):
            self.assertEqual(cases[name][-3:], ["deploy-web", "check-web", "rollback-web"])
            self.assertNotIn("start-worker", cases[name])
        self.assertNotIn("rollback-web", cases["late-worker-failure"])
        self.assertEqual(cases["staged-open-and-match-version"].count("deploy-web"), 1)
        self.assertTrue(all(row["passed"] for row in report["scenarios"]))

    def test_version_record_write_failure_rolls_back_containers_and_records(self):
        old, new = "a" * 40, "b" * 40
        with tempfile.TemporaryDirectory() as temp:
            root = Path(temp)
            releases = root / "releases"
            make_release(releases / old, commit=old)
            make_release(releases / new, commit=new)
            put(root / "web.env", f"SF_IMAGE_TAG={old}\n".encode())
            put(root / "active-web-sha", f"{old}\n".encode())
            put(root / "current-web", str(releases / old).encode())
            real_write_private = release.write_private_file
            actions = []

            def fail_active(path, content):
                if path.name == "active-web-sha":
                    raise OSError("No space left on device")
                real_write_private(path, content)

            def record_compose(role, tag, action):
                actions.append((role, tag, action[0]))

            with patch.object(release, "STATE_ROOT", root), \
                 patch.object(release, "INSTALL_ROOT", root), \
                 patch.object(release, "RELEASE_ROOT", releases), \
                 patch.object(release, "verify_host_images"), \
                 patch.object(release, "host_migrate"), \
                 patch.object(release, "docker_compose", side_effect=record_compose), \
                 patch.object(release, "write_private_file", side_effect=fail_active), \
                 patch.object(Path, "symlink_to", autospec=True) as link:
                link.side_effect = lambda path, target, **kw: path.write_text(str(target))
                with self.assertRaisesRegex(release.ReleaseError, "已恢复"):
                    release.host_deploy(SimpleNamespace(release=releases / new), "web")
            self.assertEqual(actions[-1], ("web", old, "up"))
            self.assertEqual((root / "web.env").read_text().strip(), f"SF_IMAGE_TAG={old}")
            self.assertEqual((root / "active-web-sha").read_text().strip(), old)
            self.assertEqual((root / "current-web").read_text(), str(releases / old))
            self.assertFalse((root / "previous-web-tag").exists())
            self.assertFalse((root / "active-web-sha.release-tmp").exists())
            self.assertFalse((root / "current-web.new").exists())

    def test_first_deploy_version_record_write_failure_stops_service_and_cleans_records(self):
        new = "b" * 40
        with tempfile.TemporaryDirectory() as temp:
            root = Path(temp)
            releases = root / "releases"
            make_release(releases / new, commit=new)
            put(root / "worker.env", b"SF_IMAGE_TAG=\n")
            actions = []

            def fail_previous(path, content):
                if path.name == "previous-worker-tag":
                    raise OSError("No space left on device")
                release.write_private_file(path, content)

            with patch.object(release, "STATE_ROOT", root), \
                 patch.object(release, "INSTALL_ROOT", root), \
                 patch.object(release, "RELEASE_ROOT", releases), \
                 patch.object(release, "docker_compose", side_effect=lambda r, t, a: actions.append((r, t, a[0]))), \
                 patch.object(release, "write_private_file", side_effect=fail_previous):
                with self.assertRaisesRegex(release.ReleaseError, "已恢复"):
                    release.host_deploy(SimpleNamespace(release=releases / new), "worker")
            self.assertEqual(actions[-1], ("worker", new, "down"))
            self.assertEqual((root / "worker.env").read_text(), "SF_IMAGE_TAG=\n")
            self.assertFalse((root / "previous-worker-tag").exists())
            self.assertFalse((root / "active-worker-sha").exists())
            self.assertFalse((root / "current-worker").exists())

    def test_rollback_rejects_tampered_previous_bundle_before_touching_host(self):
        old, new = "a" * 40, "b" * 40
        with tempfile.TemporaryDirectory() as temp:
            root = Path(temp)
            releases = root / "releases"
            make_release(releases / old, commit=old)
            (releases / old / "deploy/web/compose.yaml").write_text("tampered")
            put(root / "web.env", f"SF_IMAGE_TAG={new}\n".encode())
            put(root / "previous-web-tag", f"{old}\n".encode())
            put(root / "active-web-sha", f"{new}\n".encode())
            with patch.object(release, "STATE_ROOT", root), \
                 patch.object(release, "INSTALL_ROOT", root), \
                 patch.object(release, "RELEASE_ROOT", releases), \
                 patch.object(release, "verify_host_images") as verify_images, \
                 patch.object(release, "docker_compose") as compose:
                with self.assertRaisesRegex(release.ReleaseError, "摘要不符"):
                    release.host_rollback(SimpleNamespace(release=root / "current-web"), "web")
                verify_images.assert_not_called()
                compose.assert_not_called()
            self.assertEqual((root / "web.env").read_text().strip(), f"SF_IMAGE_TAG={new}")
            self.assertEqual((root / "active-web-sha").read_text().strip(), new)

    def test_rollback_rejects_mismatched_host_image_before_touching_host(self):
        old, new = "a" * 40, "b" * 40
        with tempfile.TemporaryDirectory() as temp:
            root = Path(temp)
            releases = root / "releases"
            make_release(releases / old, commit=old)
            put(root / "web.env", f"SF_IMAGE_TAG={new}\n".encode())
            put(root / "previous-web-tag", f"{old}\n".encode())
            put(root / "active-web-sha", f"{new}\n".encode())
            def fake_run(command, **kwargs):
                if command[0] == "git":
                    return SimpleNamespace(returncode=1, stdout="", stderr="")
                return SimpleNamespace(returncode=0, stdout="sha256:" + "f" * 64 + "\n", stderr="")

            with patch.object(release, "STATE_ROOT", root), \
                 patch.object(release, "INSTALL_ROOT", root), \
                 patch.object(release, "RELEASE_ROOT", releases), \
                 patch.object(release.subprocess, "run", side_effect=fake_run), \
                 patch.object(release, "docker_compose") as compose:
                with self.assertRaisesRegex(release.ReleaseError, "镜像摘要与发布清单不符"):
                    release.host_rollback(SimpleNamespace(release=root / "current-web"), "web")
                compose.assert_not_called()
            self.assertEqual((root / "web.env").read_text().strip(), f"SF_IMAGE_TAG={new}")
            self.assertEqual((root / "active-web-sha").read_text().strip(), new)

    def test_missing_migration_from_current_repo_is_rejected(self):
        full_migrations = sorted(release.list_repo_migrations() or set())
        self.assertIn("backend/db/migration/V006__cache_epoch.sql", full_migrations)
        for dropped in ("backend/db/migration/V006__cache_epoch.sql", full_migrations[-1]):
            with self.subTest(dropped=dropped), tempfile.TemporaryDirectory() as temp:
                folder = Path(temp)
                subset = [name for name in full_migrations if name != dropped]
                make_release(folder, migrations=subset, include_declared_migrations=True)
                with self.assertRaisesRegex(release.ReleaseError, "迁移"):
                    release.validate_manifest(folder)

    def test_rollback_validation_allows_contiguous_older_migration_set(self):
        with tempfile.TemporaryDirectory() as temp:
            folder = Path(temp)
            older = [
                "backend/db/migration/V001__initial_schema.sql",
                "backend/db/migration/V002__business_rules.sql",
                "backend/db/migration/V003__queries.sql",
                "backend/db/migration/V004__api_contract.sql",
                "backend/db/migration/V005__accounts.sql",
            ]
            make_release(folder, commit="a" * 40, migrations=older, include_declared_migrations=True)
            manifest = release.validate_manifest(folder, require_repo_default=False)
            self.assertEqual(manifest["commit"], "a" * 40)
            with self.assertRaisesRegex(release.ReleaseError, "缺少"):
                release.validate_manifest(folder, require_repo_default=True)

    def test_report_rollback_incompatible_is_rejected(self):
        for bad_value in (False, "true", None):
            with self.subTest(value=bad_value), tempfile.TemporaryDirectory() as temp:
                folder = Path(temp)
                manifest = make_release(folder)
                report_path = folder / "report.json"
                report = json.loads(report_path.read_text(encoding="utf-8"))
                report["rollback_compatible"] = bad_value
                report_path.write_text(json.dumps(report) + "\n", encoding="utf-8")
                manifest["files"]["report.json"] = release.digest(report_path)
                (folder / "release.json").write_text(json.dumps(manifest) + "\n", encoding="utf-8")
                with self.assertRaisesRegex(release.ReleaseError, "兼容"):
                    release.validate_manifest(folder)

    def test_deploy_rejects_tampered_previous_bundle_before_migrate_or_env_change(self):
        old, new = "a" * 40, "b" * 40
        with tempfile.TemporaryDirectory() as temp:
            root = Path(temp)
            releases = root / "releases"
            make_release(releases / old, commit=old)
            make_release(releases / new, commit=new)
            (releases / old / "deploy/web/compose.yaml").write_text("tampered")
            put(root / "web.env", f"SF_IMAGE_TAG={old}\n".encode())
            put(root / "active-web-sha", f"{old}\n".encode())
            put(root / "current-web", str(releases / old).encode())
            with patch.object(release, "STATE_ROOT", root), \
                 patch.object(release, "INSTALL_ROOT", root), \
                 patch.object(release, "RELEASE_ROOT", releases), \
                 patch.object(release, "verify_host_images") as verify_images, \
                 patch.object(release, "host_migrate") as migrate, \
                 patch.object(release, "docker_compose") as compose:
                with self.assertRaisesRegex(release.ReleaseError, "摘要不符"):
                    release.host_deploy(SimpleNamespace(release=releases / new), "web")
                verify_images.assert_not_called()
                migrate.assert_not_called()
                compose.assert_not_called()
            self.assertEqual((root / "web.env").read_text().strip(), f"SF_IMAGE_TAG={old}")
            self.assertEqual((root / "active-web-sha").read_text().strip(), old)

    def test_host_version_rejects_tampered_installed_release(self):
        old = "a" * 40
        with tempfile.TemporaryDirectory() as temp:
            root = Path(temp)
            releases = root / "releases"
            make_release(releases / old, commit=old)
            (releases / old / "deploy/web/compose.yaml").write_text("tampered")
            put(root / "web.env", f"SF_IMAGE_TAG={old}\n".encode())
            put(root / "active-web-sha", f"{old}\n".encode())
            with patch.object(release, "STATE_ROOT", root), \
                 patch.object(release, "INSTALL_ROOT", root), \
                 patch.object(release, "RELEASE_ROOT", releases), \
                 patch.object(Path, "is_symlink", return_value=True), \
                 patch.object(Path, "resolve", return_value=releases / old), \
                 patch.object(release, "verify_host_images") as verify_images:
                self.assertEqual(release.main(["host-version-web", "--release", str(releases / old)]), 2)
                verify_images.assert_not_called()

    def test_auto_recovery_rejects_tampered_previous_bundle_without_starting_it(self):
        old, new = "a" * 40, "b" * 40
        with tempfile.TemporaryDirectory() as temp:
            root = Path(temp)
            releases = root / "releases"
            make_release(releases / old, commit=old)
            make_release(releases / new, commit=new)
            put(root / "web.env", f"SF_IMAGE_TAG={old}\n".encode())
            put(root / "active-web-sha", f"{old}\n".encode())
            put(root / "current-web", str(releases / old).encode())
            actions = []

            def fail_new_health(role, tag, action):
                actions.append((role, tag, action[0]))
                if tag == new and action[0] == "up":
                    # Simulate corruption occurring after pre-check and before auto-recovery.
                    (releases / old / "deploy/web/compose.yaml").write_text("tampered")
                    raise release.ReleaseError("simulated health failure")

            with patch.object(release, "STATE_ROOT", root), \
                 patch.object(release, "INSTALL_ROOT", root), \
                 patch.object(release, "RELEASE_ROOT", releases), \
                 patch.object(release, "verify_host_images"), \
                 patch.object(release, "host_migrate"), \
                 patch.object(release, "docker_compose", side_effect=fail_new_health):
                with self.assertRaisesRegex(release.ReleaseError, "未能确认旧版恢复状态"):
                    release.host_deploy(SimpleNamespace(release=releases / new), "web")
            self.assertEqual(actions, [
                ("web", old, "config"),
                ("web", new, "config"),
                ("web", new, "up"),
            ])

    def test_unpack_interrupted_by_disk_full_cleans_staging_and_retries_cleanly(self):
        with tempfile.TemporaryDirectory() as temp:
            root = Path(temp)
            source = root / "source"
            archive = root / "release.tar.gz"
            target = root / "releases" / ("b" * 40)
            make_release(source)
            with tarfile.open(archive, "w:gz") as package:
                for path in sorted(source.rglob("*")):
                    package.add(path, arcname=path.relative_to(source).as_posix(), recursive=False)
            real_extract = release.safe_extract

            def partial_extract(bundle_path, staging_dir):
                if staging_dir.parent == target.parent:
                    put(staging_dir / "release.json", (source / "release.json").read_bytes())
                    raise OSError("No space left on device")
                return real_extract(bundle_path, staging_dir)

            with patch.object(release, "safe_extract", side_effect=partial_extract):
                with self.assertRaisesRegex(release.ReleaseError, "解压或切换正式目录失败"):
                    release.unpack_bundle(archive, target)
            self.assertFalse(target.exists())
            self.assertEqual(list((root / "releases").iterdir()), [])
            with patch.object(release, "safe_extract", side_effect=real_extract):
                release.unpack_bundle(archive, target)
            self.assertTrue((target / "release.json").is_file())
            self.assertEqual(release.validate_manifest(target)["commit"], "b" * 40)

    def test_deploy_rejects_env_incompatible_with_old_compose_before_migrate(self):
        old, new = "a" * 40, "b" * 40
        with tempfile.TemporaryDirectory() as temp:
            root = Path(temp)
            releases = root / "releases"
            make_release(releases / old, commit=old,
                         compose_override={"deploy/web/compose.yaml": b"bind: ${SF_BIND_IP:?}\n"})
            make_release(releases / new, commit=new,
                         compose_override={"deploy/web/compose.yaml": b"bind: ${SF_SITE_IP:?}\n"})
            put(root / "web.env", f"SF_IMAGE_TAG={old}\nSF_SITE_IP=127.0.0.1\n".encode())
            put(root / "active-web-sha", f"{old}\n".encode())
            put(root / "current-web", str(releases / old).encode())
            checked = []

            def fake_compose(role, tag, action):
                checked.append((role, tag, action[0]))
                content = (releases / tag / "deploy/web/compose.yaml").read_text(encoding="utf-8")
                env_text = (root / "web.env").read_text(encoding="utf-8")
                if "SF_BIND_IP" in content and "SF_BIND_IP=" not in env_text:
                    raise release.ReleaseError("web Compose 操作失败")

            with patch.object(release, "STATE_ROOT", root), \
                 patch.object(release, "INSTALL_ROOT", root), \
                 patch.object(release, "RELEASE_ROOT", releases), \
                 patch.object(release, "verify_host_images"), \
                 patch.object(release, "host_migrate") as migrate, \
                 patch.object(release, "docker_compose", side_effect=fake_compose):
                with self.assertRaisesRegex(release.ReleaseError, "Compose 操作失败"):
                    release.host_deploy(SimpleNamespace(release=releases / new), "web")
                migrate.assert_not_called()
            self.assertEqual(checked, [("web", old, "config")])
            self.assertEqual((root / "web.env").read_text(), f"SF_IMAGE_TAG={old}\nSF_SITE_IP=127.0.0.1\n")
            self.assertEqual((root / "active-web-sha").read_text().strip(), old)

    def test_host_version_rejects_env_incompatible_with_old_or_new_compose(self):
        old, new = "a" * 40, "b" * 40
        for failing_tag in (old, new):
            with self.subTest(failing_tag=failing_tag), tempfile.TemporaryDirectory() as temp:
                root = Path(temp)
                releases = root / "releases"
                make_release(releases / old, commit=old)
                make_release(releases / new, commit=new)
                put(root / "web.env", f"SF_IMAGE_TAG={old}\n".encode())
                put(root / "active-web-sha", f"{old}\n".encode())
                checked = []

                def fake_compose(role, tag, action):
                    checked.append((role, tag, action[0]))
                    if tag == failing_tag:
                        raise release.ReleaseError("web Compose 操作失败")

                with patch.object(release, "STATE_ROOT", root), \
                     patch.object(release, "INSTALL_ROOT", root), \
                     patch.object(release, "RELEASE_ROOT", releases), \
                     patch.object(Path, "is_symlink", return_value=True), \
                     patch.object(Path, "resolve", return_value=releases / old), \
                     patch.object(release, "verify_host_images"), \
                     patch.object(release, "docker_compose", side_effect=fake_compose):
                    self.assertEqual(release.main(["host-version-web", "--release", str(releases / new)]), 2)
                expected = [("web", old, "config")] if failing_tag == old else [("web", old, "config"), ("web", new, "config")]
                self.assertEqual(checked, expected)

    def test_deploy_sequence_aborts_before_stop_worker_when_old_env_incompatible(self):
        events = []

        def action(host, folder, name):
            events.append(name)
            if name == "version-web":
                raise release.ReleaseError("web Compose 操作失败")
            return "a" * 40

        with self.assertRaisesRegex(release.ReleaseError, "Compose 操作失败"):
            release.deploy_sequence("web", "worker", "b" * 40, lambda host, tag: tag, action)
        self.assertEqual(events, ["version-web"])

    def test_quick_check_rejects_mismatched_report_run_id(self):
        tag = "b" * 40
        with tempfile.TemporaryDirectory() as temp:
            root = Path(temp)
            package = root / "releases" / tag
            manifest = make_release(package, commit=tag)
            report_path = package / "report.json"
            report = json.loads(report_path.read_text(encoding="utf-8"))
            report["run_id"] = 99999
            report_path.write_text(json.dumps(report) + "\n", encoding="utf-8")
            manifest["files"]["report.json"] = release.digest(report_path)
            (package / "release.json").write_text(json.dumps(manifest) + "\n", encoding="utf-8")
            put(root / "worker.env", f"SF_IMAGE_TAG={tag}\n".encode())
            put(root / "active-worker-sha", tag.encode())
            cmd = ["host-inspect-worker", "--release", str(root / "current-worker")]
            with patch.object(release, "STATE_ROOT", root), \
                 patch.object(release, "INSTALL_ROOT", root), \
                 patch.object(release, "RELEASE_ROOT", root / "releases"), \
                 patch.object(release, "verify_host_images") as verify_images, \
                 patch.object(Path, "is_symlink", return_value=True), \
                 patch.object(Path, "resolve", return_value=package), \
                 patch.object(release, "docker_compose") as compose:
                compose.return_value.stdout = json.dumps({"Service": "worker", "State": "running",
                    "Health": "healthy", "Image": f"scholarflow/worker:{tag}"})
                self.assertEqual(release.main(cmd), 2)
                verify_images.assert_not_called()

    def test_build_images_resolves_relative_artifact_dir_before_cd(self):
        import shutil
        import subprocess
        shell = shutil.which("sh")
        if not shell:
            self.skipTest("sh is not available")
        script = (release.ROOT / "scripts/build-images.sh").resolve()
        with tempfile.TemporaryDirectory() as temp:
            root = Path(temp)
            repo = root / "repo"
            scripts_dir = repo / "scripts"
            fake_bin = root / "bin"
            caller = root / "caller"
            for directory in (scripts_dir, fake_bin, caller):
                directory.mkdir(parents=True)
            (scripts_dir / "build-images.sh").write_bytes(script.read_bytes())
            # Provide stub tools so the real script runs all path handling without Docker/Node/Git.
            stubs = {
                "git": (
                    "#!/bin/sh\n"
                    "case \"$1\" in\n"
                    "  rev-parse) echo " + "b" * 40 + " ;;\n"
                    "  diff) exit 0 ;;\n"
                    "  archive) echo stub ;;\n"
                    "esac\n"
                ),
                "tar": (
                    "#!/bin/sh\ncat >/dev/null\n"
                    "dest=.; prev=\"\"\n"
                    "for arg in \"$@\"; do\n"
                    "  if [ \"$prev\" = -C ]; then dest=$arg; fi\n"
                    "  prev=$arg\n"
                    "done\n"
                    "cd \"$dest\"\n"
                    "mkdir -p frontend/dist backend/scholar-web/target backend/scholar-worker/target deploy/web\n"
                    "printf '#!/bin/sh\\nexit 0\\n' > backend/mvnw\nchmod +x backend/mvnw\n"
                    "touch backend/scholar-web/target/scholar-web-1.jar backend/scholar-worker/target/scholar-worker-1.jar\n"
                    "touch deploy/web/nginx.conf deploy/web/Dockerfile deploy/Dockerfile\n"
                ),
                "node": "#!/bin/sh\necho v24.24.0\n",
                "npm": "#!/bin/sh\nif [ \"$1\" = -v ]; then echo 11.21.3; fi\n",
                "docker": (
                    "#!/bin/sh\n"
                    "if [ \"$1\" = save ]; then\n"
                    "  out=\"\"; prev=\"\"\n"
                    "  for arg in \"$@\"; do\n"
                    "    if [ \"$prev\" = -o ]; then out=$arg; fi\n"
                    "    prev=$arg\n"
                    "  done\n"
                    "  printf 'saved' > \"$out\"\n"
                    "fi\n"
                ),
            }
            for name, content in stubs.items():
                tool = fake_bin / name
                tool.write_text(content, encoding="utf-8", newline="\n")
                tool.chmod(0o755)
            import os
            env = dict(os.environ)
            env["PATH"] = f"{fake_bin}{os.pathsep}{env.get('PATH', '')}"
            env["SF_BUILD_ARTIFACT_DIR"] = "relative-out"
            result = subprocess.run(
                [shell, str(scripts_dir / "build-images.sh")],
                cwd=caller, env=env, text=True, capture_output=True,
            )
            self.assertEqual(result.returncode, 0, msg=result.stderr)
            self.assertTrue((caller / "relative-out" / "images.tar").is_file())
            self.assertEqual((caller / "relative-out" / "images.tar").read_text(encoding="utf-8"), "saved")


if __name__ == "__main__":
    unittest.main()
