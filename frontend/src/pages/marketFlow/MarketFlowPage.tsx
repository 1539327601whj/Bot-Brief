import { useCallback, useEffect, useMemo, useState } from 'react'
import { Link } from 'react-router-dom'
import EChart from '../../components/EChart'
import TaskStatusBanner from '../../components/TaskStatusBanner'
import { useAuth } from '../../context/AuthContext'
import { useTheme } from '../../context/ThemeContext'
import {
  fetchEtfFlowHistory,
  fetchMarketFlowDashboard,
  fetchSectorCrowdingTrend,
  syncMarketFlow,
  type EtfFlowHistoryView,
  type EtfFlowItem,
  type LedgerDashboard,
  type SectorCrowdingItem,
  type SectorTrendView,
  type SyncReport,
} from '../../api/marketFlow'
import {
  extractErrorInfo,
  getPageStateCache,
  runBackgroundTask,
  setPageStateCache,
  useBackgroundTask,
} from '../../utils/backgroundTasks'
import './MarketFlowPage.css'

type ActiveTab = 'turnover' | 'etf' | 'sector' | 'leverage'
type SectorScope = 'A_INDUSTRY' | 'ETF_CATEGORY'

const SYNC_TASK_KEY = 'market-flow:sync'
const CACHE_KEY = 'market-flow:dashboard'

function fmtYi(val: number | null | undefined, digits = 2, signed = false): string {
  if (val == null || Number.isNaN(val)) return '—'
  const yi = val / 1e8
  const prefix = signed && yi > 0 ? '+' : ''
  return `${prefix}${yi.toFixed(digits)} 亿`
}

function fmtYiHkd(val: number | null | undefined, digits = 2, signed = false): string {
  if (val == null || Number.isNaN(val)) return '—'
  const yi = val / 1e8
  const prefix = signed && yi > 0 ? '+' : ''
  return `${prefix}${yi.toFixed(digits)} 亿港元`
}

function fmtWanYi(val: number | null | undefined, digits = 2): string {
  if (val == null || Number.isNaN(val)) return '—'
  return `${(val / 1e12).toFixed(digits)} 万亿`
}

function fmtYiUnits(val: number | null | undefined, digits = 2, signed = false): string {
  if (val == null || Number.isNaN(val)) return '—'
  const yi = val / 1e8
  const prefix = signed && yi > 0 ? '+' : ''
  if (Math.abs(yi) >= 0.01) {
    return `${prefix}${yi.toFixed(digits)} 亿份`
  }
  const wan = val / 1e4
  return `${prefix}${wan.toFixed(1)} 万份`
}

function fmtYiHands(val: number | null | undefined): string {
  if (val == null || Number.isNaN(val)) return '—'
  return `${(val / 1e8).toFixed(2)} 亿手`
}

function fmtPct(val: number | null | undefined, digits = 2, signed = false): string {
  if (val == null || Number.isNaN(val)) return '—'
  const prefix = signed && val > 0 ? '+' : ''
  return `${prefix}${val.toFixed(digits)}%`
}

function signClass(val: number | null | undefined): string {
  if (val == null || val === 0) return 'mf-flat'
  return val > 0 ? 'mf-up' : 'mf-down'
}

function tempBadgeClass(code: string): string {
  if (code === 'OVERHEATED') return 'mf-badge mf-badge-hot'
  if (code === 'ACTIVE') return 'mf-badge mf-badge-warm'
  if (code === 'ICE_COLD' || code === 'COOL') return 'mf-badge mf-badge-cold'
  return 'mf-badge mf-badge-neutral'
}

function crowdingBadgeClass(code: string): string {
  if (code === 'EXTREME_HOT') return 'mf-badge mf-badge-hot'
  if (code === 'HOT') return 'mf-badge mf-badge-warm'
  if (code === 'EXTREME_COLD' || code === 'COLD') return 'mf-badge mf-badge-cold'
  return 'mf-badge mf-badge-neutral'
}

function streakText(streak: number): string {
  if (!streak) return '—'
  return streak > 0 ? `连申 ${streak} 日` : `连赎 ${Math.abs(streak)} 日`
}

function exportLedgerCsv(dashboard: LedgerDashboard) {
  const headers = [
    '交易日',
    '上证成交额(亿元)',
    '深证成交额(亿元)',
    '两市总成交额(亿元)',
    '20日均量(亿元)',
    '北证50成交额(亿元)',
    '两市成交量(亿手)',
    '上证收盘',
    '上证涨跌幅(%)',
    '上涨家数',
    '下跌家数',
    '主力大单估算(亿元)',
    '两融余额(亿元)',
    '融资余额(亿元)',
    '当日融资净流入(亿元)',
    '南向净流入(亿港元)',
    '南向沪市(亿港元)',
    '南向深市(亿港元)',
  ]
  const toYi = (v: number | null) => (v == null ? '' : (v / 1e8).toFixed(2))
  const toNum = (v: number | null) => (v == null ? '' : String(v))
  const lines = [headers.join(',')]
  for (const p of dashboard.market.series) {
    lines.push(
      [
        p.tradeDate,
        toYi(p.shAmount),
        toYi(p.szAmount),
        toYi(p.totalAmount),
        toYi(p.totalAmountMa20),
        toYi(p.bjAmount),
        toYi(p.totalVolume),
        toNum(p.shClose),
        toNum(p.shPctChange),
        toNum(p.upCount),
        toNum(p.downCount),
        toYi(p.mainNetInflow),
        toYi(p.marginBalance),
        toYi(p.marginFinanceBalance),
        toYi(p.marginNetBuy),
        toYi(p.southboundNetInflow),
        toYi(p.southboundShNet),
        toYi(p.southboundSzNet),
      ].join(','),
    )
  }
  const blob = new Blob(['\uFEFF' + lines.join('\n')], { type: 'text/csv;charset=utf-8;' })
  const url = URL.createObjectURL(blob)
  const a = document.createElement('a')
  a.href = url
  a.download = `market-flow-ledger-${dashboard.market.latestTurnoverDate || 'latest'}.csv`
  a.click()
  URL.revokeObjectURL(url)
}

export default function MarketFlowPage() {
  const { user } = useAuth()
  const { theme } = useTheme()
  const isAdmin = user?.role === 'ADMIN'

  const cached = getPageStateCache<{ days: number; data: LedgerDashboard }>(CACHE_KEY)
  const [days, setDays] = useState<number>(cached?.days ?? 120)
  const [data, setData] = useState<LedgerDashboard | null>(cached?.data ?? null)
  const [loading, setLoading] = useState<boolean>(!cached?.data)
  const [error, setError] = useState<string>('')
  const [tab, setTab] = useState<ActiveTab>('turnover')
  const [showLedgerTable, setShowLedgerTable] = useState<boolean>(false)

  // ETF 下钻与筛选状态
  const [etfQuery, setEtfQuery] = useState('')
  const [etfExchange, setEtfExchange] = useState<'ALL' | 'SSE' | 'SZSE'>('ALL')
  const [etfCategory, setEtfCategory] = useState<string>('ALL')
  const [etfSort, setEtfSort] = useState<'flow1d' | 'flow5d' | 'flow20d' | 'units'>('flow1d')
  const [selectedEtf, setSelectedEtf] = useState<string | null>(null)
  const [etfHistory, setEtfHistory] = useState<EtfFlowHistoryView | null>(null)
  const [etfHistoryLoading, setEtfHistoryLoading] = useState(false)

  // 行业拥挤度下钻状态
  const [sectorScope, setSectorScope] = useState<SectorScope>('A_INDUSTRY')
  const [sectorQuery, setSectorQuery] = useState('')
  const [selectedSector, setSelectedSector] = useState<string | null>(null)
  const [sectorTrend, setSectorTrend] = useState<SectorTrendView | null>(null)
  const [sectorTrendLoading, setSectorTrendLoading] = useState(false)

  const syncTask = useBackgroundTask<SyncReport>(SYNC_TASK_KEY)

  const loadDashboard = useCallback(async (rangeDays: number) => {
    setLoading(true)
    setError('')
    try {
      const next = await fetchMarketFlowDashboard(rangeDays)
      setData(next)
      setPageStateCache(CACHE_KEY, { days: rangeDays, data: next })
      // 如果 A 股行业快照尚为空但 ETF 赛道已有历史，自动切换到 ETF 赛道避免空视图
      if (next.industryCrowding.items.length === 0 && next.etfCategoryCrowding.items.length > 0) {
        setSectorScope('ETF_CATEGORY')
      }
    } catch (e) {
      setError(extractErrorInfo(e, '读取成交与资金流账本失败').message)
    } finally {
      setLoading(false)
    }
  }, [])

  useEffect(() => {
    loadDashboard(days)
  }, [days, loadDashboard])

  // 后台同步完成后自动刷新看板
  useEffect(() => {
    if (syncTask?.status === 'success' && syncTask.finishedAt) {
      loadDashboard(days)
    }
  }, [syncTask?.status, syncTask?.finishedAt, days, loadDashboard])

  const handleSync = (backfill: boolean) => {
    runBackgroundTask<SyncReport>({
      key: SYNC_TASK_KEY,
      title: backfill ? '回补近 1 年成交与资金流账本' : '同步最新成交与资金流账本',
      route: '/market-flow',
      detail: backfill
        ? '拉取近 1 年两市成交额、两融、港股通南向及沪深交易所 ETF 官方份额并重算拥挤度…'
        : '同步当日两市成交、交易所 ETF 官方份额、两融与南向资金并刷新本地拥挤度…',
      executor: () => syncMarketFlow(backfill),
      summarize: (r) =>
        `成交 ${r.turnoverDaysWritten} 天 · 两融 ${r.marginDaysWritten} 天 · 南向 ${r.southboundDaysWritten} 天 · 上交所ETF ${r.sseEtfRowsWritten} 条 · 深交所ETF ${r.szseEtfRowsWritten} 条`,
    })
  }

  const openEtfHistory = useCallback(async (code: string) => {
    setSelectedEtf(code)
    setEtfHistoryLoading(true)
    try {
      const h = await fetchEtfFlowHistory(code, 90)
      setEtfHistory(h)
    } catch {
      setEtfHistory(null)
    } finally {
      setEtfHistoryLoading(false)
    }
  }, [])

  const openSectorTrend = useCallback(
    async (scope: SectorScope, name: string) => {
      setSelectedSector(name)
      setSectorTrendLoading(true)
      try {
        const t = await fetchSectorCrowdingTrend(scope, name, 120)
        setSectorTrend(t)
      } catch {
        setSectorTrend(null)
      } finally {
        setSectorTrendLoading(false)
      }
    },
    [],
  )

  const filteredEtfs = useMemo<EtfFlowItem[]>(() => {
    const list = data?.etfFlows.items ?? []
    const q = etfQuery.trim().toLowerCase()
    const filtered = list.filter((item) => {
      if (etfExchange !== 'ALL' && item.exchange !== etfExchange) return false
      if (etfCategory !== 'ALL' && item.category !== etfCategory) return false
      if (q) {
        const hay = `${item.etfCode} ${item.etfName ?? ''} ${item.indexName ?? ''}`.toLowerCase()
        if (!hay.includes(q)) return false
      }
      return true
    })
    return [...filtered].sort((a, b) => {
      if (etfSort === 'units') return b.totalUnits - a.totalUnits
      const va =
        etfSort === 'flow5d' ? a.estNetFlow5D : etfSort === 'flow20d' ? a.estNetFlow20D : a.estNetFlow1D
      const vb =
        etfSort === 'flow5d' ? b.estNetFlow5D : etfSort === 'flow20d' ? b.estNetFlow20D : b.estNetFlow1D
      if (va == null && vb == null) return b.totalUnits - a.totalUnits
      if (va == null) return 1
      if (vb == null) return -1
      return vb - va
    })
  }, [data, etfQuery, etfExchange, etfCategory, etfSort])

  const activeSectorOverview = useMemo(() => {
    if (!data) return null
    return sectorScope === 'A_INDUSTRY' ? data.industryCrowding : data.etfCategoryCrowding
  }, [data, sectorScope])

  const filteredSectors = useMemo<SectorCrowdingItem[]>(() => {
    const list = activeSectorOverview?.items ?? []
    const q = sectorQuery.trim().toLowerCase()
    if (!q) return list
    return list.filter((item) => item.sectorName.toLowerCase().includes(q))
  }, [activeSectorOverview, sectorQuery])

  const market = data?.market
  const etfFlows = data?.etfFlows

  return (
    <div className="mf-page">
      {/* 顶部标题与工具栏 */}
      <section className="mf-hero">
        <div className="mf-hero-main">
          <h2>成交量与真实资金流账本</h2>
          <p className="mf-hero-sub">
            每日自动记录沪深两市成交额与量能温度计、上交所/深交所官方 ETF 份额变动估算净申赎、本地零外呼行业成交拥挤度，以及两融杠杆与港股通南向资金。
          </p>
        </div>
        <div className="mf-hero-actions">
          <div className="mf-range-group" role="group" aria-label="统计区间">
            {[60, 120, 250].map((d) => (
              <button
                key={d}
                type="button"
                className={`mf-range-btn ${days === d ? 'is-active' : ''}`}
                onClick={() => setDays(d)}
              >
                近 {d} 日
              </button>
            ))}
          </div>
          {isAdmin && (
            <>
              <button
                type="button"
                className="mf-btn mf-btn-primary"
                disabled={syncTask?.status === 'running'}
                onClick={() => handleSync(false)}
              >
                {syncTask?.status === 'running' ? '同步中…' : '同步最新'}
              </button>
              <button
                type="button"
                className="mf-btn"
                disabled={syncTask?.status === 'running'}
                onClick={() => handleSync(true)}
                title="拉取近 1 年两市成交额、两融、南向历史及上交所近 10 日 ETF 份额"
              >
                回补近 1 年历史
              </button>
            </>
          )}
          <button type="button" className="mf-btn" onClick={() => loadDashboard(days)} disabled={loading}>
            刷新视图
          </button>
        </div>
      </section>

      <TaskStatusBanner tasks={[syncTask]} showSuccess={true} showError={true} />

      {error && (
        <div className="mf-error-banner" role="alert">
          <span>{error}</span>
          <button type="button" className="mf-btn mf-btn-sm" onClick={() => loadDashboard(days)}>
            重试
          </button>
        </div>
      )}

      {loading && !data && (
        <div className="mf-empty" role="status">
          正在读取本地成交量与资金流账本…
        </div>
      )}

      {data && market && etfFlows && (
        <>
          {data.status.notes.length > 0 && (
            <div className="mf-note-banner">
              {data.status.notes.map((n, idx) => (
                <div key={idx}>• {n}</div>
              ))}
            </div>
          )}

          {/* 4 张核心 KPI 卡片 */}
          <section className="mf-kpi-grid">
            <article className="mf-kpi-card">
              <div className="mf-kpi-head">
                <span>沪深两市总成交额</span>
                <span className={tempBadgeClass(market.temperatureCode)}>{market.temperatureLabel}</span>
              </div>
              <div className="mf-kpi-val">{fmtYi(market.latestTotalAmount, 0)}</div>
              <div className="mf-kpi-meta">
                <span className={signClass(market.amountDelta)}>
                  较前日 {fmtYi(market.amountDelta, 0, true)} ({fmtPct(market.amountDeltaPct, 1, true)})
                </span>
                <span>
                  20日均比 {market.vsMa20Ratio != null ? `${market.vsMa20Ratio.toFixed(2)}x` : '—'}
                </span>
                <span>
                  1年分位 {market.turnoverPercentile1Y != null ? `${market.turnoverPercentile1Y.toFixed(1)}%` : '—'}
                </span>
              </div>
              <div className="mf-kpi-meta">
                <span>截止 {market.latestTurnoverDate ?? '—'}</span>
                <span>量 {fmtYiHands(market.latestTotalVolume)}</span>
                {market.latestBjAmount != null && <span>北证50 {fmtYi(market.latestBjAmount, 1)}</span>}
              </div>
            </article>

            <article className="mf-kpi-card">
              <div className="mf-kpi-head">
                <span>核心 ETF 估算净申赎（单日）</span>
                <span className="mf-badge mf-badge-neutral">追踪 {etfFlows.trackedCount} 只</span>
              </div>
              <div className={`mf-kpi-val ${signClass(etfFlows.totalEstNetFlow1D)}`}>
                {fmtYi(etfFlows.totalEstNetFlow1D, 2, true)}
              </div>
              <div className="mf-kpi-meta">
                <span className={signClass(etfFlows.totalEstNetFlow5D)}>
                  近5日合计 {fmtYi(etfFlows.totalEstNetFlow5D, 2, true)}
                </span>
                <span>有效核算 {etfFlows.validFlowCount1D} 只</span>
              </div>
              <div className="mf-kpi-meta">
                <span>上交所 {etfFlows.sseLatestDate ?? '—'}</span>
                <span>深交所 {etfFlows.szseLatestDate ?? '—'}</span>
              </div>
            </article>

            <article className="mf-kpi-card">
              <div className="mf-kpi-head">
                <span>沪深两融余额 & 融资净流入</span>
                <span className="mf-badge mf-badge-neutral">杠杆资金</span>
              </div>
              <div className="mf-kpi-val">{fmtWanYi(market.latestMarginBalance, 3)}</div>
              <div className="mf-kpi-meta">
                <span className={signClass(market.latestMarginNetBuy)}>
                  当日净流入 {fmtYi(market.latestMarginNetBuy, 2, true)}
                </span>
                <span className={signClass(market.marginNetBuy5D)}>
                  5日 {fmtYi(market.marginNetBuy5D, 1, true)}
                </span>
              </div>
              <div className="mf-kpi-meta">
                <span>20日 {fmtYi(market.marginNetBuy20D, 1, true)}</span>
                <span>披露日 {market.latestMarginDate ?? '—'}</span>
              </div>
            </article>

            <article className="mf-kpi-card">
              <div className="mf-kpi-head">
                <span>港股通南向资金净流入</span>
                <span className="mf-badge mf-badge-neutral">真实跨境</span>
              </div>
              <div className={`mf-kpi-val ${signClass(market.latestSouthboundNet)}`}>
                {fmtYiHkd(market.latestSouthboundNet, 2, true)}
              </div>
              <div className="mf-kpi-meta">
                <span className={signClass(market.southboundNet5D)}>
                  5日 {fmtYiHkd(market.southboundNet5D, 1, true)}
                </span>
                <span className={signClass(market.southboundNet20D)}>
                  20日 {fmtYiHkd(market.southboundNet20D, 1, true)}
                </span>
              </div>
              <div className="mf-kpi-meta">
                <span>截止 {market.latestSouthboundDate ?? '—'}</span>
                <span>单位：亿港元</span>
              </div>
            </article>
          </section>

          {/* 辅助宽度与口径提示条 */}
          <div className="mf-aux-strip">
            <span className="mf-aux-item">
              最近涨跌宽度：
              <strong className="mf-up">涨 {market.upCount ?? '—'}</strong> /
              <strong className="mf-down">跌 {market.downCount ?? '—'}</strong> /
              <span>平 {market.flatCount ?? '—'}</span>
            </span>
            <span className="mf-aux-item">
              主力资金（东财大单估算辅助口径）：
              <strong className={signClass(market.mainNetInflow)}>
                {fmtYi(market.mainNetInflow, 2, true)}
              </strong>
            </span>
            <span className="mf-aux-item">
              已沉淀记录：成交 {data.status.marketDaysCount} 日 · ETF份额 {data.status.etfFlowDaysCount} 日 · A股行业{' '}
              {data.status.industrySectorDaysCount} 日 · ETF赛道 {data.status.etfCategoryDaysCount} 日
            </span>
          </div>

          {/* 四大研究页签 */}
          <nav className="mf-tabs" role="tablist" aria-label="成交与资金流研究模块">
            <button
              type="button"
              role="tab"
              aria-selected={tab === 'turnover'}
              className={`mf-tab ${tab === 'turnover' ? 'is-active' : ''}`}
              onClick={() => setTab('turnover')}
            >
              全市场成交量与温度计
            </button>
            <button
              type="button"
              role="tab"
              aria-selected={tab === 'etf'}
              className={`mf-tab ${tab === 'etf' ? 'is-active' : ''}`}
              onClick={() => setTab('etf')}
            >
              ETF 每日份额净申赎
            </button>
            <button
              type="button"
              role="tab"
              aria-selected={tab === 'sector'}
              className={`mf-tab ${tab === 'sector' ? 'is-active' : ''}`}
              onClick={() => setTab('sector')}
            >
              行业与赛道成交拥挤度
            </button>
            <button
              type="button"
              role="tab"
              aria-selected={tab === 'leverage'}
              className={`mf-tab ${tab === 'leverage' ? 'is-active' : ''}`}
              onClick={() => setTab('leverage')}
            >
              两融杠杆与港股通南向
            </button>
          </nav>

          {/* ================= TAB 1: 全市场成交量与温度计 ================= */}
          {tab === 'turnover' && (
            <section className="mf-section">
              <div className="mf-card">
                <div className="mf-card-head">
                  <div>
                    <h3 className="mf-card-title">沪深两市每日成交额（亿元）与上证指数走势</h3>
                    <span className="mf-card-sub">
                      柱色按当日上证涨跌着色（红涨绿跌），虚线为 20 日均量；用于识别地量磨底与天量过热区间
                    </span>
                  </div>
                  {market.series.length > 0 && (
                    <button
                      type="button"
                      className="mf-btn mf-btn-sm"
                      onClick={() => exportLedgerCsv(data)}
                    >
                      导出总账 CSV
                    </button>
                  )}
                </div>
                {market.series.length >= 2 ? (
                  <EChart
                    theme={theme}
                    height={330}
                    ariaLabel="沪深两市每日成交额与上证指数走势"
                    buildOption={(c) => {
                      const dates = market.series.map((p) => p.tradeDate)
                      const amtData = market.series.map((p) => ({
                        value: p.totalAmount == null ? null : Number((p.totalAmount / 1e8).toFixed(2)),
                        itemStyle: {
                          color:
                            p.shPctChange == null
                              ? c.accent
                              : p.shPctChange >= 0
                                ? c.up
                                : c.down,
                        },
                      }))
                      const ma20Data = market.series.map((p) =>
                        p.totalAmountMa20 == null ? null : Number((p.totalAmountMa20 / 1e8).toFixed(2)),
                      )
                      const shCloseData = market.series.map((p) => p.shClose)
                      return {
                        tooltip: { trigger: 'axis' },
                        legend: {
                          data: ['两市成交额(亿)', '20日均量(亿)', '上证指数'],
                          textStyle: { color: c.muted },
                          top: 0,
                        },
                        grid: { left: 62, right: 62, top: 36, bottom: 56 },
                        dataZoom: [
                          { type: 'inside', start: 0, end: 100 },
                          { type: 'slider', height: 18, bottom: 8 },
                        ],
                        xAxis: {
                          type: 'category',
                          data: dates,
                          axisLabel: { color: c.muted },
                          axisLine: { lineStyle: { color: c.border } },
                        },
                        yAxis: [
                          {
                            type: 'value',
                            name: '成交额(亿)',
                            nameTextStyle: { color: c.muted },
                            axisLabel: { color: c.muted },
                            splitLine: { lineStyle: { color: c.border } },
                          },
                          {
                            type: 'value',
                            name: '上证点位',
                            scale: true,
                            nameTextStyle: { color: c.muted },
                            axisLabel: { color: c.muted },
                            splitLine: { show: false },
                          },
                        ],
                        series: [
                          { name: '两市成交额(亿)', type: 'bar', data: amtData, barMaxWidth: 14 },
                          {
                            name: '20日均量(亿)',
                            type: 'line',
                            data: ma20Data,
                            showSymbol: false,
                            lineStyle: { color: c.warning, width: 2, type: 'dashed' },
                            itemStyle: { color: c.warning },
                          },
                          {
                            name: '上证指数',
                            type: 'line',
                            yAxisIndex: 1,
                            data: shCloseData,
                            showSymbol: false,
                            lineStyle: { color: c.accent, width: 2 },
                            itemStyle: { color: c.accent },
                          },
                        ],
                      }
                    }}
                  />
                ) : (
                  <div className="mf-empty">
                    暂无足够日线成交数据。{isAdmin ? '请点击右上角「回补近 1 年历史」一键初始化。' : '等待管理员同步。'}
                  </div>
                )}
              </div>

              {market.series.length >= 2 && (
                <div className="mf-card">
                  <div className="mf-card-head">
                    <div>
                      <h3 className="mf-card-title">沪深成交量（亿手）与北证50成交额（亿元）</h3>
                      <span className="mf-card-sub">
                        量价配合核验：同时追踪成交手数与北交所活跃度变化
                      </span>
                    </div>
                  </div>
                  <EChart
                    theme={theme}
                    height={230}
                    ariaLabel="沪深成交量与北证50成交额"
                    buildOption={(c) => ({
                      tooltip: { trigger: 'axis' },
                      legend: {
                        data: ['两市成交量(亿手)', '北证50成交额(亿)'],
                        textStyle: { color: c.muted },
                        top: 0,
                      },
                      grid: { left: 58, right: 58, top: 34, bottom: 28 },
                      xAxis: {
                        type: 'category',
                        data: market.series.map((p) => p.tradeDate),
                        axisLabel: { color: c.muted },
                      },
                      yAxis: [
                        {
                          type: 'value',
                          name: '亿手',
                          nameTextStyle: { color: c.muted },
                          axisLabel: { color: c.muted },
                          splitLine: { lineStyle: { color: c.border } },
                        },
                        {
                          type: 'value',
                          name: '北证50(亿)',
                          nameTextStyle: { color: c.muted },
                          axisLabel: { color: c.muted },
                          splitLine: { show: false },
                        },
                      ],
                      series: [
                        {
                          name: '两市成交量(亿手)',
                          type: 'bar',
                          data: market.series.map((p) =>
                            p.totalVolume == null ? null : Number((p.totalVolume / 1e8).toFixed(2)),
                          ),
                          itemStyle: { color: c.teal },
                          barMaxWidth: 12,
                        },
                        {
                          name: '北证50成交额(亿)',
                          type: 'line',
                          yAxisIndex: 1,
                          showSymbol: false,
                          data: market.series.map((p) =>
                            p.bjAmount == null ? null : Number((p.bjAmount / 1e8).toFixed(2)),
                          ),
                          lineStyle: { color: c.warning, width: 2 },
                          itemStyle: { color: c.warning },
                        },
                      ],
                    })}
                  />
                </div>
              )}

              <div className="mf-card">
                <div className="mf-card-head">
                  <div>
                    <h3 className="mf-card-title">逐日成交量与资金总账明细</h3>
                    <span className="mf-card-sub">展示当前区间倒序逐日原始归档（缺失项显示 —，绝不补 0）</span>
                  </div>
                  <button
                    type="button"
                    className="mf-btn mf-btn-sm"
                    onClick={() => setShowLedgerTable((v) => !v)}
                  >
                    {showLedgerTable ? '收起明细表' : `展开明细表 (${market.series.length} 日)`}
                  </button>
                </div>
                {showLedgerTable && (
                  <div className="mf-table-wrap">
                    <table className="mf-table">
                      <thead>
                        <tr>
                          <th>交易日</th>
                          <th>两市成交额</th>
                          <th>上证 / 深证</th>
                          <th>成交量</th>
                          <th>上证涨跌</th>
                          <th>涨 / 跌</th>
                          <th>融资净流入</th>
                          <th>南向净流入</th>
                          <th>主力辅助</th>
                        </tr>
                      </thead>
                      <tbody>
                        {[...market.series].reverse().map((p) => (
                          <tr key={p.tradeDate}>
                            <td>{p.tradeDate}</td>
                            <td>{fmtYi(p.totalAmount, 1)}</td>
                            <td>
                              {fmtYi(p.shAmount, 0)} / {fmtYi(p.szAmount, 0)}
                            </td>
                            <td>{fmtYiHands(p.totalVolume)}</td>
                            <td className={signClass(p.shPctChange)}>{fmtPct(p.shPctChange, 2, true)}</td>
                            <td>
                              <span className="mf-up">{p.upCount ?? '—'}</span> /{' '}
                              <span className="mf-down">{p.downCount ?? '—'}</span>
                            </td>
                            <td className={signClass(p.marginNetBuy)}>{fmtYi(p.marginNetBuy, 2, true)}</td>
                            <td className={signClass(p.southboundNetInflow)}>
                              {fmtYiHkd(p.southboundNetInflow, 2, true)}
                            </td>
                            <td className={signClass(p.mainNetInflow)}>{fmtYi(p.mainNetInflow, 2, true)}</td>
                          </tr>
                        ))}
                      </tbody>
                    </table>
                  </div>
                )}
              </div>
            </section>
          )}

          {/* ================= TAB 2: ETF 每日份额净申赎 ================= */}
          {tab === 'etf' && (
            <section className="mf-section">
              {etfFlows.categorySummaries.length > 0 && (
                <div className="mf-card">
                  <div className="mf-card-head">
                    <div>
                      <h3 className="mf-card-title">各资产类别 ETF 资金净申赎汇总</h3>
                      <span className="mf-card-sub">
                        按交易所官方披露份额日变化 × 当日参考净值/收盘价估算；反映大资金真实配置方向
                      </span>
                    </div>
                  </div>
                  <div className="mf-cat-grid">
                    {etfFlows.categorySummaries.map((cat) => (
                      <div key={cat.category} className="mf-cat-tile">
                        <div className="mf-cat-tile-name">
                          <span>{cat.categoryLabel}</span>
                          <span className="mf-code-sub">{cat.etfCount} 只</span>
                        </div>
                        <div className={`mf-cat-tile-val ${signClass(cat.estNetFlow1D)}`}>
                          {fmtYi(cat.estNetFlow1D, 2, true)}
                        </div>
                        <div className="mf-cat-tile-sub">
                          5日 {fmtYi(cat.estNetFlow5D, 2, true)} · 20日 {fmtYi(cat.estNetFlow20D, 2, true)}
                        </div>
                      </div>
                    ))}
                  </div>
                </div>
              )}

              <div className="mf-two-col">
                <div className="mf-card">
                  <div className="mf-card-head">
                    <h3 className="mf-card-title">单日估算净申购 Top 12</h3>
                    <span className="mf-card-sub">点击任一标的查看历史份额曲线</span>
                  </div>
                  {etfFlows.topInflows.length > 0 ? (
                    <div className="mf-table-wrap">
                      <table className="mf-table">
                        <thead>
                          <tr>
                            <th>ETF</th>
                            <th>单日净申购</th>
                            <th>5日累计</th>
                            <th>连续</th>
                            <th>份额变化</th>
                          </tr>
                        </thead>
                        <tbody>
                          {etfFlows.topInflows.map((item) => (
                            <tr
                              key={item.etfCode}
                              className={selectedEtf === item.etfCode ? 'is-selected' : ''}
                              onClick={() => openEtfHistory(item.etfCode)}
                              style={{ cursor: 'pointer' }}
                            >
                              <td>
                                <strong>{item.etfName || item.etfCode}</strong>
                                <span className="mf-code-sub">
                                  {item.etfCode} · {item.exchange} · {item.categoryLabel}
                                </span>
                              </td>
                              <td className="mf-up">{fmtYi(item.estNetFlow1D, 2, true)}</td>
                              <td className={signClass(item.estNetFlow5D)}>{fmtYi(item.estNetFlow5D, 2, true)}</td>
                              <td className={signClass(item.streakDays)}>{streakText(item.streakDays)}</td>
                              <td className="mf-up">{fmtYiUnits(item.unitsDelta1D, 2, true)}</td>
                            </tr>
                          ))}
                        </tbody>
                      </table>
                    </div>
                  ) : (
                    <div className="mf-empty">暂无单日净申购记录（需至少 2 个交易日份额）</div>
                  )}
                </div>

                <div className="mf-card">
                  <div className="mf-card-head">
                    <h3 className="mf-card-title">单日估算净赎回 Top 12</h3>
                    <span className="mf-card-sub">点击任一标的查看历史份额曲线</span>
                  </div>
                  {etfFlows.topOutflows.length > 0 ? (
                    <div className="mf-table-wrap">
                      <table className="mf-table">
                        <thead>
                          <tr>
                            <th>ETF</th>
                            <th>单日净赎回</th>
                            <th>5日累计</th>
                            <th>连续</th>
                            <th>份额变化</th>
                          </tr>
                        </thead>
                        <tbody>
                          {etfFlows.topOutflows.map((item) => (
                            <tr
                              key={item.etfCode}
                              className={selectedEtf === item.etfCode ? 'is-selected' : ''}
                              onClick={() => openEtfHistory(item.etfCode)}
                              style={{ cursor: 'pointer' }}
                            >
                              <td>
                                <strong>{item.etfName || item.etfCode}</strong>
                                <span className="mf-code-sub">
                                  {item.etfCode} · {item.exchange} · {item.categoryLabel}
                                </span>
                              </td>
                              <td className="mf-down">{fmtYi(item.estNetFlow1D, 2, true)}</td>
                              <td className={signClass(item.estNetFlow5D)}>{fmtYi(item.estNetFlow5D, 2, true)}</td>
                              <td className={signClass(item.streakDays)}>{streakText(item.streakDays)}</td>
                              <td className="mf-down">{fmtYiUnits(item.unitsDelta1D, 2, true)}</td>
                            </tr>
                          ))}
                        </tbody>
                      </table>
                    </div>
                  ) : (
                    <div className="mf-empty">暂无单日净赎回记录（需至少 2 个交易日份额）</div>
                  )}
                </div>
              </div>

              {selectedEtf && (
                <div className="mf-card">
                  <div className="mf-card-head">
                    <div>
                      <h3 className="mf-card-title">
                        {etfHistory?.etfName || selectedEtf}（{selectedEtf}）官方每日总份额与估算净申赎走势
                      </h3>
                      <span className="mf-card-sub">
                        折线为总份额（亿份），柱体为单日估算净申赎（亿元，红申绿赎）
                      </span>
                    </div>
                    <div className="mf-toolbar">
                      <Link className="mf-btn mf-btn-sm" to={`/code-lookup?code=${selectedEtf}`}>
                        去代码查询深度诊断 →
                      </Link>
                      <button type="button" className="mf-btn mf-btn-sm" onClick={() => setSelectedEtf(null)}>
                        关闭走势
                      </button>
                    </div>
                  </div>
                  {etfHistoryLoading ? (
                    <div className="mf-empty">正在读取 {selectedEtf} 历史份额…</div>
                  ) : etfHistory && etfHistory.points.length >= 2 ? (
                    <EChart
                      theme={theme}
                      height={270}
                      ariaLabel={`${selectedEtf} 每日份额与净申赎走势`}
                      buildOption={(c) => ({
                        tooltip: { trigger: 'axis' },
                        legend: {
                          data: ['估算净申赎(亿)', '官方总份额(亿份)'],
                          textStyle: { color: c.muted },
                          top: 0,
                        },
                        grid: { left: 60, right: 64, top: 34, bottom: 30 },
                        xAxis: {
                          type: 'category',
                          data: etfHistory.points.map((p) => p.tradeDate),
                          axisLabel: { color: c.muted },
                        },
                        yAxis: [
                          {
                            type: 'value',
                            name: '净申赎(亿)',
                            nameTextStyle: { color: c.muted },
                            axisLabel: { color: c.muted },
                            splitLine: { lineStyle: { color: c.border } },
                          },
                          {
                            type: 'value',
                            name: '总份额(亿份)',
                            scale: true,
                            nameTextStyle: { color: c.muted },
                            axisLabel: { color: c.muted },
                            splitLine: { show: false },
                          },
                        ],
                        series: [
                          {
                            name: '估算净申赎(亿)',
                            type: 'bar',
                            barMaxWidth: 18,
                            data: etfHistory.points.map((p) => ({
                              value: p.estNetFlow == null ? null : Number((p.estNetFlow / 1e8).toFixed(2)),
                              itemStyle: { color: (p.estNetFlow ?? 0) >= 0 ? c.up : c.down },
                            })),
                          },
                          {
                            name: '官方总份额(亿份)',
                            type: 'line',
                            yAxisIndex: 1,
                            data: etfHistory.points.map((p) => Number((p.totalUnits / 1e8).toFixed(2))),
                            lineStyle: { color: c.accent, width: 2 },
                            itemStyle: { color: c.accent },
                          },
                        ],
                      })}
                    />
                  ) : (
                    <div className="mf-empty">
                      该 ETF 目前仅有 {etfHistory?.points.length ?? 0} 个披露日份额，连续归档 2 个以上交易日后自动成图。
                    </div>
                  )}
                </div>
              )}

              <div className="mf-card">
                <div className="mf-card-head">
                  <div>
                    <h3 className="mf-card-title">全部追踪 ETF 份额与净申赎明细</h3>
                    <span className="mf-card-sub">覆盖指数池核心 ETF、自选/持仓 ETF 及沪深高规模主流 ETF</span>
                  </div>
                  <div className="mf-toolbar">
                    <input
                      type="search"
                      className="mf-input"
                      placeholder="搜代码/名称/指数…"
                      value={etfQuery}
                      onChange={(e) => setEtfQuery(e.target.value)}
                    />
                    <select
                      className="mf-select"
                      aria-label="交易所筛选"
                      value={etfExchange}
                      onChange={(e) => setEtfExchange(e.target.value as 'ALL' | 'SSE' | 'SZSE')}
                    >
                      <option value="ALL">沪深全部</option>
                      <option value="SSE">上交所 (SSE)</option>
                      <option value="SZSE">深交所 (SZSE)</option>
                    </select>
                    <select
                      className="mf-select"
                      aria-label="资产类别筛选"
                      value={etfCategory}
                      onChange={(e) => setEtfCategory(e.target.value)}
                    >
                      <option value="ALL">全部类别</option>
                      {etfFlows.categorySummaries.map((c) => (
                        <option key={c.category} value={c.category}>
                          {c.categoryLabel}
                        </option>
                      ))}
                    </select>
                    <select
                      className="mf-select"
                      aria-label="排序方式"
                      value={etfSort}
                      onChange={(e) => setEtfSort(e.target.value as 'flow1d' | 'flow5d' | 'flow20d' | 'units')}
                    >
                      <option value="flow1d">按单日净申赎排序</option>
                      <option value="flow5d">按近 5 日净申赎排序</option>
                      <option value="flow20d">按近 20 日净申赎排序</option>
                      <option value="units">按最新总份额排序</option>
                    </select>
                  </div>
                </div>
                {filteredEtfs.length > 0 ? (
                  <div className="mf-table-wrap">
                    <table className="mf-table">
                      <thead>
                        <tr>
                          <th>ETF / 代码</th>
                          <th className="is-left">类别</th>
                          <th>最新总份额</th>
                          <th>单日份额变化</th>
                          <th>单日估算净额</th>
                          <th>近 5 日累计</th>
                          <th>近 20 日累计</th>
                          <th>连续趋势</th>
                          <th>披露日</th>
                          <th>操作</th>
                        </tr>
                      </thead>
                      <tbody>
                        {filteredEtfs.map((item) => (
                          <tr
                            key={item.etfCode}
                            className={selectedEtf === item.etfCode ? 'is-selected' : ''}
                          >
                            <td>
                              <Link className="mf-link" to={`/code-lookup?code=${item.etfCode}`}>
                                {item.etfName || item.etfCode}
                              </Link>
                              <span className="mf-code-sub">
                                {item.etfCode} · {item.exchange}
                              </span>
                            </td>
                            <td className="is-left">{item.categoryLabel}</td>
                            <td>{fmtYiUnits(item.totalUnits, 2)}</td>
                            <td className={signClass(item.unitsDelta1D)}>{fmtYiUnits(item.unitsDelta1D, 2, true)}</td>
                            <td className={signClass(item.estNetFlow1D)}>{fmtYi(item.estNetFlow1D, 2, true)}</td>
                            <td className={signClass(item.estNetFlow5D)}>{fmtYi(item.estNetFlow5D, 2, true)}</td>
                            <td className={signClass(item.estNetFlow20D)}>{fmtYi(item.estNetFlow20D, 2, true)}</td>
                            <td className={signClass(item.streakDays)}>{streakText(item.streakDays)}</td>
                            <td>{item.tradeDate}</td>
                            <td>
                              <button
                                type="button"
                                className="mf-btn mf-btn-sm"
                                onClick={() => openEtfHistory(item.etfCode)}
                              >
                                走势
                              </button>
                            </td>
                          </tr>
                        ))}
                      </tbody>
                    </table>
                  </div>
                ) : (
                  <div className="mf-empty">暂无匹配的 ETF 份额记录</div>
                )}
              </div>
            </section>
          )}

          {/* ================= TAB 3: 行业与赛道成交拥挤度 ================= */}
          {tab === 'sector' && activeSectorOverview && (
            <section className="mf-section">
              <div className="mf-card">
                <div className="mf-card-head">
                  <div>
                    <h3 className="mf-card-title">行业与赛道成交额占比（交易拥挤度）</h3>
                    <span className="mf-card-sub">
                      100% 零外呼本地聚合；截止 {activeSectorOverview.latestTradeDate ?? '—'} · 历史深度{' '}
                      {activeSectorOverview.historyDays} 个交易日
                    </span>
                  </div>
                  <div className="mf-toolbar">
                    <div className="mf-range-group" role="group" aria-label="拥挤度口径">
                      <button
                        type="button"
                        className={`mf-range-btn ${sectorScope === 'A_INDUSTRY' ? 'is-active' : ''}`}
                        onClick={() => {
                          setSectorScope('A_INDUSTRY')
                          setSelectedSector(null)
                        }}
                      >
                        A股细分行业 ({data.industryCrowding.items.length})
                      </button>
                      <button
                        type="button"
                        className={`mf-range-btn ${sectorScope === 'ETF_CATEGORY' ? 'is-active' : ''}`}
                        onClick={() => {
                          setSectorScope('ETF_CATEGORY')
                          setSelectedSector(null)
                        }}
                      >
                        核心 ETF 赛道 ({data.etfCategoryCrowding.items.length})
                      </button>
                    </div>
                    <input
                      type="search"
                      className="mf-input"
                      placeholder="筛选行业或赛道名…"
                      value={sectorQuery}
                      onChange={(e) => setSectorQuery(e.target.value)}
                    />
                  </div>
                </div>

                {activeSectorOverview.items.length > 0 ? (
                  <>
                    <div className="mf-two-col">
                      <div className="mf-cat-tile">
                        <div className="mf-cat-tile-name">
                          <span>高拥挤关注（占比居前 / 偏热）</span>
                          <span className="mf-badge mf-badge-hot">防过热波动</span>
                        </div>
                        {activeSectorOverview.topCrowded.map((s) => (
                          <div
                            key={s.sectorName}
                            style={{
                              display: 'flex',
                              justifyContent: 'space-between',
                              fontSize: 12.5,
                              padding: '3px 0',
                              cursor: 'pointer',
                            }}
                            onClick={() => openSectorTrend(sectorScope, s.sectorName)}
                          >
                            <span>
                              <strong>{s.sectorName}</strong> ({fmtPct(s.amountSharePct, 2)})
                            </span>
                            <span className={crowdingBadgeClass(s.crowdingCode)}>
                              {s.sharePercentile != null ? `${s.sharePercentile.toFixed(0)}% 分位 · ` : ''}
                              {s.crowdingLabel}
                            </span>
                          </div>
                        ))}
                      </div>

                      <div className="mf-cat-tile">
                        <div className="mf-cat-tile-name">
                          <span>低拥挤冷门区（成交占比偏低）</span>
                          <span className="mf-badge mf-badge-cold">冷门观察</span>
                        </div>
                        {activeSectorOverview.topCold.length > 0 ? (
                          activeSectorOverview.topCold.map((s) => (
                            <div
                              key={s.sectorName}
                              style={{
                                display: 'flex',
                                justifyContent: 'space-between',
                                fontSize: 12.5,
                                padding: '3px 0',
                                cursor: 'pointer',
                              }}
                              onClick={() => openSectorTrend(sectorScope, s.sectorName)}
                            >
                              <span>
                                <strong>{s.sectorName}</strong> ({fmtPct(s.amountSharePct, 2)})
                              </span>
                              <span className={crowdingBadgeClass(s.crowdingCode)}>
                                {s.sharePercentile != null ? `${s.sharePercentile.toFixed(0)}% 分位 · ` : ''}
                                {s.crowdingLabel}
                              </span>
                            </div>
                          ))
                        ) : (
                          <div className="mf-cat-tile-sub">历史样本持续积累中（满 5/20 个交易日后展示冷门对照）</div>
                        )}
                      </div>
                    </div>

                    {selectedSector && (
                      <div className="mf-card">
                        <div className="mf-card-head">
                          <div>
                            <h3 className="mf-card-title">「{selectedSector}」成交额占比与成交额历史走势</h3>
                            <span className="mf-card-sub">折线为成交额占比（%），柱体为板块当日成交额（亿元）</span>
                          </div>
                          <button type="button" className="mf-btn mf-btn-sm" onClick={() => setSelectedSector(null)}>
                            关闭走势
                          </button>
                        </div>
                        {sectorTrendLoading ? (
                          <div className="mf-empty">正在读取 {selectedSector} 拥挤度走势…</div>
                        ) : sectorTrend && sectorTrend.points.length >= 2 ? (
                          <EChart
                            theme={theme}
                            height={250}
                            ariaLabel={`${selectedSector} 成交额占比走势`}
                            buildOption={(c) => ({
                              tooltip: { trigger: 'axis' },
                              legend: {
                                data: ['成交额占比(%)', '板块成交额(亿)'],
                                textStyle: { color: c.muted },
                                top: 0,
                              },
                              grid: { left: 56, right: 56, top: 34, bottom: 28 },
                              xAxis: {
                                type: 'category',
                                data: sectorTrend.points.map((p) => p.tradeDate),
                                axisLabel: { color: c.muted },
                              },
                              yAxis: [
                                {
                                  type: 'value',
                                  name: '占比(%)',
                                  nameTextStyle: { color: c.muted },
                                  axisLabel: { color: c.muted, formatter: '{value}%' },
                                  splitLine: { lineStyle: { color: c.border } },
                                },
                                {
                                  type: 'value',
                                  name: '成交额(亿)',
                                  nameTextStyle: { color: c.muted },
                                  axisLabel: { color: c.muted },
                                  splitLine: { show: false },
                                },
                              ],
                              series: [
                                {
                                  name: '板块成交额(亿)',
                                  type: 'bar',
                                  yAxisIndex: 1,
                                  barMaxWidth: 16,
                                  data: sectorTrend.points.map((p) => Number((p.totalAmount / 1e8).toFixed(2))),
                                  itemStyle: { color: c.accentSoft, borderColor: c.accent },
                                },
                                {
                                  name: '成交额占比(%)',
                                  type: 'line',
                                  showSymbol: false,
                                  data: sectorTrend.points.map((p) => p.amountSharePct),
                                  lineStyle: { color: c.warning, width: 2 },
                                  itemStyle: { color: c.warning },
                                },
                              ],
                            })}
                          />
                        ) : (
                          <div className="mf-empty">该行业/赛道仅有 {sectorTrend?.points.length ?? 0} 个交易日样本</div>
                        )}
                      </div>
                    )}

                    <div className="mf-table-wrap">
                      <table className="mf-table">
                        <thead>
                          <tr>
                            <th>行业 / 赛道</th>
                            <th>有效标的</th>
                            <th>当日成交额</th>
                            <th>成交额占比</th>
                            <th>20日均占比</th>
                            <th>较均线偏离</th>
                            <th>历史分位</th>
                            <th>拥挤度状态</th>
                            <th>等权涨跌</th>
                            <th>趋势</th>
                          </tr>
                        </thead>
                        <tbody>
                          {filteredSectors.map((s) => (
                            <tr
                              key={s.sectorName}
                              className={selectedSector === s.sectorName ? 'is-selected' : ''}
                            >
                              <td>
                                <strong>{s.sectorName}</strong>
                              </td>
                              <td>{s.constituentCount}</td>
                              <td>{fmtYi(s.totalAmount, 1)}</td>
                              <td>{fmtPct(s.amountSharePct, 2)}</td>
                              <td>{fmtPct(s.shareMa20Pct, 2)}</td>
                              <td className={signClass(s.shareDeltaVsMa20)}>
                                {fmtPct(s.shareDeltaVsMa20, 2, true)}
                              </td>
                              <td>{s.sharePercentile != null ? `${s.sharePercentile.toFixed(1)}%` : '—'}</td>
                              <td>
                                <span className={crowdingBadgeClass(s.crowdingCode)}>{s.crowdingLabel}</span>
                              </td>
                              <td className={signClass(s.avgPctChange)}>{fmtPct(s.avgPctChange, 2, true)}</td>
                              <td>
                                <button
                                  type="button"
                                  className="mf-btn mf-btn-sm"
                                  onClick={() => openSectorTrend(sectorScope, s.sectorName)}
                                >
                                  走势
                                </button>
                              </td>
                            </tr>
                          ))}
                        </tbody>
                      </table>
                    </div>
                  </>
                ) : (
                  <div className="mf-empty">
                    当前口径暂无本地聚合数据。请切换另一口径，或待每日盘后预取/数仓日线落库后点击同步刷新。
                  </div>
                )}
              </div>
            </section>
          )}

          {/* ================= TAB 4: 两融杠杆与港股通南向 ================= */}
          {tab === 'leverage' && (
            <section className="mf-section">
              <div className="mf-card">
                <div className="mf-card-head">
                  <div>
                    <h3 className="mf-card-title">沪深两融余额（万亿元）与当日融资净流入（亿元）</h3>
                    <span className="mf-card-sub">
                      T+1 早间更新官方汇总；反映高风险偏好杠杆资金的真实扩张与收缩节奏
                    </span>
                  </div>
                </div>
                {market.series.some((p) => p.marginBalance != null || p.marginNetBuy != null) ? (
                  <EChart
                    theme={theme}
                    height={300}
                    ariaLabel="沪深两融余额与当日融资净流入"
                    buildOption={(c) => {
                      const valid = market.series.filter((p) => p.marginBalance != null || p.marginNetBuy != null)
                      return {
                        tooltip: { trigger: 'axis' },
                        legend: {
                          data: ['当日融资净流入(亿)', '两融余额(万亿)'],
                          textStyle: { color: c.muted },
                          top: 0,
                        },
                        grid: { left: 60, right: 64, top: 36, bottom: 52 },
                        dataZoom: [
                          { type: 'inside', start: 0, end: 100 },
                          { type: 'slider', height: 18, bottom: 6 },
                        ],
                        xAxis: {
                          type: 'category',
                          data: valid.map((p) => p.tradeDate),
                          axisLabel: { color: c.muted },
                        },
                        yAxis: [
                          {
                            type: 'value',
                            name: '净流入(亿)',
                            nameTextStyle: { color: c.muted },
                            axisLabel: { color: c.muted },
                            splitLine: { lineStyle: { color: c.border } },
                          },
                          {
                            type: 'value',
                            name: '余额(万亿)',
                            scale: true,
                            nameTextStyle: { color: c.muted },
                            axisLabel: { color: c.muted },
                            splitLine: { show: false },
                          },
                        ],
                        series: [
                          {
                            name: '当日融资净流入(亿)',
                            type: 'bar',
                            barMaxWidth: 14,
                            data: valid.map((p) => ({
                              value: p.marginNetBuy == null ? null : Number((p.marginNetBuy / 1e8).toFixed(2)),
                              itemStyle: { color: (p.marginNetBuy ?? 0) >= 0 ? c.up : c.down },
                            })),
                          },
                          {
                            name: '两融余额(万亿)',
                            type: 'line',
                            yAxisIndex: 1,
                            showSymbol: false,
                            data: valid.map((p) =>
                              p.marginBalance == null ? null : Number((p.marginBalance / 1e12).toFixed(4)),
                            ),
                            lineStyle: { color: c.accent, width: 2 },
                            itemStyle: { color: c.accent },
                          },
                        ],
                      }
                    }}
                  />
                ) : (
                  <div className="mf-empty">暂无沪深两融历史记录，请点击同步/回补历史。</div>
                )}
              </div>

              <div className="mf-card">
                <div className="mf-card-head">
                  <div>
                    <h3 className="mf-card-title">港股通南向资金每日净流入（亿港元）</h3>
                    <span className="mf-card-sub">
                      按沪市港股通 + 深市港股通官方披露真实净额汇总；恒生科技、港股红利等标的的重要增量风向
                    </span>
                  </div>
                </div>
                {market.series.some((p) => p.southboundNetInflow != null) ? (
                  <EChart
                    theme={theme}
                    height={280}
                    ariaLabel="港股通南向资金每日净流入"
                    buildOption={(c) => {
                      const valid = market.series.filter((p) => p.southboundNetInflow != null)
                      return {
                        tooltip: { trigger: 'axis' },
                        legend: {
                          data: ['南向合计(亿港元)', '沪市港股通', '深市港股通'],
                          textStyle: { color: c.muted },
                          top: 0,
                        },
                        grid: { left: 60, right: 32, top: 36, bottom: 52 },
                        dataZoom: [
                          { type: 'inside', start: 0, end: 100 },
                          { type: 'slider', height: 18, bottom: 6 },
                        ],
                        xAxis: {
                          type: 'category',
                          data: valid.map((p) => p.tradeDate),
                          axisLabel: { color: c.muted },
                        },
                        yAxis: {
                          type: 'value',
                          name: '亿港元',
                          nameTextStyle: { color: c.muted },
                          axisLabel: { color: c.muted },
                          splitLine: { lineStyle: { color: c.border } },
                        },
                        series: [
                          {
                            name: '南向合计(亿港元)',
                            type: 'bar',
                            barMaxWidth: 14,
                            data: valid.map((p) => ({
                              value:
                                p.southboundNetInflow == null
                                  ? null
                                  : Number((p.southboundNetInflow / 1e8).toFixed(2)),
                              itemStyle: { color: (p.southboundNetInflow ?? 0) >= 0 ? c.up : c.down },
                            })),
                          },
                          {
                            name: '沪市港股通',
                            type: 'line',
                            showSymbol: false,
                            data: valid.map((p) =>
                              p.southboundShNet == null ? null : Number((p.southboundShNet / 1e8).toFixed(2)),
                            ),
                            lineStyle: { color: c.accent, width: 1.5 },
                            itemStyle: { color: c.accent },
                          },
                          {
                            name: '深市港股通',
                            type: 'line',
                            showSymbol: false,
                            data: valid.map((p) =>
                              p.southboundSzNet == null ? null : Number((p.southboundSzNet / 1e8).toFixed(2)),
                            ),
                            lineStyle: { color: c.teal, width: 1.5 },
                            itemStyle: { color: c.teal },
                          },
                        ],
                      }
                    }}
                  />
                ) : (
                  <div className="mf-empty">暂无港股通南向资金记录，请点击同步/回补历史。</div>
                )}
              </div>

              <div className="mf-card">
                <h3 className="mf-card-title">口径说明与研究视角</h3>
                <div className="mf-guide-grid">
                  <div className="mf-guide-item">
                    <strong>为什么重点跟踪 ETF 每日份额净申赎？</strong>
                    二级市场股票成交总账恒为买等于卖，而 ETF 份额扩张或收缩代表一级市场真金白银的增量申购或离场赎回，且由上交所、深交所每日公开披露。
                  </div>
                  <div className="mf-guide-item">
                    <strong>如何看懂行业成交额占比（拥挤度）？</strong>
                    当单一热门板块成交占比冲至历史高位分位时，意味着短线筹码高度拥挤、波动放大；反之冷清低分位常对应关注度出清阶段。
                  </div>
                  <div className="mf-guide-item">
                    <strong>两融与港股通南向的时效差异</strong>
                    港股通南向资金于交易日收盘后即公布当日数据（币种为港元）；沪深两融及交易所 ETF 终值份额于次一交易日早间 09:00 前发布，系统已设 09:05 与 15:40 双时点自动归档。
                  </div>
                  <div className="mf-guide-item">
                    <strong>关于大盘“主力净流入”辅助口径</strong>
                    传统大单估算口径易受算法拆单干扰，本页仅将其作为次级辅助展示，绝不与 ETF 净申赎、两融或南向资金混算。
                  </div>
                </div>
              </div>
            </section>
          )}

          <p className="mf-disclaimer">{data.disclaimer}</p>
        </>
      )}
    </div>
  )
}
