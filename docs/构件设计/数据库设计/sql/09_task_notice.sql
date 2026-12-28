BEGIN;
SET LOCAL search_path=scholar,pg_catalog;

-- 仅由后台任务耗尽重试时的审计记录触发，采集账号无需读取用户角色。
CREATE FUNCTION scholar.notify_task_exhausted() RETURNS trigger
LANGUAGE plpgsql SECURITY DEFINER SET search_path = pg_catalog, scholar, pg_temp AS $$
BEGIN
    INSERT INTO scholar.notification_event(audit_id, recipient_id, target_id, status)
    SELECT NEW.id, a.id, t.id, 'stopped'
    FROM scholar.collection_task t CROSS JOIN scholar.user_account a
    WHERE t.id=NEW.object_id AND t.state='stopped' AND t.retry_count=3
      AND t.failed_at IS NOT NULL AND NOT t.stop_requested
      AND a.enabled AND 'admin'=ANY(a.roles);
    RETURN NEW;
END$$;
REVOKE ALL ON FUNCTION scholar.notify_task_exhausted() FROM PUBLIC;

CREATE TRIGGER task_exhausted_notice AFTER INSERT ON scholar.audit_log
FOR EACH ROW WHEN (NEW.object_type='collection_task' AND NEW.action='retry_exhausted'
                   AND NEW.system_actor='collection-worker')
EXECUTE FUNCTION scholar.notify_task_exhausted();
COMMIT;
