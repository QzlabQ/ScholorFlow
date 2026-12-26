BEGIN;
SET LOCAL search_path=scholar,pg_catalog;

-- 旧版本没有关系变更时间，首次以升级时刻为准。
ALTER TABLE cache_epoch ADD COLUMN updated_at timestamptz NOT NULL DEFAULT clock_timestamp();
COMMENT ON COLUMN cache_epoch.updated_at IS '当前版本的更新时间';

CREATE FUNCTION stamp_cache_epoch() RETURNS trigger LANGUAGE plpgsql
SET search_path=pg_catalog AS $$
BEGIN
    NEW.updated_at := clock_timestamp();
    RETURN NEW;
END$$;

CREATE TRIGGER cache_epoch_updated BEFORE UPDATE OF version ON cache_epoch
FOR EACH ROW WHEN (NEW.version IS DISTINCT FROM OLD.version)
EXECUTE FUNCTION stamp_cache_epoch();
COMMIT;
