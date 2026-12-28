-- 由迁移账号在结构迁移完成后用 psql 执行。只传入角色名，不传业务口令。
\set ON_ERROR_STOP on
\getenv web SF_DB_WEB_USER
\getenv worker SF_DB_WORKER_USER
BEGIN;
SET LOCAL search_path = scholar, pg_catalog;
SELECT count(*) = 2 AND bool_and(rolcanlogin AND NOT rolsuper AND NOT rolcreaterole
    AND NOT rolcreatedb AND NOT rolbypassrls AND rolname <> current_user)
    AND NOT pg_has_role(:'web', :'worker', 'MEMBER')
    AND NOT pg_has_role(:'worker', :'web', 'MEMBER')
    AND NOT has_database_privilege(:'web', current_database(), 'CREATE')
    AND NOT has_database_privilege(:'worker', current_database(), 'CREATE')
    AND NOT pg_has_role(:'web', current_user, 'MEMBER')
    AND NOT pg_has_role(:'worker', current_user, 'MEMBER') AS separate_roles
FROM pg_roles WHERE rolname IN (:'web', :'worker') \gset
\if :separate_roles
\else
    DO $$ BEGIN RAISE EXCEPTION 'SF_DB_WEB_USER and SF_DB_WORKER_USER require separate restricted roles'; END $$;
\endif

REVOKE ALL ON SCHEMA scholar FROM PUBLIC, :"web", :"worker";
REVOKE ALL ON ALL TABLES IN SCHEMA scholar FROM PUBLIC, :"web", :"worker";
REVOKE ALL ON ALL FUNCTIONS IN SCHEMA scholar FROM PUBLIC, :"web", :"worker";
GRANT USAGE ON SCHEMA scholar TO :"web", :"worker";

-- 正式资料、来源追溯及触发器写入的版本、审计与索引待办。
GRANT SELECT, INSERT, UPDATE ON institution, institution_alias, scholar, affiliation,
    domain, achievement, achievement_source, paper, patent, patent_document,
    research_project, award, contribution, contribution_institution,
    achievement_institution, domain_assignment, profile_source TO :"web", :"worker";
GRANT SELECT, INSERT ON audit_log, update_record, update_source, index_task,
    notification_event, annual_coverage TO :"web", :"worker";
GRANT SELECT, UPDATE ON cache_epoch TO :"web", :"worker";
GRANT SELECT ON collection_task, public_work, batch_summary, task_progress, data_source, source_config,
    source_import, source_record, processing_batch, processing_entry, task_attempt,
    match_candidate, scholar_portal TO :"web", :"worker";

-- 网站负责认证、证明、人工决定、来源管理和查询。不能领取批次或推进索引。
GRANT SELECT, INSERT, UPDATE ON user_account, account_credential, access_session,
    claim_application, claim_draft, portal_item, correction_request, request_receipt TO :"web";
GRANT SELECT, INSERT ON claim_attachment, claim_submission, submission_attachment,
    correction_revision, merge_event, search_snapshot TO :"web";
GRANT SELECT ON valid_session, public_portal_item, institution_ranking, collaboration TO :"web";
GRANT INSERT ON source_import, source_config TO :"web";
GRANT INSERT, UPDATE ON data_source, scholar_portal TO :"web";
GRANT UPDATE ON match_candidate TO :"web";
GRANT UPDATE (rollback_log_id) ON merge_event TO :"web";
GRANT UPDATE (read_at) ON notification_event TO :"web";
GRANT INSERT, UPDATE (next_run_at, stop_requested, state, finished_at, retry_count)
    ON collection_task TO :"web";
GRANT DELETE ON claim_draft, claim_attachment, search_snapshot TO :"web";
-- 署名单位纠错后，网站移除该成果不再使用的机构关联。
GRANT DELETE ON achievement_institution TO :"web";
GRANT EXECUTE ON FUNCTION decide_claim(uuid,bigint,uuid,text,text,uuid),
    control_task(uuid,bigint,uuid,text,uuid), verify_work_page(uuid,text,integer,uuid[]) TO :"web";

-- 采集端只读取投递需要的账号字段，不读会话、密码或认领材料。
GRANT SELECT (id, enabled, email) ON user_account TO :"worker";
-- PostgreSQL 行锁要求至少一列 UPDATE。只授权不可改写的来源编号，配置仍由网站管理。
CREATE OR REPLACE TRIGGER source_id_readonly BEFORE UPDATE OF id ON data_source
    FOR EACH ROW EXECUTE FUNCTION prevent_rewrite();
GRANT UPDATE (id) ON data_source TO :"worker";

-- 由触发器在受限搜索路径内锁定通知、校验重试和人工重发资格。
-- 不向 worker 开放通知修改、账号角色读取或指定人工重发人的权限。
ALTER FUNCTION scholar.check_delivery() SET search_path = pg_catalog, scholar, pg_temp;
ALTER FUNCTION scholar.check_delivery() SECURITY DEFINER;
GRANT SELECT, INSERT ON delivery_attempt TO :"web";
GRANT SELECT, INSERT (event_id, channel, attempt_no, state, scheduled_at),
    UPDATE (state, attempted_at, error_code, scheduled_at) ON delivery_attempt TO :"worker";

GRANT INSERT ON processing_batch, processing_entry, match_candidate TO :"worker";
GRANT INSERT, UPDATE ON source_record, task_attempt TO :"worker";
GRANT UPDATE ON collection_task, index_task TO :"worker";
GRANT EXECUTE ON FUNCTION confirm_batch(uuid,uuid,uuid,text) TO :"worker";
COMMIT;
