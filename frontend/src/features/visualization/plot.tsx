import { BarChart, HeatmapChart, LineChart, PieChart, ScatterChart } from 'echarts/charts'
import { AriaComponent, GridComponent, LegendComponent, TooltipComponent, VisualMapComponent } from 'echarts/components'
import { init, use, type ECharts, type EChartsCoreOption } from 'echarts/core'
import { CanvasRenderer } from 'echarts/renderers'
import { Download, Maximize2 } from 'lucide-react'
import { useEffect, useMemo, useRef, useState } from 'react'
import { Button } from '@/components/ui/button'
import { useWorkspace } from '@/stores/workspace'
import type { ChartSpec, ChartType, QueryResult } from '@/types/api'
import { cellValue, DataTable } from './data-table'

use([BarChart, HeatmapChart, LineChart, PieChart, ScatterChart, AriaComponent, GridComponent, LegendComponent, TooltipComponent, VisualMapComponent, CanvasRenderer])

const chartNames: Record<ChartType, string> = {
  KPI: 'KPI', BAR: 'Bar', HORIZONTAL_BAR: 'Horizontal bar', LINE: 'Line', AREA: 'Area',
  PIE: 'Pie', DONUT: 'Donut', STACKED_BAR: 'Stacked bar', SCATTER: 'Scatter',
  HISTOGRAM: 'Histogram', HEATMAP: 'Heatmap', TABLE: 'Table',
}

function number(value: unknown) {
  if (typeof value !== 'number' && (typeof value !== 'string' || !value.trim())) return null
  const numeric = Number(value)
  return Number.isFinite(numeric) ? numeric : null
}

function numericFields(result: QueryResult) {
  return result.columns.filter((field) => result.rows.some((row) => number(row[field]) !== null))
}

function optionsFor(result: QueryResult, type: ChartType, category: string, value: string, dark: boolean): EChartsCoreOption | null {
  if (type === 'TABLE' || type === 'KPI' || !value || !result.rows.length) return null
  const values = result.rows.map((row) => number(row[value]))
  const numbers = values.filter((entry) => entry !== null)
  if (!numbers.length) return null
  const categories = result.rows.map((row, index) => category ? cellValue(row[category]) : String(index + 1))
  const ink = dark ? '#bccbc6' : '#45554f'
  const line = dark ? '#32443f' : '#dde7e2'
  const common = {
    animationDuration: 250,
    textStyle: { color: ink, fontFamily: 'Geist, system-ui, sans-serif' },
    color: dark ? ['#3de4b6', '#80a7fd', '#f4ac71', '#d7a2f2'] : ['#087e64', '#4e69cd', '#c2713d', '#a260b9'],
    aria: { enabled: true, decal: { show: true } },
    tooltip: { trigger: 'item', renderMode: 'richText', confine: true },
    grid: { containLabel: true, top: 22, bottom: 24, left: 16, right: 16 },
  }
  const numericAxis = { type: 'value', axisLabel: { color: ink }, splitLine: { lineStyle: { color: line } } }
  const categoryAxis = { type: 'category', data: categories, axisLabel: { color: ink, overflow: 'truncate', width: 100 }, axisLine: { lineStyle: { color: line } } }

  switch (type) {
    case 'PIE':
    case 'DONUT':
      if (numbers.some((entry) => entry < 0) || !numbers.some((entry) => entry > 0)) return null
      return { ...common, series: [{ name: value, type: 'pie', radius: type === 'DONUT' ? ['45%', '72%'] : '72%', data: values.flatMap((entry, index) => entry === null ? [] : [{ name: categories[index], value: entry }]), label: { color: ink } }] }
    case 'SCATTER':
      return { ...common, xAxis: { ...numericAxis, name: category }, yAxis: { ...numericAxis, name: value }, series: [{ type: 'scatter', name: value, data: result.rows.flatMap((row, index) => {
        const x = number(row[category])
        const y = values[index]
        return x === null || y === null ? [] : [[x, y]]
      }) }] }
    case 'HEATMAP':
      return {
        ...common,
        xAxis: categoryAxis,
        yAxis: { ...categoryAxis, data: [value] },
        visualMap: { min: Math.min(...numbers), max: Math.max(...numbers), calculable: true, orient: 'horizontal', bottom: 0, inRange: { color: dark ? ['#153d35', '#4be2b9'] : ['#d5f4e8', '#087e64'] } },
        grid: { ...common.grid, bottom: 54 },
        series: [{ name: value, type: 'heatmap', data: values.flatMap((entry, index) => entry === null ? [] : [[index, 0, entry]]) }],
      }
    case 'HISTOGRAM': {
      const min = Math.min(...numbers)
      const max = Math.max(...numbers)
      const bins = min === max ? 1 : Math.min(12, Math.ceil(Math.sqrt(numbers.length)))
      const width = min === max ? 1 : (max - min) / bins
      const frequencies = Array<number>(bins).fill(0)
      numbers.forEach((entry) => { frequencies[Math.min(bins - 1, Math.floor((entry - min) / width))] += 1 })
      const labels = frequencies.map((_, index) => (min + width * index).toLocaleString(undefined, { maximumFractionDigits: 3 }))
      return { ...common, xAxis: { ...categoryAxis, data: labels }, yAxis: numericAxis, series: [{ name: 'Count', type: 'bar', data: frequencies, barCategoryGap: 0 }] }
    }
    case 'STACKED_BAR':
      return { ...common, xAxis: categoryAxis, yAxis: numericAxis, legend: { textStyle: { color: ink } }, grid: { ...common.grid, top: 42 }, series: numericFields(result).filter((name) => name !== category).map((name) => ({ name, type: 'bar', stack: 'values', data: result.rows.map((row) => number(row[name])) })) }
    case 'HORIZONTAL_BAR':
      return { ...common, xAxis: numericAxis, yAxis: categoryAxis, series: [{ name: value, type: 'bar', data: values, barMaxWidth: 35 }] }
    case 'LINE':
    case 'AREA':
      return { ...common, xAxis: categoryAxis, yAxis: numericAxis, series: [{ name: value, type: 'line', data: values, ...(type === 'AREA' ? { areaStyle: { opacity: 0.2 } } : {}) }] }
    default:
      return { ...common, xAxis: categoryAxis, yAxis: numericAxis, series: [{ name: value, type: 'bar', data: values, barMaxWidth: 42, itemStyle: { borderRadius: [5, 5, 0, 0] } }] }
  }
}

export default function Plot({ result, chart, title, controls = true }: { result: QueryResult; chart?: ChartSpec | null; title: string; controls?: boolean }) {
  const dark = useWorkspace((state) => state.theme === 'dark')
  const metrics = useMemo(() => numericFields(result), [result])
  const defaultType = result.rows.length === 1 && result.columns.length === 1 && metrics.length
    ? 'KPI'
    : chart?.type ?? (metrics.length && result.columns.length > 1 ? 'BAR' : 'TABLE')
  const [type, setType] = useState<ChartType>(defaultType)
  const value = chart?.value && metrics.includes(chart.value) ? chart.value : metrics[0] ?? ''
  const category = type === 'SCATTER'
    ? metrics.find((field) => field !== value) ?? ''
    : chart?.category && result.columns.includes(chart.category) && chart.category !== value
      ? chart.category
      : result.columns.find((field) => field !== value) ?? ''
  const options = useMemo(() => optionsFor(result, type, category, value, dark), [result, type, category, value, dark])
  const frame = useRef<HTMLDivElement>(null)
  const canvas = useRef<HTMLDivElement>(null)
  const instance = useRef<ECharts | null>(null)
  const hasOptions = options !== null

  useEffect(() => {
    if (!hasOptions || !canvas.current) return
    const plot = init(canvas.current, undefined, { renderer: 'canvas' })
    instance.current = plot
    const observer = new ResizeObserver(() => plot.resize())
    observer.observe(canvas.current)
    return () => {
      observer.disconnect()
      plot.dispose()
      instance.current = null
    }
  }, [hasOptions])

  useEffect(() => {
    if (options) instance.current?.setOption(options, { notMerge: true })
  }, [options])

  function saveImage() {
    const url = instance.current?.getDataURL({ type: 'png', pixelRatio: 2, backgroundColor: dark ? '#152521' : '#ffffff' })
    if (!url) return
    const link = document.createElement('a')
    link.download = 'datatalk-chart.png'
    link.href = url
    link.click()
  }

  return <div className="plot-frame" ref={frame}>
    {controls && <div className="plot-toolbar">
      <select aria-label="Chart type" value={type} onChange={(event) => setType(event.target.value as ChartType)}>{(Object.entries(chartNames) as [ChartType, string][])
        .filter(([key]) => key === 'TABLE' || (metrics.length > 0 && (key !== 'SCATTER' || metrics.length >= 2) && (key !== 'KPI' || result.rows.length === 1)))
        .map(([key, label]) => <option key={key} value={key}>{label}</option>)}</select>
      {hasOptions && <div className="row-actions">
        <Button variant="ghost" size="icon" aria-label="Download chart" onClick={saveImage}><Download size={16} /></Button>
        <Button variant="ghost" size="icon" aria-label="Toggle chart full screen" onClick={() => {
          const operation = document.fullscreenElement ? document.exitFullscreen() : frame.current?.requestFullscreen()
          void operation?.catch(() => undefined)
        }}><Maximize2 size={16} /></Button>
      </div>}
    </div>}
    {type === 'TABLE' ? <DataTable result={result} /> : type === 'KPI' && result.rows.length === 1 && value
      ? <div className="kpi"><span>{value}</span><strong>{cellValue(result.rows[0][value])}</strong></div>
      : hasOptions ? <div className="plot" ref={canvas} role="img" aria-label={title} />
        : <p className="muted">The result has no values suitable for this chart type.</p>}
  </div>
}
