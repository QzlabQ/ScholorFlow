import os
import shutil
import socket
import subprocess
import tempfile
import unittest
from contextlib import redirect_stdout
from io import StringIO
from pathlib import Path
from unittest.mock import patch

from dev_env import (
    REQUIRED_VARIABLES,
    SEMVER,
    Check,
    ConfigError,
    _javac_check,
    _run,
    _version_check,
    collect_checks,
    doctor,
    init_environment,
    load_config,
    missing_required,
    parse_env_text,
    port_available,
)

ROOT = Path(__file__).resolve().parents[1]


def complete_required_values(**overrides: str) -> dict[str, str]:
    values = {name: "configured" for name in REQUIRED_VARIABLES}
    values.update(overrides)
    return values


class ConfigTests(unittest.TestCase):
    def test_performance_entry_prefers_project_python(self):
        from dev_env import main

        with tempfile.TemporaryDirectory() as directory:
            python = Path(directory) / "python"
            python.touch()
            with (patch("dev_env.project_python", return_value=python),
                  patch("dev_env.subprocess.call", return_value=7) as call):
                self.assertEqual(main(["test", "performance"]), 7)
            call.assert_called_once_with([python, ROOT / "scripts/performance.py"])

    def test_process_environment_overrides_local_file(self):
        with tempfile.TemporaryDirectory() as directory:
            path = Path(directory) / ".env.local"
            path.write_text("SF_DB_NAME=local\n", encoding="utf-8")
            values = load_config(path, {"SF_DB_NAME": "process"})
        self.assertEqual(values["SF_DB_NAME"], "process")

    def test_shell_syntax_is_loaded_as_literal_text(self):
        with tempfile.TemporaryDirectory() as directory:
            sentinel = Path(directory) / "must-not-run"
            value = f"$(touch {sentinel})"
            self.assertEqual(parse_env_text(f"SF_REQUEST_HMAC_KEY={value}\n")["SF_REQUEST_HMAC_KEY"], value)
            self.assertFalse(sentinel.exists())

    def test_quoted_value_keeps_spaces_and_comment_characters(self):
        value = parse_env_text('SF_DB_WEB_PASSWORD="has spaces # and $ symbols" # ignored comment\n')
        self.assertEqual(value["SF_DB_WEB_PASSWORD"], "has spaces # and $ symbols")

    def test_invalid_assignment_does_not_echo_value(self):
        with self.assertRaises(ConfigError) as raised:
            parse_env_text("secret-value-without-assignment\n")
        self.assertNotIn("secret-value", str(raised.exception))

    def test_command_uses_resolved_windows_shim(self):
        completed = subprocess.CompletedProcess(["npm", "--version"], 0, "11.0.0\n", "")
        with (
            patch("dev_env.shutil.which", return_value=r"C:\Program Files\nodejs\npm.cmd"),
            patch("dev_env.subprocess.run", return_value=completed) as run,
        ):
            code, output = _run(["npm", "--version"])

        self.assertEqual(code, 0)
        self.assertEqual(output, "11.0.0")
        run.assert_called_once_with(
            [r"C:\Program Files\nodejs\npm.cmd", "--version"],
            check=False,
            capture_output=True,
            text=True,
            timeout=8,
        )

    def test_missing_required_values_returns_names_only(self):
        values = complete_required_values(SF_DB_NAME=" ")
        self.assertEqual(missing_required(values), ["SF_DB_NAME"])

    def test_doctor_rejects_empty_database_name(self):
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory)
            output = StringIO()
            with (
                patch("dev_env._version_check", return_value=Check("Tool", True, "ready")),
                patch("dev_env._java_check", return_value=Check("Java", True, "21")),
                patch("dev_env._javac_check", return_value=Check("javac", True, "21")),
                patch("dev_env._python_check", return_value=Check("Python", True, "3.11")),
                patch("dev_env.port_available", return_value=True),
                redirect_stdout(output),
            ):
                result = doctor(root, complete_required_values(SF_DB_NAME=" "))

        self.assertEqual(result, 1)
        self.assertIn("missing SF_DB_NAME", output.getvalue())

    def test_doctor_fails_with_names_and_never_prints_secret_values(self):
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory)
            (root / ".env.local").write_text("", encoding="utf-8")
            output = StringIO()
            with (
                patch("dev_env._version_check", return_value=Check("Tool", True, "ready")),
                patch("dev_env._java_check", return_value=Check("Java", True, "21")),
                patch("dev_env._javac_check", return_value=Check("javac", True, "21")),
                patch("dev_env._python_check", return_value=Check("Python", True, "3.11")),
                patch("dev_env.port_available", return_value=True),
                redirect_stdout(output),
            ):
                result = doctor(root, {"SF_DB_WEB_PASSWORD": "private-value"})
        self.assertEqual(result, 1)
        self.assertIn("SF_DB_WORKER_PASSWORD", output.getvalue())
        self.assertNotIn("private-value", output.getvalue())

    def test_doctor_handles_malformed_search_url_without_echoing_it(self):
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory)
            output = StringIO()
            with (
                patch("dev_env._version_check", return_value=Check("Tool", True, "ready")),
                patch("dev_env._java_check", return_value=Check("Java", True, "21")),
                patch("dev_env._javac_check", return_value=Check("javac", True, "21")),
                patch("dev_env._python_check", return_value=Check("Python", True, "3.11")),
                patch("dev_env.port_available", return_value=True),
                redirect_stdout(output),
            ):
                result = doctor(
                    root,
                    complete_required_values(SF_SEARCH_URL="http://[private-config-value"),
                )

        self.assertEqual(result, 1)
        self.assertIn("SF_SEARCH_URL", output.getvalue())
        self.assertNotIn("private-config-value", output.getvalue())


class ToolVersionTests(unittest.TestCase):
    def test_same_major_version_difference_is_reported_as_warning(self):
        with patch("dev_env._run", return_value=(0, "v24.14.0")):
            check = _version_check(
                "Node.js",
                ["node", "--version"],
                SEMVER,
                {24},
                "24.24.0",
            )

        self.assertTrue(check.ok)
        self.assertTrue(check.warning)
        self.assertIn("24.24.0", check.detail)

    def test_different_major_version_fails(self):
        with patch("dev_env._run", return_value=(0, "v23.1.0")):
            check = _version_check(
                "Node.js",
                ["node", "--version"],
                SEMVER,
                {24},
                "24.24.0",
            )

        self.assertFalse(check.ok)
        self.assertIn("24.24.0", check.detail)

    def test_javac_requires_major_version_21(self):
        with patch("dev_env._run", return_value=(0, "javac 21.0.13.1")):
            self.assertTrue(_javac_check().ok)

        with patch("dev_env._run", return_value=(0, "javac 25.0.1")):
            check = _javac_check()

        self.assertFalse(check.ok)
        self.assertIn("expected 21", check.detail)


class InitTests(unittest.TestCase):
    def make_project(self, root: Path) -> None:
        (root / ".env.example").write_text(
            "SF_DB_NAME=scholarflow\nSF_DB_WEB_PASSWORD=\nSF_REQUEST_HMAC_KEY=\n",
            encoding="utf-8",
        )

    def test_first_init_copies_template_and_creates_directories(self):
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory)
            self.make_project(root)
            created, added = init_environment(root)
            self.assertTrue(created)
            self.assertEqual(added, ["SF_DB_NAME", "SF_DB_WEB_PASSWORD", "SF_REQUEST_HMAC_KEY"])
            self.assertEqual((root / ".env.local").read_text(encoding="utf-8"), (root / ".env.example").read_text(encoding="utf-8"))
            self.assertTrue((root / ".local/storage/source").is_dir())
            self.assertTrue((root / ".local/logs/web").is_dir())

    def test_existing_values_are_preserved_and_only_missing_names_are_added(self):
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory)
            self.make_project(root)
            local = root / ".env.local"
            local.write_text("SF_DB_NAME=personal\nSF_DB_WEB_PASSWORD=custom-secret\n", encoding="utf-8")
            created, added = init_environment(root)
            result = local.read_text(encoding="utf-8")
            self.assertFalse(created)
            self.assertEqual(added, ["SF_REQUEST_HMAC_KEY"])
            self.assertIn("SF_DB_NAME=personal\n", result)
            self.assertIn("SF_DB_WEB_PASSWORD=custom-secret\n", result)
            self.assertEqual(result.count("SF_DB_NAME="), 1)

    def test_second_init_does_not_change_complete_config(self):
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory)
            self.make_project(root)
            init_environment(root)
            local = root / ".env.local"
            before = local.read_bytes()
            created, added = init_environment(root)
            self.assertFalse(created)
            self.assertEqual(added, [])
            self.assertEqual(local.read_bytes(), before)

    def test_existing_windows_line_endings_are_preserved_when_adding_names(self):
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory)
            self.make_project(root)
            local = root / ".env.local"
            original = b"SF_DB_NAME=personal\r\nSF_DB_WEB_PASSWORD=custom-secret\r\n"
            local.write_bytes(original)

            _, added = init_environment(root)

            self.assertEqual(added, ["SF_REQUEST_HMAC_KEY"])
            self.assertEqual(
                local.read_bytes(),
                original + b"SF_REQUEST_HMAC_KEY=\r\n",
            )

    def test_invalid_existing_config_is_preserved(self):
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory)
            self.make_project(root)
            local = root / ".env.local"
            original = b"\xff\xfeinvalid"
            local.write_bytes(original)

            with self.assertRaisesRegex(ConfigError, r"\.env\.local must use UTF-8"):
                init_environment(root)

            self.assertEqual(local.read_bytes(), original)


class PortTests(unittest.TestCase):
    def test_doctor_reports_conflict_between_services(self):
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory)
            with (
                patch("dev_env._version_check", return_value=Check("Tool", True, "ready")),
                patch("dev_env._java_check", return_value=Check("Java", True, "21")),
                patch("dev_env._javac_check", return_value=Check("javac", True, "21")),
                patch("dev_env._python_check", return_value=Check("Python", True, "3.11")),
                patch("dev_env.port_available", return_value=True),
            ):
                checks = collect_checks(root, complete_required_values(SF_DB_PORT="5173"))

        conflicts = [check for check in checks if check.name == "Port configuration"]
        self.assertEqual(len(conflicts), 1)
        self.assertFalse(conflicts[0].ok)
        self.assertIn("5173", conflicts[0].detail)
        self.assertIn("frontend", conflicts[0].detail)
        self.assertIn("PostgreSQL", conflicts[0].detail)
        self.assertFalse(any(check.name == "Port 5173" for check in checks))

    def test_occupied_local_port_is_not_available(self):
        listener = socket.socket(socket.AF_INET, socket.SOCK_STREAM)
        listener.bind(("127.0.0.1", 0))
        port = listener.getsockname()[1]
        listener.listen()
        try:
            self.assertFalse(port_available(port))
        finally:
            listener.close()

    def test_released_local_port_is_available(self):
        listener = socket.socket(socket.AF_INET, socket.SOCK_STREAM)
        listener.bind(("127.0.0.1", 0))
        port = listener.getsockname()[1]
        listener.close()
        self.assertTrue(port_available(port))


class WindowsLauncherTests(unittest.TestCase):
    @unittest.skipUnless(os.name == "nt", "Windows launcher test")
    def test_powershell_launcher_runs_init_in_project_root(self):
        powershell = shutil.which("pwsh") or shutil.which("powershell")
        if not powershell:
            self.skipTest("PowerShell is unavailable")

        with tempfile.TemporaryDirectory() as directory:
            project = Path(directory)
            scripts = project / "scripts"
            scripts.mkdir()
            sources = (
                ROOT / ".env.example",
                ROOT / "scripts" / "dev.ps1",
                ROOT / "scripts" / "dev_env.py",
            )
            for source in sources:
                destination = project / source.name if source.parent == ROOT else scripts / source.name
                shutil.copy2(source, destination)

            result = subprocess.run(
                [
                    powershell,
                    "-NoProfile",
                    "-ExecutionPolicy",
                    "Bypass",
                    "-File",
                    str(scripts / "dev.ps1"),
                    "init",
                    "--config-only",
                ],
                check=False,
                capture_output=True,
                text=True,
                timeout=15,
            )

            self.assertEqual(result.returncode, 0, result.stderr)
            self.assertIn("Created .env.local", result.stdout)
            self.assertEqual(
                (project / ".env.local").read_text(encoding="utf-8"),
                (project / ".env.example").read_text(encoding="utf-8"),
            )
            self.assertTrue((project / ".local" / "storage" / "source").is_dir())


if __name__ == "__main__":
    unittest.main()
