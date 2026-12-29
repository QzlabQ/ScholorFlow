BEGIN;
SET LOCAL search_path = scholar, pg_catalog;
SELECT set_config('sf.request_id', gen_random_uuid()::text, true),
       set_config('sf.system_actor', 'issue98-fixture', true),
       set_config('sf.reason', 'isolated regression fixture', true);

INSERT INTO data_source(id, source_name, endpoint, license_note, verified_at, enabled)
VALUES ('98000000-0000-4000-8000-000000000001', 'issue98-synthetic', 'https://example.invalid/issue98', 'synthetic', now(), true);
INSERT INTO source_record(id, source_id, source_record_id, source_url, collected_at, last_seen_at, license_note, raw_ref, digest)
SELECT ('98000000-0000-4000-8000-' || lpad(n::text, 12, '0'))::uuid,
       '98000000-0000-4000-8000-000000000001', 'issue98-' || n,
       'https://example.invalid/issue98/' || n, now(), now(), 'synthetic',
       'synthetic/' || n, repeat(substr(md5(n::text), 1, 1), 64)
FROM (SELECT n FROM generate_series(11, 16) AS n
      UNION ALL SELECT n FROM generate_series(21, 25) AS n) AS records;

INSERT INTO institution(id, name, is_public)
VALUES ('98000000-0000-4000-8000-000000000101', '星河实验大学', true);
INSERT INTO scholar(id, name, is_public)
VALUES ('98000000-0000-4000-8000-000000000201', '李星河', true),
       ('98000000-0000-4000-8000-000000000202', '李星河', true);
INSERT INTO profile_source(scholar_id, record_id, display_allowed)
VALUES ('98000000-0000-4000-8000-000000000201', '98000000-0000-4000-8000-000000000014', true),
       ('98000000-0000-4000-8000-000000000202', '98000000-0000-4000-8000-000000000015', true);
INSERT INTO profile_source(institution_id, record_id, display_allowed)
VALUES ('98000000-0000-4000-8000-000000000101', '98000000-0000-4000-8000-000000000013', true);
INSERT INTO affiliation(scholar_id, institution_id, evidence_ref)
VALUES ('98000000-0000-4000-8000-000000000201', '98000000-0000-4000-8000-000000000101', 'synthetic');

INSERT INTO achievement(id, type, title, title_normalized, primary_source_id, year, review_status, visibility)
VALUES ('98000000-0000-4000-8000-000000000301', 'paper', '星河检索旧论文', '星河检索旧论文', '98000000-0000-4000-8000-000000000011', 2023, 'reviewed', 'public'),
       ('98000000-0000-4000-8000-000000000302', 'paper', '星河检索新论文 10.9800/old', '星河检索新论文 10.9800/old', '98000000-0000-4000-8000-000000000012', 2025, 'reviewed', 'public');
INSERT INTO achievement_source(achievement_id, record_id)
VALUES ('98000000-0000-4000-8000-000000000301', '98000000-0000-4000-8000-000000000011'),
       ('98000000-0000-4000-8000-000000000302', '98000000-0000-4000-8000-000000000012');
INSERT INTO paper(achievement_id, doi)
VALUES ('98000000-0000-4000-8000-000000000301', '10.9800/old'),
       ('98000000-0000-4000-8000-000000000302', '10.9800/new');
INSERT INTO contribution(achievement_id, raw_name, position_no, scholar_id, confirmed)
VALUES ('98000000-0000-4000-8000-000000000301', '李星河', 1, '98000000-0000-4000-8000-000000000201', true),
       ('98000000-0000-4000-8000-000000000302', '李星河', 1, '98000000-0000-4000-8000-000000000202', true);
INSERT INTO achievement_institution(achievement_id, institution_id)
VALUES ('98000000-0000-4000-8000-000000000301', '98000000-0000-4000-8000-000000000101'),
       ('98000000-0000-4000-8000-000000000302', '98000000-0000-4000-8000-000000000101');

INSERT INTO achievement(id, type, title, title_normalized, primary_source_id, year, review_status, visibility)
VALUES ('98000000-0000-4000-8000-000000000303', 'project', '联调项目样本', '联调项目样本',
        '98000000-0000-4000-8000-000000000016', 2021, 'reviewed', 'public');
INSERT INTO achievement_source(achievement_id, record_id)
VALUES ('98000000-0000-4000-8000-000000000303', '98000000-0000-4000-8000-000000000016');
INSERT INTO research_project(achievement_id, funder, approval_no)
VALUES ('98000000-0000-4000-8000-000000000303', '合成基金', 'issue98-project');
INSERT INTO achievement_institution(achievement_id, institution_id)
VALUES ('98000000-0000-4000-8000-000000000303', '98000000-0000-4000-8000-000000000101');

INSERT INTO achievement(id, type, title, title_normalized, primary_source_id, year, review_status, visibility)
SELECT ('98000000-0000-4000-8000-' || lpad((400+n)::text, 12, '0'))::uuid,
       'paper', '联调快照 ' || chr(64+n), '联调快照 ' || chr(64+n),
       ('98000000-0000-4000-8000-' || lpad((20+n)::text, 12, '0'))::uuid,
       2024, 'reviewed', 'public'
FROM generate_series(1, 5) AS n;
INSERT INTO achievement_source(achievement_id, record_id)
SELECT ('98000000-0000-4000-8000-' || lpad((400+n)::text, 12, '0'))::uuid,
       ('98000000-0000-4000-8000-' || lpad((20+n)::text, 12, '0'))::uuid
FROM generate_series(1, 5) AS n;
INSERT INTO paper(achievement_id, doi)
SELECT ('98000000-0000-4000-8000-' || lpad((400+n)::text, 12, '0'))::uuid,
       '10.9800/snapshot-' || lower(chr(64+n))
FROM generate_series(1, 5) AS n;
COMMIT;
