-- 从正式库独立核算 E2E-08。机构条件筛选成果，排名仍计入这些成果的其他机构。
-- 合作关系仅随年份、领域和机构变化，不受上方成果类型筛选影响。
WITH filters AS (SELECT * FROM jsonb_to_record(:'scope'::jsonb)
    AS f(year integer, institution uuid, domain uuid, type text)),
scoped AS (
    SELECT w.* FROM public_work w, filters f
    WHERE (f.year IS NULL OR w.year=f.year)
      AND (f.institution IS NULL OR EXISTS (SELECT FROM achievement_institution
           WHERE achievement_id=w.id AND institution_id=f.institution))
      AND (f.domain IS NULL OR EXISTS (SELECT FROM domain_assignment
           WHERE achievement_id=w.id AND domain_id=f.domain AND is_primary))
), selected AS (
    SELECT w.* FROM scoped w, filters f WHERE f.type IS NULL OR w.type=f.type
), authors AS (
    SELECT DISTINCT c.achievement_id, c.scholar_id FROM contribution c
    JOIN scholar s ON c.scholar_id=s.id WHERE c.confirmed AND s.is_public
), annual AS (
    SELECT w.year, count(DISTINCT w.id) AS works, count(DISTINCT a.scholar_id) AS scholars
    FROM selected w LEFT JOIN authors a ON a.achievement_id=w.id GROUP BY w.year
), ranks AS (
    SELECT i.id AS institution_id, i.name, count(DISTINCT w.id) AS count,
           rank() OVER (ORDER BY count(DISTINCT w.id) DESC) AS place
    FROM selected w JOIN achievement_institution ai ON ai.achievement_id=w.id
    JOIN institution i ON i.id=ai.institution_id WHERE i.is_public GROUP BY i.id
), papers AS (
    SELECT id FROM scoped WHERE type='paper'
), edges AS (
    SELECT a.scholar_id AS first_id, b.scholar_id AS second_id, count(DISTINCT p.id) AS weight
    FROM papers p JOIN authors a ON a.achievement_id=p.id JOIN authors b ON b.achievement_id=p.id
    WHERE a.scholar_id<b.scholar_id GROUP BY a.scholar_id,b.scholar_id
)
SELECT json_build_object(
    'version', (SELECT version FROM cache_epoch WHERE namespace='public'),
    'works', (SELECT count(*) FROM selected),
    'scholars', (SELECT count(DISTINCT scholar_id) FROM authors JOIN selected ON achievement_id=id),
    'years', COALESCE((SELECT json_agg(json_build_array(year,works,scholars) ORDER BY year) FROM annual),'[]'),
    'ranks', COALESCE((SELECT json_agg(r ORDER BY place,name COLLATE "C") FROM ranks r),'[]'),
    'papers', (SELECT count(*) FROM papers),
    'edges', COALESCE((SELECT json_agg(e ORDER BY weight DESC,first_id,second_id) FROM edges e),'[]')
);
