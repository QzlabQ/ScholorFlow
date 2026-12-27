"""DATA-06 在同一事务中还原模拟资料，保留数据库的约束和办理入口。"""

import secrets
from collections.abc import Iterable
from datetime import datetime
from uuid import UUID, uuid4

from argon2 import PasswordHasher
from psycopg import Connection, sql
from psycopg.types.json import Jsonb

from catalog import REFERENCE, Catalog, Row


def copy_rows(db: Connection, table: str, fields: str, rows: Iterable[Row]) -> None:
    columns = fields.split()
    statement = sql.SQL("COPY {} ({}) FROM STDIN").format(
        sql.Identifier(table), sql.SQL(",").join(map(sql.Identifier, columns))
    )
    with db.cursor().copy(statement) as stream:
        for row in rows:
            stream.write_row(tuple(row[key] for key in columns))


def workflow_timeline(db: Connection, data: Row) -> Row:
    # decide_claim 以数据库时间生成决定和通知。按同一个事务时刻平移模拟业务时间，
    # 保留创建、提交和通知之间的相对间隔，不修改样本、采集原件或既有记录。
    shift = db.execute("SELECT transaction_timestamp()").fetchone()[0] - REFERENCE
    timeline = {}
    for group in ("accounts", "claims", "corrections", "notifications"):
        timeline[group] = []
        for row in data[group]:
            shifted = row.copy()
            for key in ("created_at", "submitted_at", "updated_at"):
                if row.get(key):
                    shifted[key] = datetime.fromisoformat(row[key].replace("Z", "+00:00")) + shift
            timeline[group].append(shifted)
    return timeline


def accounts(db: Connection, rows: list[Row]) -> dict[str, str]:
    # 与 scholar-auth 的 Argon2Passwords 采用相同参数。额外模拟申请人不交付密码。
    presets = Catalog("minimal").accounts
    hasher = PasswordHasher(time_cost=2, memory_cost=19456, parallelism=1, salt_len=16, hash_len=32)
    delivery = {}
    for row in rows:
        password = secrets.token_urlsafe(24)
        ref = str(uuid4())
        db.execute("""
            INSERT INTO user_account(id,login_name,roles,enabled,created_at,credential_ref)
            VALUES (%(id)s,%(login_name)s,%(roles)s,%(enabled)s,%(created_at)s,%(ref)s)
        """, dict(row, ref=ref))
        db.execute("INSERT INTO account_credential(account_id,credential_ref,password_hash) VALUES (%s,%s,%s)",
                   (row["id"], ref, hasher.hash(password)))
        if row["login_name"] in presets:
            delivery[row["login_name"]] = password
    return delivery


def batches(db: Connection, data: Row) -> None:
    """先恢复历史采集和原件。之后的正式资料导入另记 seed 操作，不向历史批次追加变更。"""
    copy_rows(db, "data_source", "id source_name endpoint license_note verified_at enabled "
              "config_version min_interval_ms", data["sources"])
    records = [r for w in data["achievements"] for r in w["sources"]]
    copy_rows(db, "source_record", "id source_id source_record_id source_url collected_at "
              "last_seen_at license_note raw_ref digest", records)
    for task in data["tasks"]:
        args = dict(task, scope=Jsonb(task["scope"]), lease=uuid4(),
                    position=str(len(task["scope"]["record_ids"])))
        db.execute("""
            INSERT INTO collection_task(id,name,source_id,created_by,config_version,request_key,
                                        mode,scope,created_at,scheduled_at)
            VALUES (%(id)s,%(name)s,%(source_id)s,%(created_by)s,%(config_version)s,%(request_key)s,
                    %(mode)s,%(scope)s,%(created_at)s,least(now(),%(created_at)s::timestamptz))
        """, args)
        db.execute("""
            UPDATE collection_task SET state='running',lease_id=%(lease)s,
                lease_until=clock_timestamp()+interval '90 seconds',started_at=%(started_at)s
            WHERE id=%(id)s
        """, args)
        db.execute("""
            INSERT INTO processing_batch(id,task_id,source_id,batch_no,next_position,committed_at)
            VALUES (%(batch_id)s,%(id)s,%(source_id)s,1,%(position)s,%(finished_at)s)
        """, args)
        db.execute("SELECT confirm_batch(%(id)s,%(lease)s,%(batch_id)s,NULL)", args)
        db.execute("""
            UPDATE collection_task SET state='success',lease_id=NULL,lease_until=NULL,
                finished_at=%(finished_at)s WHERE id=%(id)s
        """, args)
    copy_rows(db, "processing_entry", "batch_id row_no source_id record_id raw_ref result rule_version",
              (dict(r, record_id=r["id"], result="accepted", rule_version=data["version"]) for r in records))


def catalog(db: Connection, data: Row) -> None:
    copy_rows(db, "institution", "id name country_code is_public", data["institutions"])
    copy_rows(db, "scholar", "id name is_public", data["scholars"])
    copy_rows(db, "affiliation", "id scholar_id institution_id start_on evidence_ref",
              (dict(a, scholar_id=s["id"]) for s in data["scholars"] for a in s["affiliations"]))
    copy_rows(db, "domain", "id code name parent_id enabled", data["domains"])
    works = data["achievements"]
    copy_rows(db, "achievement", "id type title title_normalized year primary_source_id "
              "review_status visibility record_version classified", works)
    copy_rows(db, "achievement_source", "achievement_id record_id",
              (dict(achievement_id=w["id"], record_id=r["id"]) for w in works for r in w["sources"]))
    for kind, table, columns in (
        ("paper", "paper", "doi venue"),
        ("patent", "patent", "country_code application_no"),
        ("project", "research_project", "funder approval_no start_on end_on"),
        ("award", "award", "issuer award_year award_no grade"),
    ):
        copy_rows(db, table, "achievement_id " + columns,
                  (dict(w["detail"], achievement_id=w["id"]) for w in works if w["type"] == kind))
    copy_rows(db, "patent_document", "patent_id kind_code publication_no published_on record_id",
              (dict(doc, patent_id=w["id"], record_id=w["primary_source_id"])
               for w in works for doc in w["detail"].get("documents", [])))
    copy_rows(db, "domain_assignment", "achievement_id domain_id is_primary reviewer_id evidence",
              (dict(w["domain_assignment"], achievement_id=w["id"]) for w in works))
    copy_rows(db, "contribution", "id achievement_id raw_name position_no scholar_id confirmed",
              (dict(c, achievement_id=w["id"]) for w in works for c in w["contributions"]))
    copy_rows(db, "contribution_institution", "contribution_id institution_id",
              (dict(contribution_id=c["id"], institution_id=i)
               for w in works for c in w["contributions"] for i in c["institution_ids"]))
    copy_rows(db, "achievement_institution", "achievement_id institution_id",
              (dict(achievement_id=w["id"], institution_id=i) for w in works for i in w["institution_ids"]))
    copy_rows(db, "scholar_portal", "id scholar_id", data["portals"])
    copy_rows(db, "portal_item", "portal_id achievement_id visibility version",
              (dict(item, portal_id=p["id"]) for p in data["portals"] for item in p["items"]))
    profiles(db, data)


def link_evidence(db: Connection, request: UUID, data: Row) -> None:
    # work_change 已写主要原件。复跑旧版导入时也只补同一份样本的初始版本，不引用后来追加的原件。
    extra = [(work["id"], record["id"]) for work in data["achievements"]
             for record in work["sources"] if record["id"] != work["primary_source_id"]]
    if extra:
        db.cursor().executemany("""
            INSERT INTO update_source(update_id,record_id)
            SELECT u.id,%s FROM update_record u JOIN audit_log l ON l.id=u.audit_id
            WHERE l.request_id=%s AND l.system_actor='seed' AND u.entity_type='achievement'
              AND u.entity_id=%s AND u.to_version=1
            ON CONFLICT (update_id,record_id) DO NOTHING
        """, [(record, request, work) for work, record in extra])


def profiles(db: Connection, data: Row) -> None:
    db.execute("CREATE TEMP TABLE seed_profiles(kind text,id uuid) ON COMMIT DROP")
    copy_rows(db, "seed_profiles", "kind id",
              (dict(kind=k, id=row["id"]) for k in ("institution", "scholar") for row in data[k + "s"]))
    # 仅登记本次正式导入的公开署名和机构出处，绝不回填开发库中的其他资料。
    for kind, relation in (("scholar", "contribution"), ("institution", "achievement_institution")):
        db.execute(sql.SQL("""
            INSERT INTO profile_source({field},record_id,display_allowed)
            SELECT DISTINCT c.{field},a.primary_source_id,true
            FROM {relation} c JOIN achievement a ON a.id=c.achievement_id
            JOIN audit_log l ON l.object_id=a.id AND l.object_type='achievement'
            WHERE l.request_id=current_setting('sf.request_id')::uuid AND c.{field} IS NOT NULL
        """).format(field=sql.Identifier(kind + "_id"), relation=sql.Identifier(relation)))
    db.execute("""
        WITH logs AS (
            INSERT INTO audit_log(request_id,object_type,object_id,system_actor,action,reason)
            SELECT current_setting('sf.request_id')::uuid,kind,id,'seed','INSERT','模拟资料'
            FROM seed_profiles RETURNING id,object_type,object_id
        ), changes AS (
            INSERT INTO update_record(entity_type,entity_id,to_version,audit_id,reason)
            SELECT object_type,object_id,1,id,'模拟资料' FROM logs RETURNING id
        )
        INSERT INTO index_task(update_id,action) SELECT id,'upsert' FROM changes
    """)


def workflows(db: Connection, data: Row) -> None:
    automatic = set()
    for claim in data["claims"]:
        db.execute("""
            INSERT INTO claim_application(id,portal_id,applicant_id,statement,created_at)
            VALUES (%(id)s,%(portal_id)s,%(applicant_id)s,%(statement)s,%(created_at)s)
        """, claim)
        db.execute("""
            INSERT INTO claim_submission(application_id,applicant_id,material_version,request_key,
                statement,evidence_refs,submitted_at,institution_url,consent)
            VALUES (%(id)s,%(applicant_id)s,%(material_version)s,%(request_key)s,%(statement)s,
                    %(evidence_refs)s,%(submitted_at)s,%(institution_url)s,%(consent)s)
        """, claim)
        for state in ("submitted", "verifying", "reviewing"):
            db.execute("UPDATE claim_application SET state=%s,version=version+1 WHERE id=%s",
                       (state, claim["id"]))
            if state == claim["state"]:
                break
        else:
            actor = claim["reviewer_id"] or claim["applicant_id"]
            db.execute("SELECT decide_claim(%s,4,%s,%s,%s,%s)",
                       (claim["id"], actor, claim["state"], claim["decision_reason"], claim["audit_id"]))
            automatic.add(claim["id"])

    for case in data["corrections"]:
        db.execute("""
            INSERT INTO correction_request(id,receipt_no,receipt_digest,request_key,reporter_id,
                target_type,target_id,expected_version,issue_type,reason,evidence_ref,created_at)
            VALUES (%(id)s,%(receipt_no)s,%(digest)s,%(request_key)s,%(reporter_id)s,%(target_type)s,
                %(target_id)s,%(expected_version)s,%(issue_type)s,%(reason)s,%(evidence_ref)s,%(created_at)s)
        """, dict(case, digest=secrets.token_hex(32)))
        if case["state"] != "submitted":
            db.execute("UPDATE correction_request SET state='processing',handler_id=%s WHERE id=%s",
                       (case["handler_id"], case["id"]))
        if case["state"] == "rejected":
            db.execute("UPDATE correction_request SET state='rejected',decision_reason=%s WHERE id=%s",
                       (case["decision_reason"], case["id"]))

    claims = {c["id"] for c in data["claims"]}
    for note in data["notifications"]:
        if note["target_id"] in automatic:
            if db.execute("""
                SELECT count(*) FROM notification_event
                WHERE target_id=%(target_id)s AND recipient_id=%(recipient_id)s AND status=%(status)s
            """, note).fetchone()[0] != 1:
                raise ValueError("claim notification")
            continue
        db.execute("""
            INSERT INTO audit_log(id,request_id,object_type,object_id,system_actor,action,reason,created_at)
            VALUES (%(audit_id)s,current_setting('sf.request_id')::uuid,%(kind)s,%(target_id)s,
                    'seed',%(status)s,'模拟办理记录',%(created_at)s)
        """, dict(note, kind="claim" if note["target_id"] in claims else "correction"))
        db.execute("""
            INSERT INTO notification_event(id,audit_id,recipient_id,target_id,status,created_at)
            VALUES (%(id)s,%(audit_id)s,%(recipient_id)s,%(target_id)s,%(status)s,%(created_at)s)
        """, note)
