import { useState } from 'react'
import { Link } from 'react-router-dom'
import EChart from '../../components/EChart'
import { useTheme } from '../../context/ThemeContext'
import api from '../../utils/api'
import { simulate, type Allocation, type Series } from './etfMath'
import type { Product } from './EtfBoard'

const strategies = ['按比例定投', '季度再平衡', '偏离再平衡']
const money = (v: number) => v.toLocaleString('zh-CN', { maximumFractionDigits: 0 })
export default function AllocationLab({ funds }: { funds: Product[] }) {
  const { theme } = useTheme()
  const [weights, setWeights] = useState<Allocation[]>([
    { code: '510300', weight: 50 },
    { code: '513100', weight: 30 },
    { code: '518880', weight: 20 },
  ])
  const [monthly, setMonthly] = useState(3000)
  const [fee, setFee] = useState(5)
  const [drift, setDrift] = useState(5)
  const [years, setYears] = useState(3)
  const [busy, setBusy] = useState(false)
  const [error, setError] = useState('')
  const [output, setOutput] = useState<ReturnType<typeof simulate>[]>([])
  const total = weights.reduce((s, w) => s + w.weight, 0)
  const next = funds.find((f) => !weights.some((w) => w.code === f.code))
  function patch(i: number, fields: Partial<Allocation>) {
    setWeights(weights.map((w, j) => (j === i ? { ...w, ...fields } : w)))
  }
  async function run() {
    setBusy(true)
    setError('')
    setOutput([])
    try {
      const { data } = await api.get('/stock-screener/etfs/history', {
        params: { codes: weights.map((w) => w.code).join(',') },
      })
      if (data.code !== 200 || !data.data) throw Error(data.message || '无法读取日线')
      const raw = data.data as Series
      const missing = weights.filter((w) => !raw[w.code]?.length)
      if (missing.length)
        throw Error('缺少日线 · ' + missing.map((w) => w.code).join('、') + '。请在代码查询中同步后重试。')
      const ends = weights.map((w) => raw[w.code][raw[w.code].length - 1].date).sort()
      const from = new Date(ends[0])
      from.setUTCFullYear(from.getUTCFullYear() - years)
      const start = from.toISOString().slice(0, 10)
      const series = Object.fromEntries(
        Object.entries(raw).map(([k, v]) => [k, v.filter((p) => p.date >= start)]),
      )
      setOutput(
        (['fixed', 'quarter', 'drift'] as const).map((rule) =>
          simulate(series, weights, monthly, fee, rule, drift),
        ),
      )
    } catch (e) {
      setError(e instanceof Error ? e.message : '模拟失败')
    } finally {
      setBusy(false)
    }
  }
  const curve = output[0]?.curve
  return (
    <>
      <div className="etf-toolbar">
        <h3>全球 ETF 配置与定投模拟</h3>
        <Link to="/strategy-lab">自定义策略回测 →</Link>
      </div>
      <p className="etf-note">
        初始权重仅演示计算。按共同交易日对齐人民币场内前复权价格，比较同一笔月投入在三种规则下的表现。
      </p>
      <fieldset
        disabled={busy}
        onChange={() => {
          setOutput([])
          setError('')
        }}
      >
        {weights.map((w, i) => (
          <div key={i} className="etf-toolbar">
            <select
              aria-label={'产品 ' + (i + 1)}
              value={w.code}
              onChange={(e) => patch(i, { code: e.target.value })}
            >
              {funds.map((f) => (
                <option
                  key={f.code}
                  value={f.code}
                  disabled={weights.some((v, j) => j !== i && v.code === f.code)}
                >
                  {f.code} · {f.name}
                </option>
              ))}
            </select>
            <label>
              目标 %{' '}
              <input
                type="number"
                min="0"
                max="100"
                value={w.weight}
                onChange={(e) => patch(i, { weight: +e.target.value })}
              />
            </label>
            <span>￥{money((monthly * w.weight) / 100)} / 月</span>
            <button
              disabled={weights.length === 1}
              onClick={() => {
                setWeights(weights.filter((_, j) => j !== i))
                setOutput([])
              }}
            >
              移除
            </button>
          </div>
        ))}
        <div className="etf-toolbar">
          <button
            disabled={!next || weights.length >= 8}
            onClick={() => {
              if (next) setWeights([...weights, { code: next.code, weight: 0 }])
              setOutput([])
            }}
          >
            ＋ 添加 ETF
          </button>
          <strong>合计 {+total.toFixed(3)}%</strong>
        </div>
        <div className="etf-toolbar">
          <label>
            月投入（元）
            <input type="number" min="1" value={monthly} onChange={(e) => setMonthly(+e.target.value)} />
          </label>
          <label>
            单边成本（万分之）
            <input type="number" min="0" max="100" value={fee} onChange={(e) => setFee(+e.target.value)} />
          </label>
          <label>
            偏离阈值（百分点）
            <input
              type="number"
              min="0.1"
              max="100"
              value={drift}
              onChange={(e) => setDrift(+e.target.value)}
            />
          </label>
          <select aria-label="回看年限" value={years} onChange={(e) => setYears(+e.target.value)}>
            {[1, 3, 5].map((y) => (
              <option key={y} value={y}>
                最近 {y} 年
              </option>
            ))}
          </select>
          <button className="active" disabled={Math.abs(total - 100) > 1e-6} onClick={run}>
            {busy ? '正在对齐日线…' : '开始模拟'}
          </button>
        </div>
      </fieldset>
      {error && <p role="alert">{error}</p>}
      {curve && (
        <>
          <p>
            实际共同区间 {curve[0].date} — {curve[curve.length - 1].date} · {curve.length} 日 · 累计投入 ￥
            {money(output[0].invested)}
          </p>
          <div className="etf-scroll">
            <table>
              <thead>
                <tr>
                  <th>规则</th>
                  <th>期末资产</th>
                  <th>资金加权年化</th>
                  <th>净值最大回撤</th>
                  <th>再平衡次数</th>
                  <th>估算成本</th>
                </tr>
              </thead>
              <tbody>
                {output.map((r, i) => (
                  <tr key={i}>
                    <td>{strategies[i]}</td>
                    <td>{money(r.value)}</td>
                    <td>{r.annual == null ? '—' : r.annual.toFixed(2) + '%'}</td>
                    <td>{r.drawdown.toFixed(2)}%</td>
                    <td>{r.trades}</td>
                    <td>{r.costs.toFixed(2)}</td>
                  </tr>
                ))}
              </tbody>
            </table>
          </div>
          <EChart
            theme={theme}
            height={285}
            ariaLabel="不同配置规则历史资产曲线"
            buildOption={(c) => ({
              color: [c.accent, c.teal, c.warning, c.muted],
              legend: { textStyle: { color: c.muted } },
              tooltip: { trigger: 'axis' },
              grid: { left: 75, right: 20, top: 65, bottom: 30 },
              xAxis: { type: 'category', data: curve.map((v) => v.date), axisLabel: { color: c.muted } },
              yAxis: {
                type: 'value',
                axisLabel: { color: c.muted },
                splitLine: { lineStyle: { color: c.border } },
              },
              series: [
                ...output.map((r, i) => ({
                  type: 'line' as const,
                  name: strategies[i],
                  data: r.curve.map((v) => Math.round(v.value)),
                  showSymbol: false,
                })),
                {
                  type: 'line',
                  name: '累计投入',
                  data: curve.map((v) => v.invested),
                  showSymbol: false,
                  lineStyle: { type: 'dashed' },
                },
              ],
            })}
          />
        </>
      )}
      <p className="etf-note">
        每月首个共同收盘日投入，季度首个共同收盘日或触及偏离阈值后的下一共同收盘日恢复目标权重。允许零碎份额，按比例计双向成本，未模拟整手、最低佣金或停牌冲击。折算年化可能受短区间影响。
      </p>
    </>
  )
}
