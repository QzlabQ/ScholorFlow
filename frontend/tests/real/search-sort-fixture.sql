BEGIN;
SET LOCAL search_path = scholar, pg_catalog;
SELECT set_config('sf.request_id', gen_random_uuid()::text, true),
       set_config('sf.system_actor', 'issue98-fixture', true),
       set_config('sf.reason', 'isolated sort fixture', true);

INSERT INTO source_record(id, source_id, source_record_id, source_url, collected_at, last_seen_at, license_note, raw_ref, digest)
SELECT ('98000000-0000-4000-8000-' || lpad(n::text, 12, '0'))::uuid,
       '98000000-0000-4000-8000-000000000001', 'issue98-' || n,
       'https://example.invalid/issue98/' || n, now(), now(), 'synthetic',
       'synthetic/' || n, repeat(substr(md5(n::text), 1, 1), 64)
FROM generate_series(31, 33) AS n;
INSERT INTO achievement(id, type, title, title_normalized, primary_source_id, year, review_status, visibility)
VALUES ('98000000-0000-4000-8000-000000000501', 'project', '排序样本 A', '排序样本 A',
        '98000000-0000-4000-8000-000000000031', 2015, 'reviewed', 'public'),
       ('98000000-0000-4000-8000-000000000502', 'paper', '联调排序论文 B', '联调排序论文 B',
        '98000000-0000-4000-8000-000000000032', 2024, 'reviewed', 'public'),
       ('98000000-0000-4000-8000-000000000503', 'paper', '联调排序 C', '联调排序 C',
        '98000000-0000-4000-8000-000000000033', 2025, 'reviewed', 'public');
INSERT INTO achievement_source(achievement_id, record_id)
VALUES ('98000000-0000-4000-8000-000000000501', '98000000-0000-4000-8000-000000000031'),
       ('98000000-0000-4000-8000-000000000502', '98000000-0000-4000-8000-000000000032'),
       ('98000000-0000-4000-8000-000000000503', '98000000-0000-4000-8000-000000000033');
INSERT INTO research_project(achievement_id, funder, approval_no)
VALUES ('98000000-0000-4000-8000-000000000501', '合成基金', '联调排序');
INSERT INTO paper(achievement_id, doi)
VALUES ('98000000-0000-4000-8000-000000000502', '10.9800/sort-b'),
       ('98000000-0000-4000-8000-000000000503', '10.9800/sort-c');
COMMIT;
