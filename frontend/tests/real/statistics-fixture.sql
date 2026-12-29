-- 独立空库中只写入两篇论文和一个项目。编号尾数与 E2E-08 的断言一致。
BEGIN;
SET LOCAL search_path = scholar, pg_catalog;
DO $$
BEGIN
    IF current_database() <> 'scholar_statistics_102'
       OR EXISTS (SELECT FROM achievement) OR EXISTS (SELECT FROM annual_coverage) THEN
        RAISE EXCEPTION 'E2E-08 只允许在专用空库中初始化样本';
    END IF;
END $$;

SELECT set_config('sf.request_id', gen_random_uuid()::text, true),
       set_config('sf.system_actor', 'issue102-fixture', true),
       set_config('sf.reason', 'E2E-08 synthetic sample', true);
CREATE FUNCTION pg_temp.id102(n integer) RETURNS uuid LANGUAGE sql AS $$
    SELECT ('10200000-0000-4000-8000-' || lpad(n::text, 12, '0'))::uuid
$$;

INSERT INTO data_source(id, source_name, endpoint, license_note, verified_at, enabled)
SELECT pg_temp.id102(n), 'issue102-' || n, 'https://example.invalid/102/' || n,
       'synthetic', now(), true
FROM generate_series(1, 2) AS n;
INSERT INTO source_record(id, source_id, source_record_id, source_url, collected_at,
                          last_seen_at, license_note, raw_ref, digest)
SELECT pg_temp.id102(n), pg_temp.id102(source), 'record-' || n,
       'https://example.invalid/102/' || n, now(), now(), 'synthetic', 'issue102/' || n,
       encode(sha256(convert_to('issue102-' || n, 'UTF8')), 'hex')
FROM (VALUES (11, 1), (12, 2), (13, 1), (14, 2)) AS records(n, source);

INSERT INTO institution(id, name, is_public) VALUES
    (pg_temp.id102(101), '云川大学', true), (pg_temp.id102(102), '海城大学', true);
INSERT INTO scholar(id, name, is_public) VALUES
    (pg_temp.id102(201), '林苗', true), (pg_temp.id102(202), '王宁', true),
    (pg_temp.id102(203), '陈安', true), (pg_temp.id102(204), '未公开学者', false);
INSERT INTO achievement(id, type, title, title_normalized, primary_source_id, year, review_status, visibility, classified)
SELECT pg_temp.id102(n), kind, title, title, pg_temp.id102(record), yr, 'reviewed', 'public', true
FROM (VALUES (301, 'paper', '双来源合著论文', 11, 2021),
             (302, 'paper', '第二篇合著论文', 13, 2024),
             (303, 'project', '独立项目', 14, 2024)) AS works(n, kind, title, record, yr);
INSERT INTO achievement_source(achievement_id, record_id) VALUES
    (pg_temp.id102(301), pg_temp.id102(11)), (pg_temp.id102(301), pg_temp.id102(12)),
    (pg_temp.id102(302), pg_temp.id102(13)), (pg_temp.id102(303), pg_temp.id102(14));
INSERT INTO paper(achievement_id, doi) VALUES
    (pg_temp.id102(301), '10.1020/example-a'), (pg_temp.id102(302), '10.1020/example-b');
INSERT INTO research_project(achievement_id, funder, approval_no)
VALUES (pg_temp.id102(303), '模拟基金', 'issue102-project');
INSERT INTO achievement_institution(achievement_id, institution_id)
SELECT pg_temp.id102(work), pg_temp.id102(org)
FROM (VALUES (301, 101), (301, 102), (302, 101), (303, 102)) AS links(work, org);

-- 第二篇调换作者次序。未公开学者和未确认署名不应进入人数和合作关系。
INSERT INTO contribution(achievement_id, raw_name, position_no, scholar_id, confirmed)
SELECT pg_temp.id102(work), s.name, pos, s.id, true
FROM (VALUES (301, 201, 1), (301, 202, 2), (301, 204, 3),
             (302, 202, 1), (302, 201, 2), (303, 203, 1)) AS names(work, author, pos)
JOIN scholar s ON s.id = pg_temp.id102(author);
INSERT INTO contribution(achievement_id, raw_name, position_no)
VALUES (pg_temp.id102(302), '待确认署名', 3);

INSERT INTO user_account(id, login_name, credential_ref, roles, enabled)
VALUES (pg_temp.id102(401), 'fixture102', 'synthetic-102', '{reviewer}', false);
INSERT INTO domain(id, code, name) VALUES (pg_temp.id102(501), 'E2E102', '合成样本领域');
INSERT INTO domain_assignment(achievement_id, domain_id, is_primary, reviewer_id, evidence)
SELECT id, pg_temp.id102(501), true, pg_temp.id102(401), 'E2E-08'
FROM achievement WHERE id IN (pg_temp.id102(301), pg_temp.id102(302), pg_temp.id102(303));

-- 覆盖证据按指标和筛选范围分开登记。2022 年已覆盖但无记录，2023 年无证据。
WITH scopes(yr, org, kind, field) AS (
    VALUES (-1, '', '', ''), (-1, '', '', pg_temp.id102(501)::text),
           (2021, '', '', ''), (2024, '', '', ''),
           (2024, pg_temp.id102(101)::text, '', ''), (2024, pg_temp.id102(102)::text, '', ''),
           (2024, '', 'PROJECT', ''), (2024, '', 'PAPER', '')
)
INSERT INTO annual_coverage(scope_digest, year, evidence_ref, verified_at)
SELECT encode(sha256(convert_to(concat_ws(chr(10),
           'statistics-v1', 'metric=' || metric, 'dimensions=YEAR', 'domain_mode=PRIMARY',
           'year_from=' || yr, 'year_to=' || yr, 'types=' || kind, 'domain_ids=' || field,
           'institution_ids=' || org, 'author_ids='), 'UTF8')), 'hex'),
       covered, 'issue102-sample', now()
FROM scopes CROSS JOIN (VALUES ('ACHIEVEMENT_COUNT'), ('SCHOLAR_COUNT')) AS metrics(metric)
CROSS JOIN (VALUES (2021), (2022), (2024)) AS years(covered)
WHERE yr = -1 OR yr = covered;
COMMIT;
