import type { components } from './generated/schema'

type Schema = components['schemas']
type Work = Schema['Work']

// 仅模拟统计页使用的单维查询。示例中 2022 年已核实为空，2023 年缺少覆盖依据。
export function mockStatistics(url: URL, works: Work[]) {
  const params = url.searchParams
  const from = Number(params.get('year_from'))
  const to = Number(params.get('year_to'))
  const institution = params.get('institution_id')
  const domain = params.get('domain_id')
  const labels = { paper: '论文', project: '项目', patent: '专利', award: '奖励' }
  const types = (Object.keys(labels) as Work['type'][]).filter((key) =>
    params.getAll('type').includes(key),
  )
  const filters = {
    ...(from ? { year_from: from } : {}),
    ...(to ? { year_to: to } : {}),
    ...(institution ? { institution_id: [institution] } : {}),
    ...(domain ? { domain_id: [domain] } : {}),
    ...(types.length ? { type: types } : {}),
  }
  const rows = works.filter(
    (w) =>
      (!from || (w.year !== null && w.year >= from)) &&
      (!to || (w.year !== null && w.year <= to)) &&
      (!types.length || types.includes(w.type)) &&
      (!institution || w.institutions.some((i) => i.id === institution)) &&
      (!domain || w.domains[0]?.id === domain),
  )
  const meta = {
    sample_count: rows.length,
    unassigned_count: rows.filter((w) => !w.institutions.length).length,
    updated_at: '2026-11-15T10:00:00+08:00',
    calculated_at: '2026-11-15T10:01:00+08:00',
    data_version: 7,
    method: '模拟公开资料，按成果或学者编号去重。',
  }
  const metric = params.get('metric') === 'scholar_count' ? 'scholar_count' : 'achievement_count'
  const count = (items: Work[]) =>
    metric === 'achievement_count'
      ? items.length
      : new Set(items.flatMap((w) => w.authors.map((a) => a.scholar_id).filter(Boolean))).size
  const ranking = url.pathname.endsWith('/institutions')
  const dim = params.get('dimensions')
  const dimension =
    ranking || dim === 'institution'
      ? 'institution'
      : dim === 'type' || dim === 'domain'
        ? dim
        : 'year'
  const buckets = new Map<string, { label: string; items: Work[] }>()
  if (dimension === 'year' && rows.length) {
    for (let year = from || 2022; year <= (to || 2026); year++) {
      buckets.set(String(year), { label: year + ' 年', items: [] })
    }
  }
  for (const work of rows) {
    const entries =
      dimension === 'year'
        ? [{ id: String(work.year ?? 'unknown'), name: work.year ? work.year + ' 年' : '年份未知' }]
        : dimension === 'type'
          ? [{ id: work.type, name: labels[work.type] }]
          : dimension === 'domain'
            ? work.domains.slice(0, 1)
            : work.institutions
    for (const item of entries) {
      const bucket = buckets.get(item.id) ?? { label: item.name, items: [] as Work[] }
      bucket.items.push(work)
      buckets.set(item.id, bucket)
    }
  }
  if (ranking) {
    const sorted = Array.from(buckets, ([institution_id, { label: name, items }]) => ({
      institution_id,
      name,
      count: items.length,
    })).sort((a, b) => b.count - a.count || a.name.localeCompare(b.name, 'zh-CN'))
    const limit = Number(params.get('limit') ?? 10)
    const items = sorted
      .slice(0, limit)
      .map((item) => ({ ...item, place: 1 + sorted.filter((i) => i.count > item.count).length }))
    return { ...meta, filters, items, truncated: sorted.length > limit }
  }
  const groups = Array.from(buckets, ([key, { label, items }]): Schema['Group'] => {
    const unknown =
      dimension === 'year' &&
      key !== 'unknown' &&
      (Number(key) < 2022 || key === '2023' || Number(key) > 2026)
    const value = unknown ? null : count(items)
    return {
      values: [{ dimension, key, label }],
      count: value,
      coverage: unknown ? 'unknown' : 'known',
      low_sample: value !== null && value < 5,
    }
  })
  const query: Schema['Statistics']['query'] = {
    ...filters,
    dimensions: [dimension],
    metric,
    domain_mode: 'primary',
  }
  return { ...meta, groups, total: count(rows), query }
}
