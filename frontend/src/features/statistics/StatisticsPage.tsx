import { useEffect, useState, type FormEvent } from 'react'
import { ApiError } from '@/api/client'
import { Button, ErrorState, Input, LoadingState } from '@/components/ui'
import { PublicLayout } from '@/layouts/PublicLayout'
import { Chart, type Point } from './Chart'
import { CollaborationNetwork } from './CollaborationNetwork'
import {
  groups,
  loadReport,
  options,
  types,
  type Filters,
  type Report,
  type Metric,
} from './report'

const panel = 'rounded-(--radius) border border-line bg-surface p-5'
const heading = 'text-lg font-bold text-ink'
const select = 'h-10 w-full rounded-(--radius-sm) border border-line bg-surface px-3'

function FilterBar({
  report,
  filters,
  apply,
}: {
  report: Report
  filters: Filters
  apply: (f: Filters) => void
}) {
  const [error, setError] = useState('')
  const [changed, setChanged] = useState(false)
  function submit(event: FormEvent<HTMLFormElement>) {
    event.preventDefault()
    const form = new FormData(event.currentTarget)
    const from = String(form.get('from') ?? '').trim()
    const to = String(form.get('to') ?? '').trim()
    if ([from, to].some((year) => year && (!/^[0-9]{4}$/.test(year) || Number(year) < 1800))) {
      setError('请输入 1800 至 9999 之间的四位年份。')
      return
    }
    if (from && to && from > to) {
      setError('起始年份不能晚于结束年份。')
      return
    }
    const institution = String(form.get('institution') ?? '')
    const domain = String(form.get('domain') ?? '')
    const selected = (Object.keys(types) as (keyof typeof types)[]).filter((type) => form.has(type))
    apply({
      ...(from ? { year_from: Number(from) } : {}),
      ...(to ? { year_to: Number(to) } : {}),
      ...(institution ? { institution_id: [institution] } : {}),
      ...(domain ? { domain_id: [domain] } : {}),
      ...(selected.length ? { type: selected } : {}),
    })
  }
  return (
    <form
      aria-label="统计筛选"
      onSubmit={submit}
      onChange={() => {
        setChanged(true)
        setError('')
      }}
      className={panel}
    >
      <div className="grid grid-cols-[120px_120px_1fr_1fr_auto] items-end gap-4">
        <Input
          className="w-full min-w-0"
          label="起始年份"
          name="from"
          inputMode="numeric"
          placeholder="不限"
          defaultValue={filters.year_from}
        />
        <Input
          className="w-full min-w-0"
          label="结束年份"
          name="to"
          inputMode="numeric"
          placeholder="不限"
          defaultValue={filters.year_to}
        />
        <label className="grid min-w-0 gap-1.5">
          <b>机构</b>
          <select className={select} name="institution" defaultValue={filters.institution_id?.[0]}>
            <option value="">全部机构</option>
            {Array.from(options(report.institutions), ([id, label]) => (
              <option key={id} value={id}>
                {label}
              </option>
            ))}
          </select>
        </label>
        <label className="grid min-w-0 gap-1.5">
          <b>主领域</b>
          <select className={select} name="domain" defaultValue={filters.domain_id?.[0]}>
            <option value="">全部领域</option>
            {Array.from(options(report.allDomains), ([id, label]) => (
              <option key={id} value={id}>
                {label}
              </option>
            ))}
          </select>
        </label>
        <div className="flex gap-2">
          <Button className="h-10" type="submit">
            更新统计
          </Button>
          <Button className="h-10" variant="secondary" onClick={() => apply({})}>
            重置
          </Button>
        </div>
      </div>
      <fieldset className="mt-4 flex gap-6">
        <legend className="float-left mr-6 font-semibold">成果类型</legend>
        {Object.entries(types).map(([k, v]) => (
          <label key={k} className="flex items-center gap-2">
            <input
              type="checkbox"
              name={k}
              className="size-4 accent-primary"
              defaultChecked={filters.type?.some((t) => t === k)}
            />
            {v}
          </label>
        ))}
        <span className="text-muted">不选则统计全部类型</span>
      </fieldset>
      {changed && !error && (
        <p className="mt-2 text-primary" role="status">
          筛选条件已更改，点击“更新统计”后图表才会变化。
        </p>
      )}
      {error && (
        <p role="alert" className="mt-2 text-danger">
          {error}
        </p>
      )}
    </form>
  )
}

function Series({
  rows,
  label,
  unit = '成果数',
  trend = false,
}: {
  rows: Point[]
  label: string
  unit?: string
  trend?: boolean
}) {
  if (!rows.length) return <p className="py-10 text-center text-muted">暂无{label}数据</p>
  const ranked = rows[0]?.place !== undefined
  const marks = rows.map((r) => ({
    ...r,
    label: ranked ? '第 ' + r.place + ' 名  ' + r.label : r.label,
  }))
  return (
    <>
      <Chart rows={marks} trend={trend} unit={unit} />
      {rows.some((row) => row.low) && (
        <p className="text-sm text-warning">部分分组样本不足 5，比较时请留意样本量。</p>
      )}
      <details className="mt-2 text-sm">
        <summary className="cursor-pointer text-primary">查看{label}明细</summary>
        <div className="max-h-72 overflow-auto">
          <table aria-label={label + '明细'} className="w-full text-left tabular-nums">
            <thead>
              <tr>
                {ranked && <th>名次</th>}
                <th>{label}</th>
                <th>{unit}</th>
                <th>说明</th>
              </tr>
            </thead>
            <tbody>
              {rows.map((row) => (
                <tr key={row.key} className="border-t border-line">
                  {ranked && <td>{row.place}</td>}
                  <td className="py-2">{row.label}</td>
                  <td>{row.count ?? '—'}</td>
                  <td>{row.count === null ? '覆盖未知' : row.low ? '样本不足' : '—'}</td>
                </tr>
              ))}
            </tbody>
          </table>
        </div>
      </details>
    </>
  )
}

function Results({ report }: { report: Report }) {
  const { works, scholars, ranking, byType, byDomain } = report
  const [metric, setMetric] = useState<Metric>('achievement_count')
  const trend = metric === 'achievement_count' ? works : scholars
  const unit = metric === 'achievement_count' ? '成果数' : '学者人数'
  const years = groups(trend)
  const unknown = years.find((row) => row.key === 'unknown')
  const dated = years.filter((row) => row.key !== 'unknown')
  const institutions = options(report.institutions)
  const places = ranking.items.map((item) => ({
    key: item.institution_id,
    label: institutions.get(item.institution_id) ?? item.name,
    count: item.count,
    place: item.place,
    low: item.count < 5,
  }))
  const domains = groups(byDomain).sort((a, b) => (b.count ?? 0) - (a.count ?? 0))
  const summary = [
    ['公开成果', works.total, '项'],
    ['已确认学者', scholars.total, '人'],
    ['涉及机构', options(report.filteredInstitutions).size, '家'],
    ['机构未分配', works.unassigned_count, '项'],
  ] as const
  return (
    <>
      <div className="grid grid-cols-4 gap-4">
        {summary.map(([name, count, suffix], i) => (
          <div
            key={name}
            className={i === 0 ? 'rounded-(--radius) bg-primary p-5 text-white' : panel}
          >
            <p>{name}</p>
            <p className="mt-1">
              <strong className="mr-2 text-3xl tabular-nums">
                {count.toLocaleString('zh-CN')}
              </strong>
              {suffix}
            </p>
          </div>
        ))}
      </div>
      <p className="text-muted">
        样本量 {works.sample_count} 项 · 按成果编号去重，学者只统计已确认且可公开的署名。
        {works.sample_count > 0 && works.sample_count < 5 && (
          <span className="text-warning">样本不足 5 项，请谨慎解读。</span>
        )}
      </p>
      {works.sample_count === 0 ? (
        <p role="status" className={panel}>
          没有符合条件的公开成果，请调整筛选范围。
        </p>
      ) : (
        <>
          <div className="grid grid-cols-[minmax(0,1.5fr)_minmax(0,1fr)] gap-5">
            <section className={panel}>
              <div className="flex items-center justify-between">
                <h2 className={heading}>年度趋势</h2>
                <div>
                  {(['achievement_count', 'scholar_count'] as const).map((k) => (
                    <Button
                      key={k}
                      aria-pressed={metric === k}
                      variant={metric === k ? 'primary' : 'text'}
                      onClick={() => setMetric(k)}
                    >
                      {k === 'achievement_count' ? '成果数' : '学者人数'}
                    </Button>
                  ))}
                </div>
              </div>
              <p className="mt-1 text-sm text-muted">零值表示该年已覆盖，折线断开表示覆盖未知。</p>
              {unknown && (
                <p>
                  年份未知的{unit}：{unknown.count ?? '—'}
                </p>
              )}
              {dated.some((row) => row.count === null) && (
                <p className="max-h-20 overflow-auto text-sm text-warning">
                  覆盖未知的年份：
                  {dated
                    .filter((row) => row.count === null)
                    .map((row) => row.key)
                    .join('、')}
                </p>
              )}
              <Series rows={dated} label="年度" unit={unit} trend />
            </section>
            <section className={panel}>
              <h2 className={heading}>机构排名</h2>
              <p className="mt-1 text-sm text-muted">
                合作成果可计入多家机构，合计可能高于成果总数。
                {ranking.truncated ? '仅展示前 10 条记录。' : ''}
              </p>
              <Series rows={places} label="机构" />
            </section>
          </div>
          <div className="grid grid-cols-2 gap-5">
            <section className={panel}>
              <h2 className={heading}>成果类型</h2>
              <Series rows={groups(byType)} label="类型" />
            </section>
            <section className={panel}>
              <h2 className={heading}>主领域分布</h2>
              <div className="max-h-96 overflow-auto">
                <Series rows={domains} label="领域" />
              </div>
            </section>
          </div>
        </>
      )}
      <footer className="pb-6 text-sm text-muted">
        <p>
          数据更新于 {new Date(works.updated_at).toLocaleString('zh-CN')} · 公开版本{' '}
          {works.data_version}
        </p>
        <p>
          统计方法 ·{' '}
          {Array.from(new Set([works.method, scholars.method, ranking.method])).join('；')}
        </p>
      </footer>
    </>
  )
}

function Dashboard({ filters, apply }: { filters: Filters; apply: (f: Filters) => void }) {
  const [result, setResult] = useState<Report | string>()
  useEffect(() => {
    const controller = new AbortController()
    loadReport(filters, controller.signal)
      .then((data) => {
        if (!controller.signal.aborted) setResult(data)
      })
      .catch((error: unknown) => {
        if (controller.signal.aborted) return
        setResult(
          error instanceof ApiError
            ? error.message + ' 请求编号 ' + error.requestId
            : '统计数据已变化或暂不可用，请重试。',
        )
      })
    return () => controller.abort()
  }, [filters])
  if (!result) return <LoadingState label="正在获取统计数据" />
  if (typeof result === 'string')
    return (
      <div className="grid justify-items-center gap-4">
        <ErrorState message={result} onRetry={() => apply(filters)} />
        <Button variant="secondary" onClick={() => apply({})}>
          重置筛选
        </Button>
      </div>
    )
  return (
    <>
      <FilterBar report={result} filters={filters} apply={apply} />
      <Results report={result} />
      <CollaborationNetwork
        filters={filters}
        version={result.works.data_version}
        onRefresh={() => apply(filters)}
      />
    </>
  )
}

export default function StatisticsPage() {
  const [state, setState] = useState<{ filters: Filters; attempt: number }>({
    filters: {},
    attempt: 0,
  })
  return (
    <PublicLayout>
      <main className="shell grid gap-5 py-7">
        <h1 className="text-2xl font-bold text-ink">成果统计</h1>
        <Dashboard
          key={state.attempt}
          filters={state.filters}
          apply={(filters) => setState((prev) => ({ filters, attempt: prev.attempt + 1 }))}
        />
      </main>
    </PublicLayout>
  )
}
