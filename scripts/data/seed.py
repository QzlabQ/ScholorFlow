"""只在本机导入一套已核对的模拟资料，默认 development。"""

import argparse
from hashlib import sha256
import json
import os
from pathlib import Path
import subprocess
import sys
import tempfile
from uuid import UUID, uuid4

sys.path.insert(0, str(Path(__file__).resolve().parents[1]))
from dev_env import LOCAL_ENV_PATH, ROOT, load_config
from local_search import LocalSearch, SearchError
from migrate import connection_env

try:
    import psycopg
    from psycopg.types.json import Jsonb
    from catalog import Row, SIZES, raw_bytes
    from generate import ROOT as FIXTURES, counts, render
    from validate import validate_data
    import seed_db
    from seed_index import IndexNotReady, synchronize
except ImportError:
    sys.exit("请先在独立环境运行 python -m pip install -r scripts/data/requirements.txt")


class SeedError(RuntimeError):
    """只向终端返回可公开的错误摘要。"""


def snapshot(name: str, root: Path) -> tuple[Row, str]:
    # 大文件允许缺省。已有文件、场景和清单必须与固定版本逐字节一致。
    files = render(name)
    key = f"{name}/data.json"
    for relative, expected in files.items():
        path = root / relative
        if name != "minimal" and relative == key and not os.path.lexists(path):
            continue
        if path.is_symlink() or not path.is_file() or path.read_bytes() != expected:
            raise SeedError(f"样本缺失或与清单不符，停止导入 {relative}")
    data = json.loads(files[key])
    validate_data(name, data)
    return data, sha256(files[key]).hexdigest()


def target(values: dict[str, str], root: Path, *, performance: bool = False) -> tuple[dict[str, str], Path, LocalSearch]:
    env = connection_env(values)
    database = "scholarflow_test" if performance else "scholarflow"
    migration_user = "sf_migration_test" if performance else "sf_migration"
    port = "25432" if performance else values["SF_DB_PORT"]
    if (env["PGDATABASE"] != database or env["PGUSER"] != migration_user
            or (performance and (env["PGPORT"] != port
                 or values.get("SF_SEARCH_URL") != "http://127.0.0.1:29200"))
            or values.get("SF_STORAGE_TYPE") != "local"
            or values.get("SPRING_PROFILES_ACTIVE", "local") != "local"
            or values.get("SF_ENV", "local") != "local"
            or values.get("SF_NOTIFICATION_MODE") != "mock"
            or values.get("SF_COLLECTION_ENABLED") != "false"
            or any(key.upper() in ("PGSERVICE", "PGHOSTADDR", "PGOPTIONS") for key in os.environ)):
        raise SeedError("数据库、检索地址或运行配置不属于指定的本机环境")
    if performance:
        from dev_runtime import check_docker
        check_docker(os.environ)
        for service, expected_port in (("postgres-test", "25432"), ("search-test", "29200")):
            found = subprocess.run(
                ["docker", "compose", "-p", "scholarflow-performance", "-f",
                 str(root / "deploy/local/compose.test.yaml"), "ps", "-q", service],
                capture_output=True, text=True, check=False,
            )
            container = found.stdout.strip()
            if found.returncode or not container:
                raise SeedError("性能测试容器未启动或归属不明")
            checked = subprocess.run(["docker", "inspect", "--format",
                                      "{{index .Config.Labels \"com.docker.compose.project\"}}|"
                                      "{{index .Config.Labels \"com.docker.compose.service\"}}|"
                                      "{{index .Config.Labels \"com.docker.compose.project.config_files\"}}",
                                      container], capture_output=True, text=True, encoding="utf-8", check=False)
            parts = checked.stdout.strip().split("|", 2)
            port_result = subprocess.run(["docker", "inspect", "--format", "{{json .NetworkSettings.Ports}}",
                                          container], capture_output=True, text=True, check=False)
            try:
                ports = json.loads(port_result.stdout)
                binding = ports["5432/tcp" if service == "postgres-test" else "9200/tcp"]
            except (ValueError, KeyError, TypeError):
                binding = []
            if (checked.returncode or len(parts) != 3 or parts[:2] != ["scholarflow-performance", service]
                    or Path(parts[2]).resolve() != (root / "deploy/local/compose.test.yaml").resolve()
                    or len(binding) != 1 or binding[0].get("HostIp") != "127.0.0.1"
                    or binding[0].get("HostPort") != expected_port):
                raise SeedError("性能测试容器标记或端口不符")
    storage = Path(values.get("SF_STORAGE_ROOT", ""))
    if (storage.anchor and not storage.is_absolute()) or ".." in storage.parts:
        raise SeedError("请核对本机存储目录")
    folder = root / storage / "source"
    if performance and storage != Path(".local/performance/storage"):
        raise SeedError("性能样本须使用独立的本机存储目录")
    if (not folder.is_relative_to(root / ".local") or folder.is_relative_to(root / ".local/storage/proof")
            or any(p.is_symlink() or getattr(p, "is_junction", lambda: False)()
                   for p in (folder, *folder.parents) if p.is_relative_to(root))):
        raise SeedError("来源原件须保存在本机 .local 下的独立目录")
    return env, folder, LocalSearch(values.get("SF_SEARCH_URL", ""), test=performance)


def store_records(folder: Path, data: Row) -> None:
    folder.mkdir(parents=True, exist_ok=True)
    for work in data["achievements"]:
        for record in work["sources"]:
            path = folder / sha256(record["raw_ref"].encode()).hexdigest()
            if not os.path.lexists(path):
                with tempfile.NamedTemporaryFile(dir=folder, delete=False) as temp:
                    stage = Path(temp.name)
                    try:
                        temp.write(raw_bytes(record["raw"]))
                        temp.close()
                        os.link(stage, path)
                    except FileExistsError:
                        pass
                    finally:
                        stage.unlink(missing_ok=True)
            if (path.is_symlink() or not path.is_file()
                    or sha256(path.read_bytes()).hexdigest() != record["digest"]):
                raise SeedError("已有原件与样本不符，未覆盖原件")


def deliver(home: Path, request: UUID, passwords: dict[str, str]) -> Path:
    # 先创建当前用户独占的目录，再写入口令。Windows 上不能依赖旧版 Python 的 mode。
    directory = home / f".scholarflow-local-{request}"
    directory.mkdir(mode=0o700)
    path = directory / "accounts.json"
    try:
        if os.name == "nt":
            acl = subprocess.run([
                "powershell.exe", "-NoProfile", "-NonInteractive", "-Command",
                "$ErrorActionPreference='Stop';"
                "$sid=[Security.Principal.WindowsIdentity]::GetCurrent().User.Value;"
                "icacls.exe $env:SF_DELIVERY_DIR /inheritance:r /grant:r ('*'+$sid+':(OI)(CI)F');"
                "exit $LASTEXITCODE",
            ], env=dict(os.environ, SF_DELIVERY_DIR=str(directory)), capture_output=True)
            if acl.returncode:
                raise OSError("ACL")
        with os.fdopen(os.open(path, os.O_WRONLY | os.O_CREAT | os.O_EXCL, 0o600), "w",
                       encoding="utf-8") as file:
            json.dump(passwords, file, indent=2)
            file.flush()
            os.fsync(file.fileno())
    except OSError:
        path.unlink(missing_ok=True)
        directory.rmdir()
        raise
    return path


def check_accounts(db: psycopg.Connection, data: Row, repeat: bool) -> None:
    expected = {a["login_name"]: a["id"] for a in data["accounts"]}
    existing = db.execute("""
        SELECT lower(btrim(login_name)),id::text FROM user_account
        WHERE lower(btrim(login_name))=ANY(%s) OR id=ANY(%s::uuid[]) FOR UPDATE
    """, (list(expected), list(expected.values()))).fetchall()
    for name, key in existing:
        if not repeat or expected.get(name) != key:
            label = name if name in expected else "内部编号"
            raise SeedError(f"账号冲突 {label}，已停止且保留原账号")
    if repeat and dict(existing) != expected:
        raise SeedError("已有导入记录与账号编号不一致，请核实后再运行")


def previous(db: psycopg.Connection, data: Row, digest: str) -> UUID | None:
    receipt = db.execute("""
        SELECT request_id,after_ref FROM audit_log
        WHERE system_actor='seed' AND object_type='dataset' AND action='import'
    """).fetchone()
    if receipt and receipt[1]["sha256"] != digest:
        raise SeedError("目标库已有其他数据集或版本，不会自动清空或替换")
    check_accounts(db, data, receipt is not None)
    return receipt[0] if receipt else None


def restore(db: psycopg.Connection, data: Row, digest: str, home: Path, *, performance: bool = False) -> UUID:
    request = uuid4()
    db.execute("SELECT set_config('sf.request_id',%s,true)", (str(request),))
    db.execute("SET LOCAL sf.system_actor='seed'")
    db.execute("SET LOCAL sf.reason='导入模拟资料'")
    timeline = seed_db.workflow_timeline(db, data)
    passwords = seed_db.accounts(db, timeline["accounts"])
    seed_db.batches(db, data)
    seed_db.catalog(db, data)
    seed_db.link_evidence(db, request, data)
    seed_db.workflows(db, timeline)
    db.execute("SET CONSTRAINTS ALL IMMEDIATE")
    summary = dict(dataset=data["dataset"], version=data["version"], sha256=digest,
                   counts=counts(data), environment="performance" if performance else "local",
                   database="scholarflow_test" if performance else "scholarflow",
                   epoch=db.execute("SELECT version FROM cache_epoch WHERE namespace='public'").fetchone()[0])
    db.execute("""
        INSERT INTO audit_log(request_id,object_id,object_type,system_actor,action,after_ref,reason)
        VALUES (%s,%s,'dataset','seed','import',%s,'导入模拟资料')
    """, (request, request, Jsonb(summary)))
    deliver(home, request, passwords)
    return request


def run(name: str, values: dict[str, str], root: Path, home: Path, *, performance: bool = False) -> None:
    if performance and name != "performance":
        raise SeedError("性能环境只允许导入 performance 样本")
    env, folder, node = target(values, root, performance=performance)
    data, digest = snapshot(name, FIXTURES)
    if home.resolve().is_relative_to(ROOT.resolve()):
        raise SeedError("用户主目录位于仓库内，无法交付口令")
    with psycopg.connect(host=env["PGHOST"], hostaddr=env["PGHOST"], port=env["PGPORT"],
                         user=env["PGUSER"], password=env["PGPASSWORD"], dbname=env["PGDATABASE"],
                         options="-c search_path=pg_catalog,scholar -c timezone=UTC",
                         connect_timeout=5, autocommit=True) as db:
        if not db.execute("""
            SELECT current_database()=%s AND current_user=%s
                AND NOT (rolsuper OR rolcreatedb OR rolcreaterole OR rolbypassrls)
                AND EXISTS (SELECT FROM pg_namespace WHERE nspname='scholar' AND nspowner=r.oid)
                AND to_regclass('scholar.account_credential') IS NOT NULL
                AND to_regclass('public.flyway_schema_history') IS NOT NULL
            FROM pg_roles r WHERE rolname=current_user
        """, (env["PGDATABASE"], env["PGUSER"])).fetchone()[0]:
            raise SeedError("请先核对本机迁移账号及数据库版本")
        if not db.execute("SELECT pg_try_advisory_lock(hashtext('scholarflow.local.seed'))").fetchone()[0]:
            raise SeedError("另一导入正在执行")
        # 冲突在创建外部资源前报告。正式写入时再次核对并由唯一约束兜底。
        previous(db, data, digest)
        node.prepare()
        store_records(folder, data)
        with db.transaction():
            request = previous(db, data, digest)
            if request is None:
                request = restore(db, data, digest, home, performance=performance)
            else:
                seed_db.link_evidence(db, request, data)
        print(f"{env['PGDATABASE']} {name} {data['version']} SHA-256 {digest} {counts(data)}")
        location = f".scholarflow-local-{request}/accounts.json"
        if (home / location).is_file():
            print(f"首次生成的受限口令文件位于用户主目录 {location}，复跑不重置")
        else:
            print("未找到首次交付文件，已有密码保持不变")
        synchronize(db, node, request, data)
        print("本机索引准备完成")


def main() -> int:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("dataset", choices=SIZES, default="development", nargs="?")
    parser.add_argument("--performance", action="store_true", help="仅导入隔离性能环境")
    args = parser.parse_args()
    if args.performance and args.dataset != "performance":
        print("性能环境只允许导入 performance 样本", file=sys.stderr)
        return 1
    try:
        values = dict(os.environ) if args.performance else load_config(LOCAL_ENV_PATH)
        run(args.dataset, values, ROOT, Path.home(), performance=args.performance)
    except SeedError as error:
        print(error, file=sys.stderr)
    except psycopg.errors.UniqueViolation as error:
        if error.diag.table_name == "user_account":
            print("账号冲突，已保留原账号", file=sys.stderr)
        else:
            print("已有资料编号冲突，已停止导入", file=sys.stderr)
    except psycopg.Error as error:
        print(f"数据库操作未确认，请核对本机迁移和约束，SQLSTATE {error.sqlstate}", file=sys.stderr)
    except IndexNotReady:
        print("本机索引尚未同步完成，请核对公开状态、版本和同步待办后重试", file=sys.stderr)
    except SearchError:
        print("本机索引准备失败，请核对集群、映射和同步待办后重试", file=sys.stderr)
    except (OSError, ValueError, KeyError, TypeError):
        print("请核对本机配置、样本和文件权限", file=sys.stderr)
    else:
        return 0
    return 1


if __name__ == "__main__":
    sys.exit(main())
