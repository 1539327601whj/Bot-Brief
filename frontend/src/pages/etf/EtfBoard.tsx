import { useEffect, useState } from 'react'
import { Link, useNavigate } from 'react-router-dom'
import api from '../../utils/api'
import EChart from '../../components/EChart'
import { useTheme } from '../../context/ThemeContext'
import { parseFlows, premiumRank, trailing, type Price } from './etfMath'
import AllocationLab from './AllocationLab'
import './etf.css'

interface Profile {
  aum: number | null
  aumDate: string | null
  management: number | null
  custody: number | null
  tracking: number | null
  trackingDate: string | null
  target: string | null
  checkedAt: string
}
interface Observation {
  date: string
  units: number | null
  premium: number | null
  iopv: number | null
  close: number | null
  quoteTime: string | null
}
export interface Product {
  code: string
  name: string
  indexName: string
  index: string
  category: string
  primary: boolean
  profile: Profile | null
  amount20: number | null
  history: Observation[]
  prices: Price[]
}
interface Board {
  date: string
  funds: Product[]
}
interface Live {
  code: string
  premium: number | null
  time: string | null
  price: number
  iopv: number | null
}
type Num = number | null | undefined
const fmt = (n: Num, suffix = '', digits = 2) => (n == null ? '—' : n.toFixed(digits) + suffix)
const pct = (n: Num) => fmt(n, '%')
const yi = (n: Num) => (n == null ? '—' : fmt(n / 1e8, ' 亿'))
const categories: Record<string, string> = {
  broad: '宽基',
  strategy: '策略',
  sector: '行业',
  theme: '主题',
  overseas: '海外',
  gold: '黄金',
}
const last = <T,>(xs: T[]) => xs[xs.length - 1]
function order(a: Num, b: Num) {
  return a == null ? (b == null ? 0 : 1) : b == null ? -1 : b - a
}
const cost = (p: Profile | null) =>
  p?.management == null || p.custody == null ? null : p.management + p.custody
const base = '/stock-screener/etfs'
const link = (code: string) => '/stock-pick?view=peers&code=' + code
function exposures(f: Product) {
  return f.history.filter((h) => h.premium != null)
}

export default function EtfBoard({ view, code, admin }: { view: string; code: string; admin: boolean }) {
  const [data, setData] = useState<Board>()
  const [error, setError] = useState('')
  const [version, reload] = useState(0)
  useEffect(() => {
    const controller = new AbortController()
    setError('')
    api
      .get(base, { signal: controller.signal })
      .then(({ data }) => {
        if (data.code !== 200 || !data.data) throw Error(data.message)
        setData(data.data)
      })
      .catch((e) => {
        if (!controller.signal.aborted) setError(e.message || '读取 ETF 观察失败')
      })
    return () => controller.abort()
  }, [version])
  if (error)
    return (
      <p role="alert">
        {error} <button onClick={() => reload((v) => v + 1)}>重试</button>
      </p>
    )
  if (!data) return <p role="status">正在读取本地 ETF 数据…</p>
  const group = data.funds.filter((f) => f.primary)
  const current = group.find((f) => f.code === code) ?? group.find((f) => f.code === '510300') ?? group[0]
  if (!current) return <p>暂无 ETF 基础目录</p>
  return (
    <section className="etf-board">
      {view === 'peers' ? (
        <Peers
          key={current.code}
          data={data}
          current={current}
          admin={admin}
          reload={() => reload((v) => v + 1)}
        />
      ) : view === 'lab' ? (
        <AllocationLab funds={data.funds} />
      ) : (
        <Rotation funds={group} date={data.date} />
      )}
      <p className="etf-note">仅用于历史研究。数据缺失以 — 标注，历史表现不代表未来收益。</p>
    </section>
  )
}

function Rotation({ funds, date }: { funds: Product[]; date: string }) {
  const [category, choose] = useState('')
  const [days, rank] = useState(5)
  const rows = funds
    .filter((f) => !category || f.category === category)
    .map((f) => ({
      f,
      r: [1, 5, 20].map((n) => trailing(f.prices, date, n)),
      main: trailing(f.prices, date, days),
    }))
    .sort((a, b) => order(a.main, b.main))
  const active = rows.filter((v) => v.main != null)
  const positive = active.filter((v) => v.main! > 0).length
  const costly = rows.filter(({ f }) => f.history.some((h) => h.date === date && (h.premium ?? 0) >= 2.5))
  return (
    <>
      <div className="etf-toolbar">
        <div>
          <h3>每日 ETF 简报</h3>
          <small>{date} · 代表 ETF 前复权收盘价</small>
        </div>
        <select aria-label="资产类别" value={category} onChange={(e) => choose(e.target.value)}>
          <option value="">全部资产</option>
          {Object.entries(categories).map(([k, v]) => (
            <option key={k} value={k}>
              {v}
            </option>
          ))}
        </select>
      </div>
      <div className="etf-kpis">
        <div>
          近 {days} 日上涨 / 有效
          <b>
            {positive} / {active.length}
          </b>
          <small>缺价或历史不足 {rows.length - active.length} 只</small>
        </div>
        <div>
          区间领先<b>{active[0]?.f.indexName ?? '—'}</b>
          {pct(active[0]?.main)}
        </div>
        <div>
          区间末位<b>{last(active)?.f.indexName ?? '—'}</b>
          {pct(last(active)?.main)}
        </div>
        <div>
          收盘参考溢价 ≥ 2.5%<b>{costly.length} 只</b>
          <small>已采集 {rows.filter(({ f }) => last(exposures(f))?.date === date).length} 只</small>
        </div>
      </div>
      {costly.length > 0 && <p>溢价待核对 · {costly.map(({ f }) => f.indexName).join('、')}</p>}
      <div className="etf-toolbar">
        <h3>板块轮动</h3>
        <small>点击列标题排序 · 红涨绿跌</small>
      </div>
      <div className="etf-scroll">
        <table>
          <thead>
            <tr>
              <th>代表 ETF</th>
              <th>类别</th>
              {[1, 5, 20].map((n) => (
                <th key={n}>
                  <button className={days === n ? 'active' : ''} onClick={() => rank(n)}>
                    {n} 日 {days === n ? '↓' : ''}
                  </button>
                </th>
              ))}
              <th>收盘参考溢价</th>
              <th>行情截止</th>
            </tr>
          </thead>
          <tbody>
            {rows.map(({ f, r }) => (
              <tr key={f.code}>
                <td>
                  <Link to={link(f.code)}>
                    {f.indexName} · {f.code}
                  </Link>
                </td>
                <td>{categories[f.category]}</td>
                {r.map((n, i) => (
                  <td
                    key={i}
                    style={
                      n
                        ? {
                            backgroundColor:
                              'color-mix(in srgb, var(' +
                              (n > 0 ? '--up-red' : '--down-green') +
                              ') ' +
                              Math.min(47, 8 + Math.abs(n) * 4) +
                              '%, transparent)',
                          }
                        : {}
                    }
                  >
                    {pct(n)}
                  </td>
                ))}
                <td>{pct(f.history.find((h) => h.date === date)?.premium)}</td>
                <td>{last(f.prices)?.date || '—'}</td>
              </tr>
            ))}
          </tbody>
        </table>
      </div>
      <p className="etf-note">
        同一截止日按最近 1、5、20 根日线计算，停牌或缺价会拉长实际区间。点击指数查看同指数基金。
      </p>
    </>
  )
}

function Peers({
  data,
  current,
  admin,
  reload,
}: {
  data: Board
  current: Product
  admin: boolean
  reload: () => void
}) {
  const navigate = useNavigate()
  const [sort, setSort] = useState('amount')
  const [busy, setBusy] = useState(false)
  const [message, setMessage] = useState('')
  const [active, setActive] = useState(current.code)
  const [live, setLive] = useState<Live[]>([])
  const { theme } = useTheme()
  const metric = (f: Product) => {
    if (sort === 'amount') return f.amount20
    if (sort === 'aum') return f.profile?.aum
    const n = sort === 'fee' ? cost(f.profile) : f.profile?.tracking
    return n == null ? null : -n
  }
  const peers = data.funds
    .filter((f) => f.index === current.index)
    .sort((a, b) => order(metric(a), metric(b)))
  const fund = peers.find((f) => f.code === active) || current
  const premiums = exposures(fund).slice(-250)
  const prices = premiums.map((h) => h.premium!)
  const units = fund.history.filter((h) => h.units != null)
  const latest = last(units),
    previous = units[units.length - 2]
  async function refresh() {
    setBusy(true)
    setMessage('')
    try {
      const { data: res } = await api.post(base + '/' + current.code + '/refresh', null, { timeout: 90000 })
      if (res.code !== 200 || !res.data) throw Error(res.message || '更新失败')
      setLive(res.data.quotes)
      setMessage(
        res.data.notes.join(' · ') ||
          (res.data.quotes.length ? '已核对可用行情，缺失字段保留为空。' : '暂无新行情，保留历史记录。'),
      )
      reload()
    } catch (e) {
      setMessage(e instanceof Error ? e.message : '更新失败')
    } finally {
      setBusy(false)
    }
  }
  return (
    <>
      <div className="etf-toolbar">
        <div>
          <h3>同指数 ETF 对比</h3>
          <small>
            本地目录 · {current.indexName} · 已匹配 {peers.length} 只
          </small>
        </div>
        <select aria-label="跟踪指数" value={current.code} onChange={(e) => navigate(link(e.target.value))}>
          {data.funds
            .filter((f) => f.primary)
            .map((f) => (
              <option key={f.code} value={f.code}>
                {f.indexName} · {f.code}
              </option>
            ))}
        </select>
        <select aria-label="比较排序" value={sort} onChange={(e) => setSort(e.target.value)}>
          <option value="amount">成交额优先</option>
          <option value="aum">规模优先</option>
          <option value="fee">低费率优先</option>
          <option value="tracking">低跟踪误差优先</option>
        </select>
        {admin && (
          <button disabled={busy} onClick={refresh}>
            {busy ? '正在核对…' : '刷新行情与档案'}
          </button>
        )}
      </div>
      {message && <p role="status">{message}</p>}
      <div className="etf-scroll">
        <table>
          <thead>
            <tr>
              <th>基金 / 代码</th>
              <th>资产规模</th>
              <th>20 日成交额中位</th>
              <th>管理 + 托管年费</th>
              <th>年化跟踪误差</th>
              <th>参考溢价</th>
              <th>分析</th>
            </tr>
          </thead>
          <tbody>
            {peers.map((f) => {
              const p = f.profile,
                q = live.find((v) => v.code === f.code),
                obs = last(exposures(f))
              return (
                <tr key={f.code}>
                  <td>
                    <Link to={'/code-lookup?code=' + f.code}>{f.name || f.indexName}</Link>
                    <small>{f.code}</small>
                  </td>
                  <td>
                    {yi(p?.aum)}
                    <small>{p?.aumDate}</small>
                  </td>
                  <td>
                    {yi(f.amount20)}
                    <small>{last(f.prices)?.date}</small>
                  </td>
                  <td>
                    {pct(cost(p))}
                    <small>
                      {pct(p?.management)} + {pct(p?.custody)}
                    </small>
                  </td>
                  <td>
                    {pct(p?.tracking)}
                    <small>{p?.trackingDate}</small>
                  </td>
                  <td>
                    {pct(q ? q.premium : obs?.premium)}
                    <small>{q ? q.time?.replace('T', ' ') : obs?.date}</small>
                  </td>
                  <td>
                    <button
                      className={fund.code === f.code ? 'active' : ''}
                      onClick={() => setActive(f.code)}
                    >
                      历史
                    </button>
                  </td>
                </tr>
              )
            })}
          </tbody>
        </table>
      </div>
      <p className="etf-note">
        按指数池、跟踪代码或档案中一致的跟踪标的归组。每次最多核验 4
        份档案，未核验产品不作同指数比较。费率仅列管理和托管费，跟踪误差请核对截止日。
        {!admin && '演示模式仅读取已同步数据。'}
      </p>
      <h3>
        {fund.name} · {fund.code}
      </h3>
      <div className="etf-kpis">
        <div>
          最近收盘参考溢价<b>{pct(last(prices))}</b>
          <small>{last(premiums)?.date || '等待收盘归档'}</small>
        </div>
        <div>
          60 / 250 次观测分位
          <b>
            {pct(premiumRank(prices, 60))} / {pct(premiumRank(prices, 250))}
          </b>
          <small>有效观测 {prices.length} 次</small>
        </div>
        <div>
          最近披露份额
          <b>
            {yi(latest?.units)}
            {latest ? '份' : ''}
          </b>
          <small>{latest?.date || '暂无明确披露日期'}</small>
        </div>
        <div>
          较上次披露变化<b>{previous ? yi(latest.units! - previous.units!) + '份' : '—'}</b>
          <small>{previous?.date || '至少需要两期披露'}</small>
        </div>
      </div>
      {prices.length >= 2 && (
        <EChart
          theme={theme}
          height={225}
          ariaLabel="场内收盘参考折溢价百分比"
          buildOption={(c) => ({
            grid: { left: 58, right: 24, bottom: 32, top: 20 },
            tooltip: { trigger: 'axis' },
            xAxis: { type: 'category', data: premiums.map((p) => p.date), axisLabel: { color: c.muted } },
            yAxis: {
              type: 'value',
              axisLabel: { formatter: '{value}%', color: c.muted },
              splitLine: { lineStyle: { color: c.border } },
            },
            series: [{ type: 'line', name: '折溢价 (%)', data: prices, showSymbol: false, color: c.accent }],
          })}
        />
      )}
      <FlowImport key={fund.code} fund={fund} />
      <p className="etf-note">
        折溢价使用场内价格与行情源参考净值 IOPV
        计算。跨境产品需核对境外市场时差和净值时点。份额来自基金档案披露，不能直接当作每日资金流入。
        <Link to="/portfolio">前往持仓设置溢价提醒 →</Link>
      </p>
    </>
  )
}

function FlowImport({ fund }: { fund: Product }) {
  const [input, setInput] = useState('')
  const [error, setError] = useState('')
  const [flows, setFlows] = useState<ReturnType<typeof parseFlows>>()
  function calculate() {
    setError('')
    try {
      setFlows(
        parseFlows(
          input,
          fund.code,
          fund.prices.map((p) => p.date),
        ),
      )
    } catch (e) {
      setError(e instanceof Error ? e.message : '无法解析份额')
    }
  }
  return (
    <details className="etf-flow">
      <summary>按日估算净申赎 · 本地导入</summary>
      <p className="etf-note">
        粘贴当前产品的 CSV
        或表格，按顺序提供代码、日期（YYYY-MM-DD）、总份额（份）、单位净值（元）。请先调整拆分和合并。数据仅在当前页面计算。
      </p>
      <textarea
        aria-label="份额与净值明细"
        rows={4}
        maxLength={300000}
        value={input}
        placeholder="代码,日期,总份额,单位净值"
        onChange={(e) => {
          setInput(e.target.value)
          setFlows(undefined)
          setError('')
        }}
      />
      <button onClick={calculate} disabled={!input.trim()}>
        计算 {fund.code} 份额变化
      </button>
      {error && <p role="alert">{error}</p>}
      {flows && (
        <>
          <p>
            截至 {flows.date} ·{' '}
            {flows.streak
              ? '连续' + Math.abs(flows.streak) + ' 个观测日净' + (flows.streak > 0 ? '申购' : '赎回')
              : '最近一期份额不变'}
          </p>
          <div className="etf-kpis">
            {flows.windows.map((w) => (
              <div key={w.n}>
                {w.n} 日估算净额
                <b>{w.amount == null ? '—' : fmt(w.amount / 10000, ' 万元')}</b>
                <small>份额变化 {w.units == null ? '—' : fmt(w.units / 10000, ' 万份')}</small>
              </div>
            ))}
          </div>
        </>
      )}
      <p className="etf-note">
        按每日份额增减乘当天单位净值汇总。只取与本地日线连续匹配的最近区间，不含二级市场成交资金。
      </p>
    </details>
  )
}
