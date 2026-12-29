import type { components } from '@/api/generated/schema'
import { type CorrectionApi, uuid, validEvidence } from './corrections'

export type Access = { api: CorrectionApi; verify: () => Promise<boolean> }
export type Detail = components['schemas']['CorrectionDetail']
export type Draft = components['schemas']['PrepareResolution']
export type Change = Draft['changes'][number]
export type Decision = components['schemas']['ResolveCorrection']
export type Field = Change['property']
export const labels = {
  title: '题名',
  year: '年份',
  doi: 'DOI',
  visibility: '公开范围',
  raw_name: '原始署名',
  scholar_id: '学者编号',
  institution_id: '机构编号',
  name: '名称',
  owner_id: '门户管理人账号编号',
}
export const fields: Record<Detail['target_type'], Field[]> = {
  achievement: ['title', 'year', 'doi', 'visibility'],
  scholar: ['name'],
  institution: ['name'],
  contribution: ['raw_name', 'scholar_id', 'institution_id'],
  portal: ['owner_id'],
}
export const nullable = new Set<Field>(['year', 'doi', 'scholar_id'])
export function validate(changes: Change[]) {
  if (!changes.length) return '请至少选择一项修订。'
  for (const { property, new_value: value, evidence_url } of changes) {
    if (!validEvidence(evidence_url)) return '请提供有效的修订证据网址。'
    if (value === null && nullable.has(property)) continue
    if (!value?.trim()) return '请填写' + labels[property] + '。'
    if (property.endsWith('_id') && !uuid.test(value)) return '请核对' + labels[property] + '格式。'
    if (property === 'year' && !/^\d{4}$/.test(value)) return '请填写四位年份。'
  }
}

export async function currentRecord(api: CorrectionApi, item: Detail, signal: AbortSignal) {
  const id = item.target_id
  switch (item.target_type) {
    case 'achievement': {
      const {
        data: { work },
      } = await api.get('/achievements/{achievement_id}', { path: { achievement_id: id }, signal })
      if (work.achievement_id === id)
        return {
          version: work.record_version,
          text: [work.title, work.year, ...work.identifiers].filter(Boolean).join(' · '),
          link: '/achievements/' + id,
        }
      break
    }
    case 'scholar': {
      const {
        data: { scholar },
      } = await api.get('/scholars/{scholar_id}', { path: { scholar_id: id }, signal })
      if (scholar.scholar_id === id)
        return {
          version: scholar.record_version,
          text: scholar.name,
          link: '/scholar-records/' + id,
        }
      break
    }
    case 'institution': {
      const {
        data: { institution },
      } = await api.get('/institutions/{institution_id}', { path: { institution_id: id }, signal })
      if (institution.institution_id === id)
        return {
          version: institution.record_version,
          text: institution.name,
          link: '/institutions/' + id,
        }
      break
    }
    case 'portal': {
      const { data } = await api.get('/portals/{portal_id}', { path: { portal_id: id }, signal })
      if (data.portal_id === id)
        return { version: data.version, text: data.scholar.name, link: '/scholars/' + id }
      break
    }
    case 'contribution':
      return null
  }
  throw new Error('资料编号不符')
}
