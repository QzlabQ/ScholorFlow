"""本地应用管理。每项服务由独立进程看管，停止时只操作自己启动的子进程。"""

from __future__ import annotations

from collections import deque
from contextlib import contextmanager
from datetime import datetime
import json
import os
from pathlib import Path
import re
import subprocess
import sys
from threading import Thread
import time

from dev_env import LOCAL_ENV_PATH, ROOT, load_config, missing_required, port_available, project_python
from migrate import WRAPPER, connection_env, migrate, psql

PROJECT = "scholarflow-local"
COMPOSE = ROOT / "deploy/local/compose.yaml"
LOCAL = ROOT / ".local"
RUN = LOCAL / "run"
SERVICES = ("web", "worker", "frontend")
PORTS = {"web": 8080, "frontend": 5173}
VOLUMES = ("postgres-data", "postgres-admin", "search-data")


def check_local(values: dict[str, str]) -> None:
    missing = missing_required(values)
    if missing:
        raise ValueError("请配置 " + ", ".join(missing))
    connection_env(values)
    expected = {
        "SF_DB_NAME": "scholarflow", "SF_DB_MIGRATION_USER": "sf_migration",
        "SF_DB_WEB_USER": "sf_web", "SF_DB_WORKER_USER": "sf_worker",
        "SF_NOTIFICATION_MODE": "mock", "SF_STORAGE_TYPE": "local",
    }
    for name, value in expected.items():
        if values.get(name) != value:
            raise ValueError("本地环境设置不符，请检查 " + name)
    for name in ("SPRING_PROFILES_ACTIVE", "SF_ENV"):
        if values.get(name, "local") != "local":
            raise ValueError("请使用本地环境，检查 " + name)
    if values.get("SF_SEARCH_URL", "").removesuffix("/") not in (
            "http://127.0.0.1:19200", "http://localhost:19200"):
        raise ValueError("请检查 SF_SEARCH_URL 的本机地址和端口")
    if (ROOT / values["SF_STORAGE_ROOT"]).resolve() != LOCAL / "storage":
        raise ValueError("请检查 SF_STORAGE_ROOT 的本机目录")
    if values["SF_COLLECTION_ENABLED"] not in ("true", "false"):
        raise ValueError("请检查 SF_COLLECTION_ENABLED")


def command(args, *, cwd=ROOT, env=None, timeout=600) -> str:
    result = subprocess.run(args, cwd=cwd, env=env, capture_output=True, timeout=timeout,
                            encoding="utf-8", errors="replace")
    if result.returncode:
        # Compose 和 Maven 的原始异常可能包含带凭据的连接信息。
        raise ValueError(f"{Path(args[0]).name} 执行失败，请检查本地工具和服务状态")
    return result.stdout.strip()


def docker_env(values):
    env = {k: v for k, v in os.environ.items() if not k.upper().startswith(("COMPOSE_", "SF_"))}
    env.update({k: v for k, v in values.items() if k.startswith("SF_DB_")})
    return env


def check_docker(values):
    if any(values.get(k) for k in ("DOCKER_HOST", "DOCKER_CONTEXT", "DOCKER_TLS_VERIFY", "DOCKER_CERT_PATH")):
        raise ValueError("请取消 Docker 连接覆盖变量，使用本机 Docker")
    env = docker_env(values)
    endpoint = command(["docker", "context", "inspect", "--format", "{{.Endpoints.docker.Host}}"], env=env)
    if not endpoint.startswith(("unix:///", "npipe:////./pipe/")):
        raise ValueError("无法确认 Docker 引擎位于本机")
    # 同一个 Docker 上可能还有另一个检出目录。项目名称相同并不代表容器归本目录管理。
    ids = command(["docker", "ps", "-aq", "--filter",
                   f"label=com.docker.compose.project={PROJECT}"], env=env).split()
    if ids:
        for container in json.loads(command(["docker", "inspect", *ids], env=env)):
            labels = container["Config"]["Labels"]
            config = labels.get("com.docker.compose.project.config_files", "")
            if (Path(config).resolve() != COMPOSE.resolve()
                    or labels.get("com.docker.compose.service") not in ("postgres", "search")):
                raise ValueError("本机已有其他目录的同名 Compose 项目")
    return ids


def compose(values, *args):
    return command(["docker", "compose", "--project-name", PROJECT, "--env-file",
                    str(LOCAL_ENV_PATH), "-f", str(COMPOSE), *args], env=docker_env(values))


def up(values):
    check_docker(values)
    compose(values, "up", "-d", "--wait", "--wait-timeout", "210")
    print("本地 PostgreSQL 和 Elasticsearch 已通过健康检查。")


def seed_if_empty(values):
    # 初次启动才装入默认样本，避免覆盖手工添加的账号和正式资料。
    empty = psql(connection_env(values), """
        SELECT NOT EXISTS(SELECT FROM scholar.user_account)
           AND NOT EXISTS(SELECT FROM scholar.achievement)
           AND NOT EXISTS(SELECT FROM scholar.data_source)
           AND NOT EXISTS(SELECT FROM scholar.scholar)
           AND NOT EXISTS(SELECT FROM scholar.institution)
           AND NOT EXISTS(SELECT FROM scholar.audit_log);
    """)
    if empty == "f":
        print("已保留本机已有资料。")
        return
    if empty != "t":
        raise ValueError("无法确认数据库是否为空")
    python = project_python(ROOT)
    if not python.exists():
        raise ValueError("请先运行 init 安装样本导入依赖")
    # 样本导入不访问外部来源，真正的 worker 仍沿用个人配置。
    subprocess.run([python, ROOT / "scripts/data/seed.py", "development"], cwd=ROOT,
                   env=dict(os.environ, SF_COLLECTION_ENABLED="false"), check=True)


def service_env(name, values):
    env = {k: v for k, v in os.environ.items() if not k.upper().startswith(
        ("SF_", "SPRING_", "SERVER_", "VITE_", "PG", "FLYWAY_"))}
    if name == "frontend":
        return env
    role = name.upper()
    keys = ["SF_DB_HOST", "SF_DB_PORT", "SF_DB_NAME", "SF_DB_SCHEMA",
            f"SF_DB_{role}_USER", f"SF_DB_{role}_PASSWORD",
            "SF_STORAGE_TYPE", "SF_STORAGE_ROOT", "SF_SEARCH_URL",
            "SF_SEARCH_USERNAME", "SF_SEARCH_PASSWORD"]
    if name == "web":
        keys.append("SF_REQUEST_HMAC_KEY")
    else:
        keys.extend(["SF_COLLECTION_ENABLED", "SF_COLLECTION_MAX_CONCURRENCY",
                     "SF_OPENALEX_API_KEY", "SF_NOTIFICATION_MODE", "SF_INDEX_SYNC_ENABLED"])
    env.update({k: values[k] for k in keys if k in values})
    env["SPRING_PROFILES_ACTIVE"] = "local"
    return env


def build(names):
    modules = ["scholar-" + name for name in names if name != "frontend"]
    if modules:
        print("正在构建 " + ", ".join(modules), flush=True)
        command([str(WRAPPER), "-B", "-ntp", "-pl", ",".join(modules), "-am",
                 "-DskipTests", "package"], cwd=ROOT / "backend", env=service_env("frontend", {}))


def executable(name):
    if name == "frontend":
        vite = ROOT / "frontend/node_modules/vite/bin/vite.js"
        if not vite.is_file():
            raise ValueError("请先运行 init 安装前端依赖")
        args = ["node", str(vite)]
        cert = LOCAL / "https/localhost.pem"
        key = LOCAL / "https/localhost-key.pem"
        if cert.is_file() != key.is_file():
            raise ValueError("请同时准备 localhost.pem 和 localhost-key.pem")
        if cert.is_file():
            args.extend(["--mode", "https"])
        return args, ROOT / "frontend"
    target = ROOT / "backend" / ("scholar-" + name) / "target"
    jars = list(target.glob(f"scholar-{name}-*.jar"))
    if len(jars) != 1:
        raise ValueError("未找到唯一的应用包，请检查构建结果")
    return ["java", "-jar", str(jars[0])], ROOT


@contextmanager
def service_lock(name):
    """操作系统在进程退出时释放锁。旧的状态文件不会让 stop 误杀复用同一 PID 的程序。"""
    RUN.mkdir(parents=True, exist_ok=True)
    with (RUN / f"{name}.lock").open("a+b") as file:
        file.seek(0)
        try:
            if os.name == "nt":
                import msvcrt
                msvcrt.locking(file.fileno(), msvcrt.LK_NBLCK, 1)
            else:
                import fcntl
                fcntl.flock(file, fcntl.LOCK_EX | fcntl.LOCK_NB)
        except (BlockingIOError, PermissionError):
            yield False
        else:
            yield True


def running(name):
    with service_lock(name) as free:
        return not free


def log_path(name):
    return LOCAL / "logs" / name / "local.log"


def recent_events(name):
    # 旧版本或其他工具可能在同名文件中写过原始输出，只展示本脚本定义的事件。
    event = re.compile(
        rf"\d{{4}}-\d{{2}}-\d{{2}}T\d{{2}}:\d{{2}}:\d{{2}} {name} "
        r"(?:starting|ready|warning|error|stopped|exited -?\d{1,10})"
    )
    path = log_path(name)
    if not path.is_file() or path.is_symlink():
        return []
    with path.open(encoding="utf-8", errors="replace") as log:
        return deque((line.strip() for line in log if event.fullmatch(line.strip())), maxlen=30)


def run_service(name):
    with service_lock(name) as acquired:
        if not acquired:
            return 1
        ready = RUN / f"{name}.ready"
        stop = RUN / f"{name}.stop"
        ready.unlink(missing_ok=True)
        path = log_path(name)
        path.parent.mkdir(parents=True, exist_ok=True)
        values = load_config(LOCAL_ENV_PATH)
        check_local(values)
        args, cwd = executable(name)

        # 日志只保留已知事件。原始进程输出可能携带请求参数或异常上下文。
        with path.open("a", encoding="utf-8") as log:
            def event(message):
                print(datetime.now().isoformat(timespec="seconds"), name, message, file=log, flush=True)

            event("starting")
            child = subprocess.Popen(args, cwd=cwd, env=service_env(name, values),
                                     stdin=subprocess.DEVNULL, stdout=subprocess.PIPE,
                                     stderr=subprocess.STDOUT, encoding="utf-8", errors="replace",
                                     creationflags=getattr(subprocess, "CREATE_NO_WINDOW", 0))

            def observe():
                for line in child.stdout:
                    if (name == "frontend" and "ready in" in line
                            or name == "web" and "Started WebApplication " in line
                            or name == "worker" and "Started WorkerApplication " in line):
                        event("ready")
                        ready.touch()
                    elif "ERROR" in line or "APPLICATION FAILED" in line:
                        event("error")
                    elif "WARN" in line:
                        event("warning")

            reader = Thread(target=observe, daemon=True)
            reader.start()
            try:
                while child.poll() is None and not stop.exists():
                    time.sleep(0.3)
            finally:
                if child.poll() is None:
                    child.terminate()
                    try:
                        child.wait(timeout=15)
                    except subprocess.TimeoutExpired:
                        child.kill()
                        child.wait()
                reader.join(timeout=3)
                ready.unlink(missing_ok=True)
                event("stopped" if stop.exists() else f"exited {child.returncode}")
    return 0


def stop_service(name):
    if not running(name):
        return
    (RUN / f"{name}.stop").touch()
    deadline = time.monotonic() + 30
    while running(name):
        if time.monotonic() >= deadline:
            raise ValueError(f"{name} 未能停止，请检查本地进程")
        time.sleep(0.3)


def launch(name):
    if running(name):
        raise ValueError(f"{name} 已在运行")
    if name in PORTS and not port_available(PORTS[name]):
        raise ValueError(f"{name} 端口已占用")
    args, _ = executable(name)
    ready = RUN / f"{name}.ready"
    ready.unlink(missing_ok=True)
    stop = RUN / f"{name}.stop"
    stop.unlink(missing_ok=True)
    child = subprocess.Popen([sys.executable, str(Path(__file__).resolve()), name],
                             cwd=ROOT, stdin=subprocess.DEVNULL,
                             stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL,
                             start_new_session=os.name != "nt",
                             creationflags=getattr(subprocess, "CREATE_NO_WINDOW", 0))
    deadline = time.monotonic() + 180
    try:
        while child.poll() is None:
            if ready.exists():
                print(f"{name} 已启动", flush=True)
                if name == "frontend":
                    print("https://localhost:5173/" if "https" in args else
                          "http://127.0.0.1:5173/ 仅供页面预览，联调请配置本地 HTTPS 证书。")
                return
            if time.monotonic() >= deadline:
                stop_service(name)
                break
            time.sleep(0.4)
    except KeyboardInterrupt:
        stop.touch()
        raise
    raise ValueError(f"{name} 启动失败，请检查配置和 logs")


def start_apps(names):
    pending = [name for name in names if not running(name)]
    build(pending)
    started = []
    try:
        for name in pending:
            launch(name)
            started.append(name)
    except (Exception, KeyboardInterrupt):
        for name in reversed(started):
            stop_service(name)
        raise
    if not pending:
        print("所选服务已经启动。")


def reset_targets(values):
    check_local(values)
    if (values["SF_DB_PORT"] != "15432" or values.get("SF_SEARCH_USERNAME")
            or values.get("SF_SEARCH_PASSWORD")
            or any(v and k.upper().startswith(("PG", "FLYWAY_", "SPRING_DATASOURCE_", "SF_OBS_"))
                   for k, v in values.items())):
        raise ValueError("无法确认重置目标为默认本地服务")
    ids = check_docker(values)
    if len(ids) != 2:
        raise ValueError("请先准备当前目录的两个本地容器以确认归属")
    env = docker_env(values)
    volumes = [PROJECT + "_" + name for name in VOLUMES]
    # 再核实实际挂载的卷和端口，避免将另一个环境挂载到本机端口后误清其数据。
    containers = json.loads(command(["docker", "inspect", *ids], env=env))
    expected = {"postgres": ("5432/tcp", "15432", set(volumes[:2])),
                "search": ("9200/tcp", "19200", {volumes[2]})}
    for container in containers:
        service = container["Config"]["Labels"]["com.docker.compose.service"]
        if service not in expected:
            raise ValueError("本机容器与项目不符")
        port, host, names = expected.pop(service)
        bindings = container["HostConfig"]["PortBindings"].get(port)
        mounts = {m["Name"] for m in container["Mounts"] if m["Type"] == "volume"}
        if bindings != [{"HostIp": "127.0.0.1", "HostPort": host}] or mounts != names:
            raise ValueError("本机端口或挂载卷与默认配置不符")
    if expected:
        raise ValueError("本地容器不完整")
    info = json.loads(command(["docker", "volume", "inspect", *volumes], env=env))
    if {v["Name"] for v in info} != set(volumes):
        raise ValueError("本地数据卷不完整")
    for volume in info:
        labels = volume.get("Labels") or {}
        if (labels.get("com.docker.compose.project") != PROJECT
                or PROJECT + "_" + labels.get("com.docker.compose.volume", "") != volume["Name"]
                or volume.get("Driver") != "local" or volume.get("Options")):
            raise ValueError("发现其他项目或外部存储的数据卷")
    return {v["Name"]: v["CreatedAt"] for v in info}


def reset(values):
    targets = reset_targets(values)
    print("将重建本机 scholarflow 库、Elasticsearch 索引和以下数据卷。原数据将丢失。")
    for name in targets:
        print("  " + name)
    if not sys.stdin.isatty() or input("请输入 RESET scholarflow-local 确认：") != "RESET scholarflow-local":
        raise ValueError("已取消重置")
    if reset_targets(load_config(LOCAL_ENV_PATH)) != targets:
        raise ValueError("环境已变化，已取消重置")
    for name in reversed(SERVICES):
        stop_service(name)
    compose(values, "down", "--volumes")
    up(values)
    migrate(values)
    seed_if_empty(values)


def manage(action, values):
    if action == "logs":
        for name in SERVICES:
            print(name, "running" if running(name) else "stopped")
            for line in recent_events(name):
                print(line)
        return
    if action == "reset":
        reset(values)
        return
    if action == "stop":
        for name in reversed(SERVICES):
            stop_service(name)
        check_local(values)
        if check_docker(values):
            compose(values, "stop")
        print("本地服务已停止，数据卷和个人配置已保留。")
        return
    check_local(values)
    if action in ("up", "start"):
        up(values)
        if action == "start":
            migrate(values)
            seed_if_empty(values)
            start_apps(SERVICES)
    elif action in SERVICES:
        start_apps([action])
    else:
        raise ValueError("未知的本地命令")


if __name__ == "__main__":
    if len(sys.argv) != 2 or sys.argv[1] not in SERVICES:
        sys.exit(2)
    sys.exit(run_service(sys.argv[1]))
