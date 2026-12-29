#!/usr/bin/env python3
"""Shared local environment checks and initialization for dev.sh and dev.ps1."""

from __future__ import annotations

import argparse
import os
import re
import shutil
import socket
import subprocess
import sys
from dataclasses import dataclass
from pathlib import Path
from urllib.parse import urlparse


ROOT = Path(__file__).resolve().parents[1]
LOCAL_ENV_PATH = ROOT / ".env.local"
LOCAL_DIRECTORIES = (
    ".local/storage/source",
    ".local/storage/proof",
    ".local/logs/web",
    ".local/logs/worker",
    ".local/exports",
    ".local/tmp",
)
REQUIRED_VARIABLES = (
    "SF_DB_HOST",
    "SF_DB_PORT",
    "SF_DB_NAME",
    "SF_DB_SCHEMA",
    "SF_DB_WEB_USER",
    "SF_DB_WEB_PASSWORD",
    "SF_DB_WORKER_USER",
    "SF_DB_WORKER_PASSWORD",
    "SF_DB_MIGRATION_USER",
    "SF_DB_MIGRATION_PASSWORD",
    "SF_REQUEST_HMAC_KEY",
    "SF_SEARCH_URL",
    "SF_STORAGE_TYPE",
    "SF_STORAGE_ROOT",
    "SF_COLLECTION_ENABLED",
    "SF_COLLECTION_MAX_CONCURRENCY",
    "SF_NOTIFICATION_MODE",
)
DEFAULT_DB_PORT = 15432
DEFAULT_SEARCH_PORT = 19200
FIXED_APPLICATION_PORTS = (
    ("frontend", 5173),
    ("web backend", 8080),
)
PYTHON_BASELINE = "3.11.9"
NODE_BASELINE = "24.24.0"
NPM_BASELINE = "11.21.3"
DOCKER_ENGINE_BASELINE = "29.7.2"
DOCKER_COMPOSE_BASELINE = "5.3.1"
ASSIGNMENT = re.compile(r"^\s*([A-Za-z_][A-Za-z0-9_]*)\s*=\s*(.*?)\s*$")
JAVA_VERSION = re.compile(r'\bversion\s+"(\d+)(?:\.|"|-)')
JAVAC_VERSION = re.compile(r"^(?:javac\s+)?(\d+)(?:\.|\s|$)")
SEMVER = re.compile(r"v?(\d+)(?:\.(\d+))?(?:\.(\d+))?")


class ConfigError(ValueError):
    """A configuration error whose message never includes a value."""


@dataclass(frozen=True)
class Check:
    name: str
    ok: bool
    detail: str
    warning: bool = False


def _parse_value(value: str, line_number: int, name: str) -> str:
    if not value:
        return ""

    quote = value[0]
    if quote in ("'", '"'):
        closing_quote = value.find(quote, 1)
        trailing_text = value[closing_quote + 1 :].lstrip() if closing_quote >= 0 else ""
        if closing_quote < 0 or (trailing_text and not trailing_text.startswith("#")):
            raise ConfigError(f"invalid quoted value for {name} on line {line_number}")
        return value[1:closing_quote]

    comment_at = re.search(r"\s+#", value)
    if comment_at:
        value = value[: comment_at.start()].rstrip()
    return value


def parse_env_text(text: str) -> dict[str, str]:
    values: dict[str, str] = {}
    for line_number, raw_line in enumerate(text.splitlines(), start=1):
        stripped = raw_line.strip()
        if not stripped or stripped.startswith("#"):
            continue
        match = ASSIGNMENT.match(raw_line)
        if not match:
            raise ConfigError(f"invalid configuration syntax on line {line_number}")
        name, raw_value = match.groups()
        values[name] = _parse_value(raw_value, line_number, name)
    return values


def load_config(path: Path, process_env: dict[str, str] | None = None) -> dict[str, str]:
    values: dict[str, str] = {}
    if path.exists():
        try:
            values.update(parse_env_text(path.read_text(encoding="utf-8")))
        except UnicodeError as error:
            raise ConfigError("configuration file must use UTF-8") from error

    values.update(os.environ if process_env is None else process_env)
    return values


def missing_required(values: dict[str, str]) -> list[str]:
    return [name for name in REQUIRED_VARIABLES if not values.get(name, "").strip()]


def init_environment(root: Path = ROOT) -> tuple[bool, list[str]]:
    template_path = root / ".env.example"
    local_path = root / ".env.local"
    if not template_path.is_file():
        raise ConfigError(".env.example is missing")

    try:
        template_text = template_path.read_text(encoding="utf-8")
    except UnicodeError as error:
        raise ConfigError(".env.example must use UTF-8") from error
    template_values = parse_env_text(template_text)
    created = not local_path.exists()

    if created:
        local_path.write_text(template_text, encoding="utf-8", newline="\n")
        try:
            local_path.chmod(0o600)
        except OSError:
            pass
        added = list(template_values)
    else:
        try:
            local_text = local_path.read_bytes().decode("utf-8")
        except UnicodeError as error:
            raise ConfigError(".env.local must use UTF-8") from error
        existing_values = parse_env_text(local_text)
        added = [name for name in template_values if name not in existing_values]
        if added:
            newline = "\r\n" if "\r\n" in local_text else "\n"
            if local_text and not local_text.endswith(("\n", "\r")):
                local_text += newline
            new_lines = "".join(f"{name}={template_values[name]}{newline}" for name in added)
            local_path.write_bytes((local_text + new_lines).encode("utf-8"))

    for relative_path in LOCAL_DIRECTORIES:
        (root / relative_path).mkdir(parents=True, exist_ok=True)
    return created, added


def _run(command: list[str], timeout: float = 8) -> tuple[int, str]:
    resolved_command = list(command)
    executable = shutil.which(resolved_command[0])
    if executable:
        resolved_command[0] = executable
    try:
        result = subprocess.run(
            resolved_command,
            check=False,
            capture_output=True,
            text=True,
            timeout=timeout,
        )
    except (FileNotFoundError, PermissionError, subprocess.TimeoutExpired):
        return 1, ""
    output = (result.stdout or "") + "\n" + (result.stderr or "")
    return result.returncode, output.strip()


def _version_parts(match: re.Match[str]) -> tuple[int, int, int]:
    groups = list(match.groups()[:3])
    groups.extend([None] * (3 - len(groups)))
    return int(groups[0] or 0), int(groups[1] or 0), int(groups[2] or 0)


def _baseline_matches(match: re.Match[str], baseline: str) -> bool:
    expected = SEMVER.fullmatch(baseline)
    if expected is None:
        raise ValueError("invalid version baseline")
    return _version_parts(match) == _version_parts(expected)


def _version_check(
    name: str,
    command: list[str],
    pattern: re.Pattern[str],
    accepted: set[int],
    baseline: str | None = None,
) -> Check:
    code, output = _run(command)
    if code != 0:
        return Check(name, False, "missing or unavailable")
    match = pattern.search(output)
    if not match:
        return Check(name, False, "could not read version")
    version = match.group(0).strip()
    major = int(match.group(1))
    if major not in accepted:
        expectation = (
            f"project baseline {baseline}"
            if baseline
            else f"expected major {','.join(map(str, sorted(accepted)))}"
        )
        return Check(name, False, f"version {version}, {expectation}")
    if baseline and not _baseline_matches(match, baseline):
        return Check(name, True, f"{version}, project baseline {baseline}", warning=True)
    return Check(name, True, version)


def _python_check() -> Check:
    version_parts = (sys.version_info.major, sys.version_info.minor, sys.version_info.micro)
    version = ".".join(map(str, version_parts))
    if sys.version_info < (3, 10):
        return Check("Python", False, f"{version}, expected 3.10+")
    baseline_parts = tuple(map(int, PYTHON_BASELINE.split(".")))
    if version_parts != baseline_parts:
        return Check("Python", True, f"{version}, project baseline {PYTHON_BASELINE}", warning=True)
    return Check("Python", True, version)


def _java_check() -> Check:
    code, output = _run(["java", "-version"])
    if code != 0:
        return Check("Java", False, "missing or unavailable")
    match = JAVA_VERSION.search(output)
    if not match:
        return Check("Java", False, "could not read version")
    major = int(match.group(1))
    return Check("Java", major == 21, match.group(1) if major == 21 else f"{major}, expected 21")


def _javac_check() -> Check:
    code, output = _run(["javac", "-version"])
    if code != 0:
        return Check("javac", False, "missing or unavailable")
    match = JAVAC_VERSION.search(output)
    if not match:
        return Check("javac", False, "could not read version")
    major = int(match.group(1))
    return Check("javac", major == 21, match.group(1) if major == 21 else f"{major}, expected 21")


def _configured_ports(values: dict[str, str]) -> tuple[list[tuple[str, int]], list[str]]:
    ports = list(FIXED_APPLICATION_PORTS)
    invalid: list[str] = []

    db_port_text = values.get("SF_DB_PORT", str(DEFAULT_DB_PORT)).strip()
    try:
        db_port = int(db_port_text)
        if not 1 <= db_port <= 65535:
            raise ValueError
        ports.append(("PostgreSQL", db_port))
    except ValueError:
        invalid.append("SF_DB_PORT")

    search_url = values.get("SF_SEARCH_URL", f"http://127.0.0.1:{DEFAULT_SEARCH_PORT}").strip()
    try:
        parsed = urlparse(search_url)
        hostname = parsed.hostname
        if parsed.scheme not in ("http", "https") or not hostname:
            raise ValueError
        search_port = parsed.port or (443 if parsed.scheme == "https" else 80)
        if not 1 <= search_port <= 65535 or hostname not in ("localhost", "127.0.0.1", "::1"):
            raise ValueError
        ports.append(("Elasticsearch", search_port))
    except ValueError:
        invalid.append("SF_SEARCH_URL")

    db_host = values.get("SF_DB_HOST", "127.0.0.1").strip()
    if db_host not in ("localhost", "127.0.0.1", "::1"):
        invalid.append("SF_DB_HOST")
    return ports, invalid


def _port_conflicts(ports: list[tuple[str, int]]) -> list[tuple[int, list[str]]]:
    services_by_port: dict[int, list[str]] = {}
    for service, port in ports:
        services_by_port.setdefault(port, []).append(service)
    return [
        (port, services_by_port[port])
        for port in sorted(services_by_port)
        if len(services_by_port[port]) > 1
    ]


def port_available(port: int) -> bool:
    with socket.socket(socket.AF_INET, socket.SOCK_STREAM) as probe:
        try:
            probe.bind(("127.0.0.1", port))
        except OSError:
            return False
        return True


def collect_checks(root: Path = ROOT, process_env: dict[str, str] | None = None) -> list[Check]:
    checks = [
        _version_check("Git", ["git", "--version"], re.compile(r"git version (\d+)(?:\.\d+)*"), {2}),
        _python_check(),
        _java_check(),
        _javac_check(),
        _version_check("Node.js", ["node", "--version"], SEMVER, {24}, NODE_BASELINE),
        _version_check("npm", ["npm", "--version"], SEMVER, {11}, NPM_BASELINE),
        _version_check(
            "Docker Engine",
            ["docker", "version", "--format", "{{.Server.Version}}"],
            SEMVER,
            {29},
            DOCKER_ENGINE_BASELINE,
        ),
        _version_check(
            "Docker Compose",
            ["docker", "compose", "version", "--short"],
            SEMVER,
            {5},
            DOCKER_COMPOSE_BASELINE,
        ),
    ]

    try:
        values = load_config(root / ".env.local", process_env)
    except ConfigError as error:
        checks.append(Check("Configuration", False, str(error)))
        return checks

    missing = missing_required(values)
    if missing:
        detail = "missing " + ", ".join(missing)
        if not (root / ".env.local").exists():
            detail += "; run init to create .env.local from the template"
        checks.append(Check("Configuration", False, detail))
    else:
        checks.append(Check("Configuration", True, "required values are present"))

    ports, invalid_variables = _configured_ports(values)
    if invalid_variables:
        checks.append(Check("Configuration", False, "invalid " + ", ".join(sorted(set(invalid_variables)))))
    conflicts = _port_conflicts(ports)
    conflicting_ports = {port for port, _ in conflicts}
    for port, services in conflicts:
        checks.append(
            Check(
                "Port configuration",
                False,
                f"port {port} is shared by {', '.join(services)}",
            )
        )
    for port in sorted({port for _, port in ports if port not in conflicting_ports}):
        available = port_available(port)
        checks.append(Check(f"Port {port}", available, "available" if available else "already in use"))
    return checks


def doctor(root: Path = ROOT, process_env: dict[str, str] | None = None) -> int:
    checks = collect_checks(root, process_env)
    for check in checks:
        status = "FAIL" if not check.ok else "WARN" if check.warning else "OK"
        print(f"[{status}] {check.name}: {check.detail}")
    return 0 if all(check.ok for check in checks) else 1


def project_python(root: Path) -> Path:
    return root / ".local/venv" / ("Scripts/python.exe" if os.name == "nt" else "bin/python")


def install_dependencies(root: Path) -> None:
    # 依赖安装脚本无需读取数据库、对象存储或登录配置。
    env = {name: value for name, value in os.environ.items()
           if not name.upper().startswith(("SF_", "SPRING_", "FLYWAY_", "PG"))}
    python = project_python(root)
    if not python.is_file():
        subprocess.run([sys.executable, "-m", "venv", root / ".local/venv"], env=env, check=True)
    subprocess.run([python, "-m", "pip", "install", "--disable-pip-version-check",
                    "-r", root / "docs/构件设计/接口设计/requirements.txt",
                    "-r", root / "scripts/data/requirements.txt"], cwd=root, env=env, check=True)
    npm = shutil.which("npm.cmd" if os.name == "nt" else "npm")
    if not npm:
        raise ConfigError("npm is required")
    subprocess.run([npm, "ci", "--engine-strict", "--no-audit", "--no-fund"],
                   cwd=root / "frontend", env=env, check=True)
    backend = root / "backend"
    wrapper = backend / ("mvnw.cmd" if os.name == "nt" else "mvnw")
    subprocess.run([str(wrapper), "-B", "-ntp", "-DskipTests", "test-compile"],
                   cwd=backend, env=env, check=True)


def main(argv: list[str] | None = None) -> int:
    parser = argparse.ArgumentParser(description="Manage the local ScholarFlow environment.")
    parser.add_argument("command", choices=("doctor", "init", "search-init", "migrate", "seed",
                                         "up", "web", "worker", "frontend", "start", "logs", "stop", "reset", "check", "test"))
    parser.add_argument("test_kind", nargs="?", choices=("unit", "integration", "e2e", "all", "performance"))
    parser.add_argument("--config-only", action="store_true", help="init: skip dependency installation")
    args = sys.argv[1:] if argv is None else argv
    if args[:1] == ["seed"]:
        python = project_python(ROOT)
        return subprocess.call([python if python.is_file() else sys.executable,
                                ROOT / "scripts/data/seed.py", *args[1:]])
    arguments = parser.parse_args(args)
    if arguments.command == "test" and not arguments.test_kind:
        parser.error("test requires unit, integration, e2e, all or performance")
    if arguments.command != "test" and arguments.test_kind:
        parser.error("test kind is only valid with test")
    if arguments.config_only and arguments.command != "init":
        parser.error("--config-only is only valid with init")

    try:
        if arguments.command in ("check", "test"):
            if arguments.command == "test" and arguments.test_kind == "performance":
                python = project_python(ROOT)
                if python.is_file():
                    return subprocess.call([python, ROOT / "scripts/performance.py"])
                from performance import run
                return run()
            from test_entry import run
            return run(arguments.command, arguments.test_kind)
        if arguments.command == "init":
            created, added = init_environment()
            if created:
                print("Created .env.local from .env.example.")
            elif added:
                print("Added missing configuration names to .env.local.")
            else:
                print("Kept existing .env.local unchanged.")
            print(f"Prepared {len(LOCAL_DIRECTORIES)} local data and log directories.")
            if not arguments.config_only:
                install_dependencies(ROOT)
            missing = missing_required(load_config(LOCAL_ENV_PATH))
            if missing:
                print("Configure required variables: " + ", ".join(missing))
            return 0
        if arguments.command == "migrate":
            from migrate import migrate

            try:
                migrate(load_config(LOCAL_ENV_PATH))
            except (ValueError, subprocess.CalledProcessError) as error:
                print(f"[FAIL] Migration: {error}", file=sys.stderr)
                return 1
            print("Database migrations and permissions verified.")
            return 0
        if arguments.command == "search-init":
            from local_search import LocalSearch, SearchError

            try:
                LocalSearch(load_config(LOCAL_ENV_PATH).get("SF_SEARCH_URL", "")).prepare()
            except SearchError as error:
                print(f"[FAIL] Search: {error}", file=sys.stderr)
                return 1
            print("Local search indices and aliases are ready.")
            return 0
        if arguments.command == "doctor":
            return doctor()
        from dev_runtime import manage
        manage(arguments.command, load_config(LOCAL_ENV_PATH))
        return 0
    except (ConfigError, ValueError) as error:
        print(f"[FAIL] {error}", file=sys.stderr)
        return 1
    except (OSError, subprocess.SubprocessError) as error:
        print(f"[FAIL] {arguments.command}: {type(error).__name__}", file=sys.stderr)
        return 1


if __name__ == "__main__":
    raise SystemExit(main())
