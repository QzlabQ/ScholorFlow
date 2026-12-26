SET LOCAL search_path=scholar,pg_catalog;

CREATE OR REPLACE FUNCTION account_changed() RETURNS trigger LANGUAGE plpgsql
 SET search_path=pg_catalog,scholar AS $$
BEGIN
 NEW.version:=OLD.version+1;
 IF (NEW.enabled,NEW.roles,NEW.credential_ref) IS DISTINCT FROM (OLD.enabled,OLD.roles,OLD.credential_ref) THEN
   UPDATE access_session SET revoked_at=GREATEST(clock_timestamp(),issued_at)
    WHERE account_id=OLD.id AND revoked_at IS NULL;
 END IF;
 RETURN NEW;
END $$;

CREATE OR REPLACE FUNCTION password_changed() RETURNS trigger LANGUAGE plpgsql
 SET search_path=pg_catalog,scholar AS $$
BEGIN
 IF TG_OP='UPDATE' THEN
   IF (NEW.account_id,NEW.credential_ref) IS DISTINCT FROM (OLD.account_id,OLD.credential_ref) THEN
     RAISE EXCEPTION '不能把凭据转给另一个账号';
   END IF;
   NEW.changed_at:=clock_timestamp();
 END IF;
 UPDATE user_account SET version=version+1 WHERE id=OLD.account_id;
 UPDATE access_session SET revoked_at=GREATEST(clock_timestamp(),issued_at)
  WHERE account_id=OLD.account_id AND revoked_at IS NULL;
 IF TG_OP='DELETE' THEN RETURN OLD; END IF;
 RETURN NEW;
END $$;
