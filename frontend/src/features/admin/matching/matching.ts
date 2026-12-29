import { ApiError, type createApiClient } from '@/api/client'
import type { components } from '@/api/generated/schema'

type Schema = components['schemas']
export type Candidate = Schema['Candidate']
export type Detail = Schema['MatchDetail']
export type Original = Schema['MatchOriginal']
export type Decision = Schema['MatchDecision']
export type Access = {
  api: ReturnType<typeof createApiClient>
  operator: string
  admin: boolean
  verify: () => Promise<boolean>
}

export const kinds = {
  achievement: '成果',
  scholar: '学者',
  institution: '机构',
  contribution_scholar: '署名与学者',
}
export const decisions = { pending: '待核实', accepted: '已采纳', rejected: '已驳回' }

const labels = new Map(
  Object.entries({
    high: '高分候选',
    conflict: '存在冲突',
    review: '需复核',
    independent: '独立记录',
    low_confidence: '证据不足',
    title: '题名',
    year: '年份',
    authors: '作者',
    venue_or_institution: '期刊或机构',
    source_consistency: '来源一致性',
    name: '姓名',
    institution: '机构',
    orcid: 'ORCID',
    coauthor: '合作者',
    domain: '研究领域',
    doi: 'DOI',
    issuing_scope: '发号范围',
    patent_application: '专利申请号',
    project_approval: '项目批准号',
    award: '奖励编号',
    source_record: '来源记录',
  }),
)

export function label(key: string) {
  return labels.get(key.toLowerCase()) ?? key
}

export function score(value: number | null) {
  return value === null ? '未评分' : value.toFixed(4)
}

export function problem(e: unknown) {
  return e instanceof ApiError ? e.message + ' 请求编号 ' + e.requestId : '操作未完成，请稍后重试。'
}

export function checkDetail(row: Candidate, data: Detail, requestId: string) {
  const { candidate: item, left_original: left, right_original: right } = data
  const signature = item.entity_type === 'contribution_scholar'
  if (
    item.candidate_id !== row.candidate_id ||
    item.entity_type !== row.entity_type ||
    item.left_id !== row.left_id ||
    item.right_id !== row.right_id ||
    left.object_id !== item.left_id ||
    right.object_id !== item.right_id ||
    left.kind !== (signature ? 'contribution' : item.entity_type) ||
    right.kind !== (signature ? 'scholar' : item.entity_type) ||
    (!signature && item.left_id === item.right_id)
  )
    throw new ApiError(200, 'INVALID_RESPONSE', requestId)
  return data
}

export function outdated(detail: Detail) {
  // 比对时尚未建档的快照为 0，只能与首次落库的第 1 版对应。
  const changed = (saved: number, current: number) => (saved === 0 ? 1 : saved) !== current
  return (
    changed(detail.left_original.version, detail.left_version) ||
    changed(detail.right_original.version, detail.right_version)
  )
}

export function acceptanceBlock(detail: Detail) {
  const { candidate, conflicts, feature_scores } = detail
  if (conflicts.length || candidate.evidence_level === 'conflict')
    return '两端资料存在冲突，解决冲突前不能采纳。'
  if (
    !['high', 'review'].includes(candidate.evidence_level) ||
    !candidate.score ||
    !feature_scores.some((item) => item.score !== null && item.score > 0) ||
    !detail.evidence_summary.trim()
  )
    return '证据不足，不能采纳。可返回列表，保留候选待后续核实。'
  return ''
}

export const readOptions = {
  gcTime: 0,
  retry: false,
  refetchOnWindowFocus: false,
  refetchOnReconnect: false,
}

// 另一侧的原件可能也曾并入保留对象。两端共有的来源不能唯一指定采用值。
export async function adoptionSource(
  api: Access['api'],
  detail: Detail,
  keepLeft: boolean,
  signal: AbortSignal,
) {
  const { left_original: left, right_original: right } = detail
  const other = keepLeft ? right : left
  if (!other.record_id) throw new Error('缺少原件编号')
  async function review(item: Original, version: number) {
    const { data, requestId } = await api.get('/achievement-reviews', {
      query: { q: item.object_id },
      signal,
    })
    const work = data.items.find((row) => row.achievement_id === item.object_id)
    if (!work || work.record_version !== version || work.title !== item.label)
      throw new ApiError(409, 'CONFLICT', requestId)
    return work.source_ids
  }
  const [original, leftSources, rightSources] = await Promise.all([
    api.get('/source-records/{record_id}', { path: { record_id: other.record_id }, signal }),
    review(left, detail.left_version),
    review(right, detail.right_version),
  ])
  const { record_id, source_id } = original.data
  const from = keepLeft ? rightSources : leftSources
  const to = keepLeft ? leftSources : rightSources
  if (record_id !== other.record_id || !from.includes(source_id))
    throw new ApiError(200, 'INVALID_RESPONSE', original.requestId)
  return to.includes(source_id) ? null : source_id
}
