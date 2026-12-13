import { useState } from 'react'
import {
  runStrategyBacktest,
  type BacktestMetrics,
  type BacktestRunDetail,
  type RunBacktestPayload,
} from '../../api/strategyBacktest'
import { getBackgroundTask, runBackgroundTask, useBackgroundTask } from '../../utils/backgroundTasks'
import TaskStatusBanner from '../../components/TaskStatusBanner'

const KEY = 'strategy-lab:robustness'
interface Comparison {
  label: string
  metrics: BacktestMetrics | null
  error?: string | null
}
interface Results {
  source: number
  rows: Comparison[]
}

function variants(run: BacktestRunDetail, key: string) {
  const base: RunBacktestPayload = {
    strategyName: '稳健性 · ' + run.id,
    code: run.codeSnapshot,
    symbols: run.symbols,
    benchmark: run.benchmark,
    startDate: run.startDate,
    endDate: run.endDate,
    initialCapital: run.initialCapital,
    executionMode: run.executionMode,
    params: run.paramsSnapshot || {},
    feeConfig: run.feeConfig,
  }
  const tests: [string, RunBacktestPayload][] = []
  const slip = base.feeConfig.slippageRate
  tests.push([
    slip ? '滑点 × 2' : '滑点 0.05%',
    { ...base, feeConfig: { ...base.feeConfig, slippageRate: slip ? slip * 2 : 0.0005 } },
  ])
  const start = new Date(base.startDate)
  start.setUTCDate(start.getUTCDate() + 30)
  if (Date.parse(base.endDate) - start.getTime() >= 30 * 86400000)
    tests.push(['起点后移 30 天', { ...base, startDate: start.toISOString().slice(0, 10) }])
  if (base.executionMode === 'SAME_CLOSE')
    tests.push(['次日开盘成交', { ...base, executionMode: 'NEXT_OPEN' }])
  const v = base.params[key]
  if (key && typeof v === 'number' && v > 0)
    for (const direction of [-1, 1]) {
      const value: number = Number.isInteger(v)
        ? v + direction * Math.max(1, Math.round(v * 0.1))
        : +(v * (1 + direction * 0.1)).toPrecision(6)
      if (value > 0 && value !== v)
        tests.push([key + ' = ' + value, { ...base, params: { ...base.params, [key]: value } }])
    }
  return tests
}

const pct = (v?: number | null) => (v == null ? '—' : v.toFixed(2) + '%')
export default function Robustness({ run, locked }: { run: BacktestRunDetail; locked: boolean }) {
  const keys = Object.keys(run.paramsSnapshot || {}).filter((k) => {
    const v = run.paramsSnapshot?.[k]
    return typeof v === 'number' && v > 0
  })
  const [key, setKey] = useState('')
  const task = useBackgroundTask<Results>(KEY)
  const tests = variants(run, key)
  const busy = task?.status === 'running'
  const rows = task?.data?.source === run.id ? task.data.rows : []
  function runTests() {
    void runBackgroundTask<Results>({
      key: KEY,
      route: '/strategy-lab',
      title: 'ETF 策略稳健性检查',
      detail: '基于回测 #' + run.id + ' 串行执行 ' + tests.length + ' 组对照',
      executor: async () => {
        const id = getBackgroundTask(KEY)?.runId
        const results: Comparison[] = [{ label: '原始回测', metrics: run.metrics }]
        for (const [label, input] of tests) {
          if (getBackgroundTask(KEY)?.runId !== id) throw Error('任务已结束')
          try {
            const res = await runStrategyBacktest({
              ...input,
              strategyName: ('稳健性 #' + run.id + ' · ' + label).slice(0, 60),
            })
            const metrics = res.code === 200 && res.data?.status === 'SUCCESS' ? res.data.metrics : null
            results.push({
              label,
              metrics,
              error: metrics ? null : res.data?.errorMessage || res.message || '对照失败',
            })
          } catch (e) {
            results.push({ label, metrics: null, error: e instanceof Error ? e.message : '对照失败' })
            break
          }
        }
        if (!results.slice(1).some((r) => r.metrics)) throw Error(results[1]?.error || '无有效对照')
        return { source: run.id, rows: results }
      },
      summarize: (r) =>
        '回测 #' +
        r.source +
        ' 完成 ' +
        r.rows.slice(1).filter((v) => v.metrics).length +
        '/' +
        tests.length +
        ' 组对照',
    }).catch(() => {})
  }
  return (
    <details className="sl-banner sl-banner-info" open={busy || rows.length > 0}>
      <summary>稳健性检查 · 滑点、起始日与参数敏感性</summary>
      <p>
        复用本次回测的代码和参数快照。每次仅改变一个条件，对照结果单独写入回测历史，不改动已保存策略。起点变化时比较年化和回撤。
      </p>
      <label>
        扰动参数{' '}
        <select className="sl-input" disabled={busy} value={key} onChange={(e) => setKey(e.target.value)}>
          <option value="">不扰动</option>
          {keys.map((k) => (
            <option key={k} value={k}>
              {k}（约 ±10%）
            </option>
          ))}
        </select>
      </label>
      <button type="button" className="sl-btn sl-btn-accent" disabled={busy || locked} onClick={runTests}>
        {busy ? '对照计算中…' : '运行 ' + tests.length + ' 组对照'}
      </button>
      <TaskStatusBanner tasks={[task]} showError />
      {rows.length > 0 && (
        <div className="sl-table-wrap">
          <table className="sl-table">
            <thead>
              <tr>
                <th>变动项</th>
                <th>累计收益</th>
                <th>年化</th>
                <th>最大回撤</th>
                <th>换手</th>
                <th>交易次数</th>
              </tr>
            </thead>
            <tbody>
              {rows.map((r) => (
                <tr key={r.label}>
                  <td>{r.label}</td>
                  {r.metrics ? (
                    <>
                      <td>{pct(r.metrics.totalReturnPct)}</td>
                      <td>{pct(r.metrics.cagrPct)}</td>
                      <td>{pct(r.metrics.maxDrawdownPct)}</td>
                      <td>{pct(r.metrics.turnoverPct)}</td>
                      <td>{r.metrics.tradeCount}</td>
                    </>
                  ) : (
                    <td colSpan={5}>{r.error}</td>
                  )}
                </tr>
              ))}
            </tbody>
          </table>
        </div>
      )}
    </details>
  )
}
