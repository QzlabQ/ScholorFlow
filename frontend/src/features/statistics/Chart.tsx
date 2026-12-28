import { useEffect, useRef } from 'react'
import { init, use as registerCharts } from 'echarts/core'
import { BarChart, LineChart } from 'echarts/charts'
import { GridComponent, TooltipComponent } from 'echarts/components'
import { SVGRenderer } from 'echarts/renderers'

registerCharts([BarChart, LineChart, GridComponent, TooltipComponent, SVGRenderer])

export type Point = {
  key: string
  label: string
  count: number | null
  low: boolean
  place?: number
}

export function Chart({
  rows,
  trend = false,
  unit,
}: {
  rows: Point[]
  trend?: boolean
  unit: string
}) {
  const ref = useRef<HTMLDivElement>(null)
  useEffect(() => {
    const el = ref.current
    if (!el || !el.clientWidth) return
    const chart = init(el, undefined, { renderer: 'svg' })
    const category = {
      type: 'category',
      data: rows.map((row) => row.label),
      inverse: !trend,
      axisTick: { show: false },
      axisLine: { lineStyle: { color: '#dfe6f0' } },
      axisLabel: {
        color: '#475569',
        fontSize: 12,
        ...(trend
          ? { hideOverlap: true }
          : { interval: 0, width: Math.min(172, el.clientWidth * 0.36), overflow: 'truncate' }),
      },
    }
    const value = {
      type: 'value',
      min: 0,
      minInterval: 1,
      splitLine: { lineStyle: { color: '#eef2f7' } },
      axisLabel: { color: '#667085' },
    }
    chart.setOption({
      animation: false,
      grid: {
        left: trend ? 8 : 4,
        right: trend ? 18 : 46,
        top: 22,
        bottom: 10,
        containLabel: true,
      },
      xAxis: trend ? category : value,
      yAxis: trend ? value : category,
      tooltip: { trigger: 'axis', renderMode: 'richText', confine: true },
      series: [
        {
          name: unit,
          type: trend ? 'line' : 'bar',
          data: rows.map((row) => row.count),
          connectNulls: false,
          symbol: 'circle',
          symbolSize: 8,
          barMaxWidth: 17,
          lineStyle: { width: 3 },
          areaStyle: trend ? { color: '#e9f0ff' } : undefined,
          itemStyle: { color: trend ? '#2358d8' : '#0f8184', borderRadius: [0, 5, 5, 0] },
          label: {
            show: !trend || rows.length <= 12,
            position: trend ? 'top' : 'right',
            color: '#17233d',
            fontWeight: 600,
          },
        },
      ],
    })
    const observer = new ResizeObserver(() => chart.resize())
    observer.observe(el)
    return () => {
      observer.disconnect()
      chart.dispose()
    }
  }, [rows, trend, unit])
  return (
    <div
      ref={ref}
      aria-hidden="true"
      style={{ height: trend ? 258 : Math.max(180, rows.length * 34 + 50) }}
    />
  )
}
