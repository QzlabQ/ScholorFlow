import type { components } from './generated/schema'

type Schema = components['schemas']
type Work = Schema['Work']

export function mockNetwork(
  url: URL,
  works: Work[],
): Omit<Schema['Network'], 'request_id' | 'schema_version'> {
  const params = url.searchParams
  const from = Number(params.get('year_from'))
  const to = Number(params.get('year_to'))
  const domains = params.getAll('domain_id')
  const institutions = params.getAll('institution_id')
  const authors = params.getAll('author_id')
  const minWeight = Number(params.get('min_weight') ?? 1)
  const nodeLimit = Number(params.get('node_limit') ?? 100)
  const rows = works
    .filter(
      (work) =>
        work.type === 'paper' &&
        work.visibility === 'public' &&
        (!from || (work.year !== null && work.year >= from)) &&
        (!to || (work.year !== null && work.year <= to)) &&
        (!domains.length || work.domains.some((item) => domains.includes(item.id))) &&
        (!institutions.length || work.institutions.some((item) => institutions.includes(item.id))),
    )
    .filter(
      (work, index, selected) =>
        selected.findIndex((item) => item.achievement_id === work.achievement_id) === index,
    )
    .filter(
      (work) =>
        !authors.length ||
        work.authors.some((author) => author.scholar_id && authors.includes(author.scholar_id)),
    )
  const names = new Map<string, string>()
  const weights = new Map<string, number>()
  for (const work of rows) {
    const people = new Map<string, string>()
    for (const author of work.authors)
      if (author.scholar_id) people.set(author.scholar_id, author.raw_name)
    const ids = Array.from(people.keys()).sort()
    for (const [id, name] of people) names.set(id, name)
    for (let i = 0; i < ids.length; i++)
      for (let j = i + 1; j < ids.length; j++) {
        const key = `${ids[i]}|${ids[j]}`
        weights.set(key, (weights.get(key) ?? 0) + 1)
      }
  }
  const candidates = Array.from(weights, ([key, weight]) => {
    const [first_id, second_id] = key.split('|') as [string, string]
    return { first_id, second_id, weight }
  }).sort(
    (a, b) =>
      b.weight - a.weight ||
      a.first_id.localeCompare(b.first_id) ||
      a.second_id.localeCompare(b.second_id),
  )
  const selected = new Set<string>()
  const edges: Schema['Network']['edges'] = []
  let truncated = false
  for (const edge of candidates) {
    if (edge.weight < minWeight) {
      truncated = true
      continue
    }
    const next = new Set([...selected, edge.first_id, edge.second_id])
    if (next.size > nodeLimit) {
      truncated = true
      continue
    }
    selected.add(edge.first_id)
    selected.add(edge.second_id)
    edges.push(edge)
  }
  return {
    sample_count: rows.length,
    data_version: 7,
    updated_at: '2026-11-15T10:00:00+08:00',
    calculated_at: '2026-11-15T10:01:00+08:00',
    method: '按公开论文编号去重，论文内每对已确认学者计一次。',
    nodes: Array.from(selected)
      .sort()
      .map((id) => ({ id, name: names.get(id) ?? id })),
    edges,
    truncated,
    low_sample: rows.length < 5,
    min_weight: minWeight,
    node_limit: nodeLimit,
    filters: {
      ...(from ? { year_from: from } : {}),
      ...(to ? { year_to: to } : {}),
      ...(domains.length ? { domain_id: domains } : {}),
      ...(institutions.length ? { institution_id: institutions } : {}),
      ...(authors.length ? { author_id: authors } : {}),
    },
  }
}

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
