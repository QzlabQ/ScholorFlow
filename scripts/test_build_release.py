"""主分支构建报告生成、回退兼容核对与发布清单预校验测试。"""

from __future__ import annotations

import contextlib
import hashlib
import io
import json
from pathlib import Path
import shutil
import subprocess
import tarfile
import tempfile
from types import SimpleNamespace
import unittest
from unittest.mock import patch

from scripts import build_release, release

REAL_SUBPROCESS_RUN = subprocess.run


def git(repo: Path, *args: str) -> None:
    subprocess.run(
        ["git", "-c", "user.name=CI", "-c", "user.email=ci@example.invalid", *args],
        cwd=repo,
        check=True,
        capture_output=True,
        text=True,
        encoding="utf-8",
    )


def build_images_tar(
    archive_path: Path,
    commit: str,
    *,
    names: list[str] | None = None,
    tamper_config_name: str | None = None,
    omit_layer: bool = False,
) -> dict[str, str]:
    """生成符合 docker save 结构的测试用 images.tar，并返回各镜像真实配置摘要。"""
    archive_path.parent.mkdir(parents=True, exist_ok=True)
    selected = names if names is not None else sorted(release.IMAGE_KEYS)
    manifest_entries = []
    image_ids: dict[str, str] = {}
    with tarfile.open(archive_path, "w") as archive:
        for index, name in enumerate(selected, 1):
            config_payload = json.dumps({"architecture": "amd64", "service": name, "seq": index}).encode("utf-8")
            digest_hex = hashlib.sha256(config_payload).hexdigest()
            image_ids[name] = f"sha256:{digest_hex}"

            stored_config = config_payload
            if tamper_config_name == name:
                stored_config = json.dumps({"architecture": "amd64", "service": name, "tampered": True}).encode("utf-8")

            config_rel = f"blobs/sha256/{digest_hex}"
            cfg_info = tarfile.TarInfo(config_rel)
            cfg_info.size = len(stored_config)
            archive.addfile(cfg_info, io.BytesIO(stored_config))

            layer_rel = f"blobs/sha256/{index:064x}"
            if not (omit_layer and index == 1):
                layer_bytes = f"layer-{name}".encode("utf-8")
                layer_info = tarfile.TarInfo(layer_rel)
                layer_info.size = len(layer_bytes)
                archive.addfile(layer_info, io.BytesIO(layer_bytes))

            manifest_entries.append(
                {
                    "Config": config_rel,
                    "RepoTags": [f"scholarflow/{name}:{commit}"],
                    "Layers": [layer_rel],
                }
            )

        manifest_bytes = json.dumps(manifest_entries).encode("utf-8")
        manifest_info = tarfile.TarInfo("manifest.json")
        manifest_info.size = len(manifest_bytes)
        archive.addfile(manifest_info, io.BytesIO(manifest_bytes))
    return image_ids
def write_file(path: Path, content: str | bytes) -> None:
    path.parent.mkdir(parents=True, exist_ok=True)
    if isinstance(content, bytes):
        path.write_bytes(content)
    else:
        path.write_text(content, encoding="utf-8")


def init_sample_repo(repo: Path) -> str:
    write_file(repo / "deploy/web/compose.yaml", "name: scholarflow-web\n")
    write_file(repo / "deploy/worker/compose.yaml", "name: scholarflow-worker\n")
    write_file(repo / "backend/db/permissions.sql", "SELECT 1;\n")
    write_file(repo / "backend/db/migration/V001__initial_schema.sql", "CREATE TABLE scholar.t(id int);\n")
    write_file(repo / "scripts/release.py", Path(release.__file__).read_bytes())
    git(repo, "init", "-q", "-b", "main")
    git(repo, "add", ".")
    git(repo, "commit", "-qm", "initial commit")
    return subprocess.check_output(
        ["git", "rev-parse", "HEAD"], cwd=repo, text=True, encoding="utf-8"
    ).strip()


class BuildReleaseTests(unittest.TestCase):
    def test_current_repo_migration_sequence_and_compatibility_pass(self):
        compatible, reasons = build_release.check_rollback_compatibility(build_release.ROOT)
        self.assertTrue(compatible, reasons)

    def test_additive_migration_and_comments_keep_rollback_compatibility(self):
        with tempfile.TemporaryDirectory() as temp:
            repo = Path(temp)
            init_sample_repo(repo)
            write_file(
                repo / "backend/db/migration/V002__add_note.sql",
                "-- DROP TABLE scholar.t;\n/* TRUNCATE scholar.t; */\n"
                "ALTER TABLE scholar.t ADD COLUMN note text;\n"
                "ALTER TABLE scholar.t ADD COLUMN flag boolean NOT NULL DEFAULT false;\n"
                "ALTER TABLE scholar.t ADD COLUMN amount numeric(10, 2) NOT NULL DEFAULT 0, "
                "ADD COLUMN label text NOT NULL DEFAULT 'a, b';\n"
                "COMMENT ON COLUMN scholar.t.note IS 'DROP COLUMN placeholder';\n",
            )
            git(repo, "add", ".")
            git(repo, "commit", "-qm", "add additive migration")

            compatible, reasons = build_release.check_rollback_compatibility(repo)
            self.assertTrue(compatible, reasons)

    def test_multi_clause_add_column_rejects_not_null_without_default(self):
        cases = [
            (
                "required first, optional second",
                "ALTER TABLE scholar.t ADD COLUMN required_code text NOT NULL, ADD COLUMN optional_code text DEFAULT 'x';\n",
            ),
            (
                "optional first, required second",
                "ALTER TABLE scholar.t ADD COLUMN optional_code text DEFAULT 'x', ADD COLUMN required_code text NOT NULL;\n",
            ),
            (
                "not null with check default literal",
                "ALTER TABLE scholar.t ADD COLUMN required_code text NOT NULL CHECK (required_code <> 'DEFAULT');\n",
            ),
        ]
        for label, sql in cases:
            with self.subTest(case=label), tempfile.TemporaryDirectory() as temp:
                repo = Path(temp)
                init_sample_repo(repo)
                write_file(repo / "backend/db/migration/V002__multi_clause.sql", sql)
                git(repo, "add", ".")
                git(repo, "commit", "-qm", label)

                compatible, reasons = build_release.check_rollback_compatibility(repo)
                self.assertFalse(compatible, label)
                self.assertTrue(any("新增无默认值非空列" in reason for reason in reasons), reasons)

    def test_missing_or_invalid_baseline_fails_closed(self):
        with tempfile.TemporaryDirectory() as temp:
            non_git = Path(temp) / "non_git"
            write_file(non_git / "backend/db/migration/V001__initial_schema.sql", "SELECT 1;\n")
            compatible, reasons = build_release.check_rollback_compatibility(non_git, base_ref="HEAD^")
            self.assertFalse(compatible)
            self.assertTrue(any("缺少 Git" in reason for reason in reasons))

            repo = Path(temp) / "repo"
            init_sample_repo(repo)
            for bad_ref in ("", "HEAD^", "nonexistent-ref"):
                compatible, reasons = build_release.check_rollback_compatibility(repo, base_ref=bad_ref)
                self.assertFalse(compatible, bad_ref)
                self.assertTrue(reasons)

            git(repo, "checkout", "-qb", "side")
            write_file(repo / "side.txt", "side\n")
            git(repo, "add", ".")
            git(repo, "commit", "-qm", "side branch")
            side_sha = subprocess.check_output(["git", "rev-parse", "HEAD"], cwd=repo, text=True, encoding="utf-8").strip()
            git(repo, "checkout", "-q", "main")
            compatible, reasons = build_release.check_rollback_compatibility(repo, base_ref=side_sha)
            self.assertFalse(compatible)
            self.assertTrue(any("不是当前提交的祖先" in reason for reason in reasons))

    def test_cross_commit_incompatible_migration_still_blocked_after_doc_commit(self):
        with tempfile.TemporaryDirectory() as temp:
            root = Path(temp)
            repo = root / "repo"
            c0 = init_sample_repo(repo)
            write_file(repo / ".github/workflows/build.yml", "name: Build\n")
            git(repo, "add", ".")
            git(repo, "commit", "-qm", "enable build workflow")
            release_sha = subprocess.check_output(["git", "rev-parse", "HEAD"], cwd=repo, text=True, encoding="utf-8").strip()

            write_file(repo / "backend/db/migration/V002__drop.sql", "ALTER TABLE scholar.t DROP COLUMN id;\n")
            git(repo, "add", ".")
            git(repo, "commit", "-qm", "commit A breaking migration")

            write_file(repo / "README.md", "doc only change\n")
            git(repo, "add", ".")
            git(repo, "commit", "-qm", "commit B doc only")
            head_sha = subprocess.check_output(["git", "rev-parse", "HEAD"], cwd=repo, text=True, encoding="utf-8").strip()

            artifact_dir = root / "artifact"
            image_ids = build_images_tar(artifact_dir / "images.tar", head_sha)

            def fake_run(command, **kwargs):
                if command[:2] == ["gh", "api"] and "workflows/build.yml/runs" in command[2]:
                    return SimpleNamespace(
                        returncode=0,
                        stdout=json.dumps({
                            "workflow_runs": [
                                {
                                    "id": 100,
                                    "run_number": 10,
                                    "head_branch": "main",
                                    "conclusion": "success",
                                    "path": ".github/workflows/build.yml",
                                    "head_sha": release_sha,
                                }
                            ]
                        }),
                        stderr="",
                    )
                if command[:3] == ["docker", "image", "inspect"]:
                    name = command[3].removeprefix("scholarflow/").removesuffix(f":{head_sha}")
                    return SimpleNamespace(returncode=0, stdout=image_ids[name] + "\n", stderr="")
                kwargs.setdefault("text", True)
                kwargs.setdefault("encoding", "utf-8")
                return REAL_SUBPROCESS_RUN(command, **kwargs)

            report_out = root / "rb-report.json"
            with patch.object(build_release, "ROOT", repo), \
                 patch.object(build_release.release, "run_utf8", side_effect=fake_run):
                rb_code = build_release.main([
                    "check-rollback",
                    "--resolve-baseline",
                    "--run-id", "102",
                    "--head-sha", head_sha,
                    "--report-out", str(report_out),
                ])
                fin_code = build_release.main([
                    "finalize",
                    "--artifact-dir", str(artifact_dir),
                    "--head-sha", head_sha,
                    "--run-id", "102",
                    "--resolve-baseline",
                    "--check", "design-checks=success",
                ])

            self.assertEqual(rb_code, 1)
            self.assertEqual(fin_code, 1)
            self.assertFalse(json.loads(report_out.read_text(encoding="utf-8"))["rollback_compatible"])
            self.assertFalse((artifact_dir / "build-manifest.json").exists())
            self.assertFalse(json.loads((artifact_dir / "report.json").read_text(encoding="utf-8"))["rollback_compatible"])
            self.assertNotEqual(c0, release_sha)

    def test_first_release_uses_pre_workflow_parent_and_gh_error_fails_closed(self):
        with tempfile.TemporaryDirectory() as temp:
            root = Path(temp)
            repo = root / "repo"
            init_sample_repo(repo)
            write_file(repo / ".github/workflows/build.yml", "name: Build\n")
            write_file(repo / "backend/db/migration/V002__drop.sql", "DROP TABLE scholar.t;\n")
            git(repo, "add", ".")
            git(repo, "commit", "-qm", "add workflow and drop")
            write_file(repo / "README.md", "follow-up\n")
            git(repo, "add", ".")
            git(repo, "commit", "-qm", "doc follow-up")
            head_sha = subprocess.check_output(["git", "rev-parse", "HEAD"], cwd=repo, text=True, encoding="utf-8").strip()

            def empty_runs(command, **kwargs):
                if command[:2] == ["gh", "api"]:
                    return SimpleNamespace(returncode=0, stdout=json.dumps({"workflow_runs": []}), stderr="")
                kwargs.setdefault("text", True)
                kwargs.setdefault("encoding", "utf-8")
                return REAL_SUBPROCESS_RUN(command, **kwargs)

            err_buf = io.StringIO()
            with patch.object(build_release, "ROOT", repo), \
                 patch.object(build_release.release, "run_utf8", side_effect=empty_runs), \
                 contextlib.redirect_stderr(err_buf):
                code = build_release.main([
                    "check-rollback",
                    "--resolve-baseline",
                    "--run-id", "1",
                    "--head-sha", head_sha,
                ])
            self.assertEqual(code, 1)
            self.assertIn("破坏回退兼容", err_buf.getvalue())

            def failing_gh(command, **kwargs):
                if command[:2] == ["gh", "api"]:
                    raise subprocess.CalledProcessError(1, command, stderr="api error")
                kwargs.setdefault("text", True)
                kwargs.setdefault("encoding", "utf-8")
                return REAL_SUBPROCESS_RUN(command, **kwargs)

            artifact_dir = root / "artifact"
            err_buf = io.StringIO()
            with patch.object(build_release, "ROOT", repo), \
                 patch.object(build_release.release, "run_utf8", side_effect=failing_gh), \
                 contextlib.redirect_stderr(err_buf):
                fin_code = build_release.main([
                    "finalize",
                    "--artifact-dir", str(artifact_dir),
                    "--head-sha", head_sha,
                    "--run-id", "2",
                    "--resolve-baseline",
                    "--check", "design-checks=success",
                ])
            self.assertEqual(fin_code, 1)
            self.assertIn("无法从 GitHub 查询上一可用发布版本", err_buf.getvalue())
            self.assertFalse(json.loads((artifact_dir / "report.json").read_text(encoding="utf-8"))["rollback_compatible"])

    def test_modifying_existing_migration_breaks_rollback_compatibility(self):
        with tempfile.TemporaryDirectory() as temp:
            repo = Path(temp)
            init_sample_repo(repo)
            write_file(
                repo / "backend/db/migration/V001__initial_schema.sql",
                "CREATE TABLE scholar.t(id bigint);\n",
            )
            git(repo, "add", ".")
            git(repo, "commit", "-qm", "modify v1")

            compatible, reasons = build_release.check_rollback_compatibility(repo)
            self.assertFalse(compatible)
            self.assertTrue(any("既有迁移被修改或移除" in reason for reason in reasons))

    def test_destructive_new_migration_breaks_rollback_compatibility(self):
        cases = [
            ("drop column", "ALTER TABLE scholar.t DROP COLUMN id;\n"),
            ("drop table", "DROP TABLE scholar.t;\n"),
            ("rename column", "ALTER TABLE scholar.t RENAME COLUMN id TO item_id;\n"),
            ("alter type", "ALTER TABLE scholar.t ALTER COLUMN id TYPE text;\n"),
            ("set not null", "ALTER TABLE scholar.t ALTER COLUMN id SET NOT NULL;\n"),
            ("not null without default", "ALTER TABLE scholar.t ADD COLUMN code text NOT NULL;\n"),
        ]
        for label, sql in cases:
            with self.subTest(case=label), tempfile.TemporaryDirectory() as temp:
                repo = Path(temp)
                init_sample_repo(repo)
                write_file(repo / "backend/db/migration/V002__breaking.sql", sql)
                git(repo, "add", ".")
                git(repo, "commit", "-qm", label)

                compatible, reasons = build_release.check_rollback_compatibility(repo)
                self.assertFalse(compatible, label)
                self.assertTrue(any("破坏回退兼容" in reason for reason in reasons), reasons)

    def test_non_contiguous_migration_versions_fail(self):
        with tempfile.TemporaryDirectory() as temp:
            repo = Path(temp)
            init_sample_repo(repo)
            write_file(repo / "backend/db/migration/V003__gap.sql", "SELECT 1;\n")
            git(repo, "add", ".")
            git(repo, "commit", "-qm", "gap version")

            compatible, reasons = build_release.check_rollback_compatibility(repo)
            self.assertFalse(compatible)
            self.assertTrue(any("不连续" in reason for reason in reasons))

    def test_parse_checks_rejects_failed_or_missing_checks(self):
        with self.assertRaisesRegex(build_release.BuildReleaseError, "缺少前置检查"):
            build_release.parse_checks([])
        with self.assertRaisesRegex(build_release.BuildReleaseError, "停止发布打包"):
            build_release.parse_checks(["design-checks=success", "backend-checks=failure"])
        with self.assertRaisesRegex(build_release.BuildReleaseError, "停止发布打包"):
            build_release.parse_checks(["browser-checks=cancelled"])

    def test_inspect_images_requires_all_five_valid_digests(self):
        commit = "a" * 40

        def fake_inspect(command, **kwargs):
            ref = command[3]
            name = ref.removeprefix("scholarflow/").removesuffix(f":{commit}")
            idx = sorted(release.IMAGE_KEYS).index(name) + 1
            return SimpleNamespace(returncode=0, stdout=f"sha256:{idx:064x}\n")

        images = build_release.inspect_images(commit, runner=fake_inspect)
        self.assertEqual(set(images), release.IMAGE_KEYS)

        def bad_digest(command, **kwargs):
            return SimpleNamespace(returncode=0, stdout="invalid\n")

        with self.assertRaisesRegex(build_release.BuildReleaseError, "摘要格式无效"):
            build_release.inspect_images(commit, runner=bad_digest)

    def test_finalize_produces_packable_report_and_verified_manifest(self):
        with tempfile.TemporaryDirectory() as temp:
            root = Path(temp)
            repo = root / "repo"
            init_sample_repo(repo)
            write_file(repo / ".github/workflows/build.yml", "name: Build\n")
            git(repo, "add", ".")
            git(repo, "commit", "-qm", "add build workflow")
            commit = subprocess.check_output(
                ["git", "rev-parse", "HEAD"], cwd=repo, text=True, encoding="utf-8"
            ).strip()
            artifact_dir = root / "artifact"
            image_ids = build_images_tar(artifact_dir / "images.tar", commit)
            summary_file = root / "summary.md"
            bundle = root / "out/release.tar.gz"

            def fake_run(command, **kwargs):
                if command[:3] == ["docker", "image", "inspect"]:
                    ref = command[3]
                    name = ref.removeprefix("scholarflow/").removesuffix(f":{commit}")
                    return SimpleNamespace(returncode=0, stdout=image_ids[name] + "\n", stderr="")
                if command[:2] == ["gh", "api"] and "workflows/build.yml/runs" in command[2]:
                    return SimpleNamespace(returncode=0, stdout=json.dumps({"workflow_runs": []}), stderr="")
                if command[:2] == ["gh", "api"]:
                    payload = {
                        "path": ".github/workflows/build.yml",
                        "head_branch": "main",
                        "conclusion": "success",
                        "head_sha": commit,
                        "html_url": "https://github.com/QzlabQ/ScholorFlow/actions/runs/98765",
                    }
                    return SimpleNamespace(returncode=0, stdout=json.dumps(payload), stderr="")
                kwargs.setdefault("text", True)
                kwargs.setdefault("encoding", "utf-8")
                return REAL_SUBPROCESS_RUN(command, **kwargs)

            argv = [
                "finalize",
                "--artifact-dir", str(artifact_dir),
                "--head-sha", commit,
                "--run-id", "98765",
                "--workflow-url", "https://github.com/QzlabQ/ScholorFlow/actions/runs/98765",
                "--resolve-baseline",
                "--check", "design-checks=success",
                "--check", "secret-scan=success",
                "--check", "frontend-checks=success",
                "--check", "backend-checks=success",
                "--check", "browser-checks=success",
                "--summary-out", str(summary_file),
            ]
            with patch.object(build_release, "ROOT", repo), \
                 patch.object(build_release.release, "run_utf8", side_effect=fake_run):
                code = build_release.main(argv)

            self.assertEqual(code, 0)
            report = json.loads((artifact_dir / "report.json").read_text(encoding="utf-8"))
            self.assertEqual(set(report), {"head_sha", "run_id", "rollback_compatible", "checks", "images"})
            self.assertTrue(report["rollback_compatible"])
            self.assertEqual(report["head_sha"], commit)
            self.assertEqual(report["run_id"], 98765)
            self.assertEqual(len(report["checks"]), 6)

            manifest = json.loads((artifact_dir / "build-manifest.json").read_text(encoding="utf-8"))
            self.assertEqual(manifest["migrations"], ["backend/db/migration/V001__initial_schema.sql"])
            self.assertIn("deploy/web/compose.yaml", manifest["files"])
            self.assertIn("images.tar", manifest["files"])
            self.assertIn("report.json", manifest["files"])
            self.assertIn(commit, summary_file.read_text(encoding="utf-8"))

            pack_args = SimpleNamespace(run_id="98765", artifact_dir=artifact_dir, output=bundle)
            with patch.object(release, "ROOT", repo), \
                 patch.object(release.subprocess, "run", side_effect=fake_run):
                release.pack(pack_args)
                verified = release.verify_archive(bundle)
            self.assertEqual(verified["commit"], commit)
            self.assertEqual(verified["run_id"], 98765)

    def test_finalize_rejects_corrupt_missing_or_mismatched_image_archive(self):
        with tempfile.TemporaryDirectory() as temp:
            root = Path(temp)
            repo = root / "repo"
            init_sample_repo(repo)
            write_file(repo / ".github/workflows/build.yml", "name: Build\n")
            git(repo, "add", ".")
            git(repo, "commit", "-qm", "add workflow")
            commit = subprocess.check_output(
                ["git", "rev-parse", "HEAD"], cwd=repo, text=True, encoding="utf-8"
            ).strip()

            expected_ids = build_images_tar(root / "valid.tar", commit)

            def fake_run(command, **kwargs):
                if command[:3] == ["docker", "image", "inspect"]:
                    name = command[3].removeprefix("scholarflow/").removesuffix(f":{commit}")
                    return SimpleNamespace(returncode=0, stdout=expected_ids[name] + "\n", stderr="")
                if command[:2] == ["gh", "api"]:
                    return SimpleNamespace(returncode=0, stdout=json.dumps({"workflow_runs": []}), stderr="")
                kwargs.setdefault("text", True)
                kwargs.setdefault("encoding", "utf-8")
                return REAL_SUBPROCESS_RUN(command, **kwargs)

            cases = [
                ("raw bytes", lambda p: write_file(p, b"docker archive bytes"), "无法读取或已损坏"),
                ("truncated tar", lambda p: write_file(p, (root / "valid.tar").read_bytes()[:700]), "无法读取或已损坏"),
                ("missing image tag", lambda p: build_images_tar(p, commit, names=["frontend", "web", "worker", "migration"]), "缺少预期镜像"),
                ("mismatched config digest", lambda p: build_images_tar(p, commit, tamper_config_name="web"), "摘要与报告不符"),
                ("missing layer blob", lambda p: build_images_tar(p, commit, omit_layer=True), "缺少镜像层"),
            ]
            for label, prepare, pattern in cases:
                with self.subTest(case=label):
                    artifact_dir = root / f"art-{label.replace(' ', '_')}"
                    prepare(artifact_dir / "images.tar")
                    argv = [
                        "finalize",
                        "--artifact-dir", str(artifact_dir),
                        "--head-sha", commit,
                        "--run-id", "98770",
                        "--resolve-baseline",
                        "--check", "design-checks=success",
                    ]
                    with patch.object(build_release, "ROOT", repo), \
                         patch.object(build_release.release, "run_utf8", side_effect=fake_run):
                        with self.assertRaisesRegex(build_release.BuildReleaseError, pattern):
                            build_release.verify_staging_bundle(
                                repo,
                                artifact_dir,
                                build_release.build_report(
                                    commit,
                                    98770,
                                    True,
                                    [{"name": "design-checks", "conclusion": "success"}],
                                    {
                                        name: {"reference": f"scholarflow/{name}:{commit}", "image_id": expected_ids[name]}
                                        for name in sorted(release.IMAGE_KEYS)
                                    },
                                ),
                            )
                    with patch.object(build_release, "ROOT", repo), \
                         patch.object(build_release.release, "run_utf8", side_effect=fake_run):
                        code = build_release.main(argv)
                    self.assertEqual(code, 2, label)
                    self.assertFalse((artifact_dir / "build-manifest.json").exists(), label)

    def test_finalize_blocks_incompatible_migration_and_release_pack_rejects_it(self):
        with tempfile.TemporaryDirectory() as temp:
            root = Path(temp)
            repo = root / "repo"
            init_sample_repo(repo)
            write_file(repo / "backend/db/migration/V002__drop.sql", "ALTER TABLE scholar.t DROP COLUMN id;\n")
            git(repo, "add", ".")
            git(repo, "commit", "-qm", "breaking migration")
            commit = subprocess.check_output(
                ["git", "rev-parse", "HEAD"], cwd=repo, text=True, encoding="utf-8"
            ).strip()

            artifact_dir = root / "artifact"
            write_file(artifact_dir / "images.tar", b"docker archive bytes")
            argv = [
                "finalize",
                "--artifact-dir", str(artifact_dir),
                "--head-sha", commit,
                "--run-id", "98766",
                "--check", "design-checks=success",
            ]
            with patch.object(build_release, "ROOT", repo):
                code = build_release.main(argv)

            self.assertEqual(code, 1)
            self.assertFalse((artifact_dir / "build-manifest.json").exists())
            diagnostic = json.loads((artifact_dir / "report.json").read_text(encoding="utf-8"))
            self.assertFalse(diagnostic["rollback_compatible"])

            def fake_gh(command, **kwargs):
                if command[:2] == ["gh", "api"]:
                    return SimpleNamespace(
                        returncode=0,
                        stdout=json.dumps({
                            "path": ".github/workflows/build.yml",
                            "head_branch": "main",
                            "conclusion": "success",
                            "head_sha": commit,
                        }),
                        stderr="",
                    )
                kwargs.setdefault("text", True)
                kwargs.setdefault("encoding", "utf-8")
                return REAL_SUBPROCESS_RUN(command, **kwargs)

            with patch.object(release, "ROOT", repo), \
                 patch.object(release.subprocess, "run", side_effect=fake_gh):
                with self.assertRaisesRegex(release.ReleaseError, "迁移兼容性"):
                    release.pack(SimpleNamespace(run_id="98766", artifact_dir=artifact_dir, output=root / "out.tar.gz"))


if __name__ == "__main__":
    unittest.main()
