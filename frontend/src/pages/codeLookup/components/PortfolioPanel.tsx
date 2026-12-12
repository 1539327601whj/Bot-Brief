import { useEffect, useRef, useState, type ChangeEvent, type FormEvent } from 'react'
import { Link } from 'react-router-dom'
import api from '../../../utils/api'
import {
  buildInvestmentBackup,
  INVESTMENT_SYNC_EVENT,
  isValidEtfCode,
  readWatchlistEtfs,
  restoreInvestmentBackup,
  toggleWatchlistEtf,
} from '../../../utils/investmentStore'
import { num, signedPct } from '../format'
import {
  applyFill,
  compareReturns,
  GROUPS,
  groupAmounts,
  inferAssetGroup,
  readPortfolio,
  suggestedEntry,
  type AssetGroup,
  type Portfolio,
} from '../portfolio'
import type { CoreView, PricePoint, SeriesView } from '../types'

function money(value: number) {
  return value.toLocaleString('zh-CN', { maximumFractionDigits: 2 }) + ' 元'
}

function signedMoney(value: number) {
  const prefix = value > 0 ? '+' : ''
  return prefix + value.toLocaleString('zh-CN', { maximumFractionDigits: 2 }) + ' 元'
}

function displayTranches(value: number, budget: number) {
  return budget > 0 ? num((value / budget) * 10, 2) + ' 成' : '待设额度'
}

const CODE = /^\d{6}$/

export default function PortfolioPanel({ userId, core }: { userId: number; core: CoreView | null }) {
  const storageKey = `briefmind_etf_portfolio_v1_${userId}`
  const [portfolio, setPortfolio] = useState(() => readPortfolio(storageKey))
  const [planRevision, setPlanRevision] = useState(0)
  const [message, setMessage] = useState('')
  const [problem, setProblem] = useState('')
  const [livePrices, setLivePrices] = useState<Record<string, number>>({})
  const fileInputRef = useRef<HTMLInputElement>(null)

  useEffect(() => {
    function sync(event?: Event) {
      if (!event || !(event instanceof StorageEvent) || event.key === storageKey || event.key === null) {
        setPortfolio(readPortfolio(storageKey))
        setPlanRevision(value => value + 1)
      }
    }
    window.addEventListener('storage', sync)
    window.addEventListener(INVESTMENT_SYNC_EVENT, sync)
    return () => {
      window.removeEventListener('storage', sync)
      window.removeEventListener(INVESTMENT_SYNC_EVENT, sync)
    }
  }, [storageKey])

  // 当前已查 ETF 的最新价直接同步进内存映射
  useEffect(() => {
    const c = core?.code.match(/\d{6}$/)?.[0]
    const p = core?.quote?.price
    if (c && p != null && p > 0) {
      setLivePrices(prev => (prev[c] === p ? prev : { ...prev, [c]: p }))
    }
  }, [core?.code, core?.quote?.price])

  // 为其余已录入持仓按需静默拉取最新价（仅在尚未缓存时查一次，用于计算实时市值与浮动盈亏）
  const holdingCodesKey = portfolio.holdings.map(h => h.code).sort().join(',')
  useEffect(() => {
    if (!holdingCodesKey) return
    let active = true
    const missing = portfolio.holdings.map(h => h.code).filter(c => livePrices[c] === undefined)
    if (missing.length === 0) return
    Promise.allSettled(
      missing.map(async c => {
        const res = await api.get('/code-lookup/v2/core', { params: { code: c } })
        const data = res.data?.code === 200 ? (res.data.data as CoreView | undefined) : undefined
        const price = data?.quote?.price ?? data?.technical?.price ?? null
        return price != null && price > 0 ? ([c, price] as const) : null
      }),
    ).then(results => {
      if (!active) return
      const patch: Record<string, number> = {}
      for (const r of results) {
        if (r.status === 'fulfilled' && r.value) {
          patch[r.value[0]] = r.value[1]
        }
      }
      if (Object.keys(patch).length > 0) {
        setLivePrices(prev => ({ ...prev, ...patch }))
      }
    })
    return () => {
      active = false
    }
    // eslint-disable-next-line react-hooks/exhaustive-deps
  }, [holdingCodesKey])

  function persist(update: (current: Portfolio) => Portfolio, success: string, settings = false) {
    setProblem('')
    setMessage('')
    try {
      const next = update(readPortfolio(storageKey))
      localStorage.setItem(storageKey, JSON.stringify(next))
      setPortfolio(next)
      if (settings) setPlanRevision(value => value + 1)
      window.dispatchEvent(new CustomEvent(INVESTMENT_SYNC_EVENT))
      setMessage(success)
      return true
    } catch (error) {
      setProblem(error instanceof Error ? error.message : '当前浏览器无法保存仓位')
      return false
    }
  }

  function savePlan(event: FormEvent<HTMLFormElement>) {
    event.preventDefault()
    const data = new FormData(event.currentTarget)
    persist(
      current => {
        const capital = Number(data.get('capital'))
        if (!Number.isFinite(capital) || capital <= 0 || !Number.isSafeInteger(Math.round(capital * 100))) {
          throw new Error('请输入有效的计划总资金')
        }
        const allocations = { ...current.allocations }
        const codes = new Set<string>()
        let total = 0
        for (const { key, label } of GROUPS) {
          const weight = Number(data.get(`${key}-weight`))
          const floor = Number(data.get(`${key}-floor`))
          const benchmark = String(data.get(`${key}-benchmark`) ?? '').trim()
          if (!(weight >= 0 && weight <= 100 && floor >= 1 && floor <= 10)) {
            throw new Error(`${label}的计划比例须在 0% 至 100%，底仓须在 1 至 10 成之间`)
          }
          if (benchmark && (!CODE.test(benchmark) || codes.has(benchmark))) {
            throw new Error(`${label}的代表 ETF 须是未被其他类别使用的六位代码`)
          }
          if (benchmark) codes.add(benchmark)
          total += Math.round(weight * 100)
          allocations[key] = { weight, floor, benchmark }
        }
        if (total > 10000) throw new Error('各类资产计划比例合计不能超过 100%')
        return { ...current, capital, allocations }
      },
      '组合计划已保存',
      true,
    )
  }

  function handleExportBackup() {
    setProblem('')
    try {
      const backup = buildInvestmentBackup(userId)
      const blob = new Blob([JSON.stringify(backup, null, 2)], { type: 'application/json;charset=utf-8' })
      const url = URL.createObjectURL(blob)
      const a = document.createElement('a')
      const day = new Date().toISOString().slice(0, 10)
      a.href = url
      a.download = `briefmind-investment-backup-${day}.json`
      document.body.appendChild(a)
      a.click()
      a.remove()
      URL.revokeObjectURL(url)
      setMessage('已导出组合计划、实际持仓与市场观察自选 JSON 备份')
    } catch (err) {
      setProblem(err instanceof Error ? err.message : '导出备份失败')
    }
  }

  function handleImportFile(event: ChangeEvent<HTMLInputElement>) {
    const file = event.target.files?.[0]
    event.target.value = ''
    if (!file) return
    setProblem('')
    setMessage('')
    const reader = new FileReader()
    reader.onload = () => {
      try {
        const text = typeof reader.result === 'string' ? reader.result : ''
        const stats = restoreInvestmentBackup(userId, text)
        setPortfolio(readPortfolio(storageKey))
        setPlanRevision(v => v + 1)
        setMessage(`备份已恢复：${stats.holdingsCount} 只持仓、${stats.watchlistCount} 只市场观察自选 ETF`)
      } catch (err) {
        setProblem(err instanceof Error ? err.message : '导入备份失败')
      }
    }
    reader.readAsText(file, 'utf-8')
  }

  function syncHoldingsToWatchlist() {
    const existing = new Set(readWatchlistEtfs(userId))
    const candidates = new Set<string>()
    for (const h of portfolio.holdings) {
      if (isValidEtfCode(h.code)) candidates.add(h.code)
    }
    for (const { key } of GROUPS) {
      const bm = portfolio.allocations[key].benchmark
      if (bm && isValidEtfCode(bm)) candidates.add(bm)
    }
    let added = 0
    for (const c of candidates) {
      if (!existing.has(c)) {
        const res = toggleWatchlistEtf(userId, c)
        if (res.added) added += 1
      }
    }
    setMessage(
      added > 0
        ? `已将 ${added} 只组合/代表 ETF 同步至「市场观察」自选看板`
        : '组合中的 ETF 已全部在「市场观察」看板覆盖范围内',
    )
  }

  // 计算整体持仓成本、实时市值与浮动盈亏
  const totalCost = portfolio.holdings.reduce((sum, h) => sum + h.cost, 0)
  let pricedCost = 0
  let pricedMarketValue = 0
  for (const h of portfolio.holdings) {
    const p = livePrices[h.code]
    if (p != null && p > 0) {
      pricedCost += h.cost
      pricedMarketValue += h.shares * p
    }
  }
  const totalPnl = pricedCost > 0 ? pricedMarketValue - pricedCost : null
  const totalPnlPct = pricedCost > 0 && totalPnl !== null ? (totalPnl / pricedCost) * 100 : null

  const code = core?.code.match(/\d{6}$/)?.[0]
  return (
    <section className="cl-subcard cl-portfolio" aria-label="ETF 组合与仓位">
      <header>
        <h3>ETF 组合与仓位</h3>
        <div className="cl-portfolio-head-links">
          <span>仓位按各类计划额度计算</span>
          <Link to="/portfolio" className="cl-inline-link">
            云端持仓与同花顺导入 →
          </Link>
          <Link to="/market-watch" className="cl-inline-link">
            去市场观察看持仓消息面 →
          </Link>
        </div>
      </header>

      {core?.assetType === 'ETF' && code && (
        <CurrentEtf key={code} core={core} code={code} portfolio={portfolio} persist={persist} />
      )}
      {problem && (
        <p className="cl-portfolio-error" role="alert">
          {problem}
        </p>
      )}
      {message && <p role="status">{message}</p>}

      {portfolio.holdings.length > 0 && (
        <div className="cl-numbers cl-portfolio-summary-strip">
          <div>
            <label>计划总资金</label>
            <b>{portfolio.capital > 0 ? money(portfolio.capital) : '未设'}</b>
            <p>剩余可用现金 {portfolio.capital > 0 ? money(Math.max(0, portfolio.capital - totalCost)) : '—'}</p>
          </div>
          <div>
            <label>合计持仓成本</label>
            <b>{money(totalCost)}</b>
            <p>
              {portfolio.capital > 0 ? `成本占总资金 ${num((totalCost / portfolio.capital) * 100, 1)}%` : `${portfolio.holdings.length} 只持仓`}
            </p>
          </div>
          <div>
            <label>持仓实时参考市值</label>
            <b>{pricedCost > 0 ? money(pricedMarketValue + (totalCost - pricedCost)) : '读取现价中…'}</b>
            <p>
              {portfolio.capital > 0 && pricedCost > 0
                ? `市值占总资金 ${num(((pricedMarketValue + (totalCost - pricedCost)) / portfolio.capital) * 100, 1)}%`
                : '按最新行情折算'}
            </p>
          </div>
          <div>
            <label>合计浮动盈亏（不含分红）</label>
            <b className={totalPnl != null ? (totalPnl > 0 ? 'cl-up-text' : totalPnl < 0 ? 'cl-down-text' : '') : ''}>
              {totalPnl != null ? `${signedMoney(totalPnl)} (${signedPct(totalPnlPct)})` : '待现价'}
            </b>
            <p>已计价持仓 {pricedCost > 0 ? money(pricedCost) : '0 元'}</p>
          </div>
        </div>
      )}

      <details open={portfolio.capital === 0 || undefined}>
        <summary>组合计划与实际持仓明细（含实时市值与备份）</summary>
        <form key={planRevision} className="cl-portfolio-form" onSubmit={savePlan}>
          <label>
            计划总资金（元）
            <input name="capital" type="number" min="0.01" step="0.01" required defaultValue={portfolio.capital || ''} />
          </label>
          <div className="cl-table-wrap">
            <table className="cl-table">
              <thead>
                <tr>
                  <th>类别</th>
                  <th>占总资金 %</th>
                  <th>底仓成数</th>
                  <th>代表 ETF</th>
                  <th>已用成本 / 计划（元）</th>
                </tr>
              </thead>
              <tbody>
                {GROUPS.map(({ key, label }) => {
                  const plan = portfolio.allocations[key]
                  const amounts = groupAmounts(portfolio, key)
                  return (
                    <tr key={key}>
                      <th scope="row">{label}</th>
                      <td>
                        <input
                          aria-label={label + '计划比例'}
                          name={`${key}-weight`}
                          type="number"
                          min="0"
                          max="100"
                          step="0.01"
                          required
                          defaultValue={plan.weight}
                        />
                      </td>
                      <td>
                        <input
                          aria-label={label + '底仓成数'}
                          name={`${key}-floor`}
                          type="number"
                          min="1"
                          max="10"
                          step="0.1"
                          required
                          defaultValue={plan.floor}
                        />
                      </td>
                      <td>
                        <input
                          aria-label={label + '代表 ETF'}
                          name={`${key}-benchmark`}
                          inputMode="numeric"
                          maxLength={6}
                          defaultValue={plan.benchmark}
                        />
                      </td>
                      <td>
                        {num(amounts.used)} / {num(amounts.budget)}
                      </td>
                    </tr>
                  )
                })}
              </tbody>
            </table>
          </div>
          <div className="cl-portfolio-toolbar">
            <button className="cl-btn cl-btn-primary" type="submit">
              保存组合计划
            </button>
            <button className="cl-btn" type="button" onClick={syncHoldingsToWatchlist}>
              同步组合 ETF 至市场观察
            </button>
            <button className="cl-btn" type="button" onClick={handleExportBackup}>
              导出 JSON 备份
            </button>
            <button className="cl-btn" type="button" onClick={() => fileInputRef.current?.click()}>
              导入恢复备份
            </button>
            <input
              ref={fileInputRef}
              type="file"
              accept="application/json,.json"
              style={{ display: 'none' }}
              onChange={handleImportFile}
            />
          </div>
        </form>

        {portfolio.holdings.length > 0 && (
          <div className="cl-table-wrap" style={{ marginTop: 12 }}>
            <table className="cl-table">
              <thead>
                <tr>
                  <th>持仓 ETF</th>
                  <th>类别</th>
                  <th>份额</th>
                  <th>均价 / 现价</th>
                  <th>持仓成本</th>
                  <th>当前市值</th>
                  <th>浮动盈亏</th>
                  <th>成本占比 / 市值占比</th>
                </tr>
              </thead>
              <tbody>
                {portfolio.holdings.map(item => {
                  const avgCost = item.shares > 0 ? item.cost / item.shares : 0
                  const live = livePrices[item.code]
                  const mv = live != null ? item.shares * live : null
                  const pnl = mv != null ? mv - item.cost : null
                  const pnlPct = pnl != null && item.cost > 0 ? (pnl / item.cost) * 100 : null
                  const costShare = portfolio.capital > 0 ? (item.cost / portfolio.capital) * 100 : null
                  const mvShare = portfolio.capital > 0 && mv != null ? (mv / portfolio.capital) * 100 : null
                  const plannedWeight = portfolio.allocations[item.group]?.weight ?? 0
                  const overweightByMv = mvShare != null && plannedWeight > 0 && mvShare > plannedWeight * 1.15
                  return (
                    <tr key={item.code}>
                      <th scope="row">
                        <Link to={`/code-lookup?code=${item.code}`} className="cl-inline-link">
                          {item.name}（{item.code}）
                        </Link>
                      </th>
                      <td>{GROUPS.find(g => g.key === item.group)?.label}</td>
                      <td>{item.shares.toLocaleString('zh-CN')}</td>
                      <td>
                        {num(avgCost, 3)} / {live != null ? num(live, 3) : '—'}
                      </td>
                      <td>{money(item.cost)}</td>
                      <td>{mv != null ? money(mv) : '—'}</td>
                      <td className={pnl != null ? (pnl > 0 ? 'cl-up-text' : pnl < 0 ? 'cl-down-text' : '') : ''}>
                        {pnl != null ? `${signedMoney(pnl)} (${signedPct(pnlPct)})` : '—'}
                      </td>
                      <td>
                        {costShare != null ? `${num(costShare, 1)}%` : '—'} /{' '}
                        {mvShare != null ? `${num(mvShare, 1)}%` : '—'}
                        {overweightByMv && <span className="cl-overweight-tag">市值超配</span>}
                      </td>
                    </tr>
                  )
                })}
              </tbody>
            </table>
          </div>
        )}
        <p className="cl-note">
          已用额度按剩余持仓的移动平均成本计算；支持导出 JSON 本地备份以防浏览器清理缓存丢失持仓。
        </p>
      </details>
      <CorrelationPanel
        key={GROUPS.map(({ key }) => portfolio.allocations[key].benchmark).join('-')}
        portfolio={portfolio}
      />
    </section>
  )
}

function CurrentEtf({
  core,
  code,
  portfolio,
  persist,
}: {
  core: CoreView
  code: string
  portfolio: Portfolio
  persist: (update: (current: Portfolio) => Portfolio, success: string) => boolean
}) {
  const holding = portfolio.holdings.find(item => item.code === code)
  const inferred =
    GROUPS.find(({ key }) => portfolio.allocations[key].benchmark === code)?.key ?? inferAssetGroup(core)
  const [choice, setChoice] = useState<AssetGroup | ''>('')
  const group = holding?.group || choice || inferred
  const amounts = group ? groupAmounts(portfolio, group) : null
  const configured = !!amounts && amounts.budget > 0
  const reference = group
    ? suggestedEntry(core, group, !!amounts && amounts.floor > 0 && amounts.used >= amounts.floor)
    : null
  const buy =
    amounts && reference
      ? Math.floor(Math.min((amounts.budget * reference.tranches) / 10, amounts.remaining, amounts.cash) * 100) / 100
      : 0
  const highPosition = core.etfResearch?.gold
    ? (core.technical?.pricePercentile1y ?? 0) >= 80
    : core.decision?.position.key === 'HIGH'
  const reduce =
    highPosition &&
    (core.technical?.momentum20d ?? 0) < 0 &&
    !core.verdict.hardFlags?.includes('PRICE_STALE') &&
    holding &&
    amounts &&
    amounts.budget > 0
      ? Math.min(holding.cost, amounts.wave, amounts.budget / 10)
      : 0
  const prem = core.quote?.premiumRatePct ?? null
  const highPremBlocked = group === 'overseas' && prem != null && prem >= 3

  function record(event: FormEvent<HTMLFormElement>) {
    event.preventDefault()
    if (!group) return
    const form = event.currentTarget
    const data = new FormData(form)
    const sell = data.get('side') === 'sell'
    if (
      persist(
        current =>
          applyFill(current, {
            code,
            name: core.name || code,
            group,
            side: sell ? 'sell' : 'buy',
            shares: Number(data.get('shares')),
            price: Number(data.get('price')),
          }),
        '已按实际成交更新持仓',
      )
    )
      form.reset()
  }

  return (
    <div className="cl-portfolio-current">
      <label>
        本 ETF 的资产类别
        <select value={group || ''} disabled={!!holding} onChange={event => setChoice(event.target.value as AssetGroup)}>
          <option value="">选择类别</option>
          {GROUPS.map(({ key, label }) => (
            <option key={key} value={key}>
              {label}
            </option>
          ))}
        </select>
      </label>
      <div className="cl-portfolio-reference">
        <h4>进场与仓位参考</h4>
        {reference && amounts ? (
          <>
            <b>
              {!configured
                ? reference.tranches > 0
                  ? '具备分批进场条件'
                  : '观望'
                : buy > 0
                  ? holding
                    ? '可评估分批加仓'
                    : '可评估分批进场'
                  : '观望 · 新增 0 成'}
            </b>
            <p>
              {reference.reason}
              {configured && reference.tranches > 0 && buy === 0 ? '。可用计划额度已用完' : '。'}
            </p>
            {!configured && <p>保存该类计划额度后可计算单笔金额。规则参考上限 {reference.tranches} 成。</p>}
            {configured && (
              <div className="cl-numbers">
                <div>
                  <label>本次新增参考</label>
                  <b>{displayTranches(buy, amounts.budget)}</b>
                  <p>
                    {money(buy)} · 总资金 {num((buy / portfolio.capital) * 100)}%
                  </p>
                </div>
                <div>
                  <label>按参考买入后</label>
                  <b>{displayTranches(amounts.used + buy, amounts.budget)}</b>
                  <p>剩余 {displayTranches(Math.max(0, amounts.remaining - buy), amounts.budget)}</p>
                </div>
                <div>
                  <label>计划底仓 / 已持波段</label>
                  <b>
                    {displayTranches(amounts.floor, amounts.budget)} / {displayTranches(amounts.wave, amounts.budget)}
                  </b>
                  <p>按该类合计持仓成本</p>
                </div>
              </div>
            )}
            {configured && amounts.used > amounts.budget && <p>该类实际持仓成本已超过计划额度。</p>}
            {highPosition && group === 'dividend' && (
              <p>红利类处于偏高位置：按长期持有收息思路，可放缓新增节奏，不因短期波动轻易清掉底仓。</p>
            )}
            {reduce > 0 && amounts && group !== 'dividend' && (
              <p>
                位置偏高且短期走弱，可评估减少波段仓。按持仓成本计，本次参考上限{' '}
                {displayTranches(reduce, amounts.budget)}，约 {money(reduce)}。
              </p>
            )}
            {group === 'overseas' && (
              <p className="cl-note">
                {highPremBlocked
                  ? `⚠️ 当前场内实时溢价率高达 ${signedPct(prem)}（≥ 3% 警戒线），场内追高易承受溢价回落损耗，优先考虑场外联接基金或等待溢价收敛。`
                  : prem != null
                    ? `当前场内实时折溢价 ${signedPct(prem)}（IOPV ${core.quote?.iopv != null ? num(core.quote.iopv, 4) : '—'}），定投前请持续核对折溢价。`
                    : '海外 QDII 场内常出现高溢价，定投前建议核对实时折溢价，溢价偏高时优先考虑场外联接基金。'}
              </p>
            )}
          </>
        ) : (
          <p>请选择该 ETF 的资产类别，以计算参考仓位。</p>
        )}
      </div>
      <details>
        <summary>录入实际成交</summary>
        <p>
          {holding
            ? `当前录入 ${holding.shares.toLocaleString('zh-CN')} 份，剩余持仓成本 ${money(holding.cost)}`
            : '当前没有录入这只 ETF 的持仓。'}
        </p>
        <form className="cl-portfolio-fill" onSubmit={record}>
          <label>
            方向
            <select name="side">
              <option value="buy">买入</option>
              <option value="sell" disabled={!holding}>
                卖出
              </option>
            </select>
          </label>
          <label>
            成交份额
            <input name="shares" type="number" min="1" step="1" required />
          </label>
          <label>
            实际成交价（元）
            <input
              name="price"
              type="number"
              min="0.0001"
              step="any"
              defaultValue={core.quote?.price ?? ''}
              required
            />
          </label>
          <button className="cl-btn" type="submit" disabled={!group}>
            保存实际成交
          </button>
        </form>
      </details>
    </div>
  )
}

function CorrelationPanel({ portfolio }: { portfolio: Portfolio }) {
  const [days, setDays] = useState(60)
  const [loading, setLoading] = useState(false)
  const [series, setSeries] = useState<Record<string, PricePoint[]> | null>(null)
  const [failed, setFailed] = useState<string[]>([])
  const chosen = GROUPS.flatMap(({ key, label }) => {
    const code = portfolio.allocations[key].benchmark
    return code ? [{ code, label, key }] : []
  })

  async function load() {
    setLoading(true)
    setSeries(null)
    const results = await Promise.allSettled(
      chosen.map(async ({ code }) => {
        const response = await api.get('/code-lookup/v2/series', {
          params: { code, kind: 'price', range: '1y', interval: '1d' },
        })
        const data = response.data?.data as SeriesView | undefined
        if (response.data?.code !== 200 || data?.interval !== '1d' || !data.price.length) throw new Error(code)
        return [code, data.price] as const
      }),
    )
    setFailed(results.flatMap((item, index) => (item.status === 'rejected' ? [chosen[index].label] : [])))
    setSeries(Object.fromEntries(results.flatMap(item => (item.status === 'fulfilled' ? [item.value] : []))))
    setLoading(false)
  }

  return (
    <details>
      <summary>资产联动</summary>
      <p className="cl-note">
        为两类或更多资产填入代表 ETF。按已收盘的同日期日收益计算，单独统计第二只下跌时两只同跌的次数。
      </p>
      <div className="cl-portfolio-fill">
        <label>
          交易日窗口
          <select value={days} onChange={event => setDays(Number(event.target.value))}>
            <option value={60}>60 日</option>
            <option value={120}>120 日</option>
          </select>
        </label>
        <button type="button" className="cl-btn" onClick={load} disabled={loading || chosen.length < 2}>
          {loading ? '正在读取日线' : '计算联动'}
        </button>
      </div>
      {failed.length > 0 && <p className="cl-note">这些代表 ETF 的本地日线暂不可用：{failed.join('、')}。</p>}
      {series && (
        <div className="cl-table-wrap">
          <table className="cl-table">
            <thead>
              <tr>
                <th>资产对</th>
                <th>相关系数</th>
                <th>前者相对后者</th>
                <th>同跌 / 后者跌</th>
                <th>观察期</th>
              </tr>
            </thead>
            <tbody>
              {chosen.flatMap((first, index) =>
                chosen.slice(index + 1).map(second => {
                  const result = compareReturns(series[first.code] || [], series[second.code] || [], days)
                  return (
                    <tr key={first.key + second.key}>
                      <th scope="row">
                        {first.label} / {second.label}
                      </th>
                      <td>{result ? num(result.correlation) : '样本不足'}</td>
                      <td>{result ? `${num(result.relative)} 个百分点` : '—'}</td>
                      <td>{result ? `${result.bothDown} / ${result.down}` : '—'}</td>
                      <td>{result ? `${result.from} 至 ${result.to}` : '—'}</td>
                    </tr>
                  )
                }),
              )}
            </tbody>
          </table>
        </div>
      )}
    </details>
  )
}
