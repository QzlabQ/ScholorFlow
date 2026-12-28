import { Card, StatusBadge } from '@/components/ui'
import { decisions, kinds, label, score, type Detail, type Original } from './matching'

const join = (values: string[]) => values.join('、')
function rows(item: Original, current: number, missing: string[]) {
  return {
    名称或原署名: item.label,
    对象编号: item.object_id,
    '比对版本 / 当前版本': (item.version || '未生成') + ' / ' + current,
    标识: join(item.identifiers.map((id) => label(id.type) + ' · ' + id.value)),
    年份: item.year?.toString(),
    作者: join(item.authors),
    期刊或会议: item.venue,
    机构: join(item.institutions),
    任职记录: item.affiliations
      .map(
        (a) =>
          a.institution_id + '（' + (a.start ?? '起始未知') + ' 至 ' + (a.end ?? '结束未知') + '）',
      )
      .join('\n'),
    原件编号: item.record_id,
    来源: item.source_name,
    来源记录编号: item.source_record_id,
    原件地址: item.source_url,
    采集时间: item.collected_at,
    缺项: join(missing.map(label)) || '无',
  }
}

export function Comparison({ detail }: { detail: Detail }) {
  const { candidate, left_original, right_original, feature_scores, conflicts } = detail
  const signature = candidate.entity_type === 'contribution_scholar'
  const left = rows(left_original, detail.left_version, detail.missing_left)
  const right = rows(right_original, detail.right_version, detail.missing_right)
  return (
    <div className="grid gap-4">
      <Card>
        <div className="flex flex-wrap items-center gap-3">
          <h2 className="text-lg font-bold text-ink">{kinds[candidate.entity_type]}核实</h2>
          <StatusBadge tone="info" label={decisions[candidate.decision]} />
          <span className="ml-auto text-sm text-muted">算法 {candidate.algorithm_version}</span>
          <span className="font-semibold tabular-nums">匹配分 {score(candidate.score)}</span>
          <StatusBadge
            tone={conflicts.length ? 'danger' : 'neutral'}
            label={label(candidate.evidence_level)}
          />
        </div>
        <p className="mt-2 text-sm">{detail.evidence_summary}</p>
        <dl className="mt-3 flex flex-wrap gap-x-6 gap-y-2 text-sm">
          {feature_scores.map(({ feature, score: value }) => (
            <div key={feature} className="flex gap-2">
              <dt className="text-muted">{label(feature)}</dt>
              <dd className="font-semibold tabular-nums">{score(value)}</dd>
            </div>
          ))}
        </dl>
        {conflicts.length > 0 && (
          <p className="mt-3 rounded-(--radius-sm) bg-red-50 p-3 text-danger" role="alert">
            冲突项 {join(conflicts.map(label))}
          </p>
        )}
      </Card>
      <div className="overflow-hidden rounded-(--radius) border border-line bg-surface">
        <table className="w-full table-fixed text-left text-sm" aria-label="两端原件比对">
          <thead className="bg-ink text-white">
            <tr>
              <th scope="col" className="w-40 px-4 py-3">
                比对项目
              </th>
              <th scope="col" className="px-4 py-3">
                左侧 · {signature ? '原署名' : '原件'}
              </th>
              <th scope="col" className="px-4 py-3">
                右侧 · {signature ? '候选学者' : '原件'}
              </th>
            </tr>
          </thead>
          <tbody>
            {(Object.keys(left) as (keyof typeof left)[]).map((field) => {
              if (!left[field] && !right[field]) return null
              // 两个独立对象各有编号和版本，编号不同本身不构成资料差异。
              const different =
                !['对象编号', '原件编号', '来源记录编号', '比对版本 / 当前版本'].includes(field) &&
                left[field] !== right[field]
              return (
                <tr className="border-t border-line align-top" key={field}>
                  <th scope="row" className="px-4 py-2.5 text-ink">
                    {field}
                    {different && (
                      <span className="ml-2 inline-block text-xs font-normal whitespace-nowrap text-warning">
                        有差异
                      </span>
                    )}
                  </th>
                  {[left, right].map((side, i) => (
                    <td
                      key={i}
                      className={
                        'border-l border-line px-4 py-2.5 whitespace-pre-line wrap-anywhere' +
                        (different ? ' bg-amber-50/50' : '')
                      }
                    >
                      {side[field] || '未提供'}
                    </td>
                  ))}
                </tr>
              )
            })}
          </tbody>
        </table>
      </div>
    </div>
  )
}
