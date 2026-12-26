-- 在 04_contract.sql 之后执行。密码验证值只允许认证服务访问。
BEGIN;
SET LOCAL search_path=scholar,pg_catalog;

ALTER TABLE user_account
 ADD COLUMN display_name text CHECK (length(btrim(display_name)) BETWEEN 1 AND 80 AND length(display_name)<=80),
 ADD COLUMN email text CHECK (length(btrim(email)) BETWEEN 1 AND 254 AND length(email)<=254),
 ADD COLUMN institution_name text CHECK (length(btrim(institution_name)) BETWEEN 1 AND 200 AND length(institution_name)<=200),
 ADD COLUMN version bigint NOT NULL DEFAULT 1 CHECK (version>0),
 ADD UNIQUE (id,credential_ref);
COMMENT ON COLUMN user_account.display_name IS '个人显示名，未填写时使用登录名';
COMMENT ON COLUMN user_account.email IS '本人填写的可选邮箱，未经核实，不作为登录凭据';
COMMENT ON COLUMN user_account.institution_name IS '用户自述单位，不改变学者及署名机构';
COMMENT ON COLUMN user_account.version IS '账号资料、权限或密码变更后的版本';

CREATE TABLE account_credential (
 account_id uuid PRIMARY KEY,
 credential_ref text NOT NULL UNIQUE CHECK (btrim(credential_ref)<>''),
 password_hash text NOT NULL CHECK (password_hash LIKE '$argon2id$%'),
 changed_at timestamptz NOT NULL DEFAULT clock_timestamp(),
 FOREIGN KEY (account_id,credential_ref) REFERENCES user_account(id,credential_ref)
);
REVOKE ALL ON account_credential FROM PUBLIC;
COMMENT ON TABLE account_credential IS '受限的账号密码验证资料';
COMMENT ON COLUMN account_credential.account_id IS '对应的唯一账号';
COMMENT ON COLUMN account_credential.credential_ref IS '注册时生成的凭据引用，必须与账号记录一致';
COMMENT ON COLUMN account_credential.password_hash IS '含独立随机盐和参数的 Argon2id 编码值';
COMMENT ON COLUMN account_credential.changed_at IS '最近一次设置密码的时间';

CREATE FUNCTION account_changed() RETURNS trigger LANGUAGE plpgsql
 SET search_path=pg_catalog,scholar AS $$
BEGIN
 NEW.version:=OLD.version+1;
 IF (NEW.enabled,NEW.roles,NEW.credential_ref) IS DISTINCT FROM (OLD.enabled,OLD.roles,OLD.credential_ref) THEN
   UPDATE access_session SET revoked_at=GREATEST(clock_timestamp(),issued_at)
    WHERE account_id=OLD.id AND revoked_at IS NULL;
 END IF;
 RETURN NEW;
END $$;
CREATE TRIGGER account_version BEFORE UPDATE ON user_account
 FOR EACH ROW EXECUTE FUNCTION account_changed();

CREATE FUNCTION password_changed() RETURNS trigger LANGUAGE plpgsql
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
CREATE TRIGGER password_revocation BEFORE UPDATE OR DELETE ON account_credential
 FOR EACH ROW EXECUTE FUNCTION password_changed();
COMMIT;
