import { createAppClient } from '@/app/api'
import type { components } from '@/api/generated/schema'

type Schema = components['schemas']
type Statistics = Schema['Statistics']
export type Filters = Schema['Ranking']['filters']
export type Metric = Statistics['query']['metric']
type Dimension = Schema['DimensionValue']['dimension']
export const types = { paper: '论文', patent: '专利', project: '项目', award: '奖励' }

export async function loadReport(filters: Filters, signal: AbortSignal) {
  const api = createAppClient()
  const stats = async (
    dimension: Dimension,
    metric: Metric = 'achievement_count',
    scope = filters,
  ) =>
    (await api.get('/statistics', { signal, query: { ...scope, dimensions: [dimension], metric } }))
      .data
  const domains = stats('domain')
  const institutionsAll = stats('institution', 'achievement_count', {})
  const [
    works,
    scholars,
    byType,
    byDomain,
    allDomains,
    institutions,
    filteredInstitutions,
    ranking,
  ] = await Promise.all([
    stats('year'),
    stats('year', 'scholar_count'),
    stats('type'),
    domains,
    Object.keys(filters).length ? stats('domain', 'achievement_count', {}) : domains,
    institutionsAll,
    Object.keys(filters).length ? stats('institution') : institutionsAll,
    api
      .get('/statistics/institutions', { signal, query: { ...filters, limit: 10 } })
      .then((r) => r.data),
  ])
  if (
    [scholars, byType, byDomain, ranking, institutions, filteredInstitutions, allDomains].some(
      (s) => s.data_version !== works.data_version,
    )
  ) {
    throw new Error('统计期间公开资料已更新，请重新获取。')
  }
  return {
    works,
    scholars,
    byType,
    byDomain,
    ranking,
    institutions,
    filteredInstitutions,
    allDomains,
  }
}

export type Report = Awaited<ReturnType<typeof loadReport>>

export function groups(stats: Statistics) {
  return stats.groups.flatMap((g) => {
    const entry = g.values[0]
    return entry
      ? [{ ...entry, count: g.coverage === 'unknown' ? null : g.count, low: g.low_sample }]
      : []
  })
}

// 机构同名时显示足以区分两者的编号末位，筛选和关联始终使用完整编号。
export function options(stats: Statistics) {
  const rows = groups(stats).filter((row) =>
    /^[0-9a-f]{8}-(?:[0-9a-f]{4}-){3}[0-9a-f]{12}$/i.test(row.key),
  )
  const names = new Map<string, number>()
  const tails = new Map<string, number>()
  for (const { key, label } of rows) {
    names.set(label, (names.get(label) ?? 0) + 1)
    const tail = label + key.slice(-6)
    tails.set(tail, (tails.get(tail) ?? 0) + 1)
  }
  return new Map(
    rows.map(({ label, key }) => {
      const id = tails.get(label + key.slice(-6)) === 1 ? key.slice(-6) : key
      return [key, names.get(label) === 1 ? label : label + ' · ' + id]
    }),
  )
}
