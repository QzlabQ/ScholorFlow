-- 已入库原件和候选沿用原引用，缺失的历史证据留空。
BEGIN;
SET LOCAL search_path=scholar,pg_catalog;
ALTER TABLE source_record ADD COLUMN match_input jsonb;
COMMENT ON COLUMN source_record.match_input IS '清洗规则版本、来源编号范围与比对输入';
ALTER TABLE match_candidate ADD COLUMN evidence jsonb;
COMMENT ON COLUMN match_candidate.evidence IS '候选生成时的两端版本、资料与比对依据';
COMMIT;
