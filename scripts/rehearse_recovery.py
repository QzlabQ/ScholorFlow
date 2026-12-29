#!/usr/bin/env python3
"""在一次性 PostgreSQL 容器中演练备份恢复与恢复点后的决定。"""

from __future__ import annotations

import argparse
from contextlib import contextmanager, nullcontext
import hashlib
import json
import secrets
import subprocess
import sys
import tempfile
import time
import uuid
from pathlib import Path

ROOT = Path(__file__).resolve().parents[1]
MIGRATIONS = ROOT / "backend/db/migration"
IMAGE = "postgres:16.16"


class RehearsalError(Exception):
    pass


def command(args: list[str], *, input_data: bytes | None = None) -> bytes:
    result = subprocess.run(args, input=input_data, capture_output=True, check=False)
    if result.returncode:
        # postgres 和 Docker 的原始输出可能含有资料或连接参数。
        raise RehearsalError(f"演练命令失败：{args[1] if len(args) > 1 else 'docker'}")
    return result.stdout


def sql(container: str, database: str, statement: str) -> str:
    return command(
        ["docker", "exec", "-i", "-u", "postgres", container, "psql", "-XqAt", "-v", "ON_ERROR_STOP=1",
         "-U", "postgres", "-d", database, "-f", "-"], input_data=statement.encode("utf-8")
    ).decode("utf-8").strip()


def migration_sql(container: str, database: str, statement: bytes) -> None:
    command(["docker", "exec", "-i", "-u", "postgres", container, "psql", "-Xq1",
             "-v", "ON_ERROR_STOP=1", "-U", "postgres", "-d", database, "-f", "-"],
            input_data=statement)


def scalar(container: str, database: str, statement: str) -> str:
    result = sql(container, database, statement)
    if "\n" in result:
        raise RehearsalError("查询返回多行，无法核对恢复结果")
    return result


def migrate(container: str, database: str) -> list[dict[str, str]]:
    versions = []
    for path in sorted(MIGRATIONS.glob("V*__*.sql")):
        body = path.read_bytes()
        try:
            migration_sql(container, database, body)
        except RehearsalError as error:
            raise RehearsalError(f"迁移失败：{path.name}") from error
        versions.append({"file": path.name, "sha256": hashlib.sha256(body).hexdigest()})
    return versions


def fixture(container: str, database: str) -> dict[str, str]:
    ids = {key: str(uuid.uuid4()) for key in ("account", "source", "record", "record2", "withdrawn", "retained", "scholar", "portal", "claim")}
    # 出处路径中的连续数字可能触发后台的联系方式检查。
    marker = uuid.uuid4().hex[:12].translate(str.maketrans("0123456789", "ghijklmnop"))
    sql(container, database, f"""
        BEGIN;
        SET LOCAL search_path=scholar,pg_catalog;
        SELECT set_config('sf.request_id',gen_random_uuid()::text,true),
               set_config('sf.system_actor','issue113-rehearsal',true),
               set_config('sf.reason','synthetic',true);
        INSERT INTO user_account(id,login_name,credential_ref) VALUES
          ('{ids['account']}','issue113_{marker}','issue113/{marker}');
        INSERT INTO access_session(account_id,token_digest,expires_at)
          VALUES ('{ids['account']}',repeat('a',64),now()+interval '1 hour');
        INSERT INTO data_source(id,source_name,endpoint,license_note,verified_at,enabled)
          VALUES ('{ids['source']}','issue113_{marker}','https://example.org','synthetic',now(),true);
        INSERT INTO source_record(id,source_id,source_record_id,source_url,collected_at,last_seen_at,
                                  license_note,raw_ref,digest)
          VALUES ('{ids['record']}','{ids['source']}','{marker}-1','https://example.org/{marker}/1',
                  now(),now(),'synthetic','issue113/{marker}/1',repeat('b',64)),
                 ('{ids['record2']}','{ids['source']}','{marker}-2','https://example.org/{marker}/2',
                  now(),now(),'synthetic','issue113/{marker}/2',repeat('c',64));
        INSERT INTO scholar(id,name,is_public) VALUES ('{ids['scholar']}','演练学者',true);
        INSERT INTO scholar_portal(id,scholar_id) VALUES ('{ids['portal']}','{ids['scholar']}');
        INSERT INTO achievement(id,type,title,title_normalized,year,primary_source_id,review_status,visibility)
          VALUES ('{ids['withdrawn']}','paper','撤回样本{marker}','撤回样本{marker}',2024,
                  '{ids['record']}','reviewed','public'),
                 ('{ids['retained']}','paper','保留样本{marker}','保留样本{marker}',2024,
                  '{ids['record2']}','reviewed','public');
        INSERT INTO paper(achievement_id) VALUES ('{ids['withdrawn']}'),('{ids['retained']}');
        INSERT INTO achievement_source(achievement_id,record_id)
          VALUES ('{ids['withdrawn']}','{ids['record']}'),('{ids['retained']}','{ids['record2']}');
        INSERT INTO portal_item(portal_id,achievement_id,visibility)
          VALUES ('{ids['portal']}','{ids['withdrawn']}','public');
        INSERT INTO search_snapshot(entity_type,query_hash,page_size,index_version,candidate_ids,visible_ids)
          SELECT 'achievement',repeat('d',64),10,'sf-achievement-v1',array_agg(id),array_agg(id)
          FROM public_work;
        INSERT INTO claim_application(id,portal_id,applicant_id,state)
          VALUES ('{ids['claim']}','{ids['portal']}','{ids['account']}','draft');
        INSERT INTO claim_submission(application_id,applicant_id,material_version,request_key,statement,evidence_refs,consent,orcid)
          VALUES ('{ids['claim']}','{ids['account']}',1,'issue113-{marker}',
                  'synthetic claim',ARRAY['issue113/{marker}/proof'],true,'0000-0000-0000-000X');
        COMMIT;
    """)
    return ids


def observed(container: str, database: str, ids: dict[str, str]) -> dict[str, str]:
    work = ids["withdrawn"]
    account = ids["account"]
    return {
        "public_count": scalar(container, database, "SELECT count(*) FROM scholar.public_work"),
        "withdrawn_detail": scalar(container, database,
                                   f"SELECT count(*) FROM scholar.public_work WHERE id='{work}'"),
        "withdrawn_portal": scalar(container, database,
                                   f"SELECT count(*) FROM scholar.public_portal_item WHERE id='{work}'"),
        "withdrawn_query_candidate": scalar(container, database, f"""SELECT count(*) FROM scholar.public_work
            WHERE id='{work}' AND title LIKE '撤回样本%'"""),
        "valid_sessions": scalar(container, database,
                                 f"SELECT count(*) FROM scholar.valid_session WHERE account_id='{account}'"),
        "enabled": scalar(container, database,
                          f"SELECT enabled FROM scholar.user_account WHERE id='{account}'"),
        "remove_task": scalar(container, database, f"""SELECT count(*)
            FROM scholar.update_record u JOIN scholar.index_task t ON t.update_id=u.id
            WHERE u.entity_type='achievement' AND u.entity_id='{work}'
              AND u.to_version=2 AND t.action='remove' AND t.state='pending'"""),
        "snapshots": scalar(container, database, "SELECT count(*) FROM scholar.search_snapshot"),
        "index_tasks": scalar(container, database, "SELECT count(*) FROM scholar.index_task"),
        "proof_refs": scalar(container, database, "SELECT count(*) FROM scholar.claim_submission"),
        "source_refs": scalar(container, database, "SELECT count(*) FROM scholar.achievement_source"),
        "cache_version": scalar(container, database,
                                "SELECT version FROM scholar.cache_epoch WHERE namespace='public'"),
    }


def expect_observed(row: dict[str, str], *, public_count: str, withdrawn: str, enabled: str) -> None:
    expected = {
        "public_count": public_count,
        "withdrawn_detail": withdrawn,
        "withdrawn_portal": withdrawn,
        "withdrawn_query_candidate": withdrawn,
        "valid_sessions": "0" if enabled == "f" else "1",
        "enabled": enabled,
    }
    for key, value in expected.items():
        if row[key] != value:
            raise RehearsalError(f"恢复核对失败：{key}")


def require_decision_evidence(withdrawal_count: str, account_disabled: str) -> None:
    if withdrawal_count != "1" or account_disabled != "f":
        raise RehearsalError("恢复点后的决定缺少可核实依据，保持公开服务暂停")


SEARCH_IMAGE = "docker.elastic.co/elasticsearch/elasticsearch:7.10.2"
ALIAS = "sf-achievement"


@contextmanager
def search_node():
    node = command(["docker", "run", "--rm", "-d", "--network", "none",
                    "-e", "discovery.type=single-node", "-e", "xpack.security.enabled=false",
                    "-e", "ES_JAVA_OPTS=-Xms512m -Xmx512m", SEARCH_IMAGE]).decode().strip()
    try:
        for _ in range(60):
            try:
                if request(node, "GET", "")["version"]["number"] == "7.10.2":
                    break
            except RehearsalError:
                time.sleep(1)
        else:
            raise RehearsalError("Elasticsearch 未就绪")
        yield node
    finally:
        command(["docker", "stop", node])


def request(node: str, method: str, path: str, body: dict | None = None) -> dict:
    args = ["docker", "exec", "-i", node, "curl", "-fsS", "--max-time", "10",
            "-X", method, "http://127.0.0.1:9200/" + path]
    if body is not None:
        args.extend(["-H", "Content-Type: application/json", "--data-binary", "@-"])
    return json.loads(command(args, input_data=json.dumps(body).encode() if body is not None else None))


def check_hits(node: str, index: str, expected: set[str]) -> None:
    if request(node, "GET", index + "/_count")["count"] != len(expected):
        raise RehearsalError("索引文档总数与公开范围不符")
    result = request(node, "POST", index + "/_search",
                     {"query": {"bool": {
                         "must": [{"match": {"title": "样本"}}],
                         "filter": [{"term": {"visibility": "public"}},
                                    {"term": {"review_status": "reviewed"}}],
                     }}, "track_total_hits": True})
    hits = result["hits"]
    if (result["timed_out"] or result["_shards"]["failed"] or hits["total"]["value"] != len(expected)
            or {hit["_id"] for hit in hits["hits"]} != expected):
        raise RehearsalError("索引命中与核实后的公开范围不符")
    for hit in hits["hits"]:
        doc = hit.get("_source", {})
        title = doc.get("title_normalized")
        version = doc.get("record_version")
        if (doc.get("achievement_id") != hit["_id"] or type(version) is not int or version < 1
                or not isinstance(title, str) or not title.strip()
                or not isinstance(doc.get("quality_flags"), list)):
            raise RehearsalError("检索候选字段不符合网站要求")


def rebuild(node: str, container: str, database: str, expected: set[str], *, initial: bool) -> None:
    index = ALIAS + ("-v1" if initial else "-v2")
    mapping = ROOT / "docs/构件设计/数据库设计/css/achievement.json"
    request(node, "PUT", index, json.loads(mapping.read_text(encoding="utf8")))
    rows = sql(container, database, """
        SELECT json_build_object('achievement_id',w.id,'title',w.title,'record_version',w.record_version,
                                 'visibility','public','review_status','reviewed','year',w.year,
                                 'title_normalized',a.title_normalized,'quality_flags',a.quality_flags)
        FROM scholar.public_work w JOIN scholar.achievement a ON a.id=w.id;
    """)
    for row in rows.splitlines():
        doc = json.loads(row)
        request(node, "PUT", index + "/_doc/" + doc["achievement_id"], doc)
    request(node, "POST", index + "/_refresh")
    check_hits(node, index, expected)
    actions = []
    if not initial:
        actions.append({"remove": {"index": ALIAS + "-v1", "alias": ALIAS}})
    actions.append({"add": {"index": index, "alias": ALIAS}})
    if not request(node, "POST", "_aliases", {"actions": actions})["acknowledged"]:
        raise RehearsalError("读取别名切换未确认")
    check_hits(node, ALIAS, expected)


def run(*, search: bool = False) -> dict[str, object]:
    container = "scholarflow-issue113-" + secrets.token_hex(6)
    head = command(["git", "rev-parse", "HEAD"]).decode("ascii").strip()
    report: dict[str, object] = {"source_sha": head, "container_image": IMAGE, "checks": []}
    command(["docker", "run", "--rm", "-d", "--name", container,
             "--network", "none", "--tmpfs", "/var/lib/postgresql/data:rw,size=256m",
             "-e", "POSTGRES_HOST_AUTH_METHOD=trust", IMAGE])
    try:
        for _ in range(30):
            result = subprocess.run(["docker", "exec", container, "pg_isready", "-h", "127.0.0.1", "-U", "postgres"],
                                    capture_output=True, check=False)
            if result.returncode == 0:
                break
            time.sleep(1)
        else:
            raise RehearsalError("隔离数据库未就绪")
        if scalar(container, "postgres", "SELECT current_database()") != "postgres":
            raise RehearsalError("隔离数据库身份不符")
        sql(container, "postgres", "CREATE DATABASE issue113_test")
        report["migrations"] = migrate(container, "issue113_test")
        with (
            tempfile.TemporaryDirectory(prefix="sf-issue113-") as temp,
            search_node() if search else nullcontext() as node,
        ):
            backup = Path(temp) / "point.dump"
            ids = fixture(container, "issue113_test")
            before = observed(container, "issue113_test", ids)
            expect_observed(before, public_count="2", withdrawn="1", enabled="t")
            original = {ids["withdrawn"], ids["retained"]}
            if node:
                rebuild(node, container, "issue113_test", original, initial=True)
            backup.write_bytes(command(["docker", "exec", "-u", "postgres", container,
                                        "pg_dump", "-Fc", "-U", "postgres", "issue113_test"]))
            backup_sha = hashlib.sha256(backup.read_bytes()).hexdigest()
            sql(container, "issue113_test", f"""BEGIN;
                SET LOCAL search_path=scholar,pg_catalog;
                SELECT set_config('sf.request_id',gen_random_uuid()::text,true),
                       set_config('sf.system_actor','issue113-rehearsal',true),
                       set_config('sf.reason','synthetic withdrawal',true);
                UPDATE achievement SET visibility='private',record_version=record_version+1
                  WHERE id='{ids['withdrawn']}';
                UPDATE user_account SET enabled=false WHERE id='{ids['account']}';
                COMMIT;""")
            after = observed(container, "issue113_test", ids)
            expect_observed(after, public_count="1", withdrawn="0", enabled="f")
            require_decision_evidence(after["remove_task"], after["enabled"])
            sql(container, "postgres", "CREATE DATABASE issue113_restored")
            command(["docker", "exec", "-i", "-u", "postgres", container, "pg_restore", "-U", "postgres",
                     "-d", "issue113_restored", "--exit-on-error"], input_data=backup.read_bytes())
            restored = observed(container, "issue113_restored", ids)
            expect_observed(restored, public_count="2", withdrawn="1", enabled="t")
            # 备份点之后的人工决定不能随早期备份一同消失，先重放并核对，再开放查询。
            require_decision_evidence(after["remove_task"], after["enabled"])
            sql(container, "issue113_restored", f"""BEGIN;
                SET LOCAL search_path=scholar,pg_catalog;
                SELECT set_config('sf.request_id',gen_random_uuid()::text,true),
                       set_config('sf.system_actor','issue113-recovery',true),
                       set_config('sf.reason','verified post-backup decision',true);
                UPDATE achievement SET visibility='private',record_version=record_version+1
                  WHERE id='{ids['withdrawn']}';
                UPDATE user_account SET enabled=false WHERE id='{ids['account']}';
                DELETE FROM search_snapshot;
                COMMIT;""")
            final = observed(container, "issue113_restored", ids)
            expect_observed(final, public_count="1", withdrawn="0", enabled="f")
            require_decision_evidence(final["remove_task"], final["enabled"])
            if int(final["cache_version"]) <= int(restored["cache_version"]):
                raise RehearsalError("恢复后公开缓存版本未前进")
            if (final["proof_refs"] != "1" or final["proof_refs"] != restored["proof_refs"]
                    or final["source_refs"] != restored["source_refs"]
                    or final["index_tasks"] != after["index_tasks"]):
                raise RehearsalError("恢复后的证明、来源引用或索引待办与决定不一致")
            if restored["snapshots"] != "1" or final["snapshots"] != "0":
                raise RehearsalError("旧检索快照未恢复或未清除")
            if node:
                check_hits(node, ALIAS, original)
                rebuild(node, container, "issue113_restored", {ids["retained"]}, initial=False)
                report["search_image"] = SEARCH_IMAGE
                report["checks"].append({"name": "rebuilt-alias-public-only", "passed": True})
            report["backup_sha256"] = backup_sha
            report["steps"] = [
                {"name": "before-backup", "public_count": int(before["public_count"])},
                {"name": "post-backup-decisions", "public_count": int(after["public_count"]), "remove_task": True},
                {"name": "restore-point", "public_count": int(restored["public_count"]), "quarantined": True},
                {"name": "verified-decisions-reapplied", "public_count": int(final["public_count"]),
                 "account_disabled": True, "sessions_revoked": True, "cache_version": int(final["cache_version"])},
            ]
        report["checks"].append({"name": "backup-restored-with-decisions", "passed": True})
        report["passed"] = True
        return report
    finally:
        subprocess.run(["docker", "stop", container], capture_output=True, check=False)


def main() -> int:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--output", type=Path)
    parser.add_argument("--search", action="store_true", help="在独立节点重建成果索引并切换别名")
    args = parser.parse_args()
    if args.output:
        args.output.parent.mkdir(parents=True, exist_ok=True)
        args.output.write_text('{"passed": false}\n', encoding="utf8")
    try:
        report = run(search=args.search)
    except RehearsalError as error:
        print(str(error), file=sys.stderr)
        return 1
    rendered = json.dumps(report, ensure_ascii=False, indent=2) + "\n"
    if args.output:
        args.output.write_text(rendered, encoding="utf-8")
    print(rendered, end="")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
