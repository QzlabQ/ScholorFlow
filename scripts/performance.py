"""Run T-18 against an explicitly isolated local performance environment."""

from __future__ import annotations

from collections import Counter
from datetime import datetime, timezone
from hashlib import sha256
import json
import os
from pathlib import Path
import secrets
import subprocess
import sys
from urllib.request import urlopen
from urllib.parse import urlencode
from uuid import uuid5, NAMESPACE_URL

from dev_env import ROOT, project_python
from dev_runtime import check_docker

REPORTS = ROOT / ".local/test-runs/performance"
QUERIES = ROOT / "tests/performance/queries.json"
COMPOSE = ROOT / "deploy/local/compose.test.yaml"
IMAGE = "grafana/k6:0.54.0"


class PerformanceError(RuntimeError):
    pass


def settings(source: dict[str, str]) -> dict[str, str]:
    required = ("SF_TEST_DB_MIGRATION_PASSWORD", "SF_TEST_DB_WEB_PASSWORD",
                "SF_TEST_DB_WORKER_PASSWORD", "SF_REQUEST_HMAC_KEY")
    missing = [name for name in required if not source.get(name)]
    if missing:
        raise PerformanceError("缺少隔离性能环境配置：" + ", ".join(missing))
    if any(source.get(name) for name in ("DOCKER_HOST", "DOCKER_CONTEXT", "DOCKER_TLS_VERIFY",
                                         "DOCKER_CERT_PATH", "PGSERVICE", "PGHOSTADDR", "PGOPTIONS")):
        raise PerformanceError("存在远程 Docker 或 PostgreSQL 连接覆盖配置")
    if source.get("SF_PERF_BASE_URL") != "http://127.0.0.1:8080":
        raise PerformanceError("SF_PERF_BASE_URL 须为本机 127.0.0.1:8080")
    return {
        "SF_DB_HOST": "127.0.0.1", "SF_DB_PORT": "25432", "SF_DB_NAME": "scholarflow_test",
        "SF_DB_SCHEMA": "scholar", "SF_DB_MIGRATION_USER": "sf_migration_test",
        "SF_DB_MIGRATION_PASSWORD": source["SF_TEST_DB_MIGRATION_PASSWORD"],
        "SF_DB_WEB_USER": "sf_web_test", "SF_DB_WEB_PASSWORD": source["SF_TEST_DB_WEB_PASSWORD"],
        "SF_DB_WORKER_USER": "sf_worker_test", "SF_DB_WORKER_PASSWORD": source["SF_TEST_DB_WORKER_PASSWORD"],
        "SF_REQUEST_HMAC_KEY": source["SF_REQUEST_HMAC_KEY"],
        "SF_SEARCH_URL": "http://127.0.0.1:29200", "SF_STORAGE_TYPE": "local",
        "SF_STORAGE_ROOT": ".local/performance/storage", "SF_COLLECTION_ENABLED": "false",
        "SF_NOTIFICATION_MODE": "mock", "SPRING_PROFILES_ACTIVE": "local", "SF_ENV": "local",
    }


def containers() -> dict[str, dict]:
    check_docker(os.environ)
    result = {}
    for service, internal, external in (("postgres-test", "5432/tcp", "25432"),
                                        ("search-test", "9200/tcp", "29200")):
        found = subprocess.run(["docker", "compose", "-p", "scholarflow-performance",
                                "-f", str(COMPOSE), "ps", "-q", service],
                               capture_output=True, text=True, check=False)
        if found.returncode or not found.stdout.strip():
            raise PerformanceError("隔离性能容器未启动：" + service)
        inspected = subprocess.run(["docker", "inspect", "--format",
                                    "{{index .Config.Labels \"com.docker.compose.project\"}}|"
                                    "{{index .Config.Labels \"com.docker.compose.service\"}}|"
                                    "{{index .Config.Labels \"com.docker.compose.project.config_files\"}}|"
                                    "{{.State.Status}}|{{.Id}}", found.stdout.strip()],
                                   capture_output=True, text=True, encoding="utf-8", check=False)
        if inspected.returncode:
            raise PerformanceError("无法核对隔离性能容器：" + service)
        parts = inspected.stdout.strip().split("|", 4)
        binding = subprocess.run(["docker", "inspect", "--format", "{{json .NetworkSettings.Ports}}",
                                  found.stdout.strip()], capture_output=True, text=True, check=False)
        ports = json.loads(binding.stdout).get(internal) if binding.returncode == 0 else None
        if (len(parts) != 5 or parts[0] != "scholarflow-performance" or parts[1] != service
                or Path(parts[2]).resolve() != COMPOSE.resolve()
                or not ports or len(ports) != 1 or ports[0] != {"HostIp": "127.0.0.1", "HostPort": external}
                or parts[3] != "running"):
            raise PerformanceError("隔离性能容器归属或端口不符：" + service)
        result[service] = {"Id": parts[4]}
    return result


def public_counts(values: dict[str, str]) -> tuple[int, int, int, str]:
    try:
        import psycopg
    except ImportError as error:
        raise PerformanceError("缺少 psycopg，请安装 scripts/data/requirements.txt") from error
    with psycopg.connect(host="127.0.0.1", hostaddr="127.0.0.1", port=25432,
                         dbname="scholarflow_test", user="sf_migration_test",
                         password=values["SF_DB_MIGRATION_PASSWORD"],
                         options="-c search_path=scholar,pg_catalog", connect_timeout=5) as db:
        if db.execute("SELECT current_database(), current_user").fetchone() != (
                "scholarflow_test", "sf_migration_test"):
            raise PerformanceError("数据库身份与隔离性能环境不符")
        works = db.execute("SELECT count(DISTINCT id) FROM public_work").fetchone()[0]
        records = db.execute("SELECT count(*) FROM source_record").fetchone()[0]
        pending = db.execute("SELECT count(*) FROM index_task WHERE state NOT IN ('done','obsolete')").fetchone()[0]
        epoch = db.execute("SELECT version FROM cache_epoch WHERE namespace='public'").fetchone()[0]
        receipt = db.execute("SELECT after_ref FROM audit_log WHERE system_actor='seed' AND object_type='dataset' AND action='import'").fetchone()
        if not receipt or receipt[0].get("dataset") != "performance":
            raise PerformanceError("未找到已核对的 performance 导入回执")
        version = str(receipt[0].get("version"))
    return works, records, pending, f"{version}/epoch-{epoch}"


def http_json(path: str) -> dict:
    try:
        with urlopen("http://127.0.0.1:8080" + path, timeout=60) as response:
            if response.status != 200:
                raise PerformanceError("网站接口尚未返回成功")
            return json.load(response)
    except (OSError, ValueError) as error:
        raise PerformanceError("网站接口不可用或响应无效") from error


def data_gate(values: dict[str, str]) -> dict:
    from local_search import LocalSearch
    works, records, pending, version = public_counts(values)
    node = LocalSearch(values["SF_SEARCH_URL"], test=True)
    node.prepare()
    indexed = node.request("GET", "/sf-achievement/_count")["count"]
    response = http_json("/api/v1/search?entity_type=achievement&page_size=20")
    observed = response.get("total")
    if works < 10000 or records < 10001 or pending or indexed != works or observed != works:
        raise PerformanceError("公开成果、原件、索引或接口数量不符，停止正式测量")
    expected_types = {"paper": 7000, "patent": 1200, "project": 1200, "award": 600}
    actual_types = {row["key"]: row["count"] for row in response.get("facets", {}).get("type", [])}
    if actual_types != expected_types:
        raise PerformanceError("成果类型分组与固定样本不符")
    token = response.get("snapshot_token")
    if not token or len(response.get("items", [])) != 20:
        raise PerformanceError("检索第一页缺少完整结果或查询凭据")
    first = [item["achievement_id"] for item in response["items"]]
    second = http_json("/api/v1/search?" + urlencode({"entity_type": "achievement", "page_size": 20,
                                                        "page": 2, "snapshot_token": token}))
    latter = [item["achievement_id"] for item in second.get("items", [])]
    if (second.get("total") != works or len(latter) != 20 or len(set(first + latter)) != 40):
        raise PerformanceError("固定成果翻页有遗漏、重复或总数变化")
    statistic = http_json("/api/v1/statistics?metric=achievement_count&dimensions=type")
    if statistic.get("sample_count") != works or statistic.get("total") != works:
        raise PerformanceError("基础统计与正式公开成果数不符")
    institution = str(uuid5(NAMESPACE_URL, "https://scholarflow.invalid/performance/institution/0"))
    return {"public_works": works, "source_records": records, "indexed_works": indexed,
            "api_total": observed, "dataset_version": version, "institution_id": institution,
            "search_cluster": "scholarflow-test", "search_version": "7.10.2",
            "type_facets": actual_types, "page_overlap": 0, "statistics_total": statistic["total"]}


def k6(phase: str, target: Path, institution: str) -> None:
    relative = target.relative_to(REPORTS).as_posix()
    command = ["docker", "run", "--rm", "--add-host=host.docker.internal:host-gateway",
               "-v", f"{ROOT / 'tests/performance'}:/scripts:ro", "-v", f"{REPORTS}:/reports",
               "-w", "/scripts", IMAGE, "run", "--quiet", "--out", f"json=/reports/{relative}",
               "-e", f"SF_PERF_MODE={phase}", "-e", "SF_PERF_BASE_URL=http://host.docker.internal:8080",
               "-e", f"SF_PERF_INSTITUTION_ID={institution}", "query.js"]
    completed = subprocess.run(command, capture_output=True, text=True, check=False)
    if completed.returncode:
        raise PerformanceError("k6 测量失败，阶段：" + phase)


def machine_info() -> dict:
    try:
        import platform
        import psutil
        return {"system": platform.system(), "release": platform.release(),
                "cpu_count": os.cpu_count(), "memory_gib": round(psutil.virtual_memory().total / 2**30, 1)}
    except ImportError:
        import platform
        return {"system": platform.system(), "release": platform.release(),
                "cpu_count": os.cpu_count(), "memory_gib": None}


def summarize(path: Path, group: str, *, warmup: bool = False) -> dict:
    durations: list[float] = []
    results = Counter()
    retry = Counter()
    cases = Counter()
    with path.open(encoding="utf-8") as stream:
        for line in stream:
            event = json.loads(line)
            if event.get("type") != "Point":
                continue
            metric = event.get("metric")
            point = event["data"]
            tags = point.get("tags", {})
            if metric == "sf_original_duration" and tags.get("group") == group:
                durations.append(float(point["value"]))
                cases[tags.get("query_id", "unknown")] += 1
            elif metric == "sf_original_result" and tags.get("group") == group:
                results[tags.get("success", "false")] += int(point["value"])
            elif metric == "sf_retry" and tags.get("group") == group:
                retry[tags.get("success", "false")] += int(point["value"])
    expected = None if warmup else 200
    complete = (len(durations) == sum(results.values())
                and (expected is None or len(durations) == expected))
    p95 = sorted(durations)[189] if not warmup and len(durations) == 200 else None
    limit = 2000 if group == "search" else 3000
    passed = complete and (warmup or (p95 <= limit and results["false"] <= 1))
    return {"group": group, "samples": len(durations), "expected": expected,
            "p95_ms": p95, "limit_ms": limit, "failures": results["false"],
            "retries": dict(retry), "query_counts": dict(cases),
            "complete": complete, "passed": passed, "raw": str(path)}


def run() -> int:
    REPORTS.mkdir(parents=True, exist_ok=True)
    run_id = datetime.now(timezone.utc).strftime("%Y%m%dT%H%M%SZ") + "-" + secrets.token_hex(4)
    directory = REPORTS / run_id
    directory.mkdir()
    report = {"run_id": run_id, "environment": "isolated-local-preflight",
              "status": "failed", "started_at": datetime.now(timezone.utc).isoformat(), "rounds": []}
    try:
        values = settings(os.environ)
        info = containers()
        report["container_ids"] = {name: detail["Id"][:12] for name, detail in info.items()}
        local_python = project_python(ROOT)
        seeded = subprocess.run([str(local_python) if local_python.is_file() else sys.executable,
                                 str(ROOT / "scripts/data/seed.py"),
                                 "performance", "--performance"], cwd=ROOT,
                                env=dict(os.environ, **values), capture_output=True, text=True, check=False)
        if seeded.returncode:
            raise PerformanceError("性能样本导入或索引同步失败，请检查隔离服务与本机日志")
        report["data"] = data_gate(values)
        report["environment"] = "isolated-local-preliminary"
        report["commit"] = subprocess.check_output(["git", "rev-parse", "HEAD"], cwd=ROOT, text=True).strip()
        report["query_set_sha256"] = sha256(QUERIES.read_bytes()).hexdigest()
        report["client_path"] = "Docker k6 -> host.docker.internal:8080"
        report["collection_enabled"] = False
        report["k6_image"] = IMAGE
        report["host_specs"] = machine_info()
        report["postgres"] = {"version": "16.16", "database": "scholarflow_test", "port": 25432,
                              "container_id": report["container_ids"]["postgres-test"]}
        report["search"] = {"version": "7.10.2", "nodes": 1, "port": 29200,
                             "container_id": report["container_ids"]["search-test"]}
        report["validation"] = {"local_preliminary": True, "cloud_retest_required": True,
                                "page_and_facets_checked": True}
        for number in range(1, 4):
            entries = {"number": number}
            report["rounds"].append(entries)
            for phase in ("warmup", "search", "statistics"):
                path = directory / f"round-{number}-{phase}.json"
                k6(phase, path, report["data"]["institution_id"])
                entries[phase] = ([summarize(path, group, warmup=True) for group in ("search", "statistics")]
                                  if phase == "warmup" else summarize(path, phase))
        report["status"] = ("passed" if all(round_[group]["passed"] for round_ in report["rounds"]
                                             for group in ("search", "statistics")) else "failed")
    except (PerformanceError, OSError, ValueError, KeyError, TypeError, subprocess.CalledProcessError) as error:
        report["reason"] = str(error) if isinstance(error, PerformanceError) else "性能环境或测量输出无法核实"
        print(report["reason"], file=sys.stderr)
    finally:
        report["finished_at"] = datetime.now(timezone.utc).isoformat()
        destination = directory / "summary.json"
        destination.write_text(json.dumps(report, ensure_ascii=False, indent=2) + "\n", encoding="utf-8")
        print("报告：" + str(destination))
    return 0 if report["status"] == "passed" else 1


if __name__ == "__main__":
    raise SystemExit(run())
