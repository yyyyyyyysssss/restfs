import { reduced } from './Motion'
import { useEffect, useRef, useState } from 'react'
import { Alert, Segmented, Spin } from 'antd'
import { init, use } from 'echarts/core'
import { LineChart } from 'echarts/charts'
import { GridComponent, TooltipComponent } from 'echarts/components'
import { CanvasRenderer } from 'echarts/renderers'
import dayjs from 'dayjs'
import {
  appName,
  errorDetail,
  bytes,
  kindNames,
  prefs,
  tr,
  useApi,
  type Application,
  type Overview as Data,
  type Page,
  type Group,
} from './api'
import { ResourceButton } from './Resources'
import { PageHead } from './Management'

use([LineChart, GridComponent, TooltipComponent, CanvasRenderer])
type Metrics = {
  heap: number
  maxHeap: number
  uptime: number
  timers: Record<string, { count: number; meanMs: number }>
}
function Stat({value, storage}: {value:number; storage:boolean}) {
  const output = useRef<HTMLElement>(null)
  const last = useRef(0)
  useEffect(() => {
    const from = last.current
    const start = performance.now()
    let frame = 0
    function tick(now: number) {
      const t = reduced() || from === value ? 1 : Math.min(1, Math.max(0, (now-start)/550))
      last.current = Math.round(value + (from-value) * (1-t)**3)
      output.current!.textContent = storage ? bytes(last.current) : String(last.current)
      if (t < 1) frame = requestAnimationFrame(tick)
    }
    tick(start)
    return () => cancelAnimationFrame(frame)
  }, [value,storage])
  return <strong ref={output} aria-label={storage ? bytes(value) : String(value)}/>
}

function Trend({ data }: { data: Data }) {
  const el = useRef<HTMLDivElement>(null)
  const [days, setDays] = useState(7)
  const dark = prefs((s) => s.dark)
  useEffect(() => {
    const chart = init(el.current!)
    const dates = Array.from({ length: days }, (_, i) =>
      dayjs(data.refreshed.slice(0, 10))
        .subtract(days - i - 1, 'day')
        .format('YYYY-MM-DD'),
    )
    chart.setOption({
      grid: { top: 20, bottom: 25, right: 20, left: 38 },
      tooltip: { trigger: 'axis' },
      animation: !reduced(),
      animationDuration: 600,
      xAxis: {
        type: 'category',
        data: dates.map((s) => s.slice(5)),
        boundaryGap: false,
        axisLabel: { color: '#9394ad' },
        axisLine: { show: false },
      },
      yAxis: {
        type: 'value',
        minInterval: 1,
        axisLabel: { color: '#9394ad' },
        splitLine: { lineStyle: { color: dark ? '#3e4050' : '#f0eff7' } },
      },
      series: [
        {
          type: 'line',
          smooth: true,
          symbolSize: 7,
          itemStyle: { color: '#7261f6' },
          areaStyle: {
            color: {
              type: 'linear',
              x: 0,
              y: 0,
              x2: 0,
              y2: 1,
              colorStops: [
                { offset: 0, color: '#8774ff78' },
                { offset: 1, color: '#9588ff00' },
              ],
            },
          },
          data: dates.map((d) => Number(data.daily.find((x) => x.dt.startsWith(d))?.files || 0)),
        },
      ],
    })
    const ro = new ResizeObserver(() => chart.resize())
    ro.observe(el.current!)
    return () => {
      ro.disconnect()
      chart.dispose()
    }
  }, [data, days, dark])
  return (
    <section className="surface section">
      <div className="line">
        <b className="grow">{tr('现存文件上传趋势 · UTC', 'Uploads retained · UTC')}</b>
        <Segmented
          value={days}
          options={[7, 30].map((value) => ({ value, label: value + tr(' 天', ' days') }))}
          onChange={setDays}
        />
      </div>
      <div style={{ height: 245 }} ref={el} />
    </section>
  )
}
export default function Overview({ apps }: { apps: Application[] }) {
  const { data, error } = useApi<Data>('overview', 60000)
  const { data: metrics } = useApi<Metrics>('metrics', 15000)
  const { data: latest } = useApi<Page>('files?order=desc')
  if (error) return <Alert title={errorDetail(error)} type="error" />
  if (!data) return <Spin />
  const sum = (key: 'files' | 'bytes' | 'today') => data.groups.reduce((s, r) => s + Number(r[key]), 0)
  const groups = (field: keyof Group) =>
    data.groups.reduce(
      (acc, r) => {
        const k = String(r[field])
        acc[k] = (acc[k] || 0) + Number(r.bytes)
        return acc
      },
      {} as Record<string, number>,
    )
  const split = (entries: Record<string, number>, label: string) => (
    <div className="surface">
      <h3>{label}</h3>
      {Object.entries(entries)
        .sort((a, b) => b[1] - a[1])
        .map(([key, v], i) => (
          <div className="bar" key={key}>
            <div className="line">
              <span className="grow ellipsis">
                {(kindNames() as Record<string, string>)[key] || appName(apps, key)}
              </span>
              {bytes(v)}
            </div>
            <div>
              <i
                style={{
                  width: (100 * v) / Math.max(sum('bytes'), 1) + '%',
                  background: ['#7461fd', '#fb9163', '#2ab7ad', '#679ff5'][i % 4],
                }}
              />
            </div>
          </div>
        ))}
      {!Object.keys(entries).length && <small>{tr('上传文件后将在这里显示容量分布','Upload files to see storage usage')}</small>}
    </div>
  )
  return (
    <>
      <PageHead title={tr('空间概览', 'Overview')}>
        <small>
          {tr('更新于 ', 'Updated ')}
          {dayjs(data.refreshed).format('HH:mm:ss')}
        </small>
        <ResourceButton kind="node" />
      </PageHead>
      <div className="summary">
        {[sum('files'), sum('bytes'), sum('today'), apps.length].map((v, i) => (
          <div key={i}>
            <small>
              {
                [
                  tr('文件数量', 'Files'),
                  tr('总容量', 'Stored'),
                  tr('今日上传', 'Today'),
                  tr('应用总数', 'Apps'),
                ][i]
              }
            </small>
            <Stat value={v} storage={i === 1}/>
          </div>
        ))}
      </div>
      <Trend data={data} />
      <div className="cards section">
        {split(groups('storage_id'), tr('存储分布', 'Storage'))}
        {split(groups('app_id'), tr('应用用量', 'Applications'))}
        {split(Object.fromEntries(data.kinds.map((k) => [k.kind, +k.bytes])), tr('文件类型', 'File types'))}
      </div>
      <div className="cards section">
        <div className="surface">
          <h3>{tr('最近上传', 'Recent files')}</h3>
          {latest?.items.slice(0, 6).map((f) => (
            <div key={f.id} className="line bucket">
              <span className="grow ellipsis">{f.filename}</span>
              <small>{bytes(f.size)}</small>
            </div>
          ))}
        </div>
        <div className="surface">
          <h3>{tr('运行监控', 'Runtime')}</h3>
          {metrics && (
            <>
              <p>
                JVM · {bytes(metrics.heap)} / {bytes(metrics.maxHeap)} · {Math.floor(metrics.uptime / 60000)}{' '}
                min
              </p>
              {Object.entries(metrics.timers).map(([k, v]) => (
                <div key={k} className="line bucket">
                  <small className="grow">{k}</small>
                  <span>{v.count} ×</span>
                  <b>{v.meanMs.toFixed(1)} ms</b>
                </div>
              ))}
            </>
          )}
        </div>
      </div>
    </>
  )
}
