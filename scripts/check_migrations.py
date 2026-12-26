"""DEV-05 真实迁移验证。只使用本次 initdb 创建的临时实例。"""

import difflib
import os
import secrets
import socket
import subprocess
import sys
import tempfile
import time
from contextlib import contextmanager
from pathlib import Path

from psycopg2.extensions import make_dsn

from migrate import BACKEND, ROOT, connection_env, flyway, migrate, psql

DESIGN = ROOT / "docs/构件设计/数据库设计"


@contextmanager
def cluster(folder: Path):
    with socket.socket() as sock:
        sock.bind(("127.0.0.1", 0))
        port = str(sock.getsockname()[1])
    settings = dict(
        SF_DB_HOST="127.0.0.1", SF_DB_PORT=port, SF_DB_NAME="sf_template", SF_DB_SCHEMA="scholar"
    )
    for role in ("WEB", "WORKER", "MIGRATION"):
        settings[f"SF_DB_{role}_USER"] = f"sf_{role.lower()}_test"
        settings[f"SF_DB_{role}_PASSWORD"] = secrets.token_hex(24)
    admin = dict(
        connection_env(settings),
        **settings,
        PGDATABASE="postgres",
        PGUSER="sf_bootstrap",
        PGPASSWORD=secrets.token_hex(24),
    )
    data = str(folder / "data")
    password_file = folder / "password"
    password_file.write_text(admin["PGPASSWORD"] + "\n", encoding="ascii")
    subprocess.run(
        [
            "initdb",
            "-D",
            data,
            "-U",
            admin["PGUSER"],
            "--no-locale",
            "-E",
            "UTF8",
            "--auth=scram-sha-256",
            f"--pwfile={password_file}",
        ],
        env=admin,
        stdout=subprocess.DEVNULL,
        check=True,
    )
    password_file.unlink()
    ctl = ["pg_ctl", "-D", data, "-w"]
    subprocess.run(
        [
            *ctl,
            "start",
            "-l",
            str(folder / "server.log"),
            "-o",
            f"-h 127.0.0.1 -p {port} -k . -c timezone=UTC",
        ],
        env=admin,
        check=True,
    )
    try:
        psql(admin, "CREATE DATABASE sf_template;")
        psql(
            dict(admin, PGDATABASE="sf_template"),
            (ROOT / "deploy/local/roles.sql").read_text(encoding="utf-8"),
        )
        # CREATE DATABASE 不复制数据库本身的授权。
        for name in ("design_test", "fresh_test", "upgrade_test", "concurrency_test"):
            psql(
                admin,
                f"""
                CREATE DATABASE {name} TEMPLATE sf_template;
                REVOKE ALL ON DATABASE {name} FROM PUBLIC;
                GRANT CONNECT ON DATABASE {name} TO sf_migration_test, sf_web_test, sf_worker_test;
                GRANT CREATE, TEMPORARY ON DATABASE {name} TO sf_migration_test;
            """,
            )
        yield settings
    finally:
        subprocess.run([*ctl, "stop", "-m", "fast"], env=admin, check=True)


def schema(env: dict[str, str]) -> list[str]:
    dump = subprocess.check_output(
        ["pg_dump", "-w", "--schema-only", "--schema=scholar"],
        env=env,
        encoding="utf-8",
    )
    # pg_dump 为每次导出随机生成一对 psql 限制命令。
    return [line for line in dump.splitlines() if not line.startswith(("\\restrict ", "\\unrestrict "))]


def compare(expected: list[str], env: dict[str, str]) -> None:
    actual = schema(env)
    if actual != expected:
        diff = difflib.unified_diff(expected, actual, n=2)
        raise AssertionError("\n".join(list(diff)[:60]))


def history(env: dict[str, str]) -> str:
    return psql(
        env,
        """
        SELECT version, checksum, installed_by, installed_on, success
        FROM public.flyway_schema_history ORDER BY installed_rank;
    """,
    )


def check_installed_scripts(env: dict[str, str]) -> None:
    # 迁移分支可以预留版本号。按实际脚本核对执行顺序，避免用最大版本号推断迁移数量。
    files = (BACKEND / "db/migration").glob("V*__*.sql")
    expected = [path.name for path in sorted(files, key=lambda p: int(p.name[1:].split("__")[0]))]
    installed = psql(
        env,
        """
        SELECT script FROM public.flyway_schema_history
        WHERE installed_by=current_user AND success ORDER BY installed_rank;
    """,
    ).splitlines()
    assert installed == expected, (installed, expected)


def restart_applications(folder: Path, settings: dict[str, str], search_port: int) -> None:
    # 两个进程仅接收各自的业务账号。工作目录与本地配置、日志、附件目录隔离。
    common = {
        k: v
        for k, v in os.environ.items()
        if not k.upper().startswith(("SF_", "PG", "FLYWAY_", "SPRING_"))
    }
    for key in ("SF_DB_HOST", "SF_DB_PORT", "SF_DB_NAME", "SF_DB_SCHEMA"):
        common[key] = settings[key]
    common["SF_SEARCH_URL"] = f"http://127.0.0.1:{search_port}"
    common["SF_STORAGE_ROOT"] = str(folder / "storage")
    for app in ("web", "worker"):
        module = f"scholar-{app}"
        jars = list((BACKEND / module / "target").glob(f"{module}-[0-9]*.jar"))
        if len(jars) != 1:
            raise RuntimeError(f"Expected one {module} JAR. Run Maven clean package first.")
        jar = jars[0]
        env = common.copy()
        for field in ("USER", "PASSWORD"):
            key = f"SF_DB_{app.upper()}_{field}"
            env[key] = settings[key]
        if app == "web":
            env["SF_REQUEST_HMAC_KEY"] = secrets.token_hex(32)
        log = folder / f"{app}.log"
        for _ in range(2):
            with log.open("wb") as output:
                process = subprocess.Popen(
                    ["java", "-jar", str(jar), "--spring.profiles.active=local", "--server.port=0"],
                    cwd=folder,
                    env=env,
                    stdout=output,
                    stderr=subprocess.STDOUT,
                )
                try:
                    deadline = time.monotonic() + 45
                    marker = f"Started {app.title()}Application".encode()
                    while marker not in log.read_bytes():
                        if process.poll() is not None or time.monotonic() >= deadline:
                            raise AssertionError(f"{module} failed to start with its restricted role")
                        time.sleep(0.2)
                finally:
                    if process.poll() is None:
                        process.terminate()
                    process.wait(timeout=15)
        print("PASS: repeated startup", module)


def check_upgrade(folder: Path, settings: dict[str, str], expected: list[str]) -> None:
    env = connection_env(settings)
    flyway(env, "4")
    previous = history(env)
    assert len(previous.splitlines()) == 4
    psql(
        env,
        """
        SET search_path=scholar,pg_catalog;
        INSERT INTO user_account(login_name,credential_ref) VALUES ('alpha','shared'),('beta','shared');
        INSERT INTO access_session(account_id, token_digest, expires_at)
            SELECT id, repeat('a',64), now()+interval '1 day' FROM user_account WHERE login_name='alpha';
        INSERT INTO institution(name) VALUES ('示例研究院');
    """,
    )
    snapshot = """
        SELECT id,login_name,roles,enabled FROM scholar.user_account ORDER BY id;
        SELECT id,name,version FROM scholar.institution;
    """
    before = psql(env, snapshot)
    assert psql(env, "SELECT count(*) FROM scholar.valid_session") == "1"
    try:
        flyway(env)
    except ValueError as error:
        assert str(error) == "V005: invalid or duplicate credential_ref", error
        assert history(env) == previous and psql(env, snapshot) == before
        assert psql(env, "SELECT count(*) FROM scholar.valid_session") == "1"
        assert psql(env, "SELECT to_regclass('scholar.account_credential') IS NULL") == "t"
    else:
        raise AssertionError("V005 accepted duplicate credential references")

    psql(env, "UPDATE scholar.user_account SET credential_ref=id::text")
    flyway(env, "5")
    versions = "SELECT namespace,version FROM scholar.cache_epoch ORDER BY namespace"
    before_epoch = psql(env, versions)
    flyway(env, "6")
    assert psql(env, versions) == before_epoch
    timestamps = "SELECT namespace,updated_at FROM scholar.cache_epoch ORDER BY namespace"
    after_epoch = psql(env, timestamps)
    assert psql(env, "SELECT count(updated_at) FROM scholar.cache_epoch") == "2"
    psql(env, """
        SET search_path=scholar,pg_catalog;
        WITH s AS (INSERT INTO data_source(source_name,endpoint,license_note)
                   VALUES ('fixture','https://example.invalid','test') RETURNING id)
        INSERT INTO source_record(source_id,source_record_id,source_url,collected_at,last_seen_at,
                                  license_note,raw_ref,digest)
        SELECT id,'legacy','https://example.invalid',now(),now(),'test','old',repeat('1',64) FROM s;
    """)
    migrate(settings)
    assert psql(env, "SELECT raw_ref FROM scholar.source_record WHERE match_input IS NULL") == "old"
    assert psql(env, timestamps) == after_epoch
    assert psql(env, snapshot) == before
    account_state = """
        SELECT count(*) FROM scholar.valid_session;
        SELECT count(*) FROM scholar.access_session WHERE revoked_at IS NOT NULL;
        SELECT count(*) FROM scholar.user_account u LEFT JOIN scholar.account_credential c
            ON u.id=c.account_id WHERE c.account_id IS NULL;
    """
    assert psql(env, account_state) == "0\n1\n2"
    compare(expected, env)
    current = history(env)
    assert current.startswith(previous + "\n")
    check_installed_scripts(env)
    psql(
        env,
        """
        -- 仅验证核实后写入独立凭据的数据库约束，占位串不能用于登录。
        INSERT INTO scholar.account_credential(account_id, credential_ref, password_hash)
            SELECT id, credential_ref, '$argon2id$fixture' FROM scholar.user_account WHERE login_name='alpha';
        INSERT INTO scholar.access_session(account_id, token_digest, expires_at)
            SELECT id, repeat('b',64), now()+interval '1 day'
            FROM scholar.user_account WHERE login_name='alpha';
    """,
    )
    migrate(settings)
    # 迁移验证无需检索服务。占用随机端口，避免重启时访问本机开发索引。
    with socket.socket() as reserved:
        reserved.bind(("127.0.0.1", 0))
        restart_applications(folder, settings, reserved.getsockname()[1])
    assert psql(env, "SELECT count(*) FROM scholar.valid_session") == "1"
    assert history(env) == current and psql(env, snapshot) == before
    assert psql(env, timestamps) == after_epoch
    compare(expected, env)
    print(
        "PASS: rejected unsafe upgrade, preserved data, revoked sessions, no fabricated credentials, repeat migration"
    )


def run(folder: Path, settings: dict[str, str]) -> None:
    manual = dict(settings, SF_DB_NAME="design_test")
    design = connection_env(manual)
    for path in sorted((DESIGN / "sql").glob("*.sql")):
        psql(design, path.read_text(encoding="utf-8"))
    psql(design, (BACKEND / "db/permissions.sql").read_text(encoding="utf-8"))
    expected = schema(design)
    try:
        migrate(manual)
    except ValueError as error:
        assert "migration history" in str(error), error
        assert psql(design, "SELECT to_regclass('public.flyway_schema_history') IS NULL") == "t"
        compare(expected, design)
    else:
        raise AssertionError("Existing schema without Flyway history was accepted")
    print("PASS: refused to take over a manual installation")
    fresh = dict(settings, SF_DB_NAME="fresh_test")
    env = connection_env(fresh)
    # 从共享命令入口执行，所有连接参数均指向本次创建的临时库。
    subprocess.run(
        [sys.executable, str(ROOT / "scripts/dev_env.py"), "migrate"],
        env=dict(os.environ, **fresh),
        check=True,
    )
    compare(expected, env)
    check_installed_scripts(env)
    for role, can_read in (("WEB", "t"), ("WORKER", "f")):
        client = dict(
            env, PGUSER=settings[f"SF_DB_{role}_USER"], PGPASSWORD=settings[f"SF_DB_{role}_PASSWORD"]
        )
        privileges = """
            SELECT has_table_privilege('scholar.account_credential','SELECT'),
                   has_table_privilege('public.flyway_schema_history','UPDATE'),
                   has_schema_privilege('scholar','CREATE');
        """
        assert psql(client, privileges) == f"{can_read}|f|f"
    print("PASS: fresh migration matches design including grants and functions")
    for name in ("test.sql", "contract.sql", "accounts.sql", "index_check.sql"):
        sql = (DESIGN / "tests" / name).read_text(encoding="utf-8")
        psql(env, sql)
        if name == "test.sql":
            psql(design, sql)
        print("PASS:", name)
    check_upgrade(folder, dict(settings, SF_DB_NAME="upgrade_test"), expected)
    lab = dict(settings, SF_DB_NAME="concurrency_test")
    migrate(lab)
    dsn = make_dsn(
        host="127.0.0.1",
        port=lab["SF_DB_PORT"],
        dbname=lab["SF_DB_NAME"],
        user=lab["SF_DB_MIGRATION_USER"],
    )
    subprocess.run(
        [sys.executable, str(DESIGN / "tests/concurrency.py")],
        check=True,
        env=dict(connection_env(lab), SF_TEST_DSN=dsn, SF_EMPTY_LAB="yes"),
    )


if __name__ == "__main__":
    if not __debug__:
        raise SystemExit("Run without python -O to enable assertions")
    with tempfile.TemporaryDirectory(prefix="sf_migration_") as directory:
        path = Path(directory)
        with cluster(path) as config:
            run(path, config)
