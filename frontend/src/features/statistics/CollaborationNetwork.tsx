import { useEffect, useRef, useState } from 'react'
import { GraphChart } from 'echarts/charts'
import { TooltipComponent } from 'echarts/components'
import { init, use as registerCharts } from 'echarts/core'
import { SVGRenderer } from 'echarts/renderers'
import { createAppClient } from '@/app/api'
import { ApiError } from '@/api/client'
import type { components } from '@/api/generated/schema'
import { Button } from '@/components/ui'
import type { Filters } from './report'

registerCharts([GraphChart, TooltipComponent, SVGRenderer])

type Network = components['schemas']['Network']
type Scope = Pick<Filters, 'year_from' | 'year_to' | 'domain_id' | 'institution_id'>

function Graph({ network, labels }: { network: Network; labels: Map<string, string> }) {
  const ref = useRef<HTMLDivElement>(null)
  useEffect(() => {
    const el = ref.current
    if (!el || !el.clientWidth) return
    const chart = init(el, undefined, { renderer: 'svg' })
    chart.setOption({
      animation: false,
      tooltip: {
        formatter: (item: { dataType: string; data: { name?: string; value?: number } }) =>
          item.dataType === 'edge' ? `共同论文 ${item.data.value} 篇` : item.data.name,
      },
      series: [
        {
          type: 'graph',
          layout: 'force',
          roam: true,
          force: { repulsion: 180, edgeLength: 105 },
          label: { show: true, position: 'right' },
          data: network.nodes.map((node) => ({
            id: node.id,
            name: labels.get(node.id) ?? node.name,
            symbolSize: 28,
          })),
          links: network.edges.map((edge) => ({
            source: edge.first_id,
            target: edge.second_id,
            value: edge.weight,
            lineStyle: { width: Math.min(8, 1 + edge.weight), color: '#0f8184' },
          })),
        },
      ],
    })
    const observer = new ResizeObserver(() => chart.resize())
    observer.observe(el)
    return () => {
      observer.disconnect()
      chart.dispose()
    }
  }, [network, labels])
  return <div ref={ref} aria-hidden="true" className="h-96 w-full" />
}

export function CollaborationNetwork({
  filters,
  version,
  onRefresh,
}: {
  filters: Filters
  version: number
  onRefresh: () => void
}) {
  const [scholar, setScholar] = useState('')
  const [minimum, setMinimum] = useState(1)
  const [limit, setLimit] = useState(100)
  const [attempt, setAttempt] = useState(0)
  const [result, setResult] = useState<Network | string>()
  const [names, setNames] = useState<Map<string, string>>(new Map())
  const scope: Scope = {
    ...(filters.year_from ? { year_from: filters.year_from } : {}),
    ...(filters.year_to ? { year_to: filters.year_to } : {}),
    ...(filters.domain_id ? { domain_id: filters.domain_id } : {}),
    ...(filters.institution_id ? { institution_id: filters.institution_id } : {}),
  }
  const scopeKey = JSON.stringify(scope)

  useEffect(() => {
    const controller = new AbortController()
    createAppClient()
      .get('/statistics/collaborations', {
        signal: controller.signal,
        query: {
          ...(JSON.parse(scopeKey) as Scope),
          ...(scholar ? { author_id: [scholar] } : {}),
          min_weight: minimum,
          node_limit: limit,
        },
      })
      .then(({ data }) => {
        if (controller.signal.aborted) return
        if (data.data_version !== version) throw new Error('公开资料版本已变化，请刷新统计。')
        setResult(data)
        if (!scholar)
          setNames(
            (previous) =>
              new Map([
                ...previous,
                ...data.nodes.map((node): [string, string] => [node.id, node.name]),
              ]),
          )
      })
      .catch((error: unknown) => {
        if (controller.signal.aborted) return
        setResult(
          error instanceof ApiError
            ? `${error.message} 请求编号 ${error.requestId}`
            : error instanceof Error
              ? error.message
              : '合作关系暂不可用，请重试。',
        )
      })
    return () => controller.abort()
  }, [scopeKey, scholar, minimum, limit, attempt, version])

  const network = typeof result === 'object' ? result : undefined
  const visibleEdges =
    network?.edges.filter(
      (edge) => !scholar || edge.first_id === scholar || edge.second_id === scholar,
    ) ?? []
  const visibleIds = new Set(visibleEdges.flatMap((edge) => [edge.first_id, edge.second_id]))
  const visibleNetwork = network && {
    ...network,
    edges: visibleEdges,
    nodes: network.nodes.filter((node) => visibleIds.has(node.id)),
  }
  const labels = new Map<string, string>()
  if (visibleNetwork) {
    const counts = new Map<string, number>()
    for (const node of visibleNetwork.nodes) counts.set(node.name, (counts.get(node.name) ?? 0) + 1)
    for (const node of visibleNetwork.nodes)
      labels.set(
        node.id,
        counts.get(node.name) === 1 ? node.name : `${node.name} · ${node.id.slice(-6)}`,
      )
  }

  return (
    <section
      className="rounded-(--radius) border border-line bg-surface p-5"
      aria-label="论文合作关系"
    >
      <h2 className="text-lg font-bold text-ink">论文合作关系</h2>
      <p className="mt-1 text-sm text-muted">
        仅统计已确认学者共同发表的公开论文；连线权重是两人共同发表的不同论文数。拖动图形可查看节点。
      </p>
      {filters.type?.length && (
        <p className="mt-1 text-sm text-muted">
          成果类型筛选仅影响上方统计，合作关系始终只统计论文。
        </p>
      )}
      <div className="mt-4 flex flex-wrap items-end gap-4">
        <label className="grid gap-1">
          学者节点
          <select
            aria-label="学者节点"
            className="h-10 rounded-(--radius-sm) border border-line px-3"
            value={scholar}
            onChange={(event) => {
              setResult(undefined)
              setScholar(event.target.value)
            }}
          >
            <option value="">全部学者</option>
            {Array.from(names, ([id, name]) => (
              <option key={id} value={id}>
                {name} · {id.slice(-6)}
              </option>
            ))}
          </select>
        </label>
        <label className="grid gap-1">
          最低合作次数
          <input
            aria-label="最低合作次数"
            type="number"
            min={1}
            max={9999}
            value={minimum}
            className="h-10 w-28 rounded-(--radius-sm) border border-line px-3"
            onChange={(event) => {
              const next = Math.max(1, Number(event.target.value) || 1)
              if (next !== minimum) {
                setResult(undefined)
                setMinimum(next)
              }
            }}
          />
        </label>
        <label className="grid gap-1">
          节点上限
          <input
            aria-label="节点上限"
            type="number"
            min={2}
            max={100}
            value={limit}
            className="h-10 w-28 rounded-(--radius-sm) border border-line px-3"
            onChange={(event) => {
              const next = Math.max(2, Math.min(100, Number(event.target.value) || 2))
              if (next !== limit) {
                setResult(undefined)
                setLimit(next)
              }
            }}
          />
        </label>
      </div>
      {result === undefined && (
        <p role="status" className="mt-5">
          正在获取合作关系…
        </p>
      )}
      {typeof result === 'string' && (
        <div className="mt-5" role="alert">
          {result}{' '}
          <Button
            onClick={() => {
              if (result === '公开资料版本已变化，请刷新统计。') {
                onRefresh()
                return
              }
              setResult(undefined)
              setAttempt((n) => n + 1)
            }}
          >
            {result === '公开资料版本已变化，请刷新统计。' ? '刷新统计' : '重试合作关系'}
          </Button>
        </div>
      )}
      {network && (
        <>
          <p className="mt-4 text-sm text-muted">
            参与计算的公开论文 {network.sample_count} 篇 · 数据更新于{' '}
            {new Date(network.updated_at).toLocaleString('zh-CN')} · 计算于{' '}
            {new Date(network.calculated_at).toLocaleString('zh-CN')}
          </p>
          {network.low_sample && (
            <p className="text-sm text-warning">样本不足 5 篇，请谨慎解读。</p>
          )}
          {network.truncated && (
            <p className="text-sm text-warning">
              部分关系因筛选或节点限制未显示，此图不是完整网络。
            </p>
          )}
          {visibleEdges.length === 0 ? (
            <p role="status" className="py-10 text-center text-muted">
              当前范围没有符合条件的合作关系，请调整年份、学者或最低合作次数。
            </p>
          ) : (
            <>
              {scholar && (
                <p className="mt-3 text-sm text-muted">仅展示与所选学者直接相连的关系。</p>
              )}
              <Graph network={visibleNetwork!} labels={labels} />
              <table aria-label="合作关系明细" className="w-full text-left tabular-nums">
                <thead>
                  <tr>
                    <th>学者一</th>
                    <th>学者二</th>
                    <th>共同论文</th>
                  </tr>
                </thead>
                <tbody>
                  {visibleEdges.map((edge) => (
                    <tr key={`${edge.first_id}-${edge.second_id}`} className="border-t border-line">
                      <td className="py-2">{labels.get(edge.first_id)}</td>
                      <td>{labels.get(edge.second_id)}</td>
                      <td>{edge.weight} 篇</td>
                    </tr>
                  ))}
                </tbody>
              </table>
            </>
          )}
          <p className="mt-3 text-xs text-muted">统计方法：{network.method}</p>
        </>
      )}
    </section>
  )
}
