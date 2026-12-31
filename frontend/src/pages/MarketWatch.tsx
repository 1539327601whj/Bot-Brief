import { useCallback, useEffect, useMemo, useRef, useState } from 'react'
import { Link, useSearchParams } from 'react-router-dom'
import MarketMarkdown from '../components/MarketMarkdown'
import PreMarketBriefingPanel from '../components/PreMarketBriefingPanel'
import IntradayBriefingPanel from '../components/IntradayBriefingPanel'
import UsOvernightPanel from '../components/UsOvernightPanel'
import SignalTrackingPanel from '../components/SignalTrackingPanel'
import SectorMoneyFlowPanel, { type SectorLeaderTarget } from '../components/SectorMoneyFlowPanel'
import PersonalWatchStrip from '../components/PersonalWatchStrip'
import MarketWatchPushSettingsModal, {
  countEnabledPushSwitches,
} from '../components/MarketWatchPushSettingsModal'
import MarketKlineTerminal, { type KlineSidebarItem } from '../components/MarketKlineTerminal'
import TaskStatusBanner from '../components/TaskStatusBanner'
import { isSessionChangedError } from '../utils/api'
import { useAuth } from '../context/AuthContext'
import { fetchIntradayBriefing, type IntradayBriefingView } from '../api/intradayBriefing'
import { fetchPreMarketBriefing, type PreMarketBriefingView } from '../api/preMarket'
import {
  fetchMarketWatchPushSettings,
  type MarketWatchPushSettings,
} from '../api/marketWatchPushSettings'
import {
  fetchPortfolioOverview,
  fetchPortfolioWatchlist,
  type HoldingView as CloudHoldingView,
  type WatchlistItemView,
} from '../api/portfolio'
import {
  getPageStateCache,
  runBackgroundTask,
  setPageStateCache,
  useBackgroundTask,
} from '../utils/backgroundTasks'
import {
  archiveDailyMarketPulse,
  fetchMarketPulse,
  fetchMarketPulseJournalAudit,
  previewDailyMarketPulse,
  refreshMarketPulse,
  searchEtfCandidates,
  type ArchiveDailyResult,
  type EtfPulseCard,
  type EtfSearchCandidate,
  type JournalAuditView,
  type PulseNewsItem,
  type PulseSignal,
  type PulseSnapshot,
  type ReportPreviewView,
  type SignalBucketStats,
} from '../api/marketPulse'
import {
  buildPrioritizedRequestCodes,
  evaluateAutoRefreshTick,
  getBeijingTradingPhase,
  mergePersonalStocksAndEtfs,
  shouldCommitPulseSnapshot,
  type BeijingTradingPhase,
  type CloudHoldingsLoadState,
  type SnapshotCommitState,
} from '../utils/marketWatchHelpers'
import {
  formatGlobalChipTime,
  summarizeGlobalFreshness,
} from '../utils/globalBenchmarkTime'
import {
  GROUPS,
  groupAmounts,
  readPortfolio,
  type AssetGroup,
  type Holding,
  type Portfolio,
} from './codeLookup/portfolio'
import { reportIsOnDate } from '../utils/reportEdition'
import {
  INVESTMENT_SYNC_EVENT,
  isInCompareBasket,
  readWatchlistEtfs,
  toggleCompareEntry,
} from '../utils/investmentStore'
import { safeGetJson, safeSetItem } from '../utils/safeStorage'
import { safeHttpUrl } from '../utils/safeUrl'
import dayjs from '../utils/dayjs'
import api from '../utils/api'
import './MarketWatch.css'

interface Report {
  id: number
  edition: string
  title: string
  summary: string
  content?: string
  createdAt: string
  displayTime?: string
  reportDate?: string
}

interface WatchCardConfig {
  edition: 'market_watch_pulse' | 'market_watch_evening'
  title: string
  subtitle: string
  icon: string
}

const ARCHIVE_CARDS: WatchCardConfig[] = [
  {
    edition: 'market_watch_pulse',
    title: '大盘与 ETF 消息面日报',
    subtitle: '工作日 15:35 收盘后自动归档大盘点位、量能、全球风向及主流 ETF 消息面×估值四象限汇总',
    icon: '📡',
  },
  {
    edition: 'market_watch_evening',
    title: 'ETF 估值与仓位备忘日报',
    subtitle: '工作日 18:00 更新沪深300、纳指100、标普500 ETF 估值分位、仓位备忘、数据风险和两只 A 股观察候选',
    icon: '📊',
  },
]

const CATEGORY_TABS = [
  { key: 'ALL', label: '全部板块' },
  { key: 'PORTFOLIO', label: '🎯 我的持仓/组合' },
  { key: 'BROAD', label: '核心宽基' },
  { key: 'TECH', label: '科技成长' },
  { key: 'SECTOR', label: '行业主题' },
  { key: 'DIVIDEND', label: '红利防御' },
  { key: 'OVERSEAS_GOLD', label: '海外与黄金' },
  { key: 'CUSTOM', label: '我的自选' },
] as const

type CategoryFilter = (typeof CATEGORY_TABS)[number]['key']
type SignalFilter = 'ALL' | PulseSignal | 'LOW_VALUATION' | 'LOW_PRICE_ONLY'
type MarketWatchView = 'overview' | 'us-overnight' | 'premarket' | 'intraday' | 'signal-track'

function isPeValuationLowCard(card: EtfPulseCard): boolean {
  const q = card.quadrant
  if (!q) return false
  const isPeBasis =
    q.metricBasis === 'PE_PERCENTILE' ||
    (q.metricBasis == null && q.pePercentile !== null)
  return isPeBasis && (q.quadrantCode === 'LOW_BULLISH' || q.quadrantCode === 'LOW_ACCUMULATE')
}

function isPriceOnlyLowCard(card: EtfPulseCard): boolean {
  const q = card.quadrant
  if (!q) return false
  const isPriceBasis =
    q.metricBasis === 'PRICE_1Y' ||
    (q.metricBasis == null && q.pePercentile === null && q.pricePercentile1Y !== null)
  return isPriceBasis && (q.quadrantCode === 'LOW_BULLISH' || q.quadrantCode === 'LOW_ACCUMULATE')
}

function isPriceBasisQuadrant(card: EtfPulseCard): boolean {
  const q = card.quadrant
  if (!q) return false
  return (
    q.metricBasis === 'PRICE_1Y' ||
    (q.metricBasis == null && q.pePercentile === null && q.pricePercentile1Y !== null)
  )
}

function isTradingHoursBeijing(): boolean {
  const now = new Date()
  const bj = new Date(now.getTime() + (now.getTimezoneOffset() + 480) * 60_000)
  const dow = bj.getDay()
  if (dow === 0 || dow === 6) return false
  const mins = bj.getHours() * 60 + bj.getMinutes()
  return mins >= 9 * 60 && mins <= 15 * 60 + 30
}

function parseWatchView(raw: string | null): MarketWatchView {
  if (
    raw === 'us-overnight' ||
    raw === 'premarket' ||
    raw === 'intraday' ||
    raw === 'signal-track' ||
    raw === 'overview'
  ) {
    return raw
  }
  return 'overview'
}

const GROUP_LABEL_MAP: Record<AssetGroup, string> = Object.fromEntries(
  GROUPS.map(g => [g.key, g.label]),
) as Record<AssetGroup, string>

function signedNum(v: number | null | undefined, digits = 2, suffix = '') {
  if (v === null || v === undefined || Number.isNaN(v)) return '--'
  const fixed = v.toFixed(digits)
  return `${v > 0 ? '+' : ''}${fixed}${suffix}`
}

function plainNum(v: number | null | undefined, digits = 2, suffix = '') {
  if (v === null || v === undefined || Number.isNaN(v)) return '--'
  return `${v.toFixed(digits)}${suffix}`
}

function trendClass(v: number | null | undefined) {
  if (v === null || v === undefined || v === 0) return 'is-flat'
  return v > 0 ? 'is-up' : 'is-down'
}

function signalMeta(signal: PulseSignal) {
  if (signal === 'BULLISH') {
    return { cls: 'sig-bullish', icon: '▲', badge: '利好' }
  }
  if (signal === 'BEARISH') {
    return { cls: 'sig-bearish', icon: '▼', badge: '利空' }
  }
  return { cls: 'sig-wait', icon: '◆', badge: '震荡等待' }
}

function polarityClass(polarity: PulseNewsItem['polarity']) {
  if (polarity === 'BULLISH') return 'pol-bullish'
  if (polarity === 'BEARISH') return 'pol-bearish'
  return 'pol-neutral'
}

function tierClass(tier?: string) {
  if (tier === 'L1') return 'tier-l1'
  if (tier === 'L2') return 'tier-l2'
  return 'tier-l3'
}

function quadrantClass(code?: string) {
  switch (code) {
    case 'LOW_BULLISH':
      return 'quad-low-bull'
    case 'LOW_ACCUMULATE':
      return 'quad-low-acc'
    case 'HIGH_HARVEST':
      return 'quad-high-harv'
    case 'HIGH_DEFEND':
      return 'quad-high-def'
    case 'MID_OBSERVE':
      return 'quad-mid'
    default:
      return 'quad-na'
  }
}

function tapeClass(code?: string) {
  switch (code) {
    case 'CONFIRMED_STRONG':
      return 'tape-strong'
    case 'FADE_WARNING':
      return 'tape-fade'
    case 'PANIC_SELLING':
      return 'tape-panic'
    case 'LOW_VOLUME_HOLD':
      return 'tape-hold'
    default:
      return 'tape-normal'
  }
}

interface PortfolioCardHint {
  inPortfolio: boolean
  holding: Holding | null
  groupLabel: string | null
  tranchesUsedText: string | null
  floorTarget: number | null
  pnlPct: number | null
  positionNote: string
}

function computePortfolioHint(card: EtfPulseCard, portfolio: Portfolio): PortfolioCardHint {
  const holding = portfolio.holdings.find(h => h.code === card.code) || null
  const group: AssetGroup | null = holding?.group ?? card.assetGroup ?? null
  if (!group) {
    return {
      inPortfolio: Boolean(holding),
      holding,
      groupLabel: null,
      tranchesUsedText: null,
      floorTarget: null,
      pnlPct: null,
      positionNote: '',
    }
  }

  const plan = portfolio.allocations[group]
  const amounts = groupAmounts(portfolio, group)
  const isPlannedGroup = portfolio.capital > 0 && plan.weight > 0
  const isBenchmark = plan.benchmark === card.code
  const inPortfolio = Boolean(holding || isBenchmark || (isPlannedGroup && card.assetGroup === group))

  if (!inPortfolio) {
    return {
      inPortfolio: false,
      holding: null,
      groupLabel: GROUP_LABEL_MAP[group],
      tranchesUsedText: null,
      floorTarget: null,
      pnlPct: null,
      positionNote: '',
    }
  }

  const usedTranches = amounts.budget > 0 ? amounts.used / amounts.budget * 10 : null
  const tranchesUsedText = usedTranches !== null ? `${usedTranches.toFixed(1)} 成` : null

  let pnlPct: number | null = null
  if (holding && holding.shares > 0 && holding.cost > 0 && card.price !== null) {
    const avgCost = holding.cost / holding.shares
    if (avgCost > 0) {
      pnlPct = ((card.price - avgCost) / avgCost) * 100
    }
  }

  let positionNote = ''
  if (usedTranches !== null) {
    const floor = plan.floor
    const quadCode = card.quadrant?.quadrantCode
    if (usedTranches < floor - 0.05) {
      positionNote =
        quadCode === 'LOW_BULLISH' || quadCode === 'LOW_ACCUMULATE'
          ? `${GROUP_LABEL_MAP[group]}类当前 ${usedTranches.toFixed(1)}/${floor} 成（底仓未满），叠加低位区间可按计划关注`
          : `${GROUP_LABEL_MAP[group]}类当前 ${usedTranches.toFixed(1)}/${floor} 成（底仓未满）`
    } else if (usedTranches > floor + 0.5) {
      positionNote =
        quadCode === 'HIGH_HARVEST' || quadCode === 'HIGH_DEFEND'
          ? `${GROUP_LABEL_MAP[group]}类已持 ${usedTranches.toFixed(1)} 成（含波段仓位），高位区注意波段保护`
          : `${GROUP_LABEL_MAP[group]}类已持 ${usedTranches.toFixed(1)} 成（底仓 ${floor} 成已满，余下属波段额度）`
    } else {
      positionNote = `${GROUP_LABEL_MAP[group]}类底仓已达标（${usedTranches.toFixed(1)}/${floor} 成）`
    }
  } else if (holding) {
    positionNote = `持有 ${holding.shares.toLocaleString('zh-CN')} 份（投入 ${holding.cost.toLocaleString('zh-CN')} 元）`
  }

  return {
    inPortfolio: true,
    holding,
    groupLabel: GROUP_LABEL_MAP[group],
    tranchesUsedText,
    floorTarget: plan.floor,
    pnlPct,
    positionNote,
  }
}

function TrackBucketRow({ title, stats }: { title: string; stats: SignalBucketStats }) {
  return (
    <div className="mp-track-row">
      <span className="mp-track-kind">{title}</span>
      <span>触发 {stats.triggerCount} 次</span>
      <span>
        T+1 收涨：{stats.settledT1Count > 0 && stats.t1PositiveRatePct !== null ? `${stats.t1PositiveRatePct}%` : '待结算'}
      </span>
      <span className={trendClass(stats.t1MedianReturnPct)}>
        T+1：{stats.settledT1Count > 0 ? signedNum(stats.t1MedianReturnPct, 2, '%') : '--'}
      </span>
      <span className={trendClass(stats.t3MedianReturnPct)}>
        T+3：{stats.settledT3Count > 0 ? signedNum(stats.t3MedianReturnPct, 2, '%') : '--'}
      </span>
      <span className={trendClass(stats.t5MedianReturnPct)}>
        T+5：{stats.settledT5Count > 0 ? signedNum(stats.t5MedianReturnPct, 2, '%') : '--'}
      </span>
      {(stats.settledT10Count ?? 0) > 0 && (
        <span className={trendClass(stats.t10MedianReturnPct)}>
          T+10：{signedNum(stats.t10MedianReturnPct, 2, '%')}
        </span>
      )}
      {(stats.settledT20Count ?? 0) > 0 && (
        <span className={trendClass(stats.t20MedianReturnPct)}>
          T+20：{signedNum(stats.t20MedianReturnPct, 2, '%')}
          {stats.t20MedianExcessPct != null ? `（超额${signedNum(stats.t20MedianExcessPct, 1, '%')}）` : ''}
        </span>
      )}
      {(stats.settledT60Count ?? 0) > 0 && (
        <span className={trendClass(stats.t60MedianReturnPct)}>
          T+60：{signedNum(stats.t60MedianReturnPct, 2, '%')}
        </span>
      )}
    </div>
  )
}

function LatestWatchCard({ config, refreshTrigger }: { config: WatchCardConfig; refreshTrigger: number }) {
  const [report, setReport] = useState<Report | null>(null)
  const [loading, setLoading] = useState(true)
  const [expanded, setExpanded] = useState(false)

  useEffect(() => {
    let active = true
    setLoading(true)
    api
      .get('/reports/latest', { params: { edition: config.edition } })
      .then(res => {
        if (active && res.data?.code === 200 && res.data.data) setReport(res.data.data)
      })
      .catch(() => {
        /* empty state */
      })
      .finally(() => {
        if (active) setLoading(false)
      })
    return () => {
      active = false
    }
  }, [config.edition, refreshTrigger])

  const reportDate = report?.reportDate || (report ? dayjs(report.createdAt).format('YYYY-MM-DD') : '')
  const isToday = reportIsOnDate(report)

  return (
    <section className="market-watch-report-card">
      <div className="market-watch-card-header">
        <div>
          <div className="market-watch-card-title">
            <span>{config.icon}</span>
            <span>{config.title}</span>
          </div>
          <p>{config.subtitle}</p>
        </div>
        {report && (
          <Link to={`/report/${report.id}`} className="market-watch-detail-link">
            详情 →
          </Link>
        )}
      </div>

      {loading ? (
        <div className="market-watch-empty">加载中…</div>
      ) : !report ? (
        <div className="market-watch-empty">暂无{config.title}归档（收盘后将自动生成，管理员也可在顶部一键归档）</div>
      ) : (
        <>
          <h3>{report.title}</h3>
          {!isToday && <div className="market-watch-stale">当前展示最近一期归档：{reportDate}</div>}
          <div className={`market-watch-markdown ${expanded ? 'expanded' : ''}`}>
            <MarketMarkdown>{expanded ? report.content || report.summary : report.summary}</MarketMarkdown>
          </div>
          <button type="button" className="market-watch-toggle" onClick={() => setExpanded(v => !v)}>
            {expanded ? '收起正文' : '展开阅读全文'}
          </button>
        </>
      )}
    </section>
  )
}

interface SelectedNewsModalState {
  item: PulseNewsItem
  etfContext?: EtfPulseCard
}

const MARKET_WATCH_REFRESH_TASK = 'market-watch:refresh'
const MARKET_WATCH_ARCHIVE_TASK = 'market-watch:archive'
const MARKET_WATCH_SNAPSHOT_CACHE = 'market-watch:snapshot'

export default function MarketWatch() {
  const { user } = useAuth()
  const isAdmin = user?.role === 'ADMIN'
  const isDemo = user?.accountType === 'DEMO'
  const canSeePublicDigest = isDemo || isAdmin
  const refreshTask = useBackgroundTask<PulseSnapshot>(MARKET_WATCH_REFRESH_TASK)
  const archiveTask = useBackgroundTask<ArchiveDailyResult>(MARKET_WATCH_ARCHIVE_TASK)
  const currentUserKey = String(user?.id ?? 'guest')

  const storageKey = `briefmind_pulse_custom_etfs_${user?.id ?? 'guest'}`
  const portfolioStorageKey = `briefmind_etf_portfolio_v1_${user?.id ?? 0}`

  const [portfolio, setPortfolio] = useState<Portfolio>(() => readPortfolio(portfolioStorageKey))
  const [cloudState, setCloudState] = useState<CloudHoldingsLoadState>(() =>
    user && !isDemo ? 'loading' : 'idle',
  )
  const [cloudHoldings, setCloudHoldings] = useState<CloudHoldingView[]>([])
  const [cloudWatchlist, setCloudWatchlist] = useState<WatchlistItemView[]>([])
  const [customCodes, setCustomCodes] = useState<string[]>(() => {
    const saved = safeGetJson<unknown>(storageKey)
    if (!Array.isArray(saved)) return []
    return saved.filter((c): c is string => typeof c === 'string' && /^(5|1)\d{5}$/.test(c)).slice(0, 30)
  })

  // 同步云端实盘持仓与云端自选池（完整保留个股 + ETF，明确区分加载中/成功有仓/成功清仓/请求失败三态）
  const personalFetchSeqRef = useRef(0)
  const refreshPersonalData = useCallback(async () => {
    if (!user || isDemo) {
      setCloudState('idle')
      setCloudHoldings([])
      setCloudWatchlist([])
      return
    }
    const seq = ++personalFetchSeqRef.current
    setCloudState(prev => (prev === 'loaded' ? 'loaded' : 'loading'))
    const [pfRes, wlRes] = await Promise.allSettled([
      fetchPortfolioOverview(),
      fetchPortfolioWatchlist(),
    ])
    if (seq !== personalFetchSeqRef.current) return
    if (pfRes.status === 'fulfilled' && pfRes.value) {
      setCloudHoldings((pfRes.value.holdings ?? []).filter(h => h.shares > 0))
      setCloudState('loaded')
    } else {
      setCloudState(prev => (prev === 'loaded' ? 'loaded' : 'error'))
    }
    if (wlRes.status === 'fulfilled' && Array.isArray(wlRes.value)) {
      setCloudWatchlist(wlRes.value)
    }
  }, [user, isDemo])

  useEffect(() => {
    void refreshPersonalData()
  }, [refreshPersonalData])

  // 监听跨标签页及站内跨模块的组合仓位与自选变更，实时同步
  const [, setCompareSyncTick] = useState(0)
  useEffect(() => {
    setPortfolio(readPortfolio(portfolioStorageKey))
    const onStorage = (e: StorageEvent) => {
      if (e.key === portfolioStorageKey || e.key === null) {
        setPortfolio(readPortfolio(portfolioStorageKey))
      }
      if (e.key === storageKey || e.key === null) {
        setCustomCodes(readWatchlistEtfs(user?.id))
      }
      setCompareSyncTick(v => v + 1)
    }
    const onSync = () => {
      setPortfolio(readPortfolio(portfolioStorageKey))
      setCustomCodes(readWatchlistEtfs(user?.id))
      void refreshPersonalData()
      setCompareSyncTick(v => v + 1)
    }
    window.addEventListener('storage', onStorage)
    window.addEventListener(INVESTMENT_SYNC_EVENT, onSync)
    return () => {
      window.removeEventListener('storage', onStorage)
      window.removeEventListener(INVESTMENT_SYNC_EVENT, onSync)
    }
  }, [portfolioStorageKey, storageKey, user?.id, refreshPersonalData])

  const [snapshot, setSnapshot] = useState<PulseSnapshot | null>(
    () => getPageStateCache<PulseSnapshot>(MARKET_WATCH_SNAPSHOT_CACHE) ?? null,
  )
  const snapshotRef = useRef<PulseSnapshot | null>(snapshot)
  useEffect(() => {
    snapshotRef.current = snapshot
  }, [snapshot])

  // 从后端最新快照动态推导默认 ETF 池（禁止在前端硬编码复制一份默认池）
  const knownDefaultPoolCodes = useMemo(() => {
    const set = new Set<string>()
    for (const etf of snapshot?.etfs ?? []) {
      if (!etf.custom) set.add(etf.code)
    }
    return set
  }, [snapshot?.etfs])

  const cloudWatchEtfCodes = useMemo(
    () => cloudWatchlist.map(w => w.rawCode).filter(c => /^(5|1)\d{5}$/.test(c)),
    [cloudWatchlist],
  )
  const cloudHoldingEtfCodes = useMemo(
    () => cloudHoldings.map(h => h.rawCode).filter(c => /^(5|1)\d{5}$/.test(c)),
    [cloudHoldings],
  )
  const legacyLocalHoldingCodes = useMemo(
    () => portfolio.holdings.map(h => h.code).filter(c => /^(5|1)\d{5}$/.test(c)),
    [portfolio.holdings],
  )
  const legacyBenchmarkCodes = useMemo(
    () =>
      GROUPS.map(g => portfolio.allocations[g.key]?.benchmark ?? '').filter(c =>
        /^(5|1)\d{5}$/.test(c),
      ),
    [portfolio.allocations],
  )

  const maxCustomLimit = snapshot?.maxCustomCodes ?? 15

  // 严格按「真实云端持仓 > 云端自选 > 本地自选」优先级构造 ETF 研判列表；
  // 云端明确加载成功（即使 0 持仓/已清仓）时绝不复活过期 localStorage 旧持仓，且不提前硬编码截断默认池
  const requestPlan = useMemo(
    () =>
      buildPrioritizedRequestCodes({
        cloudState,
        cloudHoldingCodes: cloudHoldingEtfCodes,
        cloudWatchCodes: cloudWatchEtfCodes,
        localCustomCodes: customCodes,
        legacyLocalHoldings: legacyLocalHoldingCodes,
        legacyBenchmarks: legacyBenchmarkCodes,
        knownDefaultPoolCodes,
        maxCustomLimit,
      }),
    [
      cloudState,
      cloudHoldingEtfCodes,
      cloudWatchEtfCodes,
      customCodes,
      legacyLocalHoldingCodes,
      legacyBenchmarkCodes,
      knownDefaultPoolCodes,
      maxCustomLimit,
    ],
  )
  const effectiveRequestCodes = requestPlan.requestCodes
  const effectiveCodesSignature = effectiveRequestCodes.join(',')

  const overflowCustomCodes = useMemo(() => {
    const backendTruncated = snapshot?.truncatedCustomCodes ?? []
    if (backendTruncated.length > 0) return backendTruncated
    return requestPlan.estimatedOverflowCodes
  }, [snapshot?.truncatedCustomCodes, requestPlan.estimatedOverflowCodes])

  const [loading, setLoading] = useState(() => !getPageStateCache<PulseSnapshot>(MARKET_WATCH_SNAPSHOT_CACHE))
  const [archiveTick, setArchiveTick] = useState(0)
  const [autoRefresh, setAutoRefresh] = useState<boolean>(() => {
    try {
      const saved = localStorage.getItem('brief.marketWatch.autoRefresh')
      return saved === null ? true : saved !== 'false'
    } catch {
      return true
    }
  })
  const [rateLimitPaused, setRateLimitPaused] = useState(false)
  const [previewModal, setPreviewModal] = useState<ReportPreviewView | null>(null)
  const [previewLoading, setPreviewLoading] = useState(false)

  const handleToggleAutoRefresh = useCallback((checked: boolean) => {
    setAutoRefresh(checked)
    if (checked) setRateLimitPaused(false)
    try {
      localStorage.setItem('brief.marketWatch.autoRefresh', String(checked))
    } catch {
      // 忽略无痕模式存储异常
    }
  }, [])
  const [errorMsg, setErrorMsg] = useState('')
  const [toastMsg, setToastMsg] = useState('')
  const refreshing = refreshTask?.status === 'running'
  const archiving = archiveTask?.status === 'running'

  // 统一快照提交门禁状态：收敛手动刷新、自动刷新、后台任务监听与缓存回写全部路径
  const commitStateRef = useRef<SnapshotCommitState>({
    currentUserId: currentUserKey,
    currentCodesSignature: effectiveCodesSignature,
    codesChangedAt: Date.now(),
    committedReqSeq: 0,
    committedTaskRunId: refreshTask?.status === 'success' ? refreshTask.runId : 0,
    committedGeneratedAt: snapshot?.generatedAt ?? '',
    committedCodesSignature: effectiveCodesSignature,
  })
  const refreshTaskMetaRef = useRef<{
    userId: string
    codesSignature: string
    startedAt: number
    reqSeq: number
  } | null>(null)
  const lastArchiveRunId = useRef<number>(archiveTask?.status === 'success' ? archiveTask.runId : 0)
  const lastFetchAtRef = useRef<number>(Date.now())
  const inFlightRef = useRef<boolean>(false)
  const prevTradingPhaseRef = useRef<BeijingTradingPhase | null>(getBeijingTradingPhase(new Date()))
  const reqSeqRef = useRef(0)

  // 用户或自选集合变更时更新提交门禁基准，防止旧自选或旧账号的在途请求/后台任务覆写
  useEffect(() => {
    const prev = commitStateRef.current
    if (prev.currentUserId !== currentUserKey || prev.currentCodesSignature !== effectiveCodesSignature) {
      commitStateRef.current = {
        ...prev,
        currentUserId: currentUserKey,
        currentCodesSignature: effectiveCodesSignature,
        codesChangedAt: Date.now(),
        committedGeneratedAt: prev.currentUserId !== currentUserKey ? '' : prev.committedGeneratedAt,
      }
    }
  }, [currentUserKey, effectiveCodesSignature])

  const commitSnapshotIfFresh = useCallback(
    (
      nextSnap: PulseSnapshot,
      meta: {
        userId: string
        codesSignature: string
        reqSeq?: number
        taskRunId?: number
        taskStartedAt?: number
      },
    ): boolean => {
      const ok = shouldCommitPulseSnapshot(
        {
          userId: meta.userId,
          codesSignature: meta.codesSignature,
          generatedAt: nextSnap.generatedAt,
          reqSeq: meta.reqSeq,
          taskRunId: meta.taskRunId,
          taskStartedAt: meta.taskStartedAt,
        },
        commitStateRef.current,
      )
      if (!ok) return false
      commitStateRef.current = {
        ...commitStateRef.current,
        committedReqSeq: Math.max(commitStateRef.current.committedReqSeq, meta.reqSeq ?? 0),
        committedTaskRunId: Math.max(commitStateRef.current.committedTaskRunId, meta.taskRunId ?? 0),
        committedGeneratedAt: nextSnap.generatedAt,
        committedCodesSignature: meta.codesSignature,
      }
      setPageStateCache(MARKET_WATCH_SNAPSHOT_CACHE, nextSnap)
      setSnapshot(nextSnap)
      setSpotlightIndex(0)
      setLoading(false)
      lastFetchAtRef.current = Date.now()
      return true
    },
    [],
  )

  // 后台实时抓取任务完成时，经统一提交门禁校验（用户、自选集合、批次时间戳与生成时间）后再回写
  useEffect(() => {
    if (refreshTask?.status === 'success' && refreshTask.data) {
      const taskMeta = refreshTaskMetaRef.current
      commitSnapshotIfFresh(refreshTask.data, {
        userId: taskMeta?.userId ?? currentUserKey,
        codesSignature: taskMeta?.codesSignature ?? effectiveCodesSignature,
        reqSeq: taskMeta?.reqSeq,
        taskRunId: refreshTask.runId,
        taskStartedAt: taskMeta?.startedAt ?? refreshTask.startedAt,
      })
    }
  }, [
    refreshTask?.status,
    refreshTask?.runId,
    refreshTask?.data,
    refreshTask?.startedAt,
    currentUserKey,
    effectiveCodesSignature,
    commitSnapshotIfFresh,
  ])

  useEffect(() => {
    if (archiveTask?.status === 'success' && archiveTask.runId !== lastArchiveRunId.current) {
      lastArchiveRunId.current = archiveTask.runId
      if (archiveTask.data?.saved || archiveTask.data?.status === 'ALREADY_FINALIZED') {
        setArchiveTick(v => v + 1)
      }
    }
  }, [archiveTask?.status, archiveTask?.runId, archiveTask?.data])

  const [searchParams, setSearchParams] = useSearchParams()
  const activeView = parseWatchView(searchParams.get('view'))
  const handleSelectView = useCallback(
    (next: MarketWatchView) => {
      setSearchParams(
        prev => {
          const updated = new URLSearchParams(prev)
          if (next === 'overview') updated.delete('view')
          else updated.set('view', next)
          return updated
        },
        { replace: true },
      )
    },
    [setSearchParams],
  )
  const [signalFilter, setSignalFilter] = useState<SignalFilter>('ALL')
  const [quickIntraday, setQuickIntraday] = useState<IntradayBriefingView | null>(
    () => getPageStateCache<IntradayBriefingView>('intraday-briefing:latest') ?? null,
  )
  const [quickPreMarket, setQuickPreMarket] = useState<PreMarketBriefingView | null>(
    () => getPageStateCache<PreMarketBriefingView>('pre-market:latest') ?? null,
  )
  const [tradingNow, setTradingNow] = useState<boolean>(() => isTradingHoursBeijing())

  const refreshQuickBriefing = useCallback(async () => {
    if (!canSeePublicDigest || activeView !== 'overview') return
    const inTradingWindow = isTradingHoursBeijing()
    setTradingNow(inTradingWindow)
    try {
      if (inTradingWindow) {
        const res = await fetchIntradayBriefing()
        if (res.code === 200 && res.data) {
          setQuickIntraday(res.data)
          setPageStateCache('intraday-briefing:latest', res.data)
        }
      } else {
        const res = await fetchPreMarketBriefing()
        if (res.code === 200 && res.data) {
          setQuickPreMarket(res.data)
          setPageStateCache('pre-market:latest', res.data)
        }
      }
    } catch {
      // 静默容错，不阻断大盘主视图
    }
  }, [canSeePublicDigest, activeView])

  // 大盘默认视图顶部 40px 速览条：静默预取当前时段简报摘要，不阻断首屏渲染
  useEffect(() => {
    void refreshQuickBriefing()
  }, [refreshQuickBriefing])
  const [terminalSession, setTerminalSession] = useState<{
    code: string
    title: string
    items: KlineSidebarItem[]
    showGlobalSync?: boolean
  } | null>(null)
  const [categoryFilter, setCategoryFilter] = useState<CategoryFilter>('ALL')
  const [spotlightIndex, setSpotlightIndex] = useState(0)
  const [activeBottomTab, setActiveBottomTab] = useState<'LIVE_FEED' | 'DAILY_REPORTS'>('LIVE_FEED')
  const [selectedNews, setSelectedNews] = useState<SelectedNewsModalState | null>(null)
  const [expandedTracks, setExpandedTracks] = useState<Record<string, boolean>>({})
  const [expandedEvidence, setExpandedEvidence] = useState<Record<string, boolean>>({})
  const [journalAudit, setJournalAudit] = useState<JournalAuditView | null>(null)
  const [journalAuditLoading, setJournalAuditLoading] = useState(false)
  const [sectorRefreshTick, setSectorRefreshTick] = useState(0)
  const [pushSettings, setPushSettings] = useState<MarketWatchPushSettings | null>(null)
  const [pushSettingsLoading, setPushSettingsLoading] = useState(false)
  const [pushModalOpen, setPushModalOpen] = useState(false)

  const etfPctByCode = useMemo(() => {
    const out: Record<string, number | null> = {}
    if (snapshot?.etfs) {
      for (const e of snapshot.etfs) {
        out[e.code] = e.pctChange
      }
    }
    return out
  }, [snapshot])

  const handleLoadJournalAudit = useCallback(async () => {
    if (journalAuditLoading) return
    setJournalAuditLoading(true)
    try {
      const res = await fetchMarketPulseJournalAudit()
      if (res.code === 200 && res.data) {
        setJournalAudit(res.data)
      }
    } catch {
      setErrorMsg('只读体检回测账本失败，请稍后重试')
    } finally {
      setJournalAuditLoading(false)
    }
  }, [journalAuditLoading])

  const [searchInput, setSearchInput] = useState('')
  const [searchHits, setSearchHits] = useState<EtfSearchCandidate[]>([])
  const [searchingEtf, setSearchingEtf] = useState(false)
  const [dropdownOpen, setDropdownOpen] = useState(false)

  const persistCustomCodes = useCallback(
    (next: string[]) => {
      const unique = Array.from(new Set(next.filter(c => /^(5|1)\d{5}$/.test(c))))
      setCustomCodes(unique)
      safeSetItem(storageKey, JSON.stringify(unique))
      return unique
    },
    [storageKey],
  )

  const loadPulse = useCallback(
    async (codes: string[], force: boolean) => {
      setErrorMsg('')
      const seq = ++reqSeqRef.current
      const codesSig = codes.join(',')
      const reqUserKey = currentUserKey
      const startedAt = Date.now()
      inFlightRef.current = true

      if (force) {
        setRateLimitPaused(false)
        refreshTaskMetaRef.current = {
          userId: reqUserKey,
          codesSignature: codesSig,
          startedAt,
          reqSeq: seq,
        }
        try {
          const data = await runBackgroundTask<PulseSnapshot>({
            key: MARKET_WATCH_REFRESH_TASK,
            title: '市场观察 · 实时抓取研判',
            route: '/market-watch',
            detail: '穿透缓存抓取大盘行情、全球风向与 7×24 快讯',
            executor: async () => {
              const res = isAdmin ? await refreshMarketPulse(codes) : await fetchMarketPulse(codes)
              if (res.code === 200 && res.data) {
                return res.data
              }
              if (res.code === 429) {
                throw Object.assign(new Error(res.message || '行情源限流，请稍后再试'), { code: 'rate_limited' })
              }
              throw new Error(res.message || '获取市场消息面失败')
            },
            summarize: snap => `已更新 ${snap.etfs.length} 只 ETF 消息面与大盘研判`,
            onSuccess: snap => {
              // 仅在仍匹配当前用户与自选集合、且无更新结果时才写入页面缓存
              if (
                shouldCommitPulseSnapshot(
                  {
                    userId: reqUserKey,
                    codesSignature: codesSig,
                    generatedAt: snap.generatedAt,
                    reqSeq: seq,
                    taskStartedAt: startedAt,
                  },
                  commitStateRef.current,
                )
              ) {
                setPageStateCache(MARKET_WATCH_SNAPSHOT_CACHE, snap)
              }
            },
          })
          const committed = commitSnapshotIfFresh(data, {
            userId: reqUserKey,
            codesSignature: codesSig,
            reqSeq: seq,
            taskStartedAt: startedAt,
          })
          if (committed) {
            setToastMsg('已实时抓取最新大盘行情、全球风向与 7×24 消息面并完成研判')
          }
        } catch (err: unknown) {
          if (isSessionChangedError(err)) return
          const e = err as { code?: string; response?: { status?: number; data?: { message?: string } }; message?: string }
          if (e?.code === 'rate_limited' || e?.response?.status === 429) {
            setAutoRefresh(false)
            setRateLimitPaused(true)
          }
          setErrorMsg(`拉取消息面数据失败：${e?.response?.data?.message || e?.message || '网络请求异常'}`)
        } finally {
          inFlightRef.current = false
          setLoading(false)
        }
        return
      }

      if (!snapshotRef.current) setLoading(true)
      try {
        const res = await fetchMarketPulse(codes)
        if (seq !== reqSeqRef.current) return
        if (res.code === 200 && res.data) {
          commitSnapshotIfFresh(res.data, {
            userId: reqUserKey,
            codesSignature: codesSig,
            reqSeq: seq,
            taskStartedAt: startedAt,
          })
        } else {
          if (res.code === 429) {
            setAutoRefresh(false)
            setRateLimitPaused(true)
          }
          setErrorMsg(res.message || '获取市场消息面失败')
        }
      } catch (err: any) {
        if (seq !== reqSeqRef.current) return
        const status = err?.response?.status
        const msg = err?.response?.data?.message || err?.message || '网络请求异常'
        if (status === 429) {
          setAutoRefresh(false)
          setRateLimitPaused(true)
        }
        setErrorMsg(`拉取消息面数据失败：${msg}`)
      } finally {
        inFlightRef.current = false
        if (seq === reqSeqRef.current) {
          setLoading(false)
        }
      }
    },
    [isAdmin, currentUserKey, commitSnapshotIfFresh],
  )

  useEffect(() => {
    if (!canSeePublicDigest) return
    void loadPulse(effectiveRequestCodes, false)
  }, [canSeePublicDigest, effectiveCodesSignature, loadPulse, effectiveRequestCodes])

  useEffect(() => {
    if (!canSeePublicDigest) return
    let cancelled = false
    setPushSettingsLoading(true)
    void fetchMarketWatchPushSettings()
      .then(res => {
        if (!cancelled && res.code === 200 && res.data) {
          setPushSettings(res.data)
        }
      })
      .catch(() => {})
      .finally(() => {
        if (!cancelled) setPushSettingsLoading(false)
      })
    return () => {
      cancelled = true
    }
  }, [canSeePublicDigest])

  // 按北京时间统一驱动自动刷新：不依赖旧 snapshot.marketStatus，确保盘前开盘、午休跨 13:00 及切回可见时自动恢复并同步刷新顶部简报与行业资金流
  useEffect(() => {
    if (!canSeePublicDigest || !autoRefresh) return

    const runCheck = (trigger: 'timer' | 'visibility') => {
      const now = new Date()
      setTradingNow(isTradingHoursBeijing())
      const decision = evaluateAutoRefreshTick({
        now,
        prevPhase: prevTradingPhaseRef.current,
        lastFetchAtMs: lastFetchAtRef.current,
        intervalMs: 300_000,
        minVisibilityGapMs: 60_000,
        trigger,
        isVisible: typeof document === 'undefined' || document.visibilityState === 'visible',
        autoRefresh,
        inFlight: inFlightRef.current || refreshing,
        rateLimited: rateLimitPaused,
      })
      prevTradingPhaseRef.current = decision.nextPhase
      if (decision.shouldRefresh) {
        void loadPulse(effectiveRequestCodes, false)
        setSectorRefreshTick(v => v + 1)
        void refreshQuickBriefing()
        void refreshPersonalData()
      }
    }

    const timer = window.setInterval(() => runCheck('timer'), 30_000)
    const onVisibility = () => {
      if (typeof document !== 'undefined' && document.visibilityState === 'visible') {
        runCheck('visibility')
      }
    }
    document.addEventListener('visibilitychange', onVisibility)
    return () => {
      window.clearInterval(timer)
      document.removeEventListener('visibilitychange', onVisibility)
    }
  }, [
    canSeePublicDigest,
    autoRefresh,
    refreshing,
    rateLimitPaused,
    effectiveRequestCodes,
    loadPulse,
    refreshQuickBriefing,
    refreshPersonalData,
  ])

  useEffect(() => {
    if (!toastMsg) return
    const t = window.setTimeout(() => setToastMsg(''), 4000)
    return () => window.clearTimeout(t)
  }, [toastMsg])

  useEffect(() => {
    const q = searchInput.trim()
    if (!q) {
      setSearchHits([])
      setSearchingEtf(false)
      return
    }
    let cancelled = false
    setSearchingEtf(true)
    const timer = window.setTimeout(async () => {
      try {
        const hits = await searchEtfCandidates(q)
        if (!cancelled) {
          setSearchHits(hits.slice(0, 8))
          setDropdownOpen(true)
        }
      } catch {
        if (!cancelled) setSearchHits([])
      } finally {
        if (!cancelled) setSearchingEtf(false)
      }
    }, 260)
    return () => {
      cancelled = true
      window.clearTimeout(timer)
    }
  }, [searchInput])

  useEffect(() => {
    if (!selectedNews) return
    const prevOverflow = document.body.style.overflow
    document.body.style.overflow = 'hidden'
    const onKeyDown = (e: KeyboardEvent) => {
      if (e.key === 'Escape') setSelectedNews(null)
    }
    window.addEventListener('keydown', onKeyDown)
    return () => {
      document.body.style.overflow = prevOverflow
      window.removeEventListener('keydown', onKeyDown)
    }
  }, [selectedNews])

  const handleAddCustomEtf = (rawCode: string, label?: string | null) => {
    setErrorMsg('')
    const code = rawCode.trim()
    if (!/^(5|1)\d{5}$/.test(code)) {
      setErrorMsg('请输入合法的 6 位沪深 ETF 代码（沪市 5 开头、深市 1 开头）')
      return
    }
    if (knownDefaultPoolCodes.has(code) || snapshot?.etfs.some(item => item.code === code)) {
      setToastMsg(`${label || code} 已在当前看板中`)
      setSearchInput('')
      setDropdownOpen(false)
      return
    }
    if (customCodes.includes(code)) {
      setToastMsg(`${label || code} 已在自选列表中`)
      setSearchInput('')
      setDropdownOpen(false)
      return
    }
    // 排除默认池后检查是否超过后端 15 只非默认名额上限，超限时禁止静默截断或假成功提示
    const currentNonDefaultCount =
      knownDefaultPoolCodes.size > 0
        ? requestPlan.nonDefaultCandidates.length
        : (snapshot?.etfs.filter(e => e.custom).length ?? customCodes.length)
    if (currentNonDefaultCount >= maxCustomLimit) {
      setErrorMsg(
        `非默认池自选/扩展 ETF 已达上限（${maxCustomLimit} 只），未能添加 ${label || code}；请先移除部分自选后再试`,
      )
      setDropdownOpen(false)
      return
    }
    const next = persistCustomCodes([...customCodes, code])
    if (!next.includes(code)) {
      setErrorMsg(`添加自选 ${label || code} 失败，请检查代码格式`)
      return
    }
    setSearchInput('')
    setSearchHits([])
    setDropdownOpen(false)
    setCategoryFilter('ALL')
    setToastMsg(`已添加自选 ${label ? `${label} (${code})` : code}，正在抓取消息面…`)
  }

  const handleRemoveCustomEtf = (code: string, name: string) => {
    persistCustomCodes(customCodes.filter(c => c !== code))
    setToastMsg(`已移除自选 ${name} (${code})`)
  }

  const handlePreviewReport = async () => {
    if (!isAdmin || previewLoading) return
    setErrorMsg('')
    setPreviewLoading(true)
    try {
      const res = await previewDailyMarketPulse(effectiveRequestCodes)
      if (res.code === 200 && res.data) {
        setPreviewModal(res.data)
      } else {
        setErrorMsg(res.message || '生成参考日报预览失败')
      }
    } catch (err: any) {
      setErrorMsg(err?.response?.data?.message || err?.message || '参考日报预览请求失败')
    } finally {
      setPreviewLoading(false)
    }
  }

  const handleArchiveReport = async () => {
    if (!isAdmin || archiving) return
    setErrorMsg('')
    try {
      const outcome = await runBackgroundTask<ArchiveDailyResult>({
        key: MARKET_WATCH_ARCHIVE_TASK,
        title: '市场观察 · 正式收盘归档',
        route: '/market-watch',
        detail: '校验收盘行情完整性并定稿今日正式日报与回测账本',
        executor: async () => {
          const res = await archiveDailyMarketPulse()
          if (res.code === 200 && res.data) {
            return res.data
          }
          throw new Error(res.message || '归档失败')
        },
        summarize: data => {
          if (data.status === 'SAVED' || data.saved) {
            return data.message || '今日正式收盘日报已定稿归档'
          }
          if (data.status === 'ALREADY_FINALIZED') {
            return data.message || '今日正式收盘日报已定稿，无需重复覆盖'
          }
          return data.message || '当前未写入正式日报与回测账本'
        },
      })

      if (outcome.status === 'SAVED' || outcome.saved) {
        setToastMsg(
          outcome.message || '今日大盘与 ETF 消息面正式日报已定稿，并已同步写入历史回测账本',
        )
        setArchiveTick(v => v + 1)
        setActiveBottomTab('DAILY_REPORTS')
      } else if (outcome.status === 'ALREADY_FINALIZED') {
        setToastMsg(outcome.message || '今日正式收盘日报已定稿，无需重复归档')
        setArchiveTick(v => v + 1)
        setActiveBottomTab('DAILY_REPORTS')
      } else {
        setErrorMsg(
          outcome.message ||
            '当前尚未满足收盘正式归档条件，未写入正式日报与历史账本（可点击「预览参考日报」查看实时渲染版）',
        )
      }
    } catch (err: any) {
      if (isSessionChangedError(err)) return
      setErrorMsg(err?.response?.data?.message || err?.message || '归档请求失败')
    }
  }

  const cloudHoldingsByCode = useMemo(() => {
    const map: Record<string, CloudHoldingView> = {}
    for (const ch of cloudHoldings) {
      map[ch.rawCode] = ch
    }
    return map
  }, [cloudHoldings])

  const personalWatchRows = useMemo(
    () => mergePersonalStocksAndEtfs(cloudHoldings, cloudWatchlist),
    [cloudHoldings, cloudWatchlist],
  )

  const cloudWatchlistCodesSet = useMemo(
    () => new Set(cloudWatchlist.map(w => w.rawCode.trim().toUpperCase())),
    [cloudWatchlist],
  )

  const userHoldingCodes = useMemo(() => {
    const set = new Set<string>()
    for (const ch of cloudHoldings) {
      if (ch.rawCode && ch.shares > 0) set.add(ch.rawCode)
    }
    // 一旦云端持仓已成功拉取（哪怕已清仓为 0），严格以云端为单一事实源，绝不复活过期本地旧持仓
    if (cloudState === 'idle' || cloudState === 'error') {
      for (const h of portfolio.holdings) {
        if (h.code) set.add(h.code)
      }
    }
    return Array.from(set)
  }, [cloudState, cloudHoldings, portfolio.holdings])

  const portfolioHintsByCode = useMemo(() => {
    const map: Record<string, PortfolioCardHint> = {}
    if (!snapshot) return map
    const useCloudAsTruth = cloudState === 'loaded' || cloudHoldings.length > 0
    for (const c of snapshot.etfs) {
      const ch = cloudHoldingsByCode[c.code]
      if (ch && ch.shares > 0) {
        map[c.code] = {
          inPortfolio: true,
          holding: {
            code: ch.rawCode,
            name: ch.name,
            group: (c.assetGroup ?? 'csi300') as AssetGroup,
            shares: ch.shares,
            cost: ch.totalCost,
          },
          groupLabel: ch.assetGroupLabel || null,
          tranchesUsedText: ch.weightPct != null ? `占比 ${ch.weightPct.toFixed(1)}%` : null,
          floorTarget: null,
          pnlPct: ch.pnlPct,
          positionNote: `云端实盘持有 ${ch.shares.toLocaleString('zh-CN')} 份（占比 ${ch.weightPct.toFixed(1)}%）`,
        }
      } else if (!useCloudAsTruth) {
        map[c.code] = computePortfolioHint(c, portfolio)
      }
    }
    return map
  }, [snapshot, portfolio, cloudState, cloudHoldings, cloudHoldingsByCode])

  const portfolioMatchedCount = useMemo(() => {
    if (!snapshot) return 0
    return snapshot.etfs.filter(c => portfolioHintsByCode[c.code]?.inPortfolio).length
  }, [snapshot, portfolioHintsByCode])

  const peLowCount = useMemo(() => {
    if (!snapshot) return 0
    return snapshot.etfs.filter(isPeValuationLowCard).length
  }, [snapshot])

  const priceOnlyLowCount = useMemo(() => {
    if (!snapshot) return 0
    return snapshot.etfs.filter(isPriceOnlyLowCard).length
  }, [snapshot])

  const filteredEtfs = useMemo(() => {
    if (!snapshot) return []
    return snapshot.etfs.filter(card => {
      if (signalFilter === 'LOW_VALUATION') {
        if (!isPeValuationLowCard(card)) return false
      } else if (signalFilter === 'LOW_PRICE_ONLY') {
        if (!isPriceOnlyLowCard(card)) return false
      } else if (signalFilter !== 'ALL' && card.signal !== signalFilter) {
        return false
      }
      if (categoryFilter === 'PORTFOLIO') return Boolean(portfolioHintsByCode[card.code]?.inPortfolio)
      if (categoryFilter === 'CUSTOM') return card.custom
      if (categoryFilter !== 'ALL' && card.category !== categoryFilter) return false
      return true
    })
  }, [snapshot, signalFilter, categoryFilter, portfolioHintsByCode])

  if (!canSeePublicDigest) {
    return (
      <div className="market-watch-page">
        <header className="market-watch-hero">
          <div>
            <div className="market-watch-kicker">Market Pulse</div>
            <h2>市场观察</h2>
            <p>大盘与 ETF 消息面观察仅管理员和公开 Demo 可见。普通用户可在「首页概览」和「历史简报」查看自己订阅的主题简报。</p>
          </div>
        </header>
      </div>
    )
  }

  const ov = snapshot?.overview
  const spotlights = ov?.spotlightNews || []
  const currentSpotlight = spotlights[spotlightIndex] || spotlights[0] || null
  const hasUserPortfolio = cloudHoldings.length > 0 || portfolio.capital > 0 || portfolio.holdings.length > 0

  return (
    <div className="market-watch-page">
      {/* 顶部控制条 */}
      <header className="mp-topbar">
        <div className="mp-topbar-left">
          <div className="mp-title-row">
            <h2>大盘与 ETF 消息面看板</h2>
            {snapshot && (
              <span className={`mp-mode-pill ${snapshot.analysisMode === 'AI_ENHANCED' ? 'is-ai' : 'is-rule'}`}>
                {snapshot.analysisMode === 'AI_ENHANCED' ? '✨ DeepSeek + 规则双层研判' : '📐 确定性规则研判'}
              </span>
            )}
            {snapshot?.sentinelStatus && (
              <button
                type="button"
                className={`mp-sentinel-pill ${
                  snapshot.sentinelStatus.enabled && (pushSettings?.sentinelPushEnabled ?? true)
                    ? 'is-on'
                    : 'is-off'
                }`}
                onClick={() => setPushModalOpen(true)}
                title={
                  snapshot.sentinelStatus.lastAlertTitle
                    ? `最近突发推送 (${snapshot.sentinelStatus.lastAlertTime})：${snapshot.sentinelStatus.lastAlertTitle}（点击管理盘前/盘中推送开关）`
                    : '点击管理盘前简报、集合竞价、盘中复盘与突发哨兵推送开关'
                }
              >
                🛡️ 盘中突发哨兵{' '}
                {!snapshot.sentinelStatus.enabled
                  ? '全局已关'
                  : pushSettings && !pushSettings.sentinelPushEnabled
                    ? '推送已关'
                    : `守护中 (${snapshot.sentinelStatus.todayTriggeredCount}/${snapshot.sentinelStatus.dailyLimit})`}
              </button>
            )}
          </div>
          <p className="mp-subtitle">
            融合实时大盘点位、全球隔夜风向、7×24 快讯分级、估值四象限共振、QDII 实时溢价风控灯与 T+N 历史回测账本。
          </p>
        </div>

        <div className="mp-topbar-actions">
          <label
            className="mp-auto-toggle"
            title="交易时段每 5 分钟自动刷新（切至后台标签页或午休 11:30–13:00 自动暂停；涨跌家数已切财联社、资金流复用新浪，避开东财风控）"
          >
            <input
              type="checkbox"
              checked={autoRefresh}
              onChange={e => handleToggleAutoRefresh(e.target.checked)}
            />
            <span>盘中自动刷新 (5分)</span>
          </label>

          <button
            type="button"
            className="mp-btn mp-btn-secondary"
            onClick={() => setPushModalOpen(true)}
            title="手动开启或关闭盘前作战简报、集合竞价防追高、盘中复盘与突发哨兵自动推送"
          >
            {countEnabledPushSwitches(pushSettings) === 0
              ? '🔕 推送已关 (0/5)'
              : `🔔 推送开关 (${countEnabledPushSwitches(pushSettings)}/5)`}
          </button>

          <Link
            to="/market-flow"
            className="mp-btn mp-btn-secondary"
            title="查看每日成交量温度计、ETF 份额净申赎、行业拥挤度与两融南向账本"
          >
            成交与资金账本 →
          </Link>

          <button
            type="button"
            className="mp-btn mp-btn-primary"
            disabled={refreshing || loading}
            onClick={() => {
              void loadPulse(effectiveRequestCodes, true)
              setSectorRefreshTick(v => v + 1)
              void refreshQuickBriefing()
              void refreshPersonalData()
            }}
            title={isAdmin ? '穿透缓存实时重新抓取最新行情与快讯并重新研判' : '刷新最新消息面看板'}
          >
            {refreshing ? '正在抓取研判…' : '🔄 实时抓取刷新'}
          </button>

          {isAdmin && (
            <>
              <button
                type="button"
                className="mp-btn mp-btn-secondary"
                disabled={previewLoading || loading}
                onClick={() => void handlePreviewReport()}
                title="只读预览当前渲染版参考日报（盘中与休市日均可查看，不写入正式日报与回测账本）"
              >
                {previewLoading ? '生成预览…' : '👁 预览参考日报'}
              </button>
              <button
                type="button"
                className="mp-btn mp-btn-secondary"
                disabled={archiving || loading}
                onClick={handleArchiveReport}
                title="仅交易日 15:00 收盘行情就绪后允许正式归档并写入历史回测账本；盘中请使用预览参考日报"
              >
                {archiving ? '归档中…' : '📥 归档收盘日报'}
              </button>
            </>
          )}
        </div>
      </header>

      <TaskStatusBanner tasks={[refreshTask, archiveTask]} showSuccess={true} showError={false} />

      {/* 顶部三互斥主视图 Tab（默认实时大盘看板，不上下堆叠；一键秒切盘前/盘中作战台） */}
      <nav className="mp-view-tabs" role="tablist" aria-label="市场观察主视图切换">
        <button
          type="button"
          role="tab"
          aria-selected={activeView === 'overview'}
          className={`mp-view-tab ${activeView === 'overview' ? 'is-active' : ''}`}
          onClick={() => handleSelectView('overview')}
        >
          <span className="mp-view-tab-icon" aria-hidden="true">📡</span>
          <span className="mp-view-tab-body">
            <span className="mp-view-tab-title">实时大盘看板</span>
            <span className="mp-view-tab-sub">6大指数 · 48行业资金流 · ETF四象限</span>
          </span>
        </button>

        <button
          type="button"
          role="tab"
          aria-selected={activeView === 'us-overnight'}
          className={`mp-view-tab is-us-overnight ${activeView === 'us-overnight' ? 'is-active' : ''}`}
          onClick={() => handleSelectView('us-overnight')}
        >
          <span className="mp-view-tab-icon" aria-hidden="true">🌙</span>
          <span className="mp-view-tab-body">
            <span className="mp-view-tab-title">美股隔夜</span>
            <span className="mp-view-tab-sub">美股板块与原因 · A股开盘四栏核验</span>
          </span>
        </button>

        <button
          type="button"
          role="tab"
          aria-selected={activeView === 'premarket'}
          className={`mp-view-tab is-premarket ${activeView === 'premarket' ? 'is-active' : ''}`}
          onClick={() => handleSelectView('premarket')}
        >
          <span className="mp-view-tab-icon" aria-hidden="true">🌅</span>
          <span className="mp-view-tab-body">
            <span className="mp-view-tab-title">盘前作战简报</span>
            <span className="mp-view-tab-sub">昨收至今要闻 · 短长线分级 · 竞价校验</span>
          </span>
        </button>

        <button
          type="button"
          role="tab"
          aria-selected={activeView === 'intraday'}
          className={`mp-view-tab is-intraday ${activeView === 'intraday' ? 'is-active' : ''}`}
          onClick={() => handleSelectView('intraday')}
        >
          <span className="mp-view-tab-icon" aria-hidden="true">⚡</span>
          <span className="mp-view-tab-body">
            <span className="mp-view-tab-title">
              盘中实时简报
              <span className="mp-briefing-live-pill">09:00–15:00</span>
            </span>
            <span className="mp-view-tab-sub">实时精选要闻 · 盘中态势 · 盘前兑现</span>
          </span>
        </button>

        <button
          type="button"
          role="tab"
          aria-selected={activeView === 'signal-track'}
          className={`mp-view-tab is-signal-track ${activeView === 'signal-track' ? 'is-active' : ''}`}
          onClick={() => handleSelectView('signal-track')}
        >
          <span className="mp-view-tab-icon" aria-hidden="true">📈</span>
          <span className="mp-view-tab-body">
            <span className="mp-view-tab-title">信号跟踪复盘</span>
            <span className="mp-view-tab-sub">T+1~T+60多周期 · 沪深300超额 · 估值分组</span>
          </span>
        </button>
      </nav>

      {toastMsg && (
        <div className="mp-banner mp-banner-ok" role="status">
          <span>✅ {toastMsg}</span>
        </div>
      )}

      {errorMsg && (
        <div className="mp-banner mp-banner-err" role="alert">
          <span>⚠️ {errorMsg}</span>
          <button type="button" className="mp-inline-retry" onClick={() => loadPulse(effectiveRequestCodes, false)}>
            重试
          </button>
        </div>
      )}

      {/* ============ 美股隔夜 / 盘前 / 盘中 / 信号复盘独立视图共享：顶部紧凑实时大盘速览条 ============ */}
      {(activeView === 'us-overnight' ||
        activeView === 'premarket' ||
        activeView === 'intraday' ||
        activeView === 'signal-track') &&
        ov &&
        ov.indices.length > 0 && (
        <div className="mp-compact-ticker" aria-label="实时大盘速览条">
          <div className="mp-compact-ticker-items">
            {ov.indices.slice(0, 4).map(idx => (
              <button
                key={idx.symbol}
                type="button"
                className={`mp-compact-idx ${trendClass(idx.pctChange)}`}
                onClick={() =>
                  setTerminalSession({
                    code: idx.symbol.toUpperCase(),
                    title: 'A股核心指数',
                    items: ov.indices.map(item => ({
                      code: item.symbol.toUpperCase(),
                      name: item.name,
                      subtitle: `${item.symbol.toUpperCase()} · 核心指数`,
                      assetType: 'INDEX',
                      price: item.price,
                      pctChange: item.pctChange,
                      priceScale: 2,
                    })),
                  })
                }
                title={`点击查看 ${idx.name} K 线`}
              >
                <span className="mp-compact-idx-name">{idx.name}</span>
                <strong>{plainNum(idx.price, 2)}</strong>
                <span>{signedNum(idx.pctChange, 2, '%')}</span>
              </button>
            ))}
            {ov.turnover?.totalAmountYi != null && (
              isAdmin || isDemo ? (
                <Link
                  to="/market-flow?tab=turnover"
                  className="mp-compact-turnover is-link"
                  title="点击查看两市全历史成交量、市场宽度与资金联动图"
                >
                  两市成交 <b>{plainNum(ov.turnover.totalAmountYi, 0, '亿')}</b>
                  {ov.turnover.changeLabel ? `（${ov.turnover.changeLabel}）` : ''}
                </Link>
              ) : (
                <span className="mp-compact-turnover">
                  两市成交 <b>{plainNum(ov.turnover.totalAmountYi, 0, '亿')}</b>
                  {ov.turnover.changeLabel ? `（${ov.turnover.changeLabel}）` : ''}
                </span>
              )
            )}
          </div>
          <button
            type="button"
            className="mp-compact-back"
            onClick={() => handleSelectView('overview')}
          >
            ← 返回大盘看板
          </button>
        </div>
      )}

      {/* ============ 视图一.五：美股隔夜复盘与 A 股开盘观察独立全页视图 ============ */}
      {activeView === 'us-overnight' && (
        <UsOvernightPanel
          isAdmin={isAdmin}
          isDemo={isDemo}
          onNotify={setToastMsg}
          onError={setErrorMsg}
          onOpenKline={(code, title, items) => setTerminalSession({ code, title, items })}
        />
      )}

      {/* ============ 视图二：盘前作战简报独立全页视图 ============ */}
      {activeView === 'premarket' && (
        <PreMarketBriefingPanel
          standalone
          isAdmin={isAdmin}
          isDemo={isDemo}
          onNotify={setToastMsg}
          onError={setErrorMsg}
          onOpenUsOvernight={() => handleSelectView('us-overnight')}
        />
      )}

      {/* ============ 视图三：盘中实时简报独立全页视图 ============ */}
      {activeView === 'intraday' && (
        <IntradayBriefingPanel
          isAdmin={isAdmin}
          isDemo={isDemo}
          onNotify={setToastMsg}
          onError={setErrorMsg}
          onOpenKline={(code, title, items) => setTerminalSession({ code, title, items })}
        />
      )}

      {/* ============ 视图四：行业/ETF 利好利空多周期验证复盘看板 ============ */}
      {activeView === 'signal-track' && (
        <SignalTrackingPanel
          onError={setErrorMsg}
          onOpenKline={(code, title, items) => setTerminalSession({ code, title, items })}
        />
      )}

      {/* ============ 视图一（默认）：实时大盘与 ETF 消息面看板 ============ */}
      {activeView === 'overview' && (
        <>
          {/* 顶部极简单行作战简报直达条（仅 ~40px，不占首屏） */}
          <div className="mp-quick-briefing-bar" role="region" aria-label="作战简报快捷入口">
            <div className="mp-quick-briefing-left">
              {tradingNow ? (
                <>
                  <span className="mp-quick-pill is-intraday">⚡ 盘中实时</span>
                  <span className="mp-quick-text">
                    {quickIntraday?.available ? (
                      <>
                        {quickIntraday.snapshot?.window?.windowEnd?.slice(11, 16) || '实时'} · 精选要闻{' '}
                        <b>{quickIntraday.newNewsCount}</b> 条 · 催化走强{' '}
                        <b className="is-up">{quickIntraday.catalystUpCount}</b> / 预警{' '}
                        <b>{quickIntraday.overheatWarnCount}</b> / 防守{' '}
                        <b className="is-down">{quickIntraday.defensiveCount}</b>
                      </>
                    ) : (
                      '09:00–15:00 盘中实时搜集五源高纯度消息与 30 只 ETF 态势，11:35 / 14:25 自动 AI 复盘'
                    )}
                  </span>
                </>
              ) : (
                <>
                  <span className="mp-quick-pill is-premarket">🌅 盘前作战</span>
                  <span className="mp-quick-text">
                    {quickPreMarket?.available ? (
                      <>
                        {quickPreMarket.tradeDate} · 共振 <b>{quickPreMarket.resonanceCount}</b> / 短线催化{' '}
                        <b>{quickPreMarket.shortTermCount}</b> / 长线低估 <b>{quickPreMarket.longTermCount}</b> / 避坑{' '}
                        <b>{quickPreMarket.avoidCount}</b>
                      </>
                    ) : (
                      '交易日 08:40 汇总隔夜重磅要闻与短/长线 ETF 进场分级，09:26 竞价防追高校验'
                    )}
                  </span>
                </>
              )}
            </div>
            <div className="mp-quick-briefing-actions">
              <button
                type="button"
                className="mp-quick-link-sub"
                onClick={() => handleSelectView(tradingNow ? 'premarket' : 'intraday')}
              >
                {tradingNow ? '查看盘前' : '回看盘中'}
              </button>
              <button
                type="button"
                className="mp-quick-link-main"
                onClick={() => handleSelectView(tradingNow ? 'intraday' : 'premarket')}
              >
                {tradingNow ? '进入盘中作战 →' : '进入盘前作战 →'}
              </button>
            </div>
          </div>

          {loading && !snapshot ? (
            <div className="mp-skeleton-box">
              <div className="mp-spinner" />
              <p>正在实时抓取大盘点位、全球风向、7×24 财经快讯并计算各 ETF 消息面与估值四象限…</p>
            </div>
          ) : snapshot && ov ? (
            <>
              {/* ================= 上半部分：同花顺风格大盘全景 + 全球隔夜风向面板 ================= */}
              <section className="mp-board" aria-label="大盘点位与市场情绪">
            <div className="mp-board-status-row">
              <div className="mp-status-left">
                <span className={`mp-status-badge status-${snapshot.marketStatus.toLowerCase()}`}>
                  <span className="mp-status-dot" />
                  {snapshot.marketStatusLabel}
                </span>
                <span className="mp-market-date">
                  {snapshot.marketDate} {snapshot.weekdayLabel}
                </span>
                <span className="mp-update-clock">
                  抓取于 {snapshot.generatedAt.slice(11, 19)}
                  {snapshot.fromCache ? '（短时缓存）' : '（实时抓取）'}
                </span>
              </div>

              <div className="mp-status-right">
                {ov.netInflowYi !== null &&
                (!ov.netInflowStatus || ov.netInflowStatus === 'LIVE') ? (
                  <div
                    className="mp-netflow-box"
                    title={
                      ov.netInflowNote ||
                      '全市场资金净流入（优先复用新浪 48 行业实时资金净流合计，避开东财云机房风控）'
                    }
                  >
                    <span className={`mp-netflow-val ${trendClass(ov.netInflowYi)}`}>
                      {signedNum(ov.netInflowYi, 2, '亿')}
                    </span>
                    <span className="mp-netflow-label">
                      全市场资金净流入（大单估算·辅助）
                      {ov.netInflowDate
                        ? ` · ${ov.netInflowDate.slice(5)}${ov.netInflowCapturedAt ? ` ${ov.netInflowCapturedAt.slice(11, 16)}` : ''}`
                        : ''}
                    </span>
                  </div>
                ) : ov.netInflowStatus === 'FALLBACK_HISTORY' ? (
                  <div
                    className="mp-netflow-box is-degraded"
                    title={ov.netInflowNote || '新浪实时资金流节点暂未切换至今日，昨日数据绝不冒充今日实时'}
                  >
                    <span className="mp-netflow-degraded-title">今日实时资金流暂缺</span>
                    <span className="mp-netflow-label">
                      {ov.netInflowReferenceYi != null
                        ? `参考 ${ov.netInflowDate ? ov.netInflowDate.slice(5) : '上日'} 收盘 ${signedNum(ov.netInflowReferenceYi, 2, '亿')}`
                        : '等待今日实时数据更新'}
                    </span>
                  </div>
                ) : ov.netInflowStatus === 'ALL_ZERO_INIT' ? (
                  <div
                    className="mp-netflow-box is-degraded"
                    title={ov.netInflowNote || '新浪盘中资金流正在清零初始化'}
                  >
                    <span className="mp-netflow-degraded-title">盘中资金流初始化中</span>
                    <span className="mp-netflow-label">暂不展示全零重置值</span>
                  </div>
                ) : (
                  <div className="mp-netflow-box">
                    <span className="mp-netflow-label">资金流待更新</span>
                  </div>
                )}
              </div>
            </div>

            {/* 核心大盘指数点位横排卡片 */}
            <div className="mp-index-grid">
              {ov.indices.map(idx => {
                const cls = trendClass(idx.pctChange)
                const canonicalCode = idx.symbol.toUpperCase()
                return (
                  <button
                    key={idx.symbol}
                    type="button"
                    className={`mp-index-card ${cls}`}
                    onClick={() =>
                      setTerminalSession({
                        code: canonicalCode,
                        title: 'A股核心指数',
                        items: ov.indices.map(item => ({
                          code: item.symbol.toUpperCase(),
                          name: item.name,
                          subtitle: `${item.symbol.toUpperCase()} · 核心指数`,
                          assetType: 'INDEX',
                          price: item.price,
                          pctChange: item.pctChange,
                          priceScale: 2,
                        })),
                      })
                    }
                    title={`点击查看 ${idx.name} 专业日/周/月 K 线，并在左侧切换全部 6 大指数`}
                  >
                    <div className="mp-index-name">{idx.name}</div>
                    <div className="mp-index-price">{plainNum(idx.price, 2)}</div>
                    <div className="mp-index-delta">
                      <span>{signedNum(idx.changeAmount, 2)}</span>
                      <span>{signedNum(idx.pctChange, 2, '%')}</span>
                    </div>
                    {idx.amountYi !== null && (
                      <div className="mp-index-amt">成交 {plainNum(idx.amountYi, 0, '亿')}</div>
                    )}
                  </button>
                )
              })}
            </div>

            {/* 全球隔夜与跨市场风向条 */}
            {ov.globalBenchmarks && ov.globalBenchmarks.length > 0 && (() => {
              const nowRef = new Date()
              const globalSummary = summarizeGlobalFreshness(ov.globalBenchmarks, nowRef)
              return (
                <div className="mp-global-strip" aria-label="全球隔夜与跨市场风向">
                  <div className="mp-global-head">
                    <div className="mp-global-head-left">
                      <span className="mp-global-label">🌍 全球与跨市场风向</span>
                      {globalSummary.usLabel && (
                        <span
                          className={`mp-global-date-pill tabular-nums ${globalSummary.usStale ? 'is-stale' : 'is-fresh'}`}
                          title={globalSummary.usTooltip || undefined}
                        >
                          {globalSummary.usStale ? '⚠ ' : ''}
                          {globalSummary.usLabel}
                        </span>
                      )}
                      {globalSummary.otherLabel && (
                        <span className="mp-global-date-pill is-neutral tabular-nums">
                          {globalSummary.otherLabel}
                        </span>
                      )}
                      {globalSummary.staleItems.length > 0 && !globalSummary.usStale && (
                        <span
                          className="mp-global-date-pill is-stale tabular-nums"
                          title={globalSummary.staleItems
                            .map(s => `${s.name}（${s.label}）：${s.reason}`)
                            .join('\n')}
                        >
                          ⚠ {globalSummary.staleItems.length} 项数据偏旧
                        </span>
                      )}
                    </div>
                    <span className="mp-global-tip">均按北京时间展示 · 点击任意指标查看全历史日 K、分位与趋势</span>
                  </div>
                  <div className="mp-global-items">
                    {ov.globalBenchmarks.map(g => {
                      const timeMeta = formatGlobalChipTime(g, nowRef)
                      const isWarn = timeMeta.stale || timeMeta.missing
                      const tooltipParts = [
                        `${g.name}（${g.regionTag}）`,
                        timeMeta.fullTimeLabel,
                        ...(timeMeta.staleReason ? [`提示：${timeMeta.staleReason}`] : []),
                        '点击查看全历史日 K 线、多周期分位与均线趋势',
                      ]
                      return (
                        <button
                          key={g.symbol}
                          type="button"
                          className={`mp-global-chip is-clickable ${isWarn ? 'is-stale' : ''}`}
                          onClick={() =>
                            setTerminalSession({
                              code: g.symbol,
                              title: '全球跨市场',
                              showGlobalSync: true,
                              items: (ov.globalBenchmarks ?? []).map(item => {
                                const tm = formatGlobalChipTime(item, nowRef)
                                return {
                                  code: item.symbol,
                                  name: item.name,
                                  subtitle: `${item.regionTag} · ${tm.shortLabel}`,
                                  assetType: 'GLOBAL',
                                  price: item.price,
                                  pctChange: item.pctChange,
                                  priceScale: item.symbol === 'fx_susdcnh' ? 4 : 2,
                                }
                              }),
                            })
                          }
                          title={tooltipParts.join(' · ')}
                        >
                          <span className="mp-global-region">{g.regionTag}</span>
                          <span className="mp-global-name">{g.name}</span>
                          <span className="mp-global-price">
                            {plainNum(g.price, g.symbol === 'fx_susdcnh' ? 4 : 2)}
                          </span>
                          <span className={`mp-global-pct ${trendClass(g.pctChange)}`}>
                            {signedNum(g.pctChange, 2, '%')}
                          </span>
                          <span className={`mp-global-time tabular-nums ${isWarn ? 'is-stale' : ''}`}>
                            {timeMeta.stale ? `旧 ${timeMeta.shortLabel}` : timeMeta.shortLabel}
                          </span>
                        </button>
                      )
                    })}
                  </div>
                </div>
              )
            })()}

            {/* 涨跌家数红绿进度条 + 今日成交额总计 & 较上一日放缩量 */}
            <div className="mp-breadth-turnover-wrap">
              {ov.breadth && ov.breadth.upCount !== null && ov.breadth.downCount !== null ? (
                <div className="mp-breadth-block">
                  <div className="mp-breadth-labels">
                    <span className="is-down">跌 {ov.breadth.downCount}</span>
                    {ov.breadth.flatCount !== null && (
                      <span className="mp-breadth-flat">平 {ov.breadth.flatCount}</span>
                    )}
                    {ov.breadth.note && (
                      <span className="mp-breadth-flat" title="全市场涨跌停与均涨统计">
                        {ov.breadth.note}
                      </span>
                    )}
                    <span className="is-up">涨 {ov.breadth.upCount}</span>
                  </div>
                  <div className="mp-breadth-bar" role="img" aria-label="全市场涨跌分布条">
                    <div
                      className="mp-breadth-seg-down"
                      style={{ width: `${ov.breadth.downRatioPct ?? 50}%` }}
                    />
                    <div className="mp-breadth-seg-flat" />
                    <div
                      className="mp-breadth-seg-up"
                      style={{ width: `${ov.breadth.upRatioPct ?? 50}%` }}
                    />
                  </div>
                </div>
              ) : (
                <div className="mp-breadth-note">{ov.breadth?.note || '涨跌家数暂不可用'}</div>
              )}

              <div className="mp-turnover-row">
                <div className="mp-turnover-left">
                  {ov.turnover?.historicalFallback ? (
                    <>
                      <span
                        className="mp-turnover-total"
                        title={ov.turnover.referenceNote || '实时成交额缺失，暂不计算放缩量、全天预估与量能温度'}
                      >
                        沪深两市成交 <strong>--</strong>
                      </span>
                      <span
                        className="mp-turnover-sub is-warn"
                        title={ov.turnover.referenceNote || undefined}
                      >
                        {ov.turnover.referenceAmountYi != null
                          ? `实时缺失 · 参考 ${ov.turnover.referenceDate ? ov.turnover.referenceDate.slice(5) : '上日'} 收盘 ${ov.turnover.referenceAmountYi}亿`
                          : '实时成交额缺失（暂不估算放缩量）'}
                      </span>
                    </>
                  ) : (
                    <>
                      <span
                        className="mp-turnover-total"
                        title="沪深两市总成交额（上证指数 + 深证成指），与放缩量基准及「成交与资金」历史账本口径一致"
                      >
                        沪深两市成交{' '}
                        <strong>{ov.turnover?.totalAmountYi != null ? `${ov.turnover.totalAmountYi}亿` : '--'}</strong>
                      </span>
                      {ov.turnover?.totalAmountYi != null && ov.turnover?.bjAmountYi != null && (
                        <span className="mp-turnover-sub" title="叠加北证50指数成交额后的参考合计">
                          含北证50 {ov.turnover.totalAmountYi + ov.turnover.bjAmountYi}亿
                        </span>
                      )}
                      {ov.turnover?.intradayEstimated && ov.turnover?.estimatedFullDayYi != null && (
                        <span
                          className="mp-turnover-sub"
                          title="基于 A 股日内 U 型量能分布曲线按当前交易时段估算的全天沪深两市成交额"
                        >
                          全天预估 ~{ov.turnover.estimatedFullDayYi}亿
                        </span>
                      )}
                      {ov.turnover?.temperatureLabel && (
                        <span
                          className={`mp-turnover-temp ${
                            ov.turnover.temperatureCode === 'OVERHEATED'
                              ? 'is-hot'
                              : ov.turnover.temperatureCode === 'ACTIVE'
                                ? 'is-warm'
                                : ov.turnover.temperatureCode === 'ICE_COLD' || ov.turnover.temperatureCode === 'COOL'
                                  ? 'is-cold'
                                  : 'is-neutral'
                          }`}
                          title="基于本地近 1 年（250 交易日）沪深两市成交额基线零外呼测算的量能水位"
                        >
                          {ov.turnover.temperatureLabel}
                          {ov.turnover.vsMa20Ratio != null ? ` · 20日均 ${ov.turnover.vsMa20Ratio.toFixed(2)}x` : ''}
                          {ov.turnover.percentile1Y != null ? ` · 1年${ov.turnover.percentile1Y.toFixed(0)}%分位` : ''}
                          {ov.turnover.intradayEstimated ? '（预估）' : ''}
                        </span>
                      )}
                    </>
                  )}
                  {(isAdmin || isDemo) && (
                    <Link
                      to="/market-flow?tab=turnover"
                      className="mp-turnover-history-link"
                      title="跳转到「成交与资金」查看全历史成交量走势、市场宽度、融资交易占比与宽基 ETF 净申赎联动图"
                    >
                      历史走势 →
                    </Link>
                  )}
                </div>
                {ov.turnover?.changeLabel && (
                  <span
                    className={`mp-turnover-diff ${
                      ov.turnover.changeDirection === 'EXPAND'
                        ? 'is-up'
                        : ov.turnover.changeDirection === 'SHRINK'
                          ? 'is-down'
                          : 'is-flat'
                    }`}
                  >
                    {ov.turnover.changeLabel}
                  </span>
                )}
              </div>

              {/* 量能成色监测条（区分宽基托底代理 vs 市场内生资金 + 近5日接力变化） */}
              {ov.volumeQuality && (ov.volumeQuality.t0Label || ov.volumeQuality.t1Label) && (
                <div className="mp-vq-strip" role="region" aria-label="量能成色与资金归因监测">
                  <div className="mp-vq-left">
                    <span className="mp-vq-title">量能成色</span>
                    {ov.volumeQuality.t0Label && (
                      <span
                        className={`mp-vq-pill is-${ov.volumeQuality.t0Tone || 'calm'}`}
                        title={ov.volumeQuality.t0Summary || undefined}
                      >
                        今日T+0：{ov.volumeQuality.t0Label}
                      </span>
                    )}
                    {ov.volumeQuality.coreBroadTurnoverYi != null && (
                      <span
                        className="mp-vq-metric tabular-nums"
                        title="13 只核心宽基观察池（沪深300/上证50/中证500/1000/创业板/科创50）当日合计成交额、占两市比与相对 20 日均量倍数"
                      >
                        核心宽基 {ov.volumeQuality.coreBroadTurnoverYi.toFixed(0)}亿
                        {ov.volumeQuality.coreBroadTurnoverSharePct != null
                          ? `（占${ov.volumeQuality.coreBroadTurnoverSharePct.toFixed(1)}%）`
                          : ''}
                        {ov.volumeQuality.coreBroadVsMa20 != null
                          ? ` · 量比${ov.volumeQuality.coreBroadVsMa20.toFixed(2)}x`
                          : ''}
                        {ov.volumeQuality.coreBroadAvgPremiumPct != null
                          ? ` · 均溢价${ov.volumeQuality.coreBroadAvgPremiumPct >= 0 ? '+' : ''}${ov.volumeQuality.coreBroadAvgPremiumPct.toFixed(2)}%`
                          : ''}
                      </span>
                    )}
                    {ov.volumeQuality.t1Label && (
                      <span
                        className="mp-vq-metric tabular-nums"
                        title={ov.volumeQuality.t1Summary || undefined}
                      >
                        上日({ov.volumeQuality.lastVerifiedDate?.slice(5)})官方验真：
                        <strong className={`mp-vq-inline-tag is-${ov.volumeQuality.t1Tone || 'calm'}`}>
                          {ov.volumeQuality.t1Label}
                        </strong>
                        （宽基 {signedNum(ov.volumeQuality.lastBroadEtfNetYi, 1, '亿')} / 行业ETF{' '}
                        {signedNum(ov.volumeQuality.lastSectorEtfNetYi, 1, '亿')} / 融资{' '}
                        {signedNum(ov.volumeQuality.lastMarginNetYi, 1, '亿')}）
                      </span>
                    )}
                  </div>

                  <div className="mp-vq-right">
                    {ov.volumeQuality.relayLabel && (
                      <span
                        className={`mp-vq-pill is-${ov.volumeQuality.relayTone || 'calm'}`}
                        title={ov.volumeQuality.relaySummary || undefined}
                      >
                        近5日：{ov.volumeQuality.relayLabel}
                      </span>
                    )}
                    {ov.volumeQuality.recentDays && ov.volumeQuality.recentDays.length > 0 && (
                      <div className="mp-vq-mini-days" aria-label="近5个交易日量能成色演变">
                        {ov.volumeQuality.recentDays.map(d => (
                          <span
                            key={d.tradeDate}
                            className={`mp-vq-mini-chip is-${d.tone || 'calm'} tabular-nums`}
                            title={`${d.tradeDate} · ${d.label}（${d.verifiedByT1 ? 'T+1官方验真' : 'T+0实时指纹'}）\n宽基净申赎 ${signedNum(d.broadEtfNetYi, 1, '亿')} · 内生(行业+融资) ${signedNum(d.organicNetYi, 1, '亿')} · 成交 ${d.totalAmountYi != null ? `${d.totalAmountYi.toFixed(0)}亿` : '--'}`}
                          >
                            {d.tradeDate.slice(5)} {d.label.replace(/^实锤/, '')}
                          </span>
                        ))}
                      </div>
                    )}
                    {(isAdmin || isDemo) && (
                      <Link
                        to="/market-flow?tab=etf"
                        className="mp-turnover-history-link"
                        title="查看每日 ETF 净流入历史排行榜（行业与主题 / 宽基护盘 / 固收避险三分榜及历史日历回放）"
                      >
                        ETF净流入榜 →
                      </Link>
                    )}
                  </div>
                </div>
              )}
            </div>

            {/* 同花顺式「收盘点评 / 核心要闻」轮播 + 右侧对比微卡 */}
            <div className="mp-overview-bottom">
              <div className="mp-spotlight-card">
                <div className="mp-spotlight-head">
                  <div className="mp-spotlight-tag-group">
                    <span className="mp-spotlight-badge">大盘点评 · 核心要闻</span>
                    {currentSpotlight && (
                      <>
                        <span className={`mp-tier-badge ${tierClass(currentSpotlight.tier)}`}>
                          {currentSpotlight.tierLabel}
                        </span>
                        <span className="mp-spotlight-time">
                          {currentSpotlight.source} · {currentSpotlight.publishedAt}
                        </span>
                      </>
                    )}
                  </div>
                  {spotlights.length > 1 && (
                    <div className="mp-spotlight-dots" role="tablist" aria-label="切换核心要闻">
                      {spotlights.map((s, idx) => (
                        <button
                          key={s.id}
                          type="button"
                          className={`mp-dot ${idx === spotlightIndex ? 'active' : ''}`}
                          onClick={() => setSpotlightIndex(idx)}
                          aria-label={`第 ${idx + 1} 条要闻`}
                        />
                      ))}
                    </div>
                  )}
                </div>

                {currentSpotlight ? (
                  <div
                    className="mp-spotlight-body"
                    role="button"
                    tabIndex={0}
                    onClick={() => setSelectedNews({ item: currentSpotlight })}
                    onKeyDown={e => {
                      if (e.key === 'Enter' || e.key === ' ') {
                        e.preventDefault()
                        setSelectedNews({ item: currentSpotlight })
                      }
                    }}
                  >
                    <h3 className="mp-spotlight-title">{currentSpotlight.title}</h3>
                    <p className="mp-spotlight-excerpt">{currentSpotlight.content}</p>
                    <span className="mp-spotlight-more">点击查看完整新闻详情 →</span>
                  </div>
                ) : (
                  <p className="mp-spotlight-excerpt">{ov.marketHeadline}</p>
                )}
              </div>

              <div className="mp-mini-metrics">
                <div className="mp-mini-card">
                  <div className="mp-mini-title">ETF 消息面分布</div>
                  <div className="mp-mini-ratio">
                    <span className="is-up">{snapshot.signalSummary.bullishCount} 利好</span>
                    <span className="mp-mini-sep">:</span>
                    <span className="is-wait">{snapshot.signalSummary.waitCount} 等待</span>
                    <span className="mp-mini-sep">:</span>
                    <span className="is-down">{snapshot.signalSummary.bearishCount} 利空</span>
                  </div>
                  <div className="mp-mini-sub">
                    PE低估区 {peLowCount} 只 · 价格低位(缺PE) {priceOnlyLowCount} 只
                  </div>
                </div>

                <div className="mp-mini-card">
                  <div className="mp-mini-title">大小盘对比</div>
                  <div className="mp-mini-ratio">
                    <span className={trendClass(ov.styleCompare?.largePctChange)}>
                      {signedNum(ov.styleCompare?.largePctChange, 2, '%')}
                    </span>
                    <span className="mp-mini-sep">:</span>
                    <span className={trendClass(ov.styleCompare?.smallPctChange)}>
                      {signedNum(ov.styleCompare?.smallPctChange, 2, '%')}
                    </span>
                  </div>
                  <div className="mp-mini-sub">
                    {ov.styleCompare?.largeLabel} vs {ov.styleCompare?.smallLabel} ·{' '}
                    <strong>{ov.styleCompare?.verdictLabel}</strong>
                  </div>
                </div>
              </div>
            </div>

            <div className="mp-headline-strip">
              <span className="mp-headline-kicker">今日主线</span>
              <span className="mp-headline-text">{ov.marketHeadline}</span>
            </div>
          </section>

          {/* ================= 行业板块实时资金流向 & 每日收盘历史账本 ================= */}
          <SectorMoneyFlowPanel
            isAdmin={isAdmin}
            holdingCodes={userHoldingCodes}
            refreshSignal={sectorRefreshTick}
            etfPctMap={etfPctByCode}
            onNotify={msg => setToastMsg(msg)}
            onOpenKline={(etf, siblings, sectorName, leader) => {
              const items: KlineSidebarItem[] = []
              if (leader) {
                const lch = cloudHoldingsByCode[leader.code]
                items.push({
                  code: leader.code,
                  name: leader.name,
                  subtitle: `${leader.code} · 领涨代表股`,
                  assetType: 'STOCK',
                  price: lch?.livePrice ?? null,
                  pctChange: leader.pctChange ?? lch?.pctChange ?? null,
                  priceScale: 2,
                  costPrice: lch?.avgCost ?? null,
                  badge: lch ? '持·代表股' : '代表股',
                })
              }
              for (const s of siblings) {
                const ch = cloudHoldingsByCode[s.code]
                items.push({
                  code: s.code,
                  name: s.name,
                  subtitle: `${s.code} · ${s.sector}`,
                  assetType: 'ETF',
                  price: ch?.livePrice ?? null,
                  pctChange: ch?.pctChange ?? null,
                  priceScale: 3,
                  costPrice: ch?.avgCost ?? null,
                  badge: ch ? '持' : undefined,
                })
              }
              setTerminalSession({
                code: etf.code,
                title: `${sectorName} · 代表股与旗舰ETF`,
                items,
              })
            }}
            onOpenLeaderKline={(leader: SectorLeaderTarget, relatedEtfs, sectorName) => {
              const lch = cloudHoldingsByCode[leader.code]
              const items: KlineSidebarItem[] = [
                {
                  code: leader.code,
                  name: leader.name,
                  subtitle: `${leader.code} · 领涨代表股`,
                  assetType: 'STOCK',
                  price: lch?.livePrice ?? null,
                  pctChange: leader.pctChange ?? lch?.pctChange ?? null,
                  priceScale: 2,
                  costPrice: lch?.avgCost ?? null,
                  badge: lch ? '持·代表股' : '代表股',
                },
                ...relatedEtfs.map<KlineSidebarItem>(s => {
                  const ch = cloudHoldingsByCode[s.code]
                  return {
                    code: s.code,
                    name: s.name,
                    subtitle: `${s.code} · ${s.sector}`,
                    assetType: 'ETF',
                    price: ch?.livePrice ?? null,
                    pctChange: ch?.pctChange ?? null,
                    priceScale: 3,
                    costPrice: ch?.avgCost ?? null,
                    badge: ch ? '持' : undefined,
                  }
                }),
              ]
              setTerminalSession({
                code: leader.code,
                title: `${sectorName} · 代表股与旗舰ETF`,
                items,
              })
            }}
          />

          {/* ================= 我的股票与 ETF 紧凑实时观察区（持仓 + 自选合并，支持股票/ETF分类与异动排序） ================= */}
          <PersonalWatchStrip
            rows={personalWatchRows}
            cloudState={cloudState}
            isDemo={isDemo}
            portfolioMatchedCount={portfolioMatchedCount}
            legacyPortfolioSummary={
              cloudState === 'error' && hasUserPortfolio
                ? `已兼容本地旧组合 ${portfolio.holdings.length} 只`
                : null
            }
            onlyPortfolioEtfFilter={categoryFilter === 'PORTFOLIO'}
            onTogglePortfolioEtfFilter={() =>
              setCategoryFilter(prev => (prev === 'PORTFOLIO' ? 'ALL' : 'PORTFOLIO'))
            }
            onOpenKline={(row, orderedRows) =>
              setTerminalSession({
                code: row.rawCode,
                title: '我的股票与 ETF',
                items: orderedRows.map<KlineSidebarItem>(item => ({
                  code: item.rawCode,
                  name: item.name,
                  subtitle: `${item.rawCode} · ${item.assetType === 'ETF' ? 'ETF' : '个股'}${item.isHeld ? ' · 持仓' : ' · 自选'}`,
                  assetType: item.assetType,
                  price: item.livePrice,
                  pctChange: item.pctChange,
                  priceScale: item.assetType === 'ETF' ? 3 : 2,
                  costPrice: item.avgCost,
                  targetBuyPrice: item.targetBuyPrice,
                  badge: item.isHeld && item.isWatched ? '持+选' : item.isHeld ? '持' : '选',
                })),
              })
            }
          />

          {/* ================= 下半部分：各个 ETF 消息面研判看板 ================= */}
          <section className="mp-etf-section" aria-label="各 ETF 消息面利好利空与新闻详情">
            <div className="mp-etf-header">
              <div>
                <h3>各 ETF 消息面倾向、估值四象限与对应新闻详情</h3>
                <p>自动结合消息含金量（L1~L3）、实时 IOPV 溢价率、当日量价真伪与估值位置综合研判；点击消息可看完整正文详情。</p>
              </div>

              <div className="mp-add-etf-box">
                <form
                  onSubmit={e => {
                    e.preventDefault()
                    if (searchHits.length > 0) {
                      handleAddCustomEtf(searchHits[0].code, searchHits[0].name)
                    } else if (searchInput.trim()) {
                      handleAddCustomEtf(searchInput.trim())
                    }
                  }}
                >
                  <input
                    type="text"
                    value={searchInput}
                    onChange={e => setSearchInput(e.target.value)}
                    onFocus={() => {
                      if (searchHits.length > 0) setDropdownOpen(true)
                    }}
                    onBlur={() => window.setTimeout(() => setDropdownOpen(false), 180)}
                    placeholder="添加自选 ETF（输代码如 512660 或 军工/游戏）"
                    className="mp-add-etf-input"
                    aria-label="搜索并添加自选 ETF"
                  />
                  <button type="submit" className="mp-add-etf-btn">
                    + 加自选
                  </button>
                </form>

                {dropdownOpen && (searchingEtf || searchHits.length > 0) && (
                  <div className="mp-search-dropdown" role="listbox">
                    {searchingEtf && searchHits.length === 0 ? (
                      <div className="mp-search-empty">正在检索挂牌 ETF…</div>
                    ) : (
                      searchHits.map(hit => (
                        <button
                          key={hit.instrumentCode}
                          type="button"
                          className="mp-search-option"
                          onMouseDown={e => {
                            e.preventDefault()
                            handleAddCustomEtf(hit.code, hit.name)
                          }}
                        >
                          <span className="mp-opt-code">{hit.code}</span>
                          <span className="mp-opt-name">{hit.name || 'ETF'}</span>
                          <span className="mp-opt-add">加入看板</span>
                        </button>
                      ))
                    )}
                  </div>
                )}
              </div>
            </div>

            {/* 倾向筛选胶囊 + 板块分类标签 */}
            <div className="mp-filter-bar">
              <div className="mp-signal-filters" role="group" aria-label="按消息面倾向筛选">
                <button
                  type="button"
                  className={`mp-sig-chip ${signalFilter === 'ALL' ? 'active' : ''}`}
                  onClick={() => setSignalFilter('ALL')}
                >
                  全部 ({snapshot.signalSummary.totalCount})
                </button>
                <button
                  type="button"
                  className={`mp-sig-chip chip-bullish ${signalFilter === 'BULLISH' ? 'active' : ''}`}
                  onClick={() => setSignalFilter('BULLISH')}
                >
                  ▲ 利好 ({snapshot.signalSummary.bullishCount})
                </button>
                <button
                  type="button"
                  className={`mp-sig-chip chip-wait ${signalFilter === 'WAIT' ? 'active' : ''}`}
                  onClick={() => setSignalFilter('WAIT')}
                >
                  ◆ 震荡等待 ({snapshot.signalSummary.waitCount})
                </button>
                <button
                  type="button"
                  className={`mp-sig-chip chip-bearish ${signalFilter === 'BEARISH' ? 'active' : ''}`}
                  onClick={() => setSignalFilter('BEARISH')}
                >
                  ▼ 利空 ({snapshot.signalSummary.bearishCount})
                </button>
                <button
                  type="button"
                  className={`mp-sig-chip chip-resonance ${signalFilter === 'LOW_VALUATION' ? 'active' : ''}`}
                  onClick={() => setSignalFilter('LOW_VALUATION')}
                  title="仅含具备历史 PE 分位且处于估值低估区的 ETF，不混入无 PE 的单纯价格低位标的"
                >
                  💎 PE 低估区 ({peLowCount})
                </button>
                <button
                  type="button"
                  className={`mp-sig-chip chip-price-low ${signalFilter === 'LOW_PRICE_ONLY' ? 'active' : ''}`}
                  onClick={() => setSignalFilter('LOW_PRICE_ONLY')}
                  title="暂无 PE 估值、仅近 1 年价格分位处于低位的 ETF（价格下跌不等同于估值便宜）"
                >
                  📍 价格低位·缺PE ({priceOnlyLowCount})
                </button>
              </div>

              <div className="mp-category-tabs" role="tablist" aria-label="按板块筛选 ETF">
                {CATEGORY_TABS.map(tab => (
                  <button
                    key={tab.key}
                    type="button"
                    role="tab"
                    aria-selected={categoryFilter === tab.key}
                    className={`mp-cat-tab ${categoryFilter === tab.key ? 'active' : ''}`}
                    onClick={() => setCategoryFilter(tab.key)}
                  >
                    {tab.label}
                    {tab.key === 'PORTFOLIO' && portfolioMatchedCount > 0 ? ` (${portfolioMatchedCount})` : ''}
                    {tab.key === 'CUSTOM' && customCodes.length > 0 ? ` (${customCodes.length})` : ''}
                  </button>
                ))}
              </div>
            </div>

            {overflowCustomCodes.length > 0 && (
              <div className="mp-banner mp-banner-warn" role="status">
                <span>
                  ⚠️ 非默认池 ETF 超过 {maxCustomLimit} 只上限，已优先保留云端实盘持仓与高优自选；以下{' '}
                  {overflowCustomCodes.length} 只暂未进入本页消息面研判：
                  <strong>{overflowCustomCodes.join('、')}</strong>
                </span>
              </div>
            )}

            {/* ETF 卡片网格 */}
            {filteredEtfs.length === 0 ? (
              <div className="market-watch-empty">
                {categoryFilter === 'PORTFOLIO'
                  ? '尚未在「代码查询」配置组合计划或录入持仓，点击上方「管理组合仓位 →」即可设置。'
                  : categoryFilter === 'CUSTOM' && customCodes.length === 0
                    ? '尚未添加自选 ETF，可在右上方输入框搜索代码或名称（如 512660 / 军工 / 游戏）一键添加。'
                    : '当前筛选条件下暂无匹配的 ETF 标的。'}
              </div>
            ) : (
              <div className="mp-etf-grid">
                {filteredEtfs.map((card: EtfPulseCard) => {
                  const sig = signalMeta(card.signal)
                  const pCls = trendClass(card.pctChange)
                  const pHint = portfolioHintsByCode[card.code]
                  const pr = card.premiumRisk
                  const showPremiumPill =
                    pr &&
                    (card.qdii ||
                      pr.level === 'DANGER' ||
                      pr.level === 'WARN' ||
                      pr.level === 'DISCOUNT' ||
                      (pr.premiumRatePct !== null && Math.abs(pr.premiumRatePct) >= 0.8))
                  const trackOpen = Boolean(expandedTracks[card.code])

                  return (
                    <article key={card.code} className={`mp-etf-card ${sig.cls}`}>
                      <header className="mp-etf-card-top">
                        <div className="mp-etf-identity">
                          <div className="mp-etf-title-line">
                            <h4>{card.name}</h4>
                            <span className="mp-etf-code">{card.code}</span>
                            <span className="mp-etf-cat">{card.categoryLabel}</span>
                            {card.qdii && <span className="mp-etf-qdii">跨境QDII</span>}
                            {pHint?.holding && <span className="mp-etf-held-tag">我的持仓</span>}
                          </div>
                          <div className="mp-etf-quote-line">
                            <span className={`mp-etf-price ${pCls}`}>{plainNum(card.price, 3)}</span>
                            <span className={`mp-etf-pct ${pCls}`}>{signedNum(card.pctChange, 2, '%')}</span>
                            {card.amountYi !== null && (
                              <span className="mp-etf-meta">成交 {plainNum(card.amountYi, 2, '亿')}</span>
                            )}
                            {card.scaleYi !== null && card.scaleYi > 0 && (
                              <span className="mp-etf-meta">规模 {plainNum(card.scaleYi, 1, '亿')}</span>
                            )}
                          </div>
                        </div>

                        <div className="mp-etf-top-right">
                          <button
                            type="button"
                            className="mp-etf-kline-btn"
                            onClick={() => {
                              const costMap = new Map<string, number>()
                              for (const ch of cloudHoldings) {
                                if (ch.avgCost != null && ch.avgCost > 0) costMap.set(ch.rawCode, ch.avgCost)
                              }
                              setTerminalSession({
                                code: card.code,
                                title: '市场观察 ETF',
                                items: filteredEtfs.map(item => ({
                                  code: item.code,
                                  name: item.name,
                                  subtitle: `${item.code} · ${item.categoryLabel}`,
                                  assetType: 'ETF',
                                  price: item.price,
                                  pctChange: item.pctChange,
                                  priceScale: 3,
                                  costPrice: costMap.get(item.code) ?? null,
                                  badge: costMap.has(item.code) ? '持' : undefined,
                                })),
                              })
                            }}
                            title={`打开 ${card.name} 专业 K 线终端，并在左侧切换当前列表全部 ETF`}
                          >
                            看K线
                          </button>
                          <div className={`mp-signal-badge ${sig.cls}`}>
                            <span>{sig.icon}</span>
                            <span>{card.signalLabel}</span>
                          </div>
                          {card.custom && (
                            <button
                              type="button"
                              className="mp-remove-custom"
                              onClick={() => handleRemoveCustomEtf(card.code, card.name)}
                              title="从我的自选移除"
                            >
                              移除
                            </button>
                          )}
                        </div>
                      </header>

                      {/* 四象限估值/价格位置共振 + 实时 IOPV 溢价率风控灯 + 当日量价成色校验 */}
                      <div className="mp-factor-ribbon">
                        {card.quadrant && (
                          <span
                            className={`mp-quad-pill ${
                              isPriceBasisQuadrant(card)
                                ? 'quad-price-only'
                                : quadrantClass(card.quadrant.quadrantCode)
                            }`}
                            title={card.quadrant.actionHint}
                          >
                            {isPriceBasisQuadrant(card) ? '📍 ' : '❖ '}
                            {card.quadrant.quadrantLabel}
                            {card.quadrant.pePercentile !== null && !isPriceBasisQuadrant(card)
                              ? ` (PE分位 ${plainNum(card.quadrant.pePercentile, 0)}%)`
                              : card.quadrant.pricePercentile1Y !== null
                                ? ` (1年价位 ${plainNum(card.quadrant.pricePercentile1Y, 0)}% · 无PE)`
                                : ''}
                          </span>
                        )}

                        {showPremiumPill && pr && (
                          <span
                            className={`mp-prem-pill prem-${pr.level.toLowerCase()}`}
                            title={`${pr.advice}${pr.iopv !== null ? `（参考净值 IOPV: ${pr.iopv}）` : ''}`}
                          >
                            {pr.level === 'DANGER' ? '🚨 ' : pr.level === 'WARN' ? '⚠️ ' : '⚖️ '}
                            {pr.label}
                          </span>
                        )}

                        {card.tapeVerify && card.tapeVerify.verifyCode !== 'UNAVAILABLE' && (
                          <span
                            className={`mp-tape-pill ${tapeClass(card.tapeVerify.verifyCode)}`}
                            title={card.tapeVerify.detail}
                          >
                            {card.tapeVerify.verifyLabel}
                            {card.tapeVerify.volumeRatio !== null
                              ? ` · 量比 ${plainNum(card.tapeVerify.volumeRatio, 2)}`
                              : ''}
                          </span>
                        )}
                      </div>

                      {/* 我的组合持仓联动提示条 */}
                      {pHint?.inPortfolio && pHint.positionNote && (
                        <div className="mp-card-portfolio-tip">
                          <span className="mp-tip-main">🎯 {pHint.positionNote}</span>
                          {pHint.pnlPct !== null && (
                            <span className={`mp-tip-pnl ${trendClass(pHint.pnlPct)}`}>
                              持仓浮盈亏 {signedNum(pHint.pnlPct, 2, '%')}
                            </span>
                          )}
                        </div>
                      )}

                      {/* 核心研判结论与依据 */}
                      <div className="mp-etf-verdict-box">
                        <div className="mp-etf-headline">{card.headline}</div>
                        {card.catalysts.length > 0 && (
                          <div className="mp-catalyst-row">
                            {card.catalysts.map(cat => (
                              <span key={cat} className="mp-catalyst-pill">
                                #{cat}
                              </span>
                            ))}
                          </div>
                        )}
                        <p className="mp-etf-rationale">{card.rationale}</p>
                        {card.quadrant && card.quadrant.quadrantCode !== 'UNAVAILABLE' && (
                          <div className="mp-quad-hint-line">
                            {isPriceBasisQuadrant(card) ? '📍 价格位置参考（无PE估值）：' : '💡 估值共振参考：'}
                            {card.quadrant.actionHint}
                          </div>
                        )}

                        {/* 阶段三 + 阶段四前半段：三层研究证据与多日资金持续性摘要条 */}
                        {(card.qualityEvidence || card.flowPersistence) && (
                          <div className="mp-evidence-strip">
                            <div className="mp-evidence-strip-top">
                              <div className="mp-evidence-badges">
                                {card.qualityEvidence && (
                                  <span
                                    className={`mp-diag-pill diag-${card.qualityEvidence.diagnosisCode.toLowerCase()}`}
                                    title={`复用六态模型：${card.qualityEvidence.screeningStageLabel}（${card.qualityEvidence.strategyRoleLabel}）`}
                                  >
                                    {card.qualityEvidence.diagnosisLabel}
                                  </span>
                                )}
                                {card.qualityEvidence &&
                                  card.qualityEvidence.alignmentCode !== 'MIXED' && (
                                    <span
                                      className={`mp-align-pill align-${card.qualityEvidence.alignmentCode.toLowerCase()}`}
                                    >
                                      {card.qualityEvidence.alignmentLabel}
                                    </span>
                                  )}
                                {card.flowPersistence &&
                                  card.flowPersistence.persistenceCode !== 'NEUTRAL' && (
                                    <span
                                      className={`mp-flow-pill flow-${card.flowPersistence.persistenceCode.toLowerCase()}`}
                                      title={card.flowPersistence.summary}
                                    >
                                      {card.flowPersistence.persistenceLabel}
                                    </span>
                                  )}
                                {card.flowPersistence &&
                                  card.flowPersistence.leaderName &&
                                  card.flowPersistence.leaderSyncCode !== 'UNAVAILABLE' &&
                                  card.flowPersistence.leaderSyncCode !== 'NEUTRAL' && (
                                    <span
                                      className={`mp-sync-mini sync-${card.flowPersistence.leaderSyncCode.toLowerCase()}`}
                                    >
                                      {card.flowPersistence.leaderSyncLabel}
                                    </span>
                                  )}
                              </div>

                              <button
                                type="button"
                                className="mp-evidence-toggle"
                                onClick={() =>
                                  setExpandedEvidence(prev => ({
                                    ...prev,
                                    [card.code]: !prev[card.code],
                                  }))
                                }
                              >
                                {expandedEvidence[card.code] ? '收起三层证据 ▴' : '三层证据 ▾'}
                              </button>
                            </div>

                            {expandedEvidence[card.code] && (
                              <div className="mp-evidence-detail">
                                {card.qualityEvidence && (
                                  <>
                                    <div className="mp-evidence-layer">
                                      <strong>① 长期质量</strong>
                                      <span>{card.qualityEvidence.longTermSummary}</span>
                                    </div>
                                    <div className="mp-evidence-layer">
                                      <strong>② 当前估值</strong>
                                      <span>{card.qualityEvidence.valuationSummary}</span>
                                    </div>
                                    <div className="mp-evidence-layer">
                                      <strong>③ 短期催化</strong>
                                      <span>{card.qualityEvidence.catalystSummary}</span>
                                    </div>
                                  </>
                                )}
                                {card.flowPersistence && (
                                  <div className="mp-evidence-layer is-flow">
                                    <strong>资金持续性</strong>
                                    <span>
                                      {card.flowPersistence.summary}
                                      {card.flowPersistence.sectorNet10dYi != null
                                        ? `（行业10日 ${signedNum(card.flowPersistence.sectorNet10dYi, 1, '亿')}）`
                                        : ''}
                                      {card.flowPersistence.etfNetFlow10dYi != null
                                        ? `（ETF10日净申 ${signedNum(card.flowPersistence.etfNetFlow10dYi, 1, '亿')}）`
                                        : ''}
                                    </span>
                                  </div>
                                )}
                                {card.qualityEvidence && card.qualityEvidence.dataGaps.length > 0 && (
                                  <div className="mp-evidence-gaps">
                                    数据边界：{card.qualityEvidence.dataGaps.join('；')}
                                  </div>
                                )}
                              </div>
                            )}
                          </div>
                        )}
                      </div>

                      {/* 关联重要消息面列表（带 L1/L2/L3 硬核等级，点击打开新闻详情） */}
                      <div className="mp-etf-news-box">
                        <div className="mp-etf-news-header">
                          <span>重要关联消息面 ({card.news.length})</span>
                          <div className="mp-etf-card-links">
                            {card.trackRecord && (
                              <button
                                type="button"
                                className="mp-track-toggle-btn"
                                onClick={() =>
                                  setExpandedTracks(prev => ({ ...prev, [card.code]: !prev[card.code] }))
                                }
                              >
                                📊 历史T+N账本 {trackOpen ? '▴' : '▾'}
                              </button>
                            )}
                            <button
                              type="button"
                              className="mp-track-toggle-btn"
                              onClick={() => {
                                const res = toggleCompareEntry(user?.id, {
                                  code: card.code,
                                  name: card.name,
                                  assetType: 'ETF',
                                })
                                if (res.limitReached) {
                                  setToastMsg('PK 对比篮最多支持 4 只标的，可前往代码查询页对比或清空')
                                } else {
                                  setToastMsg(
                                    res.added
                                      ? `已将 ${card.name} 加入 PK 对比篮（${res.list.length}/4），可在代码查询页横向对比`
                                      : `已将 ${card.name} 移出 PK 对比篮`,
                                  )
                                }
                              }}
                            >
                              {isInCompareBasket(user?.id, card.code) ? '✓ 已在PK篮' : '+ PK对比'}
                            </button>
                            <Link to={`/code-lookup?code=${card.code}`} className="mp-deep-link">
                              六维诊断 →
                            </Link>
                          </div>
                        </div>

                        {trackOpen && card.trackRecord && (
                          <div className="mp-track-panel">
                            <div className="mp-track-note">{card.trackRecord.summaryNote}</div>
                            {card.trackRecord.methodologyNote && (
                              <div className="mp-track-method">{card.trackRecord.methodologyNote}</div>
                            )}
                            {card.trackRecord.statsReliable ? (
                              <>
                                <TrackBucketRow title="历史判【利好】" stats={card.trackRecord.bullishStats} />
                                <TrackBucketRow title="历史判【利空】" stats={card.trackRecord.bearishStats} />
                              </>
                            ) : (
                              <div className="mp-track-progress-box">
                                <div className="mp-track-progress-head">
                                  <span>
                                    干净样本积累进度（自 {card.trackRecord.cleanCutoffDate || '2026-12-29'} 门禁起）
                                  </span>
                                  <strong>
                                    {card.trackRecord.cleanSettledT1Count ?? 0} /{' '}
                                    {card.trackRecord.minRequiredSamples ?? 20}
                                  </strong>
                                </div>
                                <div className="mp-track-progress-bar" aria-hidden="true">
                                  <div
                                    className="mp-track-progress-fill"
                                    style={{
                                      width: `${Math.min(
                                        100,
                                        Math.round(
                                          ((card.trackRecord.cleanSettledT1Count ?? 0) /
                                            Math.max(1, card.trackRecord.minRequiredSamples ?? 20)) *
                                            100,
                                        ),
                                      )}%`,
                                    }}
                                  />
                                </div>
                                <div className="mp-track-progress-foot">
                                  <span>
                                    有效样本达到 {card.trackRecord.minRequiredSamples ?? 20}{' '}
                                    期前暂不展示胜率结论，避免小样本或门禁前旧记录误导。
                                  </span>
                                  <div className="mp-track-foot-actions">
                                    <button
                                      type="button"
                                      className="mp-audit-btn"
                                      onClick={() => handleSelectView('signal-track')}
                                    >
                                      多周期复盘看板 →
                                    </button>
                                    <button
                                      type="button"
                                      className="mp-audit-btn"
                                      disabled={journalAuditLoading}
                                      onClick={() => void handleLoadJournalAudit()}
                                    >
                                      {journalAuditLoading ? '体检中…' : '全库只读自检'}
                                    </button>
                                  </div>
                                </div>
                                {journalAudit && (
                                  <div className="mp-track-audit-note">
                                    <div>
                                      规则版本 <code>{journalAudit.ruleVersion}</code> ·{' '}
                                      {journalAudit.auditSummary}
                                    </div>
                                  </div>
                                )}
                              </div>
                            )}
                          </div>
                        )}

                        {card.news.length === 0 ? (
                          <div className="mp-etf-no-news">
                            今日暂无该细分方向突发快讯，走势主要由市场整体流动性与估值位置主导。
                          </div>
                        ) : (
                          <ul className="mp-etf-news-list">
                            {card.news.map(item => (
                              <li key={item.id}>
                                <button
                                  type="button"
                                  className="mp-news-row-btn"
                                  onClick={() =>
                                    setSelectedNews({
                                      item,
                                      etfContext: card,
                                    })
                                  }
                                >
                                  <div className="mp-news-row-main">
                                    <span className={`mp-tier-badge ${tierClass(item.tier)}`}>
                                      {item.tier || 'L3'}
                                    </span>
                                    <span className={`mp-pol-tag ${polarityClass(item.polarity)}`}>
                                      {item.polarityLabel}
                                    </span>
                                    <span className="mp-news-row-title">{item.title}</span>
                                  </div>
                                  <div className="mp-news-row-meta">
                                    <span>
                                      {item.source}
                                      {item.publishedAt ? ` · ${item.publishedAt.slice(5)}` : ''}
                                    </span>
                                    <span className="mp-news-detail-cue">详情 ›</span>
                                  </div>
                                </button>
                              </li>
                            ))}
                          </ul>
                        )}
                      </div>
                    </article>
                  )
                })}
              </div>
            )}
          </section>

          {/* ================= 底部切换区：7x24 实时重要快讯流 & 每日归档日报 ================= */}
          <section className="mp-bottom-panel">
            <div className="mp-bottom-tabs" role="tablist">
              <button
                type="button"
                role="tab"
                aria-selected={activeBottomTab === 'LIVE_FEED'}
                className={`mp-bottom-tab ${activeBottomTab === 'LIVE_FEED' ? 'active' : ''}`}
                onClick={() => setActiveBottomTab('LIVE_FEED')}
              >
                ⚡ 7×24 实时重要财经快讯 ({snapshot.liveFeed.length})
              </button>
              <button
                type="button"
                role="tab"
                aria-selected={activeBottomTab === 'DAILY_REPORTS'}
                className={`mp-bottom-tab ${activeBottomTab === 'DAILY_REPORTS' ? 'active' : ''}`}
                onClick={() => setActiveBottomTab('DAILY_REPORTS')}
              >
                📑 每日归档日报（消息面日报 & ETF 估值日报）
              </button>
            </div>

            {activeBottomTab === 'LIVE_FEED' ? (
              <div className="mp-livefeed-list">
                {snapshot.liveFeed.length === 0 ? (
                  <div className="market-watch-empty">暂未抓取到最新实时快讯</div>
                ) : (
                  snapshot.liveFeed.map(item => (
                    <div
                      key={item.id}
                      className="mp-feed-item"
                      role="button"
                      tabIndex={0}
                      onClick={() => setSelectedNews({ item })}
                      onKeyDown={e => {
                        if (e.key === 'Enter' || e.key === ' ') {
                          e.preventDefault()
                          setSelectedNews({ item })
                        }
                      }}
                    >
                      <div className="mp-feed-time-col">
                        <span className="mp-feed-clock">
                          {item.publishedAt ? item.publishedAt.slice(11, 16) : '--:--'}
                        </span>
                        <span className="mp-feed-day">
                          {item.publishedAt ? item.publishedAt.slice(5, 10) : ''}
                        </span>
                      </div>
                      <div className="mp-feed-body-col">
                        <div className="mp-feed-head">
                          <span className={`mp-tier-badge ${tierClass(item.tier)}`}>{item.tierLabel}</span>
                          <span className={`mp-pol-tag ${polarityClass(item.polarity)}`}>{item.polarityLabel}</span>
                          {item.tags.slice(0, 3).map(t => (
                            <span key={t} className="mp-feed-tag">
                              {t}
                            </span>
                          ))}
                          <span className="mp-feed-source">{item.source}</span>
                        </div>
                        <h4 className="mp-feed-title">{item.title}</h4>
                        <p className="mp-feed-snippet">{item.content}</p>
                      </div>
                    </div>
                  ))
                )}
              </div>
            ) : (
              <div className="market-watch-grid">
                {ARCHIVE_CARDS.map(card => (
                  <LatestWatchCard key={card.edition} config={card} refreshTrigger={archiveTick} />
                ))}
              </div>
            )}
          </section>

          {snapshot.degradations.length > 0 && (
            <div className="mp-degradation-box">
              <strong>数据源状态提示：</strong>
              <span>{snapshot.degradations.join('；')}</span>
            </div>
          )}

          <footer className="mp-disclaimer">{snapshot.disclaimer}</footer>
            </>
          ) : null}
        </>
      )}

      {/* ================= 新闻详情阅读弹窗 ================= */}
      {selectedNews && (
        <div
          className="mp-modal-scrim"
          role="dialog"
          aria-modal="true"
          aria-labelledby="mp-news-modal-title"
          onClick={() => setSelectedNews(null)}
        >
          <div className="mp-modal-card" onClick={e => e.stopPropagation()}>
            <header className="mp-modal-header">
              <div className="mp-modal-badges">
                <span className={`mp-tier-badge ${tierClass(selectedNews.item.tier)}`}>
                  {selectedNews.item.tierLabel}
                </span>
                <span className={`mp-pol-tag ${polarityClass(selectedNews.item.polarity)}`}>
                  {selectedNews.item.polarityLabel}
                </span>
                {selectedNews.item.tags.map(tag => (
                  <span key={tag} className="mp-feed-tag">
                    {tag}
                  </span>
                ))}
              </div>
              <button
                type="button"
                className="mp-modal-close"
                onClick={() => setSelectedNews(null)}
                aria-label="关闭新闻详情"
              >
                ✕
              </button>
            </header>

            <h3 id="mp-news-modal-title" className="mp-modal-title">
              {selectedNews.item.title}
            </h3>

            <div className="mp-modal-meta">
              <span>来源：{selectedNews.item.source}</span>
              {selectedNews.item.publishedAt && <span>发布时间：{selectedNews.item.publishedAt}</span>}
            </div>

            {selectedNews.etfContext && (
              <div className={`mp-modal-etf-context ${signalMeta(selectedNews.etfContext.signal).cls}`}>
                <div className="mp-modal-etf-head">
                  <strong>
                    关联标的：{selectedNews.etfContext.name}（{selectedNews.etfContext.code}）
                  </strong>
                  <div className="mp-modal-etf-badges">
                    {selectedNews.etfContext.quadrant && (
                      <span className={`mp-quad-pill ${quadrantClass(selectedNews.etfContext.quadrant.quadrantCode)}`}>
                        {selectedNews.etfContext.quadrant.quadrantLabel}
                      </span>
                    )}
                    <span className={`mp-signal-badge ${signalMeta(selectedNews.etfContext.signal).cls}`}>
                      {selectedNews.etfContext.signalLabel}
                    </span>
                  </div>
                </div>
                <p>{selectedNews.etfContext.rationale}</p>
              </div>
            )}

            <div className="mp-modal-impact">
              <strong>消息面线索：</strong>
              <span>{selectedNews.item.impactNote}</span>
            </div>

            <div className="mp-modal-content">
              {selectedNews.item.content.split('\n').map((para, idx) =>
                para.trim() ? <p key={idx}>{para.trim()}</p> : null,
              )}
            </div>

            <footer className="mp-modal-footer">
              <span className="mp-modal-disclaimer">以上内容抓取自公开财经资讯，仅供核实参考，不构成投资建议。</span>
              <div className="mp-modal-actions">
                {(() => {
                  const safeUrl = safeHttpUrl(selectedNews.item.url)
                  return safeUrl ? (
                    <a
                      href={safeUrl}
                      target="_blank"
                      rel="noopener noreferrer"
                      className="mp-btn mp-btn-primary"
                    >
                      查看媒体原文 ↗
                    </a>
                  ) : null
                })()}
                <button type="button" className="mp-btn mp-btn-secondary" onClick={() => setSelectedNews(null)}>
                  关闭
                </button>
              </div>
            </footer>
          </div>
        </div>
      )}

      <MarketWatchPushSettingsModal
        open={pushModalOpen}
        settings={pushSettings}
        loading={pushSettingsLoading}
        isAdmin={isAdmin}
        onUpdated={next => setPushSettings(next)}
        onNotify={msg => setToastMsg(msg)}
        onClose={() => setPushModalOpen(false)}
      />

      {/* ================= 只读参考日报预览弹窗（盘中与休市日安全预览，绝不落库） ================= */}
      {previewModal && (
        <div
          className="mp-modal-scrim"
          role="dialog"
          aria-modal="true"
          aria-labelledby="mp-preview-modal-title"
          onClick={() => setPreviewModal(null)}
        >
          <div className="mp-modal-card mp-preview-modal-card" onClick={e => e.stopPropagation()}>
            <header className="mp-modal-header">
              <div className="mp-modal-badges">
                <span className="mp-mode-pill is-rule">👁 只读参考预览（未入库）</span>
                <span className="mp-feed-tag">
                  {previewModal.reportDate} · {previewModal.marketStatusLabel}
                </span>
              </div>
              <button
                type="button"
                className="mp-modal-close"
                onClick={() => setPreviewModal(null)}
                aria-label="关闭参考日报预览"
              >
                ✕
              </button>
            </header>

            <h3 id="mp-preview-modal-title" className="mp-modal-title">
              {previewModal.title}
            </h3>

            {previewModal.archiveBlockReason && (
              <div className="mp-banner mp-banner-warn" role="status">
                <span>ℹ️ {previewModal.archiveBlockReason}</span>
              </div>
            )}

            <div className="mp-preview-md-body">
              <MarketMarkdown>{previewModal.markdown}</MarketMarkdown>
            </div>

            <footer className="mp-modal-footer">
              <span className="mp-modal-disclaimer">
                本预览仅作即时浏览参考，不会写入正式日报或修改历史回测账本。
              </span>
              <div className="mp-modal-actions">
                {previewModal.canFinalizeArchive && (
                  <button
                    type="button"
                    className="mp-btn mp-btn-primary"
                    disabled={archiving}
                    onClick={() => {
                      setPreviewModal(null)
                      void handleArchiveReport()
                    }}
                  >
                    📥 确认正式收盘归档
                  </button>
                )}
                <button
                  type="button"
                  className="mp-btn mp-btn-secondary"
                  onClick={() => setPreviewModal(null)}
                >
                  关闭
                </button>
              </div>
            </footer>
          </div>
        </div>
      )}

      {/* 统一专业 K 线终端弹窗：支持 A 股 6 大指数、12 项全球风向、行业代表股与 ETF 同组联切（ADR-039 / ADR-040） */}
      <MarketKlineTerminal
        mode="modal"
        open={terminalSession !== null}
        activeCode={terminalSession?.code ?? null}
        items={terminalSession?.items ?? []}
        sidebarTitle={terminalSession?.title ?? '行情列表'}
        sidebarPlaceholder="过滤当前列表或输 6 位股票/ETF代码"
        enableRemoteSearch={true}
        showGlobalSync={Boolean(terminalSession?.showGlobalSync)}
        isAdmin={isAdmin}
        focusedCodes={cloudWatchlistCodesSet}
        onStrikeSaved={updated => {
          setCloudWatchlist(updated)
          void refreshPersonalData()
        }}
        onSelectCode={(code, extraItem) => {
          setTerminalSession(prev => {
            if (!prev) return prev
            let nextItems = prev.items
            if (extraItem && !prev.items.some(i => i.code.toUpperCase() === code.toUpperCase() && i.assetType === extraItem.assetType)) {
              nextItems = [extraItem, ...prev.items]
            }
            return { ...prev, code, items: nextItems }
          })
        }}
        onClose={() => setTerminalSession(null)}
      />
    </div>
  )
}
