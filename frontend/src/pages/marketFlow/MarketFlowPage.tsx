import { useCallback, useEffect, useMemo, useRef, useState } from 'react'
import { Link, useSearchParams } from 'react-router-dom'
import EChart, { type ChartColors } from '../../components/EChart'
import HistoryDatePicker from '../../components/HistoryDatePicker'
import TaskStatusBanner from '../../components/TaskStatusBanner'
import { useAuth } from '../../context/AuthContext'
import { useTheme } from '../../context/ThemeContext'
import { instrumentDetailPath } from '../../utils/navigation'
import {
  fetchEtfDailyRanking,
  fetchEtfFlowHistory,
  fetchMarketFlowDashboard,
  fetchMarketFlowOverview,
  fetchSectorCrowdingTrend,
  fetchVolumeQuality,
  syncMarketFlow,
  type EtfDailyRankingView,
  type EtfFlowHistoryView,
  type EtfFlowItem,
  type LedgerDashboard,
  type MarketOverview,
  type SectorCrowdingItem,
  type SectorTrendView,
  type SyncReport,
  type VolumeQualityOverview,
} from '../../api/marketFlow'
import {
  buildBroadEtfDivergenceOption,
  buildMarginLeverageOption,
  buildMarginRatioOption,
  buildPrimaryTurnoverBreadthOption,
  buildSouthboundFlowOption,
  buildStyleCrowdingOption,
  buildVolumeBjOption,
  buildVolumeQualityDualTrackOption,
  type BarColorMode,
  type OverlayIndexKey,
  type SecondaryChartMode,
} from './marketFlowCharts'
import {
  extractErrorInfo,
  getPageStateCache,
  runBackgroundTask,
  setPageStateCache,
  useBackgroundTask,
} from '../../utils/backgroundTasks'
import { isSessionChangedError } from '../../utils/api'
import './MarketFlowPage.css'

type ActiveTab = 'turnover' | 'etf' | 'sector' | 'leverage'
type SectorScope = 'A_INDUSTRY' | 'ETF_CATEGORY'

const VALID_TABS: readonly ActiveTab[] = ['turnover', 'etf', 'sector', 'leverage']
const RANGE_OPTIONS: ReadonlyArray<{ label: string; days: number }> = [
  { label: '近 60 日', days: 60 },
  { label: '近 120 日', days: 120 },
  { label: '近 250 日', days: 250 },
  { label: '近 3 年', days: 750 },
  { label: '近 5 年', days: 1250 },
  { label: '全部', days: 0 },
]
const QUALITY_DAY_WINDOWS = [10, 30, 60, 120] as const
type QualityDayWindow = (typeof QUALITY_DAY_WINDOWS)[number]
const LEDGER_TABLE_PREVIEW_LIMIT = 250

function parseActiveTab(raw: string | null): ActiveTab {
  if (raw && (VALID_TABS as readonly string[]).includes(raw)) {
    return raw as ActiveTab
  }
  return 'turnover'
}

const SYNC_TASK_KEY = 'market-flow:sync'
const CACHE_KEY = 'market-flow:dashboard'
const RANGE_CACHE_TTL_MS = 3 * 60 * 1000

interface MarketFlowPageCache {
  days: number
  data: LedgerDashboard
  fetchedAt?: number
  marketByDays?: Record<number, { market: MarketOverview; volumeQuality?: VolumeQualityOverview | null; fetchedAt: number }>
}

function isNotFoundHttpError(err: unknown): boolean {
  const e = err as { response?: { status?: number } }
  return e?.response?.status === 404
}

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

function qualityBadgeClass(tone: string | null | undefined): string {
  if (tone === 'organic') return 'mf-badge mf-badge-organic'
  if (tone === 'resonance') return 'mf-badge mf-badge-hot'
  if (tone === 'support') return 'mf-badge mf-badge-warm'
  if (tone === 'exit') return 'mf-badge mf-badge-cold'
  return 'mf-badge mf-badge-neutral'
}

function exportVolumeQualityCsv(vq: VolumeQualityOverview) {
  const headers = [
    '交易日',
    '量能成色结论',
    '是否T+1官方验真',
    'T+0盘中指纹',
    '两市成交额(亿)',
    '较前日变化(亿)',
    '20日均量比',
    '上涨家数占比(%)',
    '沪深300-中证1000(%)',
    '核心宽基成交额(亿)',
    '宽基成交占比(%)',
    '宽基20日均量比',
    '宽基护盘池净申赎(亿)',
    '行业主题ETF净申赎(亿)',
    '两融融资净买入(亿)',
    '市场内生真资金·行业+融资(亿)',
    '固收商品避险ETF净申赎(亿)',
  ]
  const toYi = (v: number | null | undefined) => (v == null ? '' : (v / 1e8).toFixed(2))
  const toNum = (v: number | null | undefined) => (v == null ? '' : String(v))
  const lines = [headers.join(',')]
  for (const d of vq.series) {
    lines.push(
      [
        d.tradeDate,
        d.effectiveLabel,
        d.verifiedByT1 ? 'T+1官方验真' : 'T+0实时指纹',
        d.t0Label,
        toYi(d.totalAmount),
        toYi(d.amountDelta),
        toNum(d.vsMa20Ratio),
        toNum(d.upRatioPct),
        toNum(d.styleSpreadPct),
        toYi(d.coreBroadTurnover),
        toNum(d.coreBroadTurnoverSharePct),
        toNum(d.coreBroadVsMa20),
        toYi(d.broadEtfNetFlow),
        toYi(d.sectorEtfNetFlow),
        toYi(d.marginNetBuy),
        toYi(d.organicNetFlow),
        toYi(d.safeHavenEtfNetFlow),
      ].join(','),
    )
  }
  const blob = new Blob(['\uFEFF' + lines.join('\n')], { type: 'text/csv;charset=utf-8;' })
  const url = URL.createObjectURL(blob)
  const a = document.createElement('a')
  a.href = url
  a.download = `volume-quality-ledger-${vq.latest?.tradeDate || 'latest'}.csv`
  a.click()
  URL.revokeObjectURL(url)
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
    '沪深300收盘',
    '中证1000收盘',
    '大小盘强弱(基期=100)',
    '上涨家数',
    '下跌家数',
    '上涨家数占比(%)',
    '主力大单估算(亿元)',
    '两融余额(亿元)',
    '融资余额(亿元)',
    '当日融资发生额(亿元)',
    '融资交易占比(%)',
    '当日融资净流入(亿元)',
    '宽基ETF汇总净申赎(亿元)',
    'Top5行业成交占比(%)',
    '南向净流入(亿港元)',
    '南向沪市(亿港元)',
    '南向深市(亿港元)',
  ]
  const toYi = (v: number | null | undefined) => (v == null ? '' : (v / 1e8).toFixed(2))
  const toNum = (v: number | null | undefined) => (v == null ? '' : String(v))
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
        toNum(p.hs300Close),
        toNum(p.csi1000Close),
        toNum(p.styleRatio),
        toNum(p.upCount),
        toNum(p.downCount),
        toNum(p.upRatioPct),
        toYi(p.mainNetInflow),
        toYi(p.marginBalance),
        toYi(p.marginFinanceBalance),
        toYi(p.marginBuyAmount),
        toNum(p.marginBuyRatioPct),
        toYi(p.marginNetBuy),
        toYi(p.broadEtfNetFlow),
        toNum(p.top5IndustrySharePct),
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
  const [searchParams, setSearchParams] = useSearchParams()
  const isAdmin = user?.role === 'ADMIN'
  const canSeeCodeLookup = isAdmin || user?.accountType === 'DEMO'

  const cached = getPageStateCache<MarketFlowPageCache>(CACHE_KEY)
  const [days, setDays] = useState<number>(cached?.days ?? 120)
  const [data, setData] = useState<LedgerDashboard | null>(cached?.data ?? null)
  const [loading, setLoading] = useState<boolean>(!cached?.data)
  const [error, setError] = useState<string>('')
  const [tab, setTabState] = useState<ActiveTab>(() => parseActiveTab(searchParams.get('tab')))
  const [showLedgerTable, setShowLedgerTable] = useState<boolean>(false)
  const [overlayIndex, setOverlayIndex] = useState<OverlayIndexKey>('sh')
  const [barColorMode, setBarColorMode] = useState<BarColorMode>('index')
  const [secondaryMode, setSecondaryMode] = useState<SecondaryChartMode>('leverage')
  const dataRef = useRef<LedgerDashboard | null>(cached?.data ?? null)
  const daysRef = useRef<number>(cached?.days ?? 120)
  const lastHandledSyncAtRef = useRef<number | null>(null)
  dataRef.current = data
  daysRef.current = days

  const setTab = useCallback(
    (next: ActiveTab) => {
      setTabState(next)
      setSearchParams(
        (prev) => {
          const updated = new URLSearchParams(prev)
          if (next === 'turnover') {
            updated.delete('tab')
          } else {
            updated.set('tab', next)
          }
          return updated
        },
        { replace: true },
      )
    },
    [setSearchParams],
  )

  useEffect(() => {
    const paramTab = searchParams.get('tab')
    if (paramTab) {
      const parsed = parseActiveTab(paramTab)
      setTabState((prev) => (prev === parsed ? prev : parsed))
    }
  }, [searchParams])

  // 量能成色逐日卡片窗口（10/30/60/120天）与明细表开关
  const [qualityWindowDays, setQualityWindowDays] = useState<QualityDayWindow>(10)
  const [qualityExtraOverview, setQualityExtraOverview] = useState<VolumeQualityOverview | null>(null)
  const [qualityWindowLoading, setQualityWindowLoading] = useState<boolean>(false)
  const [showQualityTable, setShowQualityTable] = useState<boolean>(false)
  const qualityStripRef = useRef<HTMLDivElement | null>(null)
  const qualityReqSeqRef = useRef(0)

  // ETF 历史日排行榜回放与下钻筛选状态
  const [rankingDate, setRankingDate] = useState<string>('')
  const [rankingBucket, setRankingBucket] = useState<'SECTOR_THEME' | 'BROAD_SUPPORT' | 'SAFE_HAVEN' | 'ALL'>('SECTOR_THEME')
  const [rankingWindow, setRankingWindow] = useState<'1d' | '5d' | '20d' | 'streak'>('1d')
  const [rankingData, setRankingData] = useState<EtfDailyRankingView | null>(null)
  const [rankingLoading, setRankingLoading] = useState<boolean>(false)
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
  const dashReqSeqRef = useRef(0)
  const rankingReqSeqRef = useRef(0)
  const etfReqSeqRef = useRef(0)
  const sectorReqSeqRef = useRef(0)

  const loadEtfRanking = useCallback(
    async (dateStr: string, bucketVal: string, windowVal: string) => {
      const seq = ++rankingReqSeqRef.current
      setRankingLoading(true)
      try {
        const res = await fetchEtfDailyRanking({
          date: dateStr || undefined,
          bucket: bucketVal,
          window: windowVal,
          limit: 15,
        })
        if (seq !== rankingReqSeqRef.current) return
        setRankingData(res)
      } catch (e) {
        if (seq !== rankingReqSeqRef.current || isSessionChangedError(e)) return
        setRankingData(null)
      } finally {
        if (seq === rankingReqSeqRef.current) setRankingLoading(false)
      }
    },
    [],
  )

  const loadDashboard = useCallback(async (rangeDays: number, clearRangeCache = false) => {
    const seq = ++dashReqSeqRef.current
    setLoading(true)
    setError('')
    try {
      const next = await fetchMarketFlowDashboard(rangeDays)
      if (seq !== dashReqSeqRef.current) return
      const now = Date.now()
      const prevCache = clearRangeCache ? undefined : getPageStateCache<MarketFlowPageCache>(CACHE_KEY)
      const marketByDays: Record<number, { market: MarketOverview; volumeQuality?: VolumeQualityOverview | null; fetchedAt: number }> = {
        ...(prevCache?.marketByDays ?? {}),
        [rangeDays]: { market: next.market, volumeQuality: next.volumeQuality ?? null, fetchedAt: now },
      }
      setData(next)
      setQualityExtraOverview(null)
      setPageStateCache<MarketFlowPageCache>(CACHE_KEY, {
        days: rangeDays,
        data: next,
        fetchedAt: now,
        marketByDays,
      })
      // 如果 A 股行业快照尚为空但 ETF 赛道已有历史，自动切换到 ETF 赛道避免空视图
      if (next.industryCrowding.items.length === 0 && next.etfCategoryCrowding.items.length > 0) {
        setSectorScope('ETF_CATEGORY')
      }
    } catch (e) {
      if (seq !== dashReqSeqRef.current || isSessionChangedError(e)) return
      setError(extractErrorInfo(e, '读取成交与资金流账本失败').message)
    } finally {
      if (seq === dashReqSeqRef.current) setLoading(false)
    }
  }, [])

  const selectRange = useCallback(
    async (rangeDays: number) => {
      setDays(rangeDays)
      const current = dataRef.current
      if (!current) {
        await loadDashboard(rangeDays)
        return
      }
      const now = Date.now()
      const cacheEntry = getPageStateCache<MarketFlowPageCache>(CACHE_KEY)
      const hit = cacheEntry?.marketByDays?.[rangeDays]
      if (hit && now - hit.fetchedAt < RANGE_CACHE_TTL_MS) {
        // 命中 3 分钟内同会话区间缓存，0ms 瞬切且取消在途旧请求
        dashReqSeqRef.current++
        setLoading(false)
        setError('')
        const merged: LedgerDashboard = {
          ...current,
          market: hit.market,
          volumeQuality: hit.volumeQuality !== undefined ? hit.volumeQuality : current.volumeQuality,
          status: {
            ...current.status,
            marketDaysCount: Math.max(current.status.marketDaysCount, hit.market.turnoverHistoryDays),
          },
        }
        setData(merged)
        setPageStateCache<MarketFlowPageCache>(CACHE_KEY, {
          days: rangeDays,
          data: merged,
          fetchedAt: cacheEntry?.fetchedAt ?? now,
          marketByDays: cacheEntry?.marketByDays,
        })
        return
      }

      const seq = ++dashReqSeqRef.current
      setLoading(true)
      setError('')
      try {
        const [nextMarket, nextVq] = await Promise.all([
          fetchMarketFlowOverview(rangeDays),
          fetchVolumeQuality(rangeDays).catch(() => null),
        ])
        if (seq !== dashReqSeqRef.current) return
        const latest = dataRef.current ?? current
        const merged: LedgerDashboard = {
          ...latest,
          market: nextMarket,
          volumeQuality: nextVq ?? latest.volumeQuality,
          status: {
            ...latest.status,
            marketDaysCount: Math.max(latest.status.marketDaysCount, nextMarket.turnoverHistoryDays),
          },
        }
        const latestCache = getPageStateCache<MarketFlowPageCache>(CACHE_KEY)
        const updatedAt = Date.now()
        setData(merged)
        setPageStateCache<MarketFlowPageCache>(CACHE_KEY, {
          days: rangeDays,
          data: merged,
          fetchedAt: latestCache?.fetchedAt ?? updatedAt,
          marketByDays: {
            ...(latestCache?.marketByDays ?? {}),
            [rangeDays]: { market: nextMarket, volumeQuality: merged.volumeQuality, fetchedAt: updatedAt },
          },
        })
      } catch (e) {
        if (seq !== dashReqSeqRef.current || isSessionChangedError(e)) return
        // 兼容滚动发布窗口：若后端尚未上线 /market 端点返回 404，自动无缝回退全量 /dashboard
        if (isNotFoundHttpError(e)) {
          await loadDashboard(rangeDays)
          return
        }
        setError(extractErrorInfo(e, '读取成交量区间数据失败').message)
      } finally {
        if (seq === dashReqSeqRef.current) setLoading(false)
      }
    },
    [loadDashboard],
  )

  useEffect(() => {
    loadDashboard(daysRef.current)
  }, [loadDashboard])

  // 切换到 ETF 页签或切换回放日期/分榜/窗口时加载历史 ETF 净流入排行榜
  useEffect(() => {
    if (tab !== 'etf') return
    void loadEtfRanking(rankingDate, rankingBucket, rankingWindow)
  }, [tab, rankingDate, rankingBucket, rankingWindow, loadEtfRanking])

  // 后台同步完成后自动全量刷新看板（记录 finishedAt 避免切区间时重复触发）
  useEffect(() => {
    if (
      syncTask?.status === 'success' &&
      syncTask.finishedAt &&
      lastHandledSyncAtRef.current !== syncTask.finishedAt
    ) {
      lastHandledSyncAtRef.current = syncTask.finishedAt
      loadDashboard(daysRef.current, true)
    }
  }, [syncTask?.status, syncTask?.finishedAt, loadDashboard])

  const handleSync = (backfill: boolean) => {
    runBackgroundTask<SyncReport>({
      key: SYNC_TASK_KEY,
      title: backfill ? '回补全历史成交与资金流账本（2010至今）' : '同步最新成交与资金流账本',
      route: '/market-flow',
      detail: backfill
        ? '拉取 2010 至今沪深两市成交与两融、2014 至今港股通南向，并按批温和回补交易所官方 ETF 份额…'
        : '同步当日两市成交、交易所 ETF 官方份额、两融与南向资金并刷新本地拥挤度…',
      executor: () => syncMarketFlow(backfill),
      summarize: (r) =>
        `成交 ${r.turnoverDaysWritten} 天 · 两融 ${r.marginDaysWritten} 天 · 南向 ${r.southboundDaysWritten} 天 · 上交所ETF ${r.sseEtfRowsWritten} 条 · 深交所ETF ${r.szseEtfRowsWritten} 条`,
    })
  }

  const openEtfHistory = useCallback(async (code: string) => {
    const seq = ++etfReqSeqRef.current
    setSelectedEtf(code)
    setEtfHistoryLoading(true)
    try {
      const h = await fetchEtfFlowHistory(code, 90)
      if (seq !== etfReqSeqRef.current) return
      setEtfHistory(h)
    } catch {
      if (seq === etfReqSeqRef.current) setEtfHistory(null)
    } finally {
      if (seq === etfReqSeqRef.current) setEtfHistoryLoading(false)
    }
  }, [])

  const openSectorTrend = useCallback(
    async (scope: SectorScope, name: string) => {
      const seq = ++sectorReqSeqRef.current
      setSelectedSector(name)
      setSectorTrendLoading(true)
      try {
        const t = await fetchSectorCrowdingTrend(scope, name, 120)
        if (seq !== sectorReqSeqRef.current) return
        setSectorTrend(t)
      } catch {
        if (seq === sectorReqSeqRef.current) setSectorTrend(null)
      } finally {
        if (seq === sectorReqSeqRef.current) setSectorTrendLoading(false)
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
  const volumeQuality = data?.volumeQuality
  const marketSeries = market?.series
  const qualitySourceSeries = useMemo(() => {
    const base = volumeQuality?.series ?? []
    const extra = qualityExtraOverview?.series ?? []
    if (base.length >= qualityWindowDays) return base
    return extra.length > base.length ? extra : base
  }, [volumeQuality?.series, qualityExtraOverview?.series, qualityWindowDays])

  const qualityStripDays = useMemo(() => {
    if (qualitySourceSeries.length === 0) return volumeQuality?.recentDays ?? []
    return qualitySourceSeries.slice(-qualityWindowDays)
  }, [qualitySourceSeries, volumeQuality?.recentDays, qualityWindowDays])

  const qualityWindowStats = useMemo(() => {
    let organicOrRes = 0
    let support = 0
    let exit = 0
    let calm = 0
    let broadSum = 0
    let broadCnt = 0
    let organicSum = 0
    let organicCnt = 0
    for (const d of qualityStripDays) {
      if (d.effectiveTone === 'organic' || d.effectiveTone === 'resonance') organicOrRes++
      else if (d.effectiveTone === 'support') support++
      else if (d.effectiveTone === 'exit') exit++
      else calm++
      if (d.broadEtfNetFlow != null) {
        broadSum += d.broadEtfNetFlow
        broadCnt++
      }
      if (d.organicNetFlow != null) {
        organicSum += d.organicNetFlow
        organicCnt++
      }
    }
    return {
      organicOrRes,
      support,
      exit,
      calm,
      broadSum: broadCnt > 0 ? broadSum : null,
      organicSum: organicCnt > 0 ? organicSum : null,
    }
  }, [qualityStripDays])

  const handleSelectQualityWindow = useCallback(
    async (nextWindow: QualityDayWindow) => {
      setQualityWindowDays(nextWindow)
      const baseLen = dataRef.current?.volumeQuality?.series.length ?? 0
      const extraLen = qualityExtraOverview?.series.length ?? 0
      if (Math.max(baseLen, extraLen) >= nextWindow) return
      const seq = ++qualityReqSeqRef.current
      setQualityWindowLoading(true)
      try {
        const fetched = await fetchVolumeQuality(nextWindow)
        if (seq !== qualityReqSeqRef.current) return
        setQualityExtraOverview(fetched)
      } catch (e) {
        if (seq !== qualityReqSeqRef.current || isSessionChangedError(e)) return
      } finally {
        if (seq === qualityReqSeqRef.current) setQualityWindowLoading(false)
      }
    },
    [qualityExtraOverview?.series.length],
  )

  useEffect(() => {
    if (qualityWindowDays >= 60 && qualityStripRef.current) {
      qualityStripRef.current.scrollTop = qualityStripRef.current.scrollHeight
    }
  }, [qualityWindowDays, qualityStripDays.length])

  const hasVolumeQualitySeries = useMemo(
    () => (volumeQuality?.series ?? []).some((d) => d.broadEtfNetFlow != null || d.organicNetFlow != null),
    [volumeQuality?.series],
  )
  const buildVolumeQualityOption = useCallback(
    (c: ChartColors) => buildVolumeQualityDualTrackOption(volumeQuality?.series ?? [], c),
    [volumeQuality?.series],
  )

  const hasBreadthSeries = useMemo(
    () => (marketSeries ?? []).some((p) => p.upRatioPct != null),
    [marketSeries],
  )
  const hasHs300Series = useMemo(
    () => (marketSeries ?? []).some((p) => p.hs300Close != null),
    [marketSeries],
  )
  const hasCsi1000Series = useMemo(
    () => (marketSeries ?? []).some((p) => p.csi1000Close != null),
    [marketSeries],
  )
  const hasMarginRatioSeries = useMemo(
    () => (marketSeries ?? []).some((p) => p.marginBuyRatioPct != null),
    [marketSeries],
  )
  const hasBroadEtfSeries = useMemo(
    () => (marketSeries ?? []).some((p) => p.broadEtfNetFlow != null),
    [marketSeries],
  )
  const hasStyleOrCrowdingSeries = useMemo(
    () => (marketSeries ?? []).some((p) => p.styleRatio != null || p.top5IndustrySharePct != null),
    [marketSeries],
  )

  const buildTurnoverOption = useCallback(
    (c: ChartColors) =>
      buildPrimaryTurnoverBreadthOption(marketSeries ?? [], c, overlayIndex, barColorMode),
    [marketSeries, overlayIndex, barColorMode],
  )

  const buildSecondaryOption = useCallback(
    (c: ChartColors) => {
      const s = marketSeries ?? []
      if (secondaryMode === 'leverage') return buildMarginRatioOption(s, c)
      if (secondaryMode === 'broadEtf') return buildBroadEtfDivergenceOption(s, c)
      if (secondaryMode === 'styleCrowding') return buildStyleCrowdingOption(s, c)
      return buildVolumeBjOption(s, c)
    },
    [marketSeries, secondaryMode],
  )

  const buildEtfHistoryOption = useCallback(
    (c: ChartColors) => {
      const pts = etfHistory?.points ?? []
      return {
        tooltip: { trigger: 'axis' as const },
        legend: {
          data: ['估算净申赎(亿)', '官方总份额(亿份)'],
          textStyle: { color: c.muted },
          top: 0,
        },
        grid: { left: 60, right: 64, top: 34, bottom: 30 },
        xAxis: {
          type: 'category' as const,
          data: pts.map((p) => p.tradeDate),
          axisLabel: { color: c.muted },
        },
        yAxis: [
          {
            type: 'value' as const,
            name: '净申赎(亿)',
            nameTextStyle: { color: c.muted },
            axisLabel: { color: c.muted },
            splitLine: { lineStyle: { color: c.border } },
          },
          {
            type: 'value' as const,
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
            type: 'bar' as const,
            barMaxWidth: 18,
            data: pts.map((p) => ({
              value: p.estNetFlow == null ? null : Number((p.estNetFlow / 1e8).toFixed(2)),
              itemStyle: { color: (p.estNetFlow ?? 0) >= 0 ? c.up : c.down },
            })),
          },
          {
            name: '官方总份额(亿份)',
            type: 'line' as const,
            yAxisIndex: 1,
            data: pts.map((p) => Number((p.totalUnits / 1e8).toFixed(2))),
            lineStyle: { color: c.accent, width: 2 },
            itemStyle: { color: c.accent },
          },
        ],
      }
    },
    [etfHistory],
  )

  const buildSectorTrendOption = useCallback(
    (c: ChartColors) => {
      const pts = sectorTrend?.points ?? []
      return {
        tooltip: { trigger: 'axis' as const },
        legend: {
          data: ['成交额占比(%)', '板块成交额(亿)'],
          textStyle: { color: c.muted },
          top: 0,
        },
        grid: { left: 56, right: 56, top: 34, bottom: 28 },
        xAxis: {
          type: 'category' as const,
          data: pts.map((p) => p.tradeDate),
          axisLabel: { color: c.muted },
        },
        yAxis: [
          {
            type: 'value' as const,
            name: '占比(%)',
            nameTextStyle: { color: c.muted },
            axisLabel: { color: c.muted, formatter: '{value}%' },
            splitLine: { lineStyle: { color: c.border } },
          },
          {
            type: 'value' as const,
            name: '成交额(亿)',
            nameTextStyle: { color: c.muted },
            axisLabel: { color: c.muted },
            splitLine: { show: false },
          },
        ],
        series: [
          {
            name: '板块成交额(亿)',
            type: 'bar' as const,
            yAxisIndex: 1,
            barMaxWidth: 16,
            data: pts.map((p) => Number((p.totalAmount / 1e8).toFixed(2))),
            itemStyle: { color: c.accentSoft, borderColor: c.accent },
          },
          {
            name: '成交额占比(%)',
            type: 'line' as const,
            showSymbol: false,
            data: pts.map((p) => p.amountSharePct),
            lineStyle: { color: c.warning, width: 2 },
            itemStyle: { color: c.warning },
          },
        ],
      }
    },
    [sectorTrend],
  )

  const buildMarginOption = useCallback(
    (c: ChartColors) => buildMarginLeverageOption(marketSeries ?? [], c),
    [marketSeries],
  )

  const buildSouthboundOption = useCallback(
    (c: ChartColors) => buildSouthboundFlowOption(marketSeries ?? [], c),
    [marketSeries],
  )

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
            {RANGE_OPTIONS.map((opt) => (
              <button
                key={opt.days}
                type="button"
                className={`mf-range-btn ${days === opt.days ? 'is-active' : ''}`}
                onClick={() => selectRange(opt.days)}
              >
                {opt.label}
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
                title="一次性补齐 2010 至今两市成交与两融、2014 至今港股通南向历史，并按批温和回补交易所官方 ETF 份额"
              >
                回补全历史（2010至今）
              </button>
            </>
          )}
          <button type="button" className="mf-btn" onClick={() => loadDashboard(days, true)} disabled={loading}>
            刷新视图
          </button>
        </div>
      </section>

      <TaskStatusBanner tasks={[syncTask]} showSuccess={true} showError={true} />

      {error && (
        <div className="mf-error-banner" role="alert">
          <span>{error}</span>
          <button type="button" className="mf-btn mf-btn-sm" onClick={() => loadDashboard(days, true)}>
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
                {market.turnoverPercentileAll != null && (
                  <span>全区间分位 {market.turnoverPercentileAll.toFixed(1)}%</span>
                )}
              </div>
              <div className="mf-kpi-meta">
                <span>截止 {market.latestTurnoverDate ?? '—'}</span>
                {market.earliestTurnoverDate && <span>起于 {market.earliestTurnoverDate}</span>}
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
                {market.latestMarginBuyRatioPct != null && (
                  <span>交易占比 {market.latestMarginBuyRatioPct.toFixed(2)}%</span>
                )}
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
              {market.regimeSignals && market.regimeSignals.length > 0 && (
                <div className="mf-regime-grid" aria-label="多维量能状态客观摘要">
                  {market.regimeSignals.map((sig) => (
                    <div key={sig.dimension} className={`mf-regime-pill is-${sig.tone || 'neutral'}`}>
                      <div className="mf-regime-head">
                        <span>{sig.dimension}</span>
                        <span
                          className={
                            sig.tone === 'hot'
                              ? 'mf-badge mf-badge-hot'
                              : sig.tone === 'warm'
                                ? 'mf-badge mf-badge-warm'
                                : sig.tone === 'cold'
                                  ? 'mf-badge mf-badge-cold'
                                  : 'mf-badge mf-badge-neutral'
                          }
                        >
                          {sig.label}
                        </span>
                      </div>
                      <div className="mf-regime-val">{sig.valueText || '—'}</div>
                    </div>
                  ))}
                </div>
              )}

              {/* 新增：量能成色与资金归因（宽基护盘代理 vs 市场内生资金：行业ETF+融资） */}
              {volumeQuality && (volumeQuality.latest || volumeQuality.latestVerified) && (
                <div className="mf-card mf-vq-card" aria-label="量能成色与资金归因历史监测">
                  <div className="mf-card-head">
                    <div>
                      <h3 className="mf-card-title">
                        量能成色与资金归因（宽基托底代理 vs 市场内生资金）
                      </h3>
                      <span className="mf-card-sub">
                        严守可观测事实：用「核心宽基观察池净申赎/异常放量」代理大资金托底特征，用「行业主题 ETF 净申赎 + 两融融资净买入 + 涨跌宽度」代理市场内生真资金进场
                      </span>
                    </div>
                    <div className="mf-toolbar">
                      {volumeQuality.relay && (
                        <span
                          className={qualityBadgeClass(volumeQuality.relay.tone)}
                          title={volumeQuality.relay.summary}
                        >
                          近期演变：{volumeQuality.relay.label}
                        </span>
                      )}
                      {volumeQuality.series.length > 0 && (
                        <button
                          type="button"
                          className="mf-btn mf-btn-sm"
                          onClick={() => exportVolumeQualityCsv(volumeQuality)}
                        >
                          导出成色台账 CSV
                        </button>
                      )}
                    </div>
                  </div>

                  {/* 双线对比 KPI 卡片 */}
                  <div className="mf-vq-kpi-grid">
                    <div className="mf-vq-tile">
                      <div className="mf-vq-tile-head">
                        <span>最新量能判定</span>
                        <span className={qualityBadgeClass(volumeQuality.latest?.effectiveTone)}>
                          {volumeQuality.latest?.effectiveLabel || '—'}
                        </span>
                      </div>
                      <div className="mf-vq-tile-sub">
                        {volumeQuality.latest?.tradeDate} ·{' '}
                        {volumeQuality.latest?.verifiedByT1 ? 'T+1 官方份额与两融已验真' : 'T+0 盘中/收盘指纹（待次日 09:05 验真）'}
                      </div>
                      <div className="mf-vq-tile-note">{volumeQuality.latest?.effectiveSummary}</div>
                    </div>

                    <div className="mf-vq-tile">
                      <div className="mf-vq-tile-head">
                        <span>宽基护盘观察池（托底代理）</span>
                        <span className="mf-code-sub">
                          最近验真 {volumeQuality.latestVerified?.tradeDate ?? '—'}
                        </span>
                      </div>
                      <div className={`mf-vq-tile-val ${signClass(volumeQuality.broadEtfNetFlow5D)}`}>
                        近5日 {fmtYi(volumeQuality.broadEtfNetFlow5D, 1, true)}
                      </div>
                      <div className="mf-vq-tile-sub">
                        单日 {fmtYi(volumeQuality.latestVerified?.broadEtfNetFlow, 1, true)} · 近20日{' '}
                        <span className={signClass(volumeQuality.broadEtfNetFlow20D)}>
                          {fmtYi(volumeQuality.broadEtfNetFlow20D, 1, true)}
                        </span>
                      </div>
                    </div>

                    <div className="mf-vq-tile">
                      <div className="mf-vq-tile-head">
                        <span>市场内生真资金（行业ETF + 融资）</span>
                        <span className="mf-code-sub">剔除宽基与固收货币</span>
                      </div>
                      <div className={`mf-vq-tile-val ${signClass(volumeQuality.organicNetFlow5D)}`}>
                        近5日 {fmtYi(volumeQuality.organicNetFlow5D, 1, true)}
                      </div>
                      <div className="mf-vq-tile-sub">
                        行业ETF {fmtYi(volumeQuality.sectorEtfNetFlow5D, 1, true)} · 融资{' '}
                        {fmtYi(volumeQuality.marginNetBuy5D, 1, true)} · 近20日{' '}
                        <span className={signClass(volumeQuality.organicNetFlow20D)}>
                          {fmtYi(volumeQuality.organicNetFlow20D, 1, true)}
                        </span>
                      </div>
                    </div>

                    <div className="mf-vq-tile">
                      <div className="mf-vq-tile-head">
                        <span>固收/黄金/货币避险资金</span>
                        <span className="mf-code-sub">风险偏好反向参考</span>
                      </div>
                      <div className={`mf-vq-tile-val ${signClass(volumeQuality.safeHavenEtfNetFlow5D)}`}>
                        近5日 {fmtYi(volumeQuality.safeHavenEtfNetFlow5D, 1, true)}
                      </div>
                      <div className="mf-vq-tile-sub">
                        单日 {fmtYi(volumeQuality.latestVerified?.safeHavenEtfNetFlow, 1, true)} · 近20日{' '}
                        {fmtYi(volumeQuality.safeHavenEtfNetFlow20D, 1, true)}
                      </div>
                    </div>
                  </div>

                  {/* 近 10 / 30 / 60 / 120 个交易日逐日成色接力条 */}
                  {qualityStripDays.length > 0 && (
                    <div className="mf-vq-relay-wrap">
                      <div className="mf-vq-relay-head">
                        <div className="mf-vq-relay-left">
                          <strong>
                            近 {qualityStripDays.length} 个交易日逐日变化（从左到右按时间推进）
                          </strong>
                          <div className="mf-range-group" role="group" aria-label="逐日变化回看天数">
                            {QUALITY_DAY_WINDOWS.map((w) => (
                              <button
                                key={w}
                                type="button"
                                className={`mf-range-btn ${qualityWindowDays === w ? 'is-active' : ''}`}
                                onClick={() => void handleSelectQualityWindow(w)}
                              >
                                {w}天
                              </button>
                            ))}
                          </div>
                          {qualityWindowLoading && (
                            <span className="mf-code-sub">加载中…</span>
                          )}
                        </div>
                        <div className="mf-vq-window-stats">
                          <span>
                            内生/共振 <strong className="mf-up">{qualityWindowStats.organicOrRes}</strong> 日 · 宽基独托{' '}
                            <strong className="mf-vq-warn-num">{qualityWindowStats.support}</strong> 日 · 净流出{' '}
                            <strong className="mf-down">{qualityWindowStats.exit}</strong> 日 · 存量{' '}
                            <strong>{qualityWindowStats.calm}</strong> 日
                          </span>
                          <span className="mf-vq-stats-sep">|</span>
                          <span>
                            区间累计：宽基{' '}
                            <strong className={signClass(qualityWindowStats.broadSum)}>
                              {fmtYi(qualityWindowStats.broadSum, 0, true)}
                            </strong>{' '}
                            / 内生{' '}
                            <strong className={signClass(qualityWindowStats.organicSum)}>
                              {fmtYi(qualityWindowStats.organicSum, 0, true)}
                            </strong>
                          </span>
                        </div>
                      </div>
                      <div
                        ref={qualityStripRef}
                        className={`mf-vq-day-strip ${qualityWindowDays >= 30 ? 'is-expanded' : ''}`}
                      >
                        {qualityStripDays.map((d) => (
                          <div
                            key={d.tradeDate}
                            className={`mf-vq-day-chip is-${d.effectiveTone || 'calm'}`}
                            title={`${d.tradeDate} · ${d.effectiveLabel}（${d.verifiedByT1 ? 'T+1官方验真' : 'T+0指纹'}）\n${d.effectiveSummary}\n两市成交 ${fmtYi(d.totalAmount, 0)} · 宽基净申赎 ${fmtYi(d.broadEtfNetFlow, 1, true)} · 行业ETF ${fmtYi(d.sectorEtfNetFlow, 1, true)} · 融资 ${fmtYi(d.marginNetBuy, 1, true)}`}
                          >
                            <div className="mf-vq-day-top">
                              <span>{d.tradeDate.slice(5)}</span>
                              <span className="mf-vq-day-tag">{d.verifiedByT1 ? 'T+1' : 'T+0'}</span>
                            </div>
                            <strong className="mf-vq-day-lbl">{d.effectiveLabel}</strong>
                            <div className="mf-vq-day-nums">
                              <span className={signClass(d.broadEtfNetFlow)}>
                                宽 {d.broadEtfNetFlow != null ? `${(d.broadEtfNetFlow / 1e8).toFixed(0)}亿` : '—'}
                              </span>
                              <span className={signClass(d.organicNetFlow)}>
                                内 {d.organicNetFlow != null ? `${(d.organicNetFlow / 1e8).toFixed(0)}亿` : '—'}
                              </span>
                            </div>
                          </div>
                        ))}
                      </div>
                    </div>
                  )}

                  {/* 宽基托底 vs 市场内生双轨历史走势图 */}
                  {hasVolumeQualitySeries ? (
                    <EChart
                      theme={theme}
                      height={295}
                      ariaLabel="宽基护盘观察池与市场内生资金每日演变图"
                      buildOption={buildVolumeQualityOption}
                    />
                  ) : (
                    <div className="mf-empty">
                      暂无足够 ETF 官方份额或两融历史数据以绘制双轨演变图，请等待每日自动同步。
                    </div>
                  )}

                  {/* 可展开的逐日量能成色历史台账 */}
                  <div className="mf-vq-table-toggle">
                    <span className="mf-card-sub">
                      已回算最近 {volumeQuality.series.length} 个交易日的量能成色与资金归因历史（同时保留 T+0 盘中指纹与 T+1 官方验真）
                    </span>
                    <button
                      type="button"
                      className="mf-btn mf-btn-sm"
                      onClick={() => setShowQualityTable((v) => !v)}
                    >
                      {showQualityTable ? '收起成色明细' : `展开逐日成色记录 (${volumeQuality.series.length} 日)`}
                    </button>
                  </div>
                  {showQualityTable && (
                    <div className="mf-table-wrap">
                      <table className="mf-table">
                        <thead>
                          <tr>
                            <th>交易日</th>
                            <th className="is-left">量能成色结论</th>
                            <th>两市成交额</th>
                            <th>核心宽基占比 / 量比</th>
                            <th>上涨占比</th>
                            <th>宽基护盘净申赎</th>
                            <th>行业主题ETF净申赎</th>
                            <th>融资净买入</th>
                            <th>内生真资金合计</th>
                            <th>避险ETF净申赎</th>
                          </tr>
                        </thead>
                        <tbody>
                          {[...volumeQuality.series]
                            .reverse()
                            .slice(0, LEDGER_TABLE_PREVIEW_LIMIT)
                            .map((d) => (
                              <tr key={d.tradeDate}>
                                <td>{d.tradeDate}</td>
                                <td className="is-left" title={d.effectiveSummary}>
                                  <span className={qualityBadgeClass(d.effectiveTone)}>{d.effectiveLabel}</span>
                                  <span className="mf-code-sub">
                                    {d.verifiedByT1 ? `T+1验真 · T+0:${d.t0Label}` : 'T+0实时指纹'}
                                  </span>
                                </td>
                                <td>
                                  {fmtYi(d.totalAmount, 0)}
                                  {d.amountDelta != null && (
                                    <span className={`mf-code-sub ${signClass(d.amountDelta)}`}>
                                      {fmtYi(d.amountDelta, 0, true)}
                                    </span>
                                  )}
                                </td>
                                <td>
                                  {d.coreBroadTurnoverSharePct != null ? `${d.coreBroadTurnoverSharePct.toFixed(1)}%` : '—'}
                                  {' / '}
                                  {d.coreBroadVsMa20 != null ? `${d.coreBroadVsMa20.toFixed(2)}x` : '—'}
                                </td>
                                <td>{d.upRatioPct != null ? `${d.upRatioPct.toFixed(0)}%` : '—'}</td>
                                <td className={signClass(d.broadEtfNetFlow)}>{fmtYi(d.broadEtfNetFlow, 1, true)}</td>
                                <td className={signClass(d.sectorEtfNetFlow)}>{fmtYi(d.sectorEtfNetFlow, 1, true)}</td>
                                <td className={signClass(d.marginNetBuy)}>{fmtYi(d.marginNetBuy, 1, true)}</td>
                                <td className={signClass(d.organicNetFlow)}>
                                  <strong>{fmtYi(d.organicNetFlow, 1, true)}</strong>
                                </td>
                                <td className={signClass(d.safeHavenEtfNetFlow)}>
                                  {fmtYi(d.safeHavenEtfNetFlow, 1, true)}
                                </td>
                              </tr>
                            ))}
                        </tbody>
                      </table>
                    </div>
                  )}
                </div>
              )}

              <div className="mf-card">
                <div className="mf-card-head">
                  <div>
                    <h3 className="mf-card-title">沪深两市成交额、宽基指数与全市场宽度联动</h3>
                    <span className="mf-card-sub">
                      {hasBreadthSeries
                        ? '上图：两市成交额 + 20日均量 + 可切换宽基指数；下图同步联动全市场上涨家数占比（标出 20% 冰点 / 80% 高潮参考线）'
                        : '柱色按涨跌着色，虚线为 20 日均量；支持切换上证 / 沪深300 / 中证1000 交叉验证量价配合'}
                    </span>
                  </div>
                  <div className="mf-chart-controls">
                    <div className="mf-range-group" role="group" aria-label="叠加宽基指数">
                      <button
                        type="button"
                        className={`mf-range-btn ${overlayIndex === 'sh' ? 'is-active' : ''}`}
                        onClick={() => setOverlayIndex('sh')}
                      >
                        上证指数
                      </button>
                      <button
                        type="button"
                        className={`mf-range-btn ${overlayIndex === 'hs300' ? 'is-active' : ''}`}
                        disabled={!hasHs300Series}
                        title={hasHs300Series ? '叠加沪深300收盘走势' : '待本地日线库落库 sh000300 后可用'}
                        onClick={() => setOverlayIndex('hs300')}
                      >
                        沪深300
                      </button>
                      <button
                        type="button"
                        className={`mf-range-btn ${overlayIndex === 'csi1000' ? 'is-active' : ''}`}
                        disabled={!hasCsi1000Series}
                        title={hasCsi1000Series ? '叠加中证1000收盘走势，识破权重失真' : '待本地日线库落库 sh000852 后可用'}
                        onClick={() => setOverlayIndex('csi1000')}
                      >
                        中证1000
                      </button>
                    </div>
                    {hasBreadthSeries && (
                      <div className="mf-range-group" role="group" aria-label="柱体着色口径">
                        <button
                          type="button"
                          className={`mf-range-btn ${barColorMode === 'index' ? 'is-active' : ''}`}
                          onClick={() => setBarColorMode('index')}
                        >
                          按指数涨跌
                        </button>
                        <button
                          type="button"
                          className={`mf-range-btn ${barColorMode === 'breadth' ? 'is-active' : ''}`}
                          onClick={() => setBarColorMode('breadth')}
                          title="按全市场上涨家数占比 ≥50% 红 / <50% 绿着色，快速识别赚指数不赚钱"
                        >
                          按上涨占比
                        </button>
                      </div>
                    )}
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
                </div>
                {market.series.length >= 2 ? (
                  <EChart
                    theme={theme}
                    height={hasBreadthSeries ? 440 : 340}
                    ariaLabel="沪深两市每日成交额与宽基指数、市场宽度联动图"
                    buildOption={buildTurnoverOption}
                  />
                ) : (
                  <div className="mf-empty">
                    暂无足够日线成交数据。{isAdmin ? '请点击右上角「回补全历史（2010至今）」一键初始化。' : '等待管理员同步。'}
                  </div>
                )}
              </div>

              {market.series.length >= 2 && (
                <div className="mf-card">
                  <div className="mf-card-head">
                    <div>
                      <h3 className="mf-card-title">
                        {secondaryMode === 'leverage'
                          ? '量能 × 杠杆情绪（融资发生额占两市成交额比）'
                          : secondaryMode === 'broadEtf'
                            ? '量能 × 核心宽基 ETF 汇总净申赎背离'
                            : secondaryMode === 'styleCrowding'
                              ? '量能 × 大小盘风格强弱（沪深300/中证1000）与 Top5 行业集中度'
                              : '沪深成交量（亿手）与北证50成交额（亿元）'}
                      </h3>
                      <span className="mf-card-sub">
                        {secondaryMode === 'leverage'
                          ? 'A股两融交易占比常态约 7%–11%；冲高超 11% 常见于杠杆偏热，回落至 7% 以下多为情绪降温出清'
                          : secondaryMode === 'broadEtf'
                            ? '交易所官方份额变化估算的宽基 ETF 净申赎合计：用于观察放量/缩量期大资金逆势承接或逢高兑现'
                            : secondaryMode === 'styleCrowding'
                              ? '基期归一化=100（高于100为大盘蓝筹跑赢小盘，低于100为小盘占优）；叠加 Top5 热门行业成交集中度'
                              : '量价配合辅助视角：同时追踪成交手数与北证50活跃度变化'}
                      </span>
                    </div>
                    <div className="mf-range-group" role="group" aria-label="多维分析视角">
                      <button
                        type="button"
                        className={`mf-range-btn ${secondaryMode === 'leverage' ? 'is-active' : ''}`}
                        onClick={() => setSecondaryMode('leverage')}
                      >
                        杠杆情绪
                      </button>
                      <button
                        type="button"
                        className={`mf-range-btn ${secondaryMode === 'broadEtf' ? 'is-active' : ''}`}
                        onClick={() => setSecondaryMode('broadEtf')}
                      >
                        宽基ETF逆势
                      </button>
                      <button
                        type="button"
                        className={`mf-range-btn ${secondaryMode === 'styleCrowding' ? 'is-active' : ''}`}
                        onClick={() => setSecondaryMode('styleCrowding')}
                      >
                        风格与抱团
                      </button>
                      <button
                        type="button"
                        className={`mf-range-btn ${secondaryMode === 'volumeBj' ? 'is-active' : ''}`}
                        onClick={() => setSecondaryMode('volumeBj')}
                      >
                        手数与北证50
                      </button>
                    </div>
                  </div>
                  {secondaryMode === 'leverage' && !hasMarginRatioSeries ? (
                    <div className="mf-empty">当前区间暂无融资发生额数据，请先同步或回补两融历史。</div>
                  ) : secondaryMode === 'broadEtf' && !hasBroadEtfSeries ? (
                    <div className="mf-empty">当前区间暂无宽基 ETF 估算净申赎样本（至少需 2 个交易日官方份额披露）。</div>
                  ) : secondaryMode === 'styleCrowding' && !hasStyleOrCrowdingSeries ? (
                    <div className="mf-empty">当前区间暂无沪深300/中证1000日线或行业集中度样本，待本地日线与盘后预取落库后自动展示。</div>
                  ) : (
                    <EChart
                      theme={theme}
                      height={290}
                      ariaLabel="成交量多维联动副图"
                      buildOption={buildSecondaryOption}
                    />
                  )}
                </div>
              )}

              <div className="mf-card">
                <div className="mf-card-head">
                  <div>
                    <h3 className="mf-card-title">逐日成交量与资金总账明细</h3>
                    <span className="mf-card-sub">
                      {market.series.length > LEDGER_TABLE_PREVIEW_LIMIT
                        ? `当前区间共 ${market.series.length} 日，表格默认预览最近 ${LEDGER_TABLE_PREVIEW_LIMIT} 日（完整历史请点击上方「导出总账 CSV」）`
                        : '展示当前区间倒序逐日原始归档（缺失项显示 —，绝不补 0）'}
                    </span>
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
                          <th>上证涨跌</th>
                          <th>涨 / 跌（占比）</th>
                          <th>融资占比 / 净流入</th>
                          <th>宽基ETF净申赎</th>
                          <th>Top5行业占比</th>
                          <th>南向净流入</th>
                        </tr>
                      </thead>
                      <tbody>
                        {[...market.series]
                          .reverse()
                          .slice(0, LEDGER_TABLE_PREVIEW_LIMIT)
                          .map((p) => (
                            <tr key={p.tradeDate}>
                              <td>{p.tradeDate}</td>
                              <td>{fmtYi(p.totalAmount, 1)}</td>
                              <td>
                                {fmtYi(p.shAmount, 0)} / {fmtYi(p.szAmount, 0)}
                              </td>
                              <td className={signClass(p.shPctChange)}>{fmtPct(p.shPctChange, 2, true)}</td>
                              <td>
                                <span className="mf-up">{p.upCount ?? '—'}</span> /{' '}
                                <span className="mf-down">{p.downCount ?? '—'}</span>
                                {p.upRatioPct != null ? ` (${p.upRatioPct.toFixed(0)}%)` : ''}
                              </td>
                              <td>
                                {p.marginBuyRatioPct != null ? `${p.marginBuyRatioPct.toFixed(2)}%` : '—'} /{' '}
                                <span className={signClass(p.marginNetBuy)}>{fmtYi(p.marginNetBuy, 1, true)}</span>
                              </td>
                              <td className={signClass(p.broadEtfNetFlow)}>
                                {fmtYi(p.broadEtfNetFlow, 2, true)}
                              </td>
                              <td>
                                {p.top5IndustrySharePct != null ? `${p.top5IndustrySharePct.toFixed(1)}%` : '—'}
                              </td>
                              <td className={signClass(p.southboundNetInflow)}>
                                {fmtYiHkd(p.southboundNetInflow, 2, true)}
                              </td>
                            </tr>
                          ))}
                      </tbody>
                    </table>
                  </div>
                )}
              </div>
            </section>
          )}

          {/* ================= TAB 2: ETF 每日份额净申赎与历史排行榜 ================= */}
          {tab === 'etf' && (
            <section className="mf-section">
              {/* 新增：按历史任意日期回放的 ETF 净流入三分榜 + 事后 T+1/T+5 表现对照 */}
              <div className="mf-card">
                <div className="mf-card-head">
                  <div>
                    <h3 className="mf-card-title">
                      每日 ETF 净流入历史排行榜（按日回放 · 宽基与行业分榜）
                    </h3>
                    <span className="mf-card-sub">
                      默认聚焦「行业与主题 ETF」防止宽基与短融货币霸屏；支持回放任意历史交易日并自动对照上榜 ETF 的次日（T+1）与后 5 日（T+5）实际涨跌幅
                    </span>
                  </div>
                  <div className="mf-toolbar">
                    <HistoryDatePicker
                      value={rankingDate}
                      onChange={(d) => setRankingDate(d)}
                      availableDates={rankingData?.availableDates ?? []}
                      label="历史回放"
                      emptyLabel={
                        rankingData?.latestAvailableDate
                          ? `最新终值 (${rankingData.latestAvailableDate})`
                          : '最新官方终值'
                      }
                      selectedSuffix="净申赎榜"
                      liveOptionLabel="回到最新披露日"
                      size="sm"
                      align="right"
                      ariaLabel="选择历史 ETF 净流入排行榜日期"
                    />
                    <div className="mf-range-group" role="group" aria-label="排序窗口">
                      {(
                        [
                          { k: '1d', lbl: '单日' },
                          { k: '5d', lbl: '近5日' },
                          { k: '20d', lbl: '近20日' },
                          { k: 'streak', lbl: '连申天数' },
                        ] as const
                      ).map((w) => (
                        <button
                          key={w.k}
                          type="button"
                          className={`mf-range-btn ${rankingWindow === w.k ? 'is-active' : ''}`}
                          onClick={() => setRankingWindow(w.k)}
                        >
                          {w.lbl}
                        </button>
                      ))}
                    </div>
                  </div>
                </div>

                {/* 三大资金属性桶汇总 + 切换卡 */}
                <div className="mf-bucket-bar" role="tablist" aria-label="按资金属性分榜">
                  {(
                    [
                      { key: 'SECTOR_THEME', title: '行业与主题 ETF', desc: '市场真实风险偏好主线' },
                      { key: 'BROAD_SUPPORT', title: '宽基护盘观察池', desc: '沪深300/上证50/500/1000等' },
                      { key: 'SAFE_HAVEN', title: '固收/商品避险', desc: '黄金/国债/短融/货币' },
                      { key: 'ALL', title: '全市场 ETF', desc: '全部追踪标的合并' },
                    ] as const
                  ).map((b) => {
                    const summary = rankingData?.bucketSummaries.find((s) => s.bucket === b.key)
                    return (
                      <button
                        key={b.key}
                        type="button"
                        role="tab"
                        aria-selected={rankingBucket === b.key}
                        className={`mf-bucket-btn ${rankingBucket === b.key ? 'is-active' : ''}`}
                        onClick={() => setRankingBucket(b.key)}
                      >
                        <div className="mf-bucket-head">
                          <strong>{b.title}</strong>
                          <span className="mf-code-sub">
                            {summary ? `${summary.etfCount} 只` : b.desc}
                          </span>
                        </div>
                        {summary ? (
                          <div className="mf-bucket-vals">
                            <span className={signClass(summary.estNetFlow1D)}>
                              当日 {fmtYi(summary.estNetFlow1D, 1, true)}
                            </span>
                            <span className="mf-code-sub">
                              5日 {fmtYi(summary.estNetFlow5D, 1, true)} · 20日 {fmtYi(summary.estNetFlow20D, 1, true)}
                            </span>
                          </div>
                        ) : (
                          <div className="mf-bucket-vals">
                            <span className="mf-code-sub">{b.desc}</span>
                          </div>
                        )}
                      </button>
                    )
                  })}
                </div>

                {rankingLoading ? (
                  <div className="mf-empty">正在加载 {rankingDate || '最新'} ETF 净流入历史排行榜…</div>
                ) : (
                  <div className="mf-two-col">
                    <div className="mf-subpanel">
                      <div className="mf-card-head">
                        <h4 className="mf-sub-title">
                          净流入 Top 15（{rankingData?.tradeDate ?? '—'} ·{' '}
                          {rankingWindow === '5d'
                            ? '近5日累计'
                            : rankingWindow === '20d'
                              ? '近20日累计'
                              : rankingWindow === 'streak'
                                ? '连续净申购'
                                : '单日净申购'}
                          ）
                        </h4>
                        <span className="mf-card-sub">点击任意行看份额走势</span>
                      </div>
                      {rankingData && rankingData.topInflows.length > 0 ? (
                        <div className="mf-table-wrap">
                          <table className="mf-table">
                            <thead>
                              <tr>
                                <th>#</th>
                                <th className="is-left">ETF</th>
                                <th>单日净申购</th>
                                <th>5日累计</th>
                                <th>连续</th>
                                <th title="上榜次日实际收盘涨跌幅（未来交易日未发生时留空）">次日(T+1)</th>
                                <th title="上榜后第 5 个交易日相对上榜日收盘累计涨跌幅">后5日(T+5)</th>
                              </tr>
                            </thead>
                            <tbody>
                              {rankingData.topInflows.map((item, idx) => (
                                <tr
                                  key={item.etfCode}
                                  className={selectedEtf === item.etfCode ? 'is-selected' : ''}
                                  onClick={() => openEtfHistory(item.etfCode)}
                                  style={{ cursor: 'pointer' }}
                                >
                                  <td>{idx + 1}</td>
                                  <td className="is-left">
                                    <strong>{item.etfName || item.etfCode}</strong>
                                    <span className="mf-code-sub">
                                      {item.etfCode} · {item.exchange} · {item.bucketLabel || item.categoryLabel}
                                    </span>
                                  </td>
                                  <td className="mf-up">{fmtYi(item.estNetFlow1D, 2, true)}</td>
                                  <td className={signClass(item.estNetFlow5D)}>{fmtYi(item.estNetFlow5D, 2, true)}</td>
                                  <td className={signClass(item.streakDays)}>{streakText(item.streakDays)}</td>
                                  <td className={signClass(item.next1dPctChange)}>
                                    {fmtPct(item.next1dPctChange, 2, true)}
                                  </td>
                                  <td className={signClass(item.next5dPctChange)}>
                                    {fmtPct(item.next5dPctChange, 2, true)}
                                  </td>
                                </tr>
                              ))}
                            </tbody>
                          </table>
                        </div>
                      ) : (
                        <div className="mf-empty">该日期与分类下暂无净申购记录</div>
                      )}
                    </div>

                    <div className="mf-subpanel">
                      <div className="mf-card-head">
                        <h4 className="mf-sub-title">
                          净流出 Top 15（{rankingData?.tradeDate ?? '—'} ·{' '}
                          {rankingWindow === '5d'
                            ? '近5日累计'
                            : rankingWindow === '20d'
                              ? '近20日累计'
                              : rankingWindow === 'streak'
                                ? '连续净赎回'
                                : '单日净赎回'}
                          ）
                        </h4>
                        <span className="mf-card-sub">点击任意行看份额走势</span>
                      </div>
                      {rankingData && rankingData.topOutflows.length > 0 ? (
                        <div className="mf-table-wrap">
                          <table className="mf-table">
                            <thead>
                              <tr>
                                <th>#</th>
                                <th className="is-left">ETF</th>
                                <th>单日净赎回</th>
                                <th>5日累计</th>
                                <th>连续</th>
                                <th>次日(T+1)</th>
                                <th>后5日(T+5)</th>
                              </tr>
                            </thead>
                            <tbody>
                              {rankingData.topOutflows.map((item, idx) => (
                                <tr
                                  key={item.etfCode}
                                  className={selectedEtf === item.etfCode ? 'is-selected' : ''}
                                  onClick={() => openEtfHistory(item.etfCode)}
                                  style={{ cursor: 'pointer' }}
                                >
                                  <td>{idx + 1}</td>
                                  <td className="is-left">
                                    <strong>{item.etfName || item.etfCode}</strong>
                                    <span className="mf-code-sub">
                                      {item.etfCode} · {item.exchange} · {item.bucketLabel || item.categoryLabel}
                                    </span>
                                  </td>
                                  <td className="mf-down">{fmtYi(item.estNetFlow1D, 2, true)}</td>
                                  <td className={signClass(item.estNetFlow5D)}>{fmtYi(item.estNetFlow5D, 2, true)}</td>
                                  <td className={signClass(item.streakDays)}>{streakText(item.streakDays)}</td>
                                  <td className={signClass(item.next1dPctChange)}>
                                    {fmtPct(item.next1dPctChange, 2, true)}
                                  </td>
                                  <td className={signClass(item.next5dPctChange)}>
                                    {fmtPct(item.next5dPctChange, 2, true)}
                                  </td>
                                </tr>
                              ))}
                            </tbody>
                          </table>
                        </div>
                      ) : (
                        <div className="mf-empty">该日期与分类下暂无净赎回记录</div>
                      )}
                    </div>
                  </div>
                )}
              </div>

              {etfFlows.categorySummaries.length > 0 && (
                <div className="mf-card">
                  <div className="mf-card-head">
                    <div>
                      <h3 className="mf-card-title">各资产类别 ETF 资金净申赎汇总（最新终值）</h3>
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
                      buildOption={buildEtfHistoryOption}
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
                              <Link className="mf-link" to={instrumentDetailPath(item.etfCode, canSeeCodeLookup)}>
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
                              <div style={{ display: 'inline-flex', gap: 6, alignItems: 'center' }}>
                                <button
                                  type="button"
                                  className="mf-btn mf-btn-sm"
                                  onClick={() => openEtfHistory(item.etfCode)}
                                >
                                  走势
                                </button>
                                <Link className="mf-btn mf-btn-sm" to={`/market-quotes?code=${item.etfCode}`}>
                                  看K线
                                </Link>
                              </div>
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
                            buildOption={buildSectorTrendOption}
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
                    buildOption={buildMarginOption}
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
                    buildOption={buildSouthboundOption}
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
