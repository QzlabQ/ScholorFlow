"""Verify that required workflow checks fail on damaged inputs and redact secrets."""

from __future__ import annotations

import json
import os
import shutil
import subprocess
import sys
import tempfile
import unittest
from pathlib import Path


ROOT = Path(__file__).resolve().parents[1]
WORKFLOWS = ROOT / ".github" / "workflows"
GITLEAKS = os.environ.get("GITLEAKS_PATH")


def run_script(script: Path, cwd: Path) -> subprocess.CompletedProcess[str]:
    return subprocess.run(
        [sys.executable, str(script)],
        cwd=cwd,
        check=False,
        capture_output=True,
        text=True,
        timeout=30,
    )


class WorkflowTests(unittest.TestCase):
    def test_ci_runs_all_design_checks_on_pull_requests(self):
        workflow = (WORKFLOWS / "ci.yml").read_text(encoding="utf-8")

        self.assertIn("pull_request:", workflow)
        for script in (
            "scripts/check_design.py",
            "docs/构件设计/接口设计/check.py",
            "docs/构件设计/数据处理与查询/check_examples.py",
        ):
            self.assertIn(script, workflow)

    def test_ci_checks_frontend_and_generated_types(self):
        # 独立的安全扫描任务只用标准库，PyYAML 由设计检查任务安装。
        import yaml

        workflow = yaml.safe_load((WORKFLOWS / "ci.yml").read_text(encoding="utf-8"))
        steps = workflow["jobs"]["frontend-checks"]["steps"]
        setup = next(step for step in steps if step.get("uses", "").startswith("actions/setup-node@"))
        self.assertRegex(setup["uses"], r"^actions/setup-node@[0-9a-f]{40}$")
        self.assertEqual(setup["with"]["node-version-file"], "frontend/.nvmrc")
        scope = next(step for step in steps if step.get("id") == "scope")
        self.assertEqual(scope["run"], "python scripts/workflow_scope.py frontend")
        commands = "\n".join(step["run"] for step in steps if step.get("working-directory") == "frontend")
        self.assertLess(commands.index("npm ci"), commands.index("npm run check"))

        package = json.loads((ROOT / "frontend/package.json").read_text(encoding="utf-8"))
        scripts = package["scripts"]
        self.assertIn("npm run api:check", scripts["check"])
        self.assertEqual(scripts["api:check"], scripts["api:generate"] + " --check")

    def test_image_build_archives_and_checks_design_inputs(self):
        # 在临时仓库实际运行归档步骤。只替换 Node 与 npm，在调用 Maven、Docker 前停止。
        shell = shutil.which("sh")
        if not shell and os.name == "nt":
            shell = Path(shutil.which("git")).resolve().parents[1] / "bin/sh.exe"
        script = "scripts/build-images.sh"
        schema = "docs/构件设计/接口设计/openapi.yaml"
        mapping = "docs/构件设计/数据库设计/css/achievement.json"
        engines = json.loads((ROOT / "frontend/package.json").read_text(encoding="utf-8"))["engines"]
        probe = f"""
            node() {{ echo v{engines['node']}; }}
            npm() {{
                case "$1" in
                    -v) echo {engines['npm']} ;;
                    ci) return 0 ;;
                    run) cat ../{schema} ../{mapping} && exit 42 ;;
                esac
            }}
            . "$0"
        """
        with tempfile.TemporaryDirectory() as directory:
            project = Path(directory)
            (project / "scripts").mkdir()
            shutil.copyfile(ROOT / script, project / script)
            for path in (schema, mapping, "frontend/package.json", "backend/pom.xml", "deploy/Dockerfile"):
                (project / path).parent.mkdir(parents=True, exist_ok=True)
                (project / path).write_text(path, encoding="utf-8")
            for args in (["init", "-q"], ["add", "."], ["commit", "-qm", "build inputs"]):
                subprocess.run(
                    ["git", "-c", "user.name=CI", "-c", "user.email=ci@example.invalid", *args],
                    cwd=project, check=True, capture_output=True, timeout=15,
                )

            def build():
                return subprocess.run(
                    [shell, "-c", probe, script], cwd=project, capture_output=True, timeout=30,
                )

            result = build()
            self.assertEqual(result.returncode, 42, result.stderr)
            self.assertEqual(result.stdout, (schema + mapping).encode("utf-8"))
            for path in (schema, mapping):
                with self.subTest(dirty=path):
                    (project / path).write_text("changed", encoding="utf-8")
                    dirty = build()
                    self.assertNotEqual(dirty.returncode, 0)
                    self.assertIn(b"Commit build inputs first.", dirty.stderr)
                    (project / path).write_text(path, encoding="utf-8")

    def test_ci_checks_backend_and_publishes_merged_coverage(self):
        import yaml

        workflow = yaml.safe_load((WORKFLOWS / "ci.yml").read_text(encoding="utf-8"))
        steps = workflow["jobs"]["backend-checks"]["steps"]
        setup = next(step for step in steps if step.get("uses", "").startswith("actions/setup-java@"))
        self.assertRegex(setup["uses"], r"^actions/setup-java@[0-9a-f]{40}$")
        self.assertEqual(setup["with"]["distribution"], "temurin")
        self.assertEqual(setup["with"]["java-version"], "21")
        scope = next(step for step in steps if step.get("id") == "scope")
        self.assertEqual(scope["run"], "python scripts/workflow_scope.py backend")
        commands = "\n".join(step.get("run", "") for step in steps)
        order = ["clean verify", "jacoco:merge", "jacoco:report", "scripts/check_backend_coverage.py",
                 "scripts/check_operations.py"]
        positions = [commands.index(command) for command in order]
        self.assertEqual(positions, sorted(positions))
        self.assertIn('jacoco.dataFile="$PWD/target/jacoco.exec"', commands)
        self.assertIn("python scripts/check_migrations.py", commands)
        self.assertIn("python tests/integration/test_local_search.py", commands)
        upload = next(step for step in steps if step.get("uses", "").startswith("actions/upload-artifact@"))
        self.assertIn("always()", upload["if"])
        self.assertEqual(upload["with"]["if-no-files-found"], "error")
        self.assertIn("backend/scholar-*/target/site/jacoco/", upload["with"]["path"])
        self.assertIn("backend/target/operations.md", upload["with"]["path"])

    def test_security_scan_uses_redacted_sarif_report(self):
        workflow = (WORKFLOWS / "security.yml").read_text(encoding="utf-8")

        self.assertIn("pull_request:", workflow)
        self.assertIn("--redact=100", workflow)
        self.assertIn("--report-format sarif", workflow)
        self.assertIn("actions/upload-artifact", workflow)

    def test_regression_has_schedule_full_entry_and_four_browser_projects(self):
        import yaml

        workflow = yaml.safe_load((WORKFLOWS / "regression.yml").read_text(encoding="utf-8"))
        self.assertEqual(workflow["on"]["schedule"], [{"cron": "0 18 * * *"}])
        self.assertIn("workflow_dispatch", workflow["on"])
        full_steps = workflow["jobs"]["full-regression"]["steps"]
        self.assertEqual(full_steps[0]["with"]["fetch-depth"], 0)
        install = next(step["run"] for step in full_steps if "pip install" in step.get("run", ""))
        self.assertIn("--requirement scripts/data/requirements.txt", install)
        self.assertTrue(any("python scripts/dev_env.py test all" in step.get("run", "")
                            for step in full_steps))
        self.assertTrue(any(step.get("if") == "always()" and
                            step.get("with", {}).get("if-no-files-found") == "error"
                            for step in full_steps))
        browser = workflow["jobs"]["browser-regression"]
        self.assertEqual(browser["strategy"]["matrix"]["project"],
                         ["chromium", "firefox", "webkit", "mobile-chromium"])
        commands = "\n".join(step.get("run", "") for step in browser["steps"])
        self.assertIn("playwright install --with-deps", commands)
        self.assertIn("--project", commands)

    def test_security_schedules_pinned_dependency_checks(self):
        import yaml

        workflow = yaml.safe_load((WORKFLOWS / "security.yml").read_text(encoding="utf-8"))
        self.assertEqual(workflow["on"]["schedule"], [{"cron": "0 18 * * *"}])
        audit = workflow["jobs"]["dependency-audit"]
        commands = "\n".join(step.get("run", "") for step in audit["steps"])
        self.assertIn("npm audit --audit-level=high", commands)
        self.assertIn("OSV_SCANNER_SHA256", commands)
        self.assertIn("sha256sum --check", commands)
        self.assertIn("cyclonedx-maven-plugin:2.9.3:makeAggregateBom", commands)
        self.assertIn("scan source --no-resolve --format=json", commands)
        self.assertIn("--lockfile=backend/target/bom.json", commands)

    def test_build_workflow_retests_main_before_packaging_with_pinned_actions(self):
        import re
        import yaml

        workflow = yaml.safe_load((WORKFLOWS / "build.yml").read_text(encoding="utf-8"))
        self.assertEqual(workflow["on"]["push"]["branches"], ["main"])
        self.assertIn("workflow_dispatch", workflow["on"])
        self.assertIs(workflow["concurrency"]["cancel-in-progress"], False)
        self.assertEqual(workflow["permissions"], {"contents": "read", "actions": "read"})

        jobs = workflow["jobs"]
        expected_checks = {
            "design-checks",
            "secret-scan",
            "frontend-checks",
            "backend-checks",
            "browser-checks",
        }
        self.assertTrue(expected_checks.issubset(jobs.keys()))
        self.assertEqual(jobs["design-checks"]["steps"][0]["with"]["fetch-depth"], 0)

        for job in jobs.values():
            for step in job.get("steps", []):
                uses = step.get("uses")
                if uses:
                    self.assertRegex(uses, r"^[A-Za-z0-9_.-]+/[A-Za-z0-9_.-]+@[0-9a-f]{40}$")

        self.assertEqual(jobs["backend-checks"]["steps"][0]["with"]["fetch-depth"], 0)
        backend_cmd = "\n".join(s.get("run", "") for s in jobs["backend-checks"]["steps"])
        for expected in (
            "clean verify",
            "jacoco:merge",
            "jacoco:report",
            "scripts/check_backend_coverage.py",
            "scripts/check_migrations.py",
            "scripts/build_release.py check-rollback",
            "--resolve-baseline",
            "tests/integration/test_local_search.py",
        ):
            self.assertIn(expected, backend_cmd)

        browser_cmd = "\n".join(s.get("run", "") for s in jobs["browser-checks"]["steps"])
        self.assertIn("playwright test --project chromium", browser_cmd)
        self.assertIn("E2E-08", browser_cmd)

        package = jobs["package"]
        self.assertEqual(package["steps"][0]["with"]["fetch-depth"], 0)
        self.assertEqual(set(package["needs"]), expected_checks)
        self.assertIn("success()", package["if"])
        self.assertIn("refs/heads/main", package["if"])
        pkg_cmd = "\n".join(s.get("run", "") for s in package["steps"])
        self.assertIn("scripts/build-images.sh", pkg_cmd)
        self.assertIn("scripts/build_release.py check-rollback", pkg_cmd)
        self.assertIn("scripts/build_release.py finalize", pkg_cmd)
        self.assertIn("--resolve-baseline", pkg_cmd)

        uploads = {
            step["with"]["name"]: step
            for step in package["steps"]
            if step.get("uses", "").startswith("actions/upload-artifact@")
        }
        self.assertIn("release-images", uploads)
        self.assertIn("images.tar", uploads["release-images"]["with"]["path"])
        self.assertIn("report.json", uploads["release-images"]["with"]["path"])
        self.assertEqual(uploads["release-images"]["with"]["if-no-files-found"], "error")
        self.assertEqual(uploads["release-images"]["with"]["retention-days"], 30)
        self.assertIn("release-manifest", uploads)
        self.assertIn("build-manifest.json", uploads["release-manifest"]["with"]["path"])
        self.assertEqual(uploads["release-manifest"]["with"]["if-no-files-found"], "error")
        self.assertEqual(uploads["release-manifest"]["with"]["retention-days"], 30)

    def test_damaged_design_copy_fails(self):
        with tempfile.TemporaryDirectory() as directory:
            project = Path(directory)
            shutil.copytree(ROOT / "docs", project / "docs")
            shutil.copy2(ROOT / "README.md", project / "README.md")
            shutil.copytree(ROOT / "scripts", project / "scripts")
            (project / "docs" / "需求" / "diagrams" / "unexpected.svg").write_text(
                "<svg/>",
                encoding="utf-8",
            )

            result = run_script(project / "scripts" / "check_design.py", project)

        self.assertNotEqual(result.returncode, 0)
        self.assertIn("需求图源文件与预览图不同", result.stderr)

    def test_damaged_api_copy_fails(self):
        with tempfile.TemporaryDirectory() as directory:
            project = Path(directory)
            api = project / "docs" / "构件设计" / "接口设计"
            shutil.copytree(ROOT / "docs" / "构件设计" / "接口设计", api)
            (api / "examples" / "success.json").unlink()

            result = run_script(api / "check.py", project)

        self.assertNotEqual(result.returncode, 0)
        self.assertIn("success.json", result.stderr)

    def test_damaged_modeling_examples_copy_fails(self):
        with tempfile.TemporaryDirectory() as directory:
            project = Path(directory)
            examples_dir = project / "docs" / "构件设计" / "数据处理与查询"
            shutil.copytree(
                ROOT / "docs" / "构件设计" / "数据处理与查询",
                examples_dir,
            )
            examples_path = examples_dir / "examples.json"
            examples = json.loads(examples_path.read_text(encoding="utf-8-sig"))
            examples["batches"]["before_failure"] += 1
            examples_path.write_text(
                json.dumps(examples, ensure_ascii=False),
                encoding="utf-8",
            )

            result = run_script(examples_dir / "check_examples.py", project)

        self.assertNotEqual(result.returncode, 0)
        self.assertIn("提交前", result.stderr)

    @unittest.skipUnless(GITLEAKS, "GITLEAKS_PATH is required")
    def test_gitleaks_detects_synthetic_secret_without_reporting_value(self):
        executable = Path(GITLEAKS or "").resolve()
        self.assertTrue(executable.is_file(), executable)
        fixture_access = "".join(("AKIA", "Z7Y8", "X9W2", "V3U4", "T5S6"))
        fixture_credential = "".join(
            ("Ab3d", "Ef7h", "Ij9k", "Lm2n", "Op5q", "Rs8t", "Uv1w", "Xy4z", "Ab7c", "De9f")
        )

        with tempfile.TemporaryDirectory() as directory:
            project = Path(directory)
            repository = project / "repository"
            repository.mkdir()
            (repository / "fixture.txt").write_text(
                f"aws_access_key_id={fixture_access}\naws_secret_access_key={fixture_credential}\n",
                encoding="utf-8",
            )
            for command in (
                ["git", "-C", str(repository), "init", "--quiet", "-b", "main"],
                ["git", "-C", str(repository), "config", "user.name", "CI Test"],
                ["git", "-C", str(repository), "config", "user.email", "ci-test@example.invalid"],
                ["git", "-C", str(repository), "add", "fixture.txt"],
                ["git", "-C", str(repository), "commit", "--quiet", "-m", "add synthetic secret"],
            ):
                subprocess.run(command, check=True, capture_output=True, text=True, timeout=15)

            report = project / "gitleaks.sarif"
            result = subprocess.run(
                [
                    str(executable),
                    "git",
                    "--redact=100",
                    "--no-banner",
                    "--no-color",
                    "--report-format",
                    "sarif",
                    "--report-path",
                    str(report),
                    str(repository),
                ],
                check=False,
                capture_output=True,
                text=True,
                timeout=30,
            )
            report_text = report.read_text(encoding="utf-8")

        self.assertEqual(result.returncode, 1, result.stderr)
        output = result.stdout + result.stderr
        self.assertNotIn(fixture_access, output)
        self.assertNotIn(fixture_credential, output)
        self.assertNotIn(fixture_access, report_text)
        self.assertNotIn(fixture_credential, report_text)
        self.assertIn("REDACTED", report_text)


if __name__ == "__main__":
    unittest.main()
