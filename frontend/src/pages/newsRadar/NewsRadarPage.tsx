import { useCallback, useEffect, useMemo, useRef, useState } from 'react'
import { Link, useSearchParams } from 'react-router-dom'
import ReactMarkdown from 'react-markdown'
import {
  addNewsKeywordWatch,
  deleteNewsKeywordWatch,
  fetchMacroCalendar,
  fetchNewsKeywordWatches,
  fetchNewsRadarAiSummary,
  fetchNewsRadarCatalog,
  fetchNewsRadarFeed,
  fetchNewsTrackStats,
  searchNewsRadarStocks,
  triggerNewsAiRefine,
  triggerNewsRadarCrawl,
  triggerNewsTrackBackfill,
  type AiSummaryResponse,
  type CatalogResponse,
  type DateRangePreset,
  type ImpactTarget,
  type KeywordWatchView,
  type MacroCalendarResponse,
  type NewsItemView,
  type NewsRadarFeedResponse,
  type TargetCatalogItem,
  type TrackStatsResponse,
} from '../../api/newsRadar'
import { safeHttpUrl } from '../../utils/safeUrl'
import TaskStatusBanner from '../../components/TaskStatusBanner'
import HistoryDatePicker from '../../components/HistoryDatePicker'
import { runBackgroundTask, useBackgroundTask } from '../../utils/backgroundTasks'
import OccurredCalendarModal from './OccurredCalendarModal'
import './NewsRadarPage.css'

const NEWS_RADAR_CRAWL_TASK = 'news-radar:crawl'
const NEWS_RADAR_AI_SUMMARY_TASK = 'news-radar:ai-summary'
const NEWS_RADAR_AI_REFINE_TASK = 'news-radar:ai-refine'
const NEWS_RADAR_BACKFILL_TASK = 'news-radar:backfill'

const RANGE_OPTIONS: { key: DateRangePreset; label: string }[] = [
  { key: 'today', label: '今天' },
  { key: '3d', label: '近 3 天' },
  { key: '7d', label: '近 7 天' },
  { key: 'all', label: '全部已存' },
]

const POLARITY_OPTIONS: { key: string; label: string }[] = [
  { key: 'ALL', label: '全部方向' },
  { key: 'BULLISH', label: '只看利好' },
  { key: 'BEARISH', label: '只看利空' },
  { key: 'MIXED', label: '多空交织' },
]

const TIER_OPTIONS: { key: string; label: string }[] = [
  { key: 'ALL', label: '全部级别' },
  { key: 'L1_L2', label: 'L1 + L2 重磅' },
  { key: 'L1', label: '仅 L1 政策' },
]

const GROUP_TABS: { key: string; label: string }[] = [
  { key: 'popular', label: '热门高频' },
  { key: 'broad', label: '核心宽基' },
  { key: 'tech', label: '科技成长' },
  { key: 'consumer', label: '消费医药农业' },
  { key: 'finance', label: '金融地产' },
  { key: 'dividend_cyc', label: '红利周期军工' },
  { key: 'overseas_gold', label: '黄金与海外' },
]

const POPULAR_CODES = new Set([
  '510300', '159915', '588000', '512480', '562500', '515070', '518880',
  '513180', '513050', '513100', '512890', '512000', '159672',
  '159847', '512200', '159865', '159206',
])

const WEEKDAYS = ['周日', '周一', '周二', '周三', '周四', '周五', '周六']

function formatDateHeading(dateStr: string): string {
  const parts = dateStr.split('-').map(Number)
  if (parts.length !== 3) return dateStr
  const d = new Date(parts[0], parts[1] - 1, parts[2])
  const wd = WEEKDAYS[d.getDay()] || ''
  return `${dateStr} ${wd}`
}

function shortTime(publishedAt: string): string {
  if (!publishedAt) return '--:--'
  const idx = publishedAt.indexOf(' ')
  return idx >= 0 ? publishedAt.slice(idx + 1, idx + 6) : publishedAt
}

function polaritySymbol(polarity: string): string {
  if (polarity === 'BULLISH') return '▲'
  if (polarity === 'BEARISH') return '▼'
  if (polarity === 'MIXED') return '⇅'
  return '●'
}

function fmtSignedPct(v: number): string {
  return `${v >= 0 ? '+' : ''}${v.toFixed(2)}%`
}

function prioritizeImpacts(impacts: ImpactTarget[], selectedCodes: string[]): ImpactTarget[] {
  if (!selectedCodes.length || impacts.length <= 1) return impacts
  const set = new Set(selectedCodes)
  return [...impacts].sort((a, b) => {
    const ah = set.has(a.code) ? 0 : 1
    const bh = set.has(b.code) ? 0 : 1
    if (ah !== bh) return ah - bh
    return b.relevanceScore - a.relevanceScore
  })
}

export default function NewsRadarPage() {
  const [searchParams] = useSearchParams()
  const initialTarget = searchParams.get('target')?.trim() || ''

  const [catalog, setCatalog] = useState<CatalogResponse | null>(null)
  const [calendar, setCalendar] = useState<MacroCalendarResponse | null>(null)
  const [calendarExpanded, setCalendarExpanded] = useState<boolean>(true)
  const [calendarShowAll, setCalendarShowAll] = useState<boolean>(false)
  const [occurredModalOpen, setOccurredModalOpen] = useState<boolean>(false)
  const [trackStats, setTrackStats] = useState<TrackStatsResponse | null>(null)
  const [trackStatsOpen, setTrackStatsOpen] = useState<boolean>(false)
  const [feed, setFeed] = useState<NewsRadarFeedResponse | null>(null)
  const [timelineItems, setTimelineItems] = useState<NewsItemView[]>([])

  // 筛选状态
  const [range, setRange] = useState<DateRangePreset>(initialTarget ? '7d' : '3d')
  const [exactDate, setExactDate] = useState<string>('')
  const [selectedTargets, setSelectedTargets] = useState<string[]>(initialTarget ? [initialTarget] : [])
  const [onlyHoldings, setOnlyHoldings] = useState<boolean>(false)
  const [includeWatchlist, setIncludeWatchlist] = useState<boolean>(false)
  const [keywordWatches, setKeywordWatches] = useState<KeywordWatchView[]>([])
  const [newWatchKw, setNewWatchKw] = useState<string>('')
  const [savingKwWatch, setSavingKwWatch] = useState<boolean>(false)
  const [polarity, setPolarity] = useState<string>('ALL')
  const [tier, setTier] = useState<string>('ALL')
  const [source, setSource] = useState<string>('ALL')
  const [effectiveOnly, setEffectiveOnly] = useState<boolean>(false)
  const [highValueOnly, setHighValueOnly] = useState<boolean>(true)
  const [keywordInput, setKeywordInput] = useState<string>('')
  const [appliedKeyword, setAppliedKeyword] = useState<string>('')
  const [targetSearch, setTargetSearch] = useState<string>('')
  const [activeGroupTab, setActiveGroupTab] = useState<string>('popular')
  const [advancedFilterOpen, setAdvancedFilterOpen] = useState<boolean>(Boolean(initialTarget))
  const [stockResults, setStockResults] = useState<TargetCatalogItem[]>([])
  const [searchingStocks, setSearchingStocks] = useState<boolean>(false)
  const [extraTargetNames, setExtraTargetNames] = useState<Record<string, string>>({})

  // 交互状态（耗时动作托管到全局后台任务，切页不中断）
  const crawlTask = useBackgroundTask<string>(NEWS_RADAR_CRAWL_TASK)
  const aiSummaryTask = useBackgroundTask<AiSummaryResponse>(NEWS_RADAR_AI_SUMMARY_TASK)
  const aiRefineTask = useBackgroundTask<string>(NEWS_RADAR_AI_REFINE_TASK)
  const backfillTask = useBackgroundTask<string>(NEWS_RADAR_BACKFILL_TASK)

  const [loading, setLoading] = useState<boolean>(true)
  const [loadingMore, setLoadingMore] = useState<boolean>(false)
  const [autoRefresh, setAutoRefresh] = useState<boolean>(true)
  const [notice, setNotice] = useState<string>('')
  const [errorMsg, setErrorMsg] = useState<string>('')

  const crawling = crawlTask?.status === 'running'
  const refining = aiRefineTask?.status === 'running'
  const backfilling = backfillTask?.status === 'running'
  const aiLoading = aiSummaryTask?.status === 'running'

  // AI 聚焦总结 & 详情弹窗
  const [aiSummary, setAiSummary] = useState<AiSummaryResponse | null>(
    () => (aiSummaryTask?.status === 'success' ? (aiSummaryTask.data ?? null) : null),
  )
  const [activeDetail, setActiveDetail] = useState<NewsItemView | null>(null)

  const pageSize = 40
  const reqIdRef = useRef(0)
  const lastCrawlRunId = useRef<number>(crawlTask?.status === 'success' ? crawlTask.runId : 0)
  const lastRefineRunId = useRef<number>(aiRefineTask?.status === 'success' ? aiRefineTask.runId : 0)
  const lastBackfillRunId = useRef<number>(backfillTask?.status === 'success' ? backfillTask.runId : 0)

  const loadCatalog = useCallback(async () => {
    try {
      const c = await fetchNewsRadarCatalog()
      setCatalog(c)
    } catch {
      // 容错：主列表会继续加载
    }
  }, [])

  const loadFeed = useCallback(
    async (opts?: { silent?: boolean; appendOffset?: number }) => {
      const reqId = ++reqIdRef.current
      const isAppend = (opts?.appendOffset ?? 0) > 0
      if (!opts?.silent && !isAppend) setLoading(true)
      if (isAppend) setLoadingMore(true)
      setErrorMsg('')
      try {
        const res = await fetchNewsRadarFeed({
          date: exactDate || undefined,
          range: exactDate ? undefined : range,
          targets: selectedTargets,
          onlyHoldings,
          includeWatchlist: onlyHoldings && includeWatchlist,
          polarity,
          tier,
          source,
          effectiveOnly,
          highValueOnly,
          keyword: appliedKeyword || undefined,
          limit: pageSize,
          offset: opts?.appendOffset ?? 0,
        })
        if (reqId !== reqIdRef.current) return
        setFeed(res)
        if (isAppend) {
          setTimelineItems((prev) => {
            const seen = new Set(prev.map((x) => x.fingerprint))
            const next = [...prev]
            for (const item of res.timeline) {
              if (!seen.has(item.fingerprint)) next.push(item)
            }
            return next
          })
        } else if (opts?.silent) {
          // 静默轮询刷新时保留用户已展开的历史分页，仅将最新快讯合入顶部并更新对应指纹内容
          setTimelineItems((prev) => {
            if (prev.length <= pageSize) return res.timeline
            const incomingMap = new Map(res.timeline.map((x) => [x.fingerprint, x]))
            const mergedTop = [...res.timeline]
            for (const oldItem of prev) {
              if (!incomingMap.has(oldItem.fingerprint)) {
                mergedTop.push(oldItem)
              }
            }
            return mergedTop
          })
        } else {
          setTimelineItems(res.timeline)
        }
      } catch (err) {
        if (reqId !== reqIdRef.current) return
        setErrorMsg(err instanceof Error ? err.message : '加载实时资讯失败')
      } finally {
        if (reqId === reqIdRef.current) {
          setLoading(false)
          setLoadingMore(false)
        }
      }
    },
    [exactDate, range, selectedTargets, onlyHoldings, includeWatchlist, polarity, tier, source, effectiveOnly, highValueOnly, appliedKeyword],
  )

  const loadCalendar = useCallback(async () => {
    try {
      const cal = await fetchMacroCalendar(7)
      setCalendar(cal)
    } catch {
      // 容错：主列表会继续加载
    }
  }, [])

  useEffect(() => {
    loadCatalog()
    loadCalendar()
    fetchNewsTrackStats(30).then(setTrackStats).catch(() => {})
    fetchNewsKeywordWatches().then(setKeywordWatches).catch(() => {})
  }, [loadCatalog, loadCalendar])

  async function handleAddKwWatch(e: React.FormEvent) {
    e.preventDefault()
    const kw = newWatchKw.trim()
    if (kw.length < 2) return
    setSavingKwWatch(true)
    setErrorMsg('')
    try {
      const list = await addNewsKeywordWatch(kw)
      setKeywordWatches(list)
      setNewWatchKw('')
      setNotice(`已添加自定义主题监控词「${kw}」`)
    } catch (err) {
      setErrorMsg(err instanceof Error ? err.message : '添加自定义监控词失败')
    } finally {
      setSavingKwWatch(false)
    }
  }

  async function handleRemoveKwWatch(id: number) {
    try {
      const list = await deleteNewsKeywordWatch(id)
      setKeywordWatches(list)
    } catch (err) {
      setErrorMsg(err instanceof Error ? err.message : '移除自定义监控词失败')
    }
  }

  useEffect(() => {
    loadFeed()
  }, [loadFeed])

  // 后台任务在当前页或切页返回后完成时自动刷新对应视图与 AI 总结
  useEffect(() => {
    if (aiSummaryTask?.status === 'success' && aiSummaryTask.data) {
      setAiSummary(aiSummaryTask.data)
    }
  }, [aiSummaryTask?.status, aiSummaryTask?.runId, aiSummaryTask?.data])

  useEffect(() => {
    if (crawlTask?.status === 'success' && crawlTask.runId !== lastCrawlRunId.current) {
      lastCrawlRunId.current = crawlTask.runId
      void Promise.all([loadCatalog(), loadFeed({ silent: true })])
    }
  }, [crawlTask?.status, crawlTask?.runId, loadCatalog, loadFeed])

  useEffect(() => {
    if (aiRefineTask?.status === 'success' && aiRefineTask.runId !== lastRefineRunId.current) {
      lastRefineRunId.current = aiRefineTask.runId
      void loadFeed({ silent: true })
    }
  }, [aiRefineTask?.status, aiRefineTask?.runId, loadFeed])

  useEffect(() => {
    if (backfillTask?.status === 'success' && backfillTask.runId !== lastBackfillRunId.current) {
      lastBackfillRunId.current = backfillTask.runId
      void Promise.all([
        loadFeed({ silent: true }),
        fetchNewsTrackStats(30).then(setTrackStats).catch(() => {}),
      ])
    }
  }, [backfillTask?.status, backfillTask?.runId, loadFeed])

  // 智能自动刷新：回看历史日期时暂停轮询；交易时段每 60 秒、休市时段每 3 分钟静默刷新
  useEffect(() => {
    if (!autoRefresh) return
    const now = new Date()
    const bj = new Date(now.getTime() + (now.getTimezoneOffset() + 480) * 60_000)
    const todayStr = `${bj.getFullYear()}-${String(bj.getMonth() + 1).padStart(2, '0')}-${String(bj.getDate()).padStart(2, '0')}`
    if (exactDate && exactDate !== todayStr) return

    const isTradingWindow = () => {
      const d = new Date()
      const b = new Date(d.getTime() + (d.getTimezoneOffset() + 480) * 60_000)
      const dow = b.getDay()
      if (dow === 0 || dow === 6) return false
      const m = b.getHours() * 60 + b.getMinutes()
      return m >= 8 * 60 + 30 && m <= 16 * 60
    }
    const intervalMs = isTradingWindow() ? 60_000 : 180_000
    const timer = window.setInterval(() => {
      if (document.visibilityState === 'visible') {
        loadFeed({ silent: true })
        loadCalendar()
      }
    }, intervalMs)
    return () => window.clearInterval(timer)
  }, [autoRefresh, exactDate, loadFeed, loadCalendar])

  // Esc 关闭详情弹窗
  useEffect(() => {
    if (!activeDetail) return
    const onKey = (e: KeyboardEvent) => {
      if (e.key === 'Escape') setActiveDetail(null)
    }
    window.addEventListener('keydown', onKey)
    return () => window.removeEventListener('keydown', onKey)
  }, [activeDetail])

  // 标的目录按名称查表（合并标准 ETF 池 + 个人持仓 + 已搜索的任意 A 股个股）
  const targetNameByCode = useMemo(() => {
    const map = new Map<string, string>()
    for (const t of catalog?.targets ?? []) map.set(t.code, t.name)
    for (const h of catalog?.userHoldings ?? []) map.set(h.code, h.name)
    for (const [c, n] of Object.entries(extraTargetNames)) map.set(c, n)
    return map
  }, [catalog, extraTargetNames])

  // 全市场 A 股个股实时防抖联想（支持搜 5,000+ 本地股票与 ETF）
  useEffect(() => {
    const q = targetSearch.trim()
    if (!q) {
      setStockResults([])
      setSearchingStocks(false)
      return
    }
    let cancelled = false
    const timer = window.setTimeout(async () => {
      setSearchingStocks(true)
      try {
        const list = await searchNewsRadarStocks(q, 12)
        if (!cancelled) {
          const etfCodeSet = new Set((catalog?.targets ?? []).map((t) => t.code))
          setStockResults(list.filter((item) => !etfCodeSet.has(item.code)))
        }
      } catch {
        if (!cancelled) setStockResults([])
      } finally {
        if (!cancelled) setSearchingStocks(false)
      }
    }, 260)
    return () => {
      cancelled = true
      window.clearTimeout(timer)
    }
  }, [targetSearch, catalog])

  // 当前分组/搜索展示的可选 ETF 芯片
  const visibleCatalogTargets = useMemo<TargetCatalogItem[]>(() => {
    const all = catalog?.targets ?? []
    const q = targetSearch.trim().toLowerCase()
    if (q) {
      return all.filter(
        (t) =>
          t.code.includes(q) ||
          t.name.toLowerCase().includes(q) ||
          t.groupLabel.toLowerCase().includes(q) ||
          (t.holdingName && t.holdingName.toLowerCase().includes(q)),
      )
    }
    if (activeGroupTab === 'popular') {
      return all.filter((t) => POPULAR_CODES.has(t.code))
    }
    if (activeGroupTab === 'dividend_cyc') {
      return all.filter((t) => ['dividend', 'cyclical', 'defense', 'media'].includes(t.groupKey))
    }
    return all.filter((t) => t.groupKey === activeGroupTab)
  }, [catalog, activeGroupTab, targetSearch])

  function toggleTarget(code: string) {
    setSelectedTargets((prev) => (prev.includes(code) ? prev.filter((c) => c !== code) : [...prev, code]))
  }

  function focusSingleTarget(code: string) {
    setSelectedTargets((prev) => (prev.length === 1 && prev[0] === code ? [] : [code]))
    setOnlyHoldings(false)
  }

  function clearAllFilters() {
    setExactDate('')
    setRange('3d')
    setSelectedTargets([])
    setOnlyHoldings(false)
    setIncludeWatchlist(false)
    setPolarity('ALL')
    setTier('ALL')
    setSource('ALL')
    setEffectiveOnly(false)
    setHighValueOnly(true)
    setKeywordInput('')
    setAppliedKeyword('')
    setTargetSearch('')
    setAiSummary(null)
  }

  const hasActiveFilters =
    Boolean(exactDate) ||
    selectedTargets.length > 0 ||
    onlyHoldings ||
    polarity !== 'ALL' ||
    tier !== 'ALL' ||
    source !== 'ALL' ||
    effectiveOnly ||
    Boolean(appliedKeyword)

  async function handleManualCrawl(focusCode?: string) {
    setErrorMsg('')
    setNotice('')
    const focusName = focusCode ? targetNameByCode.get(focusCode) || focusCode : ''
    try {
      const msg = await runBackgroundTask<string>({
        key: NEWS_RADAR_CRAWL_TASK,
        title: focusCode ? `实时资讯 · 定向深挖 ${focusName}` : '实时资讯 · 多源实时爬取',
        route: '/news-radar',
        detail: focusCode
          ? `正在定向抓取 ${focusName} 专项财经资讯并入库分析`
          : '正在同步人民财讯、东财 7×24、同花顺、华尔街见闻与新浪快讯',
        executor: async () => {
          const res = await triggerNewsRadarCrawl(focusCode, !focusCode)
          return res.message
        },
        summarize: summary => summary,
      })
      setNotice(msg)
      await Promise.all([loadCatalog(), loadFeed({ silent: true })])
    } catch (err) {
      setErrorMsg(err instanceof Error ? err.message : '手动实时爬取失败')
    }
  }

  async function handleAiRefine() {
    setErrorMsg('')
    setNotice('')
    try {
      const msg = await runBackgroundTask<string>({
        key: NEWS_RADAR_AI_REFINE_TASK,
        title: '实时资讯 · AI 语义精标',
        route: '/news-radar',
        detail: '正在调用 DeepSeek 对近期 L1/L2 重磅消息做精准利好/利空精标',
        executor: async () => {
          const res = await triggerNewsAiRefine(6)
          return `${res.message}（今日剩余精标配额 ${res.remainingDailyQuota} 条）`
        },
        summarize: summary => summary,
      })
      setNotice(msg)
      await loadFeed({ silent: true })
    } catch (err) {
      setErrorMsg(err instanceof Error ? err.message : '触发 AI 语义精标失败')
    }
  }

  async function handleBackfillTracks() {
    setErrorMsg('')
    setNotice('')
    try {
      const msg = await runBackgroundTask<string>({
        key: NEWS_RADAR_BACKFILL_TASK,
        title: '实时资讯 · T+1/T+3 涨跌幅回填',
        route: '/news-radar',
        detail: '正在结合本地前复权日线核算近 14 天重磅新闻的事后兑现度',
        executor: async () => {
          const res = await triggerNewsTrackBackfill(14)
          return res.message
        },
        summarize: summary => summary,
      })
      setNotice(msg)
      await Promise.all([
        loadFeed({ silent: true }),
        fetchNewsTrackStats(30).then(setTrackStats).catch(() => {}),
      ])
    } catch (err) {
      setErrorMsg(err instanceof Error ? err.message : '事后涨跌幅回填失败')
    }
  }

  function handleSelectStockResult(item: TargetCatalogItem) {
    setExtraTargetNames((prev) => ({ ...prev, [item.code]: item.name }))
    toggleTarget(item.code)
  }

  async function handleAiSummary() {
    setErrorMsg('')
    const req = {
      date: exactDate || null,
      range: exactDate ? undefined : range,
      targets: selectedTargets,
      onlyHoldings,
      polarity,
      tier,
      keyword: appliedKeyword || null,
      highValueOnly,
    }
    try {
      const res = await runBackgroundTask<AiSummaryResponse>({
        key: NEWS_RADAR_AI_SUMMARY_TASK,
        title: '实时资讯 · AI 聚焦总结',
        route: '/news-radar',
        detail: '正在基于当前筛选条件归纳主线利好、利空与关注要点',
        executor: () => fetchNewsRadarAiSummary(req),
        summarize: data => `已完成「${data.scopeLabel}」归纳（共 ${data.analyzedCount} 条消息）`,
      })
      setAiSummary(res)
    } catch (err) {
      setErrorMsg(err instanceof Error ? err.message : '生成 AI 聚焦总结失败')
    }
  }

  function handleKeywordSubmit(e: React.FormEvent) {
    e.preventDefault()
    setAppliedKeyword(keywordInput.trim())
  }

  const stats = feed?.stats
  const bullPct = useMemo(() => {
    if (!stats) return 50
    const dirTotal = stats.bullishCount + stats.bearishCount
    if (dirTotal === 0) return 50
    return Math.round((stats.bullishCount / dirTotal) * 100)
  }, [stats])

  const singleSelectedCode = selectedTargets.length === 1 ? selectedTargets[0] : null
  const singleSelectedName = singleSelectedCode ? targetNameByCode.get(singleSelectedCode) || singleSelectedCode : null

  return (
    <div className="nr-page">
      {/* 顶部 Hero 与多源爬虫实时状态栏 */}
      <section className="nr-hero">
        <div className="nr-hero-main">
          <div className="nr-eyebrow">
            <span className="nr-live-badge">
              <span className={`nr-live-dot ${autoRefresh ? 'is-pulsing' : ''}`} />
              <span>7×24 多源实时爬取</span>
            </span>
            <span className="nr-pill">已沉淀 {stats?.totalStoredInDb ?? catalog?.totalStoredCount ?? 0} 条</span>
            {feed?.lastCrawledAt && <span className="nr-pill">最近更新 {feed.lastCrawledAt.slice(5, 16)}</span>}
            {feed?.readOnlyDemo && <span className="nr-pill nr-pill-warn">公开 Demo 只读</span>}
          </div>
          <h1 className="nr-hero-title">实时财经资讯雷达 · 利好利空一目了然</h1>
          <p className="nr-hero-desc">
            聚合人民财讯、东财 7×24 要闻、同花顺快讯、华尔街见闻与新浪财经五大权威快讯源（交易日盘中 3 分钟、夜盘 8 分钟、休市 15 分钟智能节流），入库自动滤除非投资杂讯并防海外误贴；上区聚焦最重要且目前生效要闻，下区按时间由近及远呈现。
          </p>
          <div className="nr-source-strip">
            {(feed?.sourceStatuses ?? catalog?.sourceStatuses ?? []).map((st) => (
              <span
                key={st.sourceName}
                className={`nr-source-chip ${st.healthy ? 'is-ok' : 'is-warn'}`}
                title={st.note || undefined}
              >
                <span className="nr-source-dot" />
                <span>{st.sourceName}</span>
                {st.lastFetchedCount > 0 && <em className="tabular-nums">+{st.lastFetchedCount}</em>}
              </span>
            ))}
          </div>
        </div>

        <div className="nr-hero-actions">
          <label className="nr-switch-pill" title="每 60 秒自动静默拉取最新入库资讯">
            <input
              type="checkbox"
              checked={autoRefresh}
              onChange={(e) => setAutoRefresh(e.target.checked)}
            />
            <span>60s 自动刷新</span>
          </label>
          <button
            type="button"
            className="nr-btn"
            onClick={handleBackfillTracks}
            disabled={backfilling || loading || Boolean(feed?.readOnlyDemo)}
            title="利用本地同源前复权日线，自动回填近 14 天 L1/L2 重磅新闻发布后的 T+1 / T+3 真实涨跌幅"
          >
            {backfilling ? '回填验证中…' : '回填 T+N 兑现度'}
          </button>
          <button
            type="button"
            className="nr-btn"
            onClick={handleAiRefine}
            disabled={refining || loading || Boolean(feed?.readOnlyDemo)}
            title="调用 DeepSeek 对近期 L1/标红重磅新闻做精准利好/利空语义精标"
          >
            {refining ? 'DeepSeek 精标中…' : '✦ AI 精标重磅'}
          </button>
          <button
            type="button"
            className="nr-btn"
            onClick={handleAiSummary}
            disabled={aiLoading || loading}
          >
            {aiLoading ? 'AI 归纳中…' : 'AI 聚焦总结'}
          </button>
          {singleSelectedCode && !feed?.readOnlyDemo && (
            <button
              type="button"
              className="nr-btn nr-btn-teal"
              onClick={() => handleManualCrawl(singleSelectedCode)}
              disabled={crawling}
              title={`针对 ${singleSelectedName} 定向补充东财专项深度资讯`}
            >
              {crawling ? '深挖中…' : `定向深挖 ${singleSelectedName}`}
            </button>
          )}
          <button
            type="button"
            className="nr-btn nr-btn-primary"
            onClick={() => handleManualCrawl()}
            disabled={crawling || Boolean(feed?.readOnlyDemo)}
          >
            {crawling ? '正在实时爬取…' : '立即实时爬取'}
          </button>
        </div>
      </section>

      <TaskStatusBanner tasks={[crawlTask, aiSummaryTask, aiRefineTask, backfillTask]} showSuccess={true} showError={false} />

      {notice && (
        <div className="nr-banner nr-banner-ok" role="status">
          <span>{notice}</span>
          <button type="button" className="nr-banner-close" onClick={() => setNotice('')}>
            关闭
          </button>
        </div>
      )}
      {errorMsg && (
        <div className="nr-banner nr-banner-err" role="alert">
          <span>{errorMsg}</span>
          <button type="button" className="nr-banner-close" onClick={() => setErrorMsg('')}>
            关闭
          </button>
        </div>
      )}

      {/* 未来 7 天重磅财经日历（事前预警 · 仅展示未来未发生大事件 + 红框已发生重大事件监督入口） */}
      {calendar && (calendar.events.length > 0 || calendar.occurredCount > 0) && (
        <section className="nr-card nr-cal-card" aria-label="未来7天重磅财经日历">
          <div className="nr-section-head">
            <div className="nr-cal-head-left">
              <h2 className="nr-section-title">
                <span className="nr-zone-tag is-cal">事前预警</span>
                <span>未来 7 天重磅财经日历</span>
                <span className="nr-count-badge tabular-nums">{calendar.events.length} 项未来日程</span>
                {calendar.holdingHitCount > 0 && (
                  <span className="nr-hold-badge">命中您持仓 {calendar.holdingHitCount} 项</span>
                )}
                <span
                  className="nr-cal-monitor-pill"
                  title="系统自动监督日程：事件越过预定时间或公布结果后，自动移出此处并归入「已发生重大事件」，核验结果并标注股市及 ETF 利好/利空"
                >
                  <span className="nr-cal-monitor-dot" />
                  <span>事后监督中</span>
                </span>
              </h2>
            </div>
            <div className="nr-cal-head-actions">
              <button
                type="button"
                className="nr-btn nr-btn-xs nr-btn-occurred"
                onClick={() => setOccurredModalOpen(true)}
                title="查看事前预警中已经发生的重大事件结果、对股市利好/利空及具体对哪些 ETF 利好/利空"
              >
                <span>已发生重大事件</span>
                {calendar.occurredCount > 0 && (
                  <span className="nr-occ-btn-count tabular-nums">{calendar.occurredCount}</span>
                )}
              </button>
              <button
                type="button"
                className="nr-btn nr-btn-xs"
                onClick={() => setCalendarExpanded((v) => !v)}
              >
                {calendarExpanded ? '收起日历' : '展开日历'}
              </button>
            </div>
          </div>
          {calendarExpanded && (
            calendar.events.length > 0 ? (
              <>
                <div className="nr-cal-grid">
                  {(calendarShowAll ? calendar.events : calendar.events.slice(0, 8)).map((ev) => (
                    <div
                      key={ev.id}
                      className={`nr-cal-item ${ev.hitsUserHolding ? 'is-holding-hit' : ''}`}
                    >
                      <div className="nr-cal-top">
                        <span className="nr-cal-countdown">{ev.countdownLabel}</span>
                        <span className="nr-cal-country">{ev.country}</span>
                        <span className="nr-cal-stars" title={`重要度 ${ev.importance} 星`}>
                          {'★'.repeat(Math.min(4, Math.max(1, ev.importance)))}
                        </span>
                        {ev.hitsUserHolding && (
                          <span className="nr-hold-badge">
                            持仓：{ev.matchedHoldingNames.slice(0, 2).join('、')}
                          </span>
                        )}
                      </div>
                      <div className="nr-cal-title">{ev.title}</div>
                      {(ev.forecast || ev.previous) && (
                        <div className="nr-cal-nums tabular-nums">
                          {ev.previous && <span>前值 {ev.previous}{ev.unit}</span>}
                          {ev.forecast && <span>预期 {ev.forecast}{ev.unit}</span>}
                        </div>
                      )}
                      {ev.affectedCodes.length > 0 && (
                        <div className="nr-cal-etfs">
                          {ev.affectedCodes.slice(0, 3).map((code, i) => (
                            <button
                              key={code}
                              type="button"
                              className="nr-cal-etf-btn"
                              onClick={() => focusSingleTarget(code)}
                              title={`点击聚焦 ${ev.affectedNames[i] || code} 相关新闻`}
                            >
                              {ev.affectedNames[i] || code}
                            </button>
                          ))}
                        </div>
                      )}
                    </div>
                  ))}
                </div>
                {calendar.events.length > 8 && (
                  <div className="nr-cal-foot">
                    <button
                      type="button"
                      className="nr-link-btn"
                      onClick={() => setCalendarShowAll((v) => !v)}
                    >
                      {calendarShowAll
                        ? '收起至前 8 项未来日程'
                        : `展开全部 ${calendar.events.length} 项未来日程`}
                    </button>
                  </div>
                )}
              </>
            ) : (
              <div className="nr-cal-empty-inline">
                <span>未来 7 天暂未监测到新的待发生重磅日程，可点击右上角「已发生重大事件」查看近期事件结果与 ETF 利好/利空复盘。</span>
              </div>
            )
          )}
        </section>
      )}

      {/* 多维精准筛选控制台（精简主栏 1 行 + 可折叠高级筛选抽屉，把首屏空间留给快讯正文） */}
      <section className="nr-card nr-filter-panel" aria-label="多维资讯筛选">
        <div className="nr-filter-row nr-filter-row-split">
          <div className="nr-filter-group">
            <div className="nr-seg-group">
              {RANGE_OPTIONS.map((opt) => (
                <button
                  key={opt.key}
                  type="button"
                  className={`nr-chip ${!exactDate && range === opt.key ? 'active' : ''}`}
                  onClick={() => {
                    setExactDate('')
                    setRange(opt.key)
                  }}
                >
                  {opt.label}
                </button>
              ))}
            </div>
            <div className="nr-seg-group">
              {POLARITY_OPTIONS.map((opt) => (
                <button
                  key={opt.key}
                  type="button"
                  className={`nr-chip nr-chip-pol-${opt.key} ${polarity === opt.key ? 'active' : ''}`}
                  onClick={() => setPolarity(opt.key)}
                >
                  {opt.label}
                </button>
              ))}
            </div>
            <div className="nr-seg-group">
              {TIER_OPTIONS.map((opt) => (
                <button
                  key={opt.key}
                  type="button"
                  className={`nr-chip ${tier === opt.key ? 'active' : ''}`}
                  onClick={() => setTier(opt.key)}
                >
                  {opt.label}
                </button>
              ))}
            </div>
            <button
              type="button"
              className={`nr-holding-toggle ${onlyHoldings ? 'active' : ''}`}
              onClick={() => setOnlyHoldings((v) => !v)}
            >
              仅看我持仓相关
              {catalog && catalog.userHoldings.length > 0 && (
                <span className="tabular-nums">（{catalog.userHoldings.length}）</span>
              )}
            </button>
          </div>

          <div className="nr-filter-group">
            <form className="nr-search-form" onSubmit={handleKeywordSubmit}>
              <input
                type="text"
                className="nr-search-input"
                placeholder="搜关键词（降准 / 英伟达 / 猪价）…"
                value={keywordInput}
                onChange={(e) => {
                  setKeywordInput(e.target.value)
                  if (!e.target.value.trim()) setAppliedKeyword('')
                }}
              />
              <button type="submit" className="nr-btn nr-btn-sm">
                搜索
              </button>
            </form>
            {(() => {
              const advCount =
                (exactDate ? 1 : 0) +
                (source !== 'ALL' ? 1 : 0) +
                selectedTargets.length +
                (onlyHoldings && includeWatchlist ? 1 : 0)
              return (
                <button
                  type="button"
                  className={`nr-chip ${advancedFilterOpen || advCount > 0 ? 'active' : ''}`}
                  onClick={() => setAdvancedFilterOpen((v) => !v)}
                  aria-expanded={advancedFilterOpen}
                >
                  {advancedFilterOpen ? '收起高级筛选 ▲' : '高级筛选（日期/来源/标的/监控词）▼'}
                  {advCount > 0 && <em className="nr-adv-count">{advCount}</em>}
                </button>
              )
            })()}
          </div>
        </div>

        {/* 可折叠高级筛选抽屉 */}
        {advancedFilterOpen && (
          <div className="nr-adv-drawer">
            <div className="nr-filter-row nr-filter-row-split">
              <div className="nr-filter-group">
                <div className="nr-date-picker-wrap">
                  <HistoryDatePicker
                    label="指定某天："
                    size="sm"
                    align="left"
                    value={exactDate}
                    onChange={setExactDate}
                    availableDates={(catalog?.availableDates ?? []).map(d => ({
                      date: d,
                      summary: '有入库资讯记录',
                    }))}
                    emptyLabel="全部日期"
                    liveOptionLabel="清除指定日"
                    ariaLabel="指定某一天资讯日期"
                  />
                </div>
                {catalog && catalog.availableDates.length > 0 && (
                  <div className="nr-quick-dates">
                    {catalog.availableDates.slice(0, 5).map((d) => (
                      <button
                        key={d}
                        type="button"
                        className={`nr-mini-date ${exactDate === d ? 'active' : ''}`}
                        onClick={() => setExactDate(exactDate === d ? '' : d)}
                      >
                        {d.slice(5)}
                      </button>
                    ))}
                  </div>
                )}
              </div>

              <div className="nr-filter-group">
                <span className="nr-filter-label">来源</span>
                <select
                  className="nr-select"
                  value={source}
                  onChange={(e) => setSource(e.target.value)}
                  aria-label="资讯来源筛选"
                >
                  <option value="ALL">全部来源</option>
                  {(catalog?.sources ?? []).map((s) => (
                    <option key={s} value={s}>
                      {s}
                    </option>
                  ))}
                </select>
              </div>
            </div>

            {/* 自定义主题关键词监控雷达（ADR-034 / ADR-042） */}
            <div className="nr-kw-watch-row">
              <span
                className="nr-filter-label"
                title="命中监控词的资讯会自动豁免噪音剪枝、提高重要度并优先进入 DeepSeek 精标（仅站内高亮展示，不额外推送）"
              >
                自定义主题雷达
              </span>
              <div className="nr-kw-watch-chips">
                {keywordWatches.map((w) => {
                  const active = appliedKeyword === w.keyword
                  return (
                    <span key={`${w.id}-${w.keyword}`} className={`nr-kw-watch-chip ${active ? 'active' : ''}`}>
                      <button
                        type="button"
                        className="nr-kw-watch-btn"
                        onClick={() => {
                          const next = active ? '' : w.keyword
                          setKeywordInput(next)
                          setAppliedKeyword(next)
                        }}
                        title={`点击一键聚焦近期的「${w.keyword}」相关资讯`}
                      >
                        <span>{w.keyword}</span>
                        {w.recentHitCount > 0 && <em className="tabular-nums">{w.recentHitCount}</em>}
                      </button>
                      {!feed?.readOnlyDemo && w.id > 0 && (
                        <button
                          type="button"
                          className="nr-kw-watch-del"
                          onClick={() => void handleRemoveKwWatch(w.id)}
                          title="移除此监控词"
                        >
                          ×
                        </button>
                      )}
                    </span>
                  )
                })}
                {!feed?.readOnlyDemo && (
                  <form className="nr-kw-watch-form" onSubmit={handleAddKwWatch}>
                    <input
                      type="text"
                      className="nr-kw-watch-input"
                      placeholder="+ 新增关注词（如 固态电池 / 机器人）"
                      value={newWatchKw}
                      onChange={(e) => setNewWatchKw(e.target.value)}
                      maxLength={30}
                    />
                    <button
                      type="submit"
                      className="nr-btn nr-btn-xs"
                      disabled={savingKwWatch || newWatchKw.trim().length < 2}
                    >
                      添加
                    </button>
                  </form>
                )}
              </div>
            </div>

            {/* 精准 ETF / 标的筛选器 + 持仓/自选联动 */}
            <div className="nr-target-filter-box">
              <div className="nr-target-header">
                <div className="nr-target-header-left">
                  <span className="nr-filter-label">按 ETF / 板块精准筛选</span>
                  {!feed?.readOnlyDemo && (
                    <button
                      type="button"
                      className={`nr-holding-toggle ${onlyHoldings && includeWatchlist ? 'active' : ''}`}
                      onClick={() => {
                        if (!onlyHoldings) {
                          setOnlyHoldings(true)
                          setIncludeWatchlist(true)
                        } else {
                          setIncludeWatchlist((v) => !v)
                        }
                      }}
                      title="把您在「我的持仓 -> 云端自选池」关注的标的与实盘持仓一并纳入资讯聚焦"
                    >
                      含云端自选
                    </button>
                  )}
                  <div className="nr-group-tabs">
                    {GROUP_TABS.map((g) => (
                      <button
                        key={g.key}
                        type="button"
                        className={`nr-group-tab ${activeGroupTab === g.key && !targetSearch ? 'active' : ''}`}
                        onClick={() => {
                          setTargetSearch('')
                          setActiveGroupTab(g.key)
                        }}
                      >
                        {g.label}
                      </button>
                    ))}
                  </div>
                </div>
                <input
                  type="text"
                  className="nr-target-search"
                  placeholder="搜任意 A 股或 ETF（如 茅台 / 600519 / 沪深300）"
                  value={targetSearch}
                  onChange={(e) => setTargetSearch(e.target.value)}
                />
              </div>

              {catalog && catalog.userHoldings.length > 0 && (
                <div className="nr-holding-chips-row">
                  <span className="nr-sub-label">我的持仓：</span>
                  {catalog.userHoldings.map((h) => {
                    const targetKey = h.canonicalCode || h.code
                    const active = selectedTargets.includes(targetKey)
                    return (
                      <button
                        key={h.code}
                        type="button"
                        className={`nr-etf-chip is-holding ${active ? 'active' : ''}`}
                        onClick={() => toggleTarget(targetKey)}
                        title={`点击精准筛选「${h.name}（${h.code}）」相关新闻`}
                      >
                        <span>{h.name}</span>
                        <em className="tabular-nums">{h.code}</em>
                      </button>
                    )
                  })}
                </div>
              )}

              <div className="nr-etf-chips-wrap">
                {visibleCatalogTargets.map((t) => {
                  const active = selectedTargets.includes(t.code)
                  return (
                    <button
                      key={t.code}
                      type="button"
                      className={`nr-etf-chip ${t.inUserPortfolio ? 'is-holding' : ''} ${active ? 'active' : ''}`}
                      onClick={() => toggleTarget(t.code)}
                      title={`点击切换筛选：${t.name}（${t.code}）`}
                    >
                      <span>{t.name}</span>
                      <em className="tabular-nums">{t.code}</em>
                      {t.inUserPortfolio && <b className="nr-etf-hold-dot" title="已持有" />}
                    </button>
                  )
                })}
                {visibleCatalogTargets.length === 0 && stockResults.length === 0 && !searchingStocks && (
                  <span className="nr-empty-inline">未找到匹配标的，可直接用上方关键词框全文检索。</span>
                )}
              </div>

              {targetSearch.trim() && (searchingStocks || stockResults.length > 0) && (
                <div className="nr-stock-results-row">
                  <span className="nr-sub-label">全市场 A 股个股：</span>
                  {searchingStocks && <span className="nr-empty-inline">正在检索 5,000+ 本地 A 股库…</span>}
                  {stockResults.map((st) => {
                    const active = selectedTargets.includes(st.code)
                    return (
                      <button
                        key={st.code}
                        type="button"
                        className={`nr-etf-chip is-stock ${active ? 'active' : ''}`}
                        onClick={() => handleSelectStockResult(st)}
                        title={`点击精准聚焦「${st.name}（${st.code} · ${st.groupLabel}）」相关新闻`}
                      >
                        <span>{st.name}</span>
                        <em className="tabular-nums">{st.code}</em>
                      </button>
                    )
                  })}
                </div>
              )}
            </div>
          </div>
        )}

        {/* 已激活筛选状态条 */}
        {hasActiveFilters && (
            <div className="nr-active-bar">
              <div className="nr-active-tags">
                <span className="nr-active-title">当前精准聚焦：</span>
                {exactDate && <span className="nr-active-pill">日期 {exactDate}</span>}
                {onlyHoldings && <span className="nr-active-pill">仅看我的实盘持仓</span>}
                {selectedTargets.map((code) => (
                  <button
                    key={code}
                    type="button"
                    className="nr-active-pill is-removable"
                    onClick={() => toggleTarget(code)}
                    title="点击取消该标的筛选"
                  >
                    <span>{targetNameByCode.get(code) || code}</span>
                    <em className="tabular-nums">{code}</em>
                    <span>×</span>
                  </button>
                ))}
                {polarity !== 'ALL' && (
                  <span className="nr-active-pill">
                    方向：{POLARITY_OPTIONS.find((x) => x.key === polarity)?.label}
                  </span>
                )}
                {tier !== 'ALL' && (
                  <span className="nr-active-pill">
                    级别：{TIER_OPTIONS.find((x) => x.key === tier)?.label}
                  </span>
                )}
                {appliedKeyword && <span className="nr-active-pill">关键词「{appliedKeyword}」</span>}
                {selectedTargets.length === 1 && (
                  <span className="nr-active-hint">
                    上下两区已严格锁定，仅展示与「{singleSelectedName}」直接或宏观政策相关的资讯
                  </span>
                )}
              </div>
              <button type="button" className="nr-clear-all-btn" onClick={clearAllFilters}>
                清空全部筛选
              </button>
            </div>
          )}
      </section>

      {/* 动态情绪雷达总览 + 当前受影响最热 ETF 榜单 */}
      {stats && (
        <section className="nr-stats-bar">
          <div className="nr-stats-metrics">
            <div className="nr-stat-tile">
              <span className="nr-stat-label">当前命中资讯</span>
              <strong className="nr-stat-val tabular-nums">{stats.totalMatched}</strong>
              <span className="nr-stat-sub">
                目前生效中 {stats.effectiveCount} 条
                {highValueOnly && (stats.filteredNoiseCount ?? 0) > 0 && (
                  <> · 已滤杂讯 {stats.filteredNoiseCount} 条</>
                )}
              </span>
            </div>
            <div className="nr-stat-tile is-teal">
              <span className="nr-stat-label">重要且有效（上区）</span>
              <strong className="nr-stat-val tabular-nums">{stats.importantEffectiveCount}</strong>
              <span className="nr-stat-sub">高权重仍在窗口期</span>
            </div>
            <div className="nr-stat-sentiment">
              <div className="nr-sentiment-head">
                <span className="is-bull tabular-nums">▲ 利好 {stats.bullishCount}</span>
                <span className="is-mixed tabular-nums">⇅ 多空 {stats.mixedCount}</span>
                <span className="is-bear tabular-nums">▼ 利空 {stats.bearishCount}</span>
                <span className="is-neutral tabular-nums">● 中性 {stats.neutralCount}</span>
              </div>
              <div className="nr-sentiment-track" aria-label="多空情绪占比条">
                <div className="nr-sentiment-bull" style={{ width: `${bullPct}%` }} />
                <div className="nr-sentiment-bear" style={{ width: `${100 - bullPct}%` }} />
              </div>
            </div>
          </div>

          {feed && feed.hotTargets.length > 0 && (
            <div className="nr-hot-targets">
              <span className="nr-hot-label">本范围受影响最多 ETF（点击一键聚焦）：</span>
              <div className="nr-hot-list">
                {feed.hotTargets.map((h) => {
                  const active = selectedTargets.length === 1 && selectedTargets[0] === h.code
                  return (
                    <button
                      key={h.code}
                      type="button"
                      className={`nr-hot-chip ${active ? 'active' : ''} ${h.inUserPortfolio ? 'is-holding' : ''}`}
                      onClick={() => focusSingleTarget(h.code)}
                      title={`点击只看与 ${h.name}（${h.code}）相关的新闻`}
                    >
                      <span className="nr-hot-name">{h.name}</span>
                      {h.bullishCount > 0 && (
                        <span className="nr-hot-bull tabular-nums">利好{h.bullishCount}</span>
                      )}
                      {h.bearishCount > 0 && (
                        <span className="nr-hot-bear tabular-nums">利空{h.bearishCount}</span>
                      )}
                      {h.bullishCount === 0 && h.bearishCount === 0 && (
                        <span className="nr-hot-neu tabular-nums">{h.totalCount}条</span>
                      )}
                    </button>
                  )
                })}
              </div>
            </div>
          )}
        </section>
      )}

      {/* 近 30 天 L1/L2 重磅新闻 T+1 / T+3 事后兑现统计看板（ADR-031） */}
      {trackStats && (
        <section className="nr-card nr-track-stats-card" aria-label="近30天重磅新闻事后兑现统计">
          <div className="nr-section-head">
            <h2 className="nr-section-title">
              <span className="nr-zone-tag is-time">事后复盘</span>
              <span>近 {trackStats.days} 天重磅消息 T+1 / T+3 历史兑现统计</span>
              <span className="nr-count-badge tabular-nums">已验证 {trackStats.totalSettledCount} 条</span>
            </h2>
            <button
              type="button"
              className="nr-btn nr-btn-xs"
              onClick={() => setTrackStatsOpen((v) => !v)}
            >
              {trackStatsOpen ? '收起统计' : '展开详情'}
            </button>
          </div>
          {trackStatsOpen && (
            <>
              {trackStats.totalSettledCount > 0 ? (
                <>
                  <div className="nr-track-stats-grid tabular-nums">
                    <div className="nr-track-kpi">
                      <span>利好消息 T+1 同向收红占比</span>
                      <strong className="nr-track-val is-up">
                        {trackStats.bullishT1RealizedPct != null ? `${trackStats.bullishT1RealizedPct.toFixed(1)}%` : '--'}
                      </strong>
                      <span>
                        样本 {trackStats.bullishCount} 条 · 均值{' '}
                        {trackStats.bullishAvgT1Pct != null ? fmtSignedPct(trackStats.bullishAvgT1Pct) : '--'}
                      </span>
                    </div>
                    <div className="nr-track-kpi">
                      <span>利好消息 T+3 同向收红占比</span>
                      <strong className="nr-track-val is-up">
                        {trackStats.bullishT3RealizedPct != null ? `${trackStats.bullishT3RealizedPct.toFixed(1)}%` : '--'}
                      </strong>
                      <span>
                        T+3 均值{' '}
                        {trackStats.bullishAvgT3Pct != null ? fmtSignedPct(trackStats.bullishAvgT3Pct) : '--'}
                      </span>
                    </div>
                    <div className="nr-track-kpi">
                      <span>利空消息 T+1 同向承压占比</span>
                      <strong className="nr-track-val is-down">
                        {trackStats.bearishT1RealizedPct != null ? `${trackStats.bearishT1RealizedPct.toFixed(1)}%` : '--'}
                      </strong>
                      <span>
                        样本 {trackStats.bearishCount} 条 · 均值{' '}
                        {trackStats.bearishAvgT1Pct != null ? fmtSignedPct(trackStats.bearishAvgT1Pct) : '--'}
                      </span>
                    </div>
                    <div className="nr-track-kpi">
                      <span>高频兑现样本标的数</span>
                      <strong>{trackStats.topTargets.length} 只</strong>
                      <span>纯历史客观回溯，不构成预测</span>
                    </div>
                  </div>
                  {trackStats.topTargets.length > 0 && (
                    <div className="nr-track-targets-row">
                      <span className="nr-sub-label">按标的看历史 T+1 / T+3 均幅：</span>
                      {trackStats.topTargets.map((tg) => (
                        <button
                          key={tg.code}
                          type="button"
                          className="nr-track-target-chip tabular-nums"
                          onClick={() => focusSingleTarget(tg.code)}
                          title={`点击聚焦 ${tg.name}（${tg.code}）相关资讯`}
                        >
                          <span>{tg.name}</span>
                          <span>({tg.sampleCount}条)</span>
                          {tg.avgT1Pct != null && (
                            <span className={`nr-track-val ${tg.avgT1Pct >= 0 ? 'is-up' : 'is-down'}`}>
                              T+1 {fmtSignedPct(tg.avgT1Pct)}
                            </span>
                          )}
                          {tg.avgT3Pct != null && (
                            <span className={`nr-track-val ${tg.avgT3Pct >= 0 ? 'is-up' : 'is-down'}`}>
                              T+3 {fmtSignedPct(tg.avgT3Pct)}
                            </span>
                          )}
                        </button>
                      ))}
                    </div>
                  )}
                </>
              ) : (
                <p className="nr-section-sub">{trackStats.note}</p>
              )}
            </>
          )}
        </section>
      )}

      {/* 可折叠 AI 聚焦总结卡片 */}
      {aiSummary && (
        <section className="nr-card nr-ai-card">
          <div className="nr-section-head">
            <div>
              <h2 className="nr-section-title">
                AI 聚焦研判总结 · {aiSummary.scopeLabel}
                <span className="nr-pill nr-pill-teal">
                  {aiSummary.aiGenerated ? 'DeepSeek 深度提炼' : '规则提炼版'} · {aiSummary.analyzedCount} 条样本
                </span>
              </h2>
            </div>
            <button type="button" className="nr-btn nr-btn-sm" onClick={() => setAiSummary(null)}>
              收起总结
            </button>
          </div>
          <div className="nr-ai-markdown">
            <ReactMarkdown>{aiSummary.summaryMarkdown}</ReactMarkdown>
          </div>
        </section>
      )}

      {loading && !feed ? (
        <div className="nr-loading-box">正在实时拉取并分析多源财经资讯…</div>
      ) : (
        <>
          {/* ========================================================== */}
          {/* 上区：筛选出来「最重要且目前有效」的精选要闻                */}
          {/* ========================================================== */}
          <section className="nr-card nr-zone-top" aria-label="最重要且目前有效资讯">
            <div className="nr-section-head">
              <div>
                <h2 className="nr-section-title">
                  <span className="nr-zone-tag is-hot">核心精选</span>
                  <span>最重要且目前有效的资讯</span>
                  <span className="nr-count-badge tabular-nums">
                    {feed?.importantEffective.length ?? 0} 条
                  </span>
                </h2>
                <p className="nr-section-sub">
                  按当前筛选条件自动筛出仍在生效窗口内（政策 3–7 天 / 行业数据 48h / 热点催化 24h）的高权重 L1/L2 与标红重磅消息，已过时效或普通快讯自动归入下方时间线。
                </p>
              </div>
            </div>

            {feed && feed.importantEffective.length > 0 ? (
              <div className="nr-important-grid">
                {feed.importantEffective.map((item) => {
                  const orderedImpacts = prioritizeImpacts(item.impacts, selectedTargets)
                  return (
                    <article
                      key={item.fingerprint}
                      className={`nr-imp-card is-pol-${item.polarity}`}
                      onClick={() => setActiveDetail(item)}
                    >
                      <div className="nr-imp-top">
                        <span className={`nr-pol-badge is-${item.polarity}`}>
                          {polaritySymbol(item.polarity)} {item.polarityLabel}
                        </span>
                        <span className={`nr-tier-badge is-${item.tier}`}>{item.tierLabel}</span>
                        <span className="nr-valid-badge is-active">{item.validityBadge}</span>
                        {item.aiRefined && (
                          <span className="nr-ai-badge" title="已由 DeepSeek 完成语义与标的传导精标">
                            ✦ AI 精标
                          </span>
                        )}
                        {item.corroboratedSources.length >= 2 && (
                          <span className="nr-corr-badge">
                            多源印证 ×{item.corroboratedSources.length}
                          </span>
                        )}
                        {item.hitsUserHolding && (
                          <span className="nr-hold-badge">
                            命中持仓：{item.matchedHoldingNames.slice(0, 2).join('、')}
                          </span>
                        )}
                        {(item.t1ReturnPct != null || item.t3ReturnPct != null) && (
                          <span
                            className="nr-track-badge tabular-nums"
                            title={`主关联标的 ${item.leadEtfCode || ''} 发布后真实涨跌幅事后验证`}
                          >
                            <span>事后验证</span>
                            {item.t1ReturnPct != null && (
                              <span className={`nr-track-val ${item.t1ReturnPct >= 0 ? 'is-up' : 'is-down'}`}>
                                T+1 {fmtSignedPct(item.t1ReturnPct)}
                              </span>
                            )}
                            {item.t3ReturnPct != null && (
                              <span className={`nr-track-val ${item.t3ReturnPct >= 0 ? 'is-up' : 'is-down'}`}>
                                T+3 {fmtSignedPct(item.t3ReturnPct)}
                              </span>
                            )}
                          </span>
                        )}
                      </div>

                      <h3 className="nr-imp-title">{item.title}</h3>
                      {item.aiNote && (
                        <p className="nr-ai-note-line">
                          <b>✦ AI 传导精解：</b>{item.aiNote}
                        </p>
                      )}

                      {/* 一眼看清对什么利好、对什么利空 */}
                      {orderedImpacts.length > 0 && (
                        <div className="nr-impacts-row" onClick={(e) => e.stopPropagation()}>
                          {orderedImpacts.map((imp) => {
                            const isPinned = selectedTargets.includes(imp.code)
                            return (
                              <span
                                key={imp.code}
                                className={`nr-impact-pill is-${imp.direction} ${isPinned ? 'is-pinned' : ''}`}
                                title={imp.reason}
                              >
                                <button
                                  type="button"
                                  className="nr-impact-btn"
                                  onClick={() => focusSingleTarget(imp.code)}
                                >
                                  <b>{imp.directionLabel}</b>
                                  <span>{imp.name}</span>
                                </button>
                                <Link
                                  to={`/code-lookup?code=${imp.code}`}
                                  className="nr-impact-jump"
                                  title={`查看 ${imp.name}（${imp.code}）估值与体检`}
                                >
                                  ↗
                                </Link>
                              </span>
                            )
                          })}
                        </div>
                      )}

                      <p className="nr-imp-snippet">{item.content}</p>

                      <div className="nr-imp-foot">
                        <span className="nr-meta-time tabular-nums">
                          {item.publishedAt} · {item.timeAgoLabel}
                        </span>
                        <span className="nr-meta-source">
                          {item.source} · 权重 {item.importanceScore}
                        </span>
                      </div>
                    </article>
                  )
                })}
              </div>
            ) : (
              <div className="nr-empty-zone">
                {stats && stats.totalMatched > 0 ? (
                  <>
                    <strong>当前筛选条件下暂无仍在生效窗口内的高权重重磅消息</strong>
                    <span>
                      提示：历史日期的短线快讯已自然超过时效窗口（或本批以常规中性播报为主），下方时间线已为您完整保留全部 {stats.totalMatched} 条相关新闻。
                    </span>
                  </>
                ) : (
                  <>
                    <strong>当前筛选条件下暂无匹配资讯</strong>
                    <span>
                      可以放宽时间范围（如切到「近 7 天」/「全部已存」），或点击右上角「{singleSelectedCode ? `定向深挖 ${singleSelectedName}` : '立即实时爬取'}」补充最新数据。
                    </span>
                  </>
                )}
              </div>
            )}
          </section>

          {/* ========================================================== */}
          {/* 下区：按时间由近及远排列的全量实时资讯时间线                */}
          {/* ========================================================== */}
          <section className="nr-card nr-zone-bottom" aria-label="实时资讯时间线">
            <div className="nr-section-head">
              <div>
                <h2 className="nr-section-title">
                  <span className="nr-zone-tag is-time">时间线</span>
                  <span>{highValueOnly ? '高价值匹配资讯（由近及远）' : '全部原始资讯（由近及远）'}</span>
                  <span className="nr-count-badge tabular-nums">
                    共 {feed?.timelineTotal ?? 0} 条
                  </span>
                </h2>
                <p className="nr-section-sub">
                  {highValueOnly
                    ? '已开启「精简高价值模式」：自动滤除与 A 股/ETF/宏观无实质关联的杂讯，点击任意一条可查看完整正文与逐标的传导理由。'
                    : '当前已展开全部已入库原始快讯，按发布时间从新到旧排列，点击任意一条可查看完整正文与逐标的传导理由。'}
                </p>
              </div>
              <div className="nr-zone-switches">
                <label
                  className={`nr-switch-pill ${highValueOnly ? 'is-checked' : ''}`}
                  title="默认仅展示 L1/L2、官方标红、AI 精标、命中持仓或有明确 ETF/个股关联的高信噪比资讯，取消勾选可查看全部原始流"
                >
                  <input
                    type="checkbox"
                    checked={highValueOnly}
                    onChange={(e) => setHighValueOnly(e.target.checked)}
                  />
                  <span>
                    精简高价值
                    {(stats?.filteredNoiseCount ?? 0) > 0 && (
                      <em className="nr-switch-count tabular-nums">
                        {highValueOnly ? `已滤${stats?.filteredNoiseCount}条` : `含${stats?.filteredNoiseCount}条杂讯`}
                      </em>
                    )}
                  </span>
                </label>
                <label className="nr-switch-pill">
                  <input
                    type="checkbox"
                    checked={effectiveOnly}
                    onChange={(e) => setEffectiveOnly(e.target.checked)}
                  />
                  <span>仅看生效中</span>
                </label>
              </div>
            </div>

            {timelineItems.length > 0 ? (
              <div className="nr-timeline">
                {timelineItems.map((item, idx) => {
                  const prevDate = idx > 0 ? timelineItems[idx - 1].publishDate : null
                  const showDateDivider = idx === 0 || prevDate !== item.publishDate
                  const orderedImpacts = prioritizeImpacts(item.impacts, selectedTargets)
                  const safeLink = safeHttpUrl(item.url)

                  return (
                    <div key={item.fingerprint}>
                      {showDateDivider && (
                        <div className="nr-date-divider">
                          <span>{formatDateHeading(item.publishDate)}</span>
                        </div>
                      )}
                      <div
                        className={`nr-tl-row ${item.effectiveNow ? '' : 'is-expired'}`}
                        onClick={() => setActiveDetail(item)}
                      >
                        <div className="nr-tl-time-col">
                          <span className="nr-tl-hm tabular-nums">{shortTime(item.publishedAt)}</span>
                          <span className="nr-tl-ago">{item.timeAgoLabel}</span>
                        </div>

                        <div className="nr-tl-axis">
                          <span className={`nr-tl-dot is-${item.polarity}`} />
                          <span className="nr-tl-line" />
                        </div>

                        <div className="nr-tl-body">
                          <div className="nr-tl-head">
                            <span className={`nr-pol-badge is-sm is-${item.polarity}`}>
                              {polaritySymbol(item.polarity)} {item.polarityLabel}
                            </span>
                            {item.tier !== 'L3' && (
                              <span className={`nr-tier-badge is-${item.tier}`}>{item.tier}</span>
                            )}
                            {item.aiRefined && <span className="nr-ai-badge">✦ AI 精标</span>}
                            <h3 className="nr-tl-title">{item.title}</h3>
                          </div>

                          {/* 标的利好/利空胶囊 */}
                          {orderedImpacts.length > 0 && (
                            <div className="nr-impacts-row is-compact" onClick={(e) => e.stopPropagation()}>
                              {orderedImpacts.map((imp) => {
                                const isPinned = selectedTargets.includes(imp.code)
                                return (
                                  <span
                                    key={imp.code}
                                    className={`nr-impact-pill is-sm is-${imp.direction} ${isPinned ? 'is-pinned' : ''}`}
                                    title={imp.reason}
                                  >
                                    <button
                                      type="button"
                                      className="nr-impact-btn"
                                      onClick={() => focusSingleTarget(imp.code)}
                                    >
                                      <b>{imp.directionLabel}</b>
                                      <span>{imp.name}</span>
                                    </button>
                                  </span>
                                )
                              })}
                            </div>
                          )}

                          {item.content && item.content !== item.title && (
                            <p className="nr-tl-snippet">{item.content}</p>
                          )}

                          <div className="nr-tl-meta" onClick={(e) => e.stopPropagation()}>
                            <span className={`nr-valid-badge ${item.effectiveNow ? 'is-active' : 'is-expired'}`}>
                              {item.effectiveNow ? item.validityBadge : '历史参考'}
                            </span>
                            <span>{item.source}</span>
                            {item.corroboratedSources.length >= 2 && (
                              <span className="nr-corr-inline">
                                多源印证：{item.corroboratedSources.join(' / ')}
                              </span>
                            )}
                            {item.hitsUserHolding && (
                              <span className="nr-hold-inline">
                                命中持仓：{item.matchedHoldingNames.join('、')}
                              </span>
                            )}
                            {(item.t1ReturnPct != null || item.t3ReturnPct != null) && (
                              <span className="nr-track-badge tabular-nums">
                                <span>兑现({item.leadEtfCode || 'ETF'})</span>
                                {item.t1ReturnPct != null && (
                                  <span className={`nr-track-val ${item.t1ReturnPct >= 0 ? 'is-up' : 'is-down'}`}>
                                    T+1 {fmtSignedPct(item.t1ReturnPct)}
                                  </span>
                                )}
                                {item.t3ReturnPct != null && (
                                  <span className={`nr-track-val ${item.t3ReturnPct >= 0 ? 'is-up' : 'is-down'}`}>
                                    T+3 {fmtSignedPct(item.t3ReturnPct)}
                                  </span>
                                )}
                              </span>
                            )}
                            <button
                              type="button"
                              className="nr-link-btn"
                              onClick={() => setActiveDetail(item)}
                            >
                              查看详情与理由
                            </button>
                            {safeLink && (
                              <a
                                href={safeLink}
                                target="_blank"
                                rel="noopener noreferrer"
                                className="nr-ext-link"
                              >
                                原文 ↗
                              </a>
                            )}
                          </div>
                        </div>
                      </div>
                    </div>
                  )
                })}

                {feed?.hasMoreTimeline && (
                  <div className="nr-load-more-wrap">
                    <button
                      type="button"
                      className="nr-btn"
                      disabled={loadingMore}
                      onClick={() => loadFeed({ appendOffset: timelineItems.length })}
                    >
                      {loadingMore
                        ? '加载中…'
                        : `加载更多（已显示 ${timelineItems.length} / ${feed.timelineTotal} 条）`}
                    </button>
                  </div>
                )}
              </div>
            ) : (
              <div className="nr-empty-zone">
                <strong>时间线暂无匹配记录</strong>
                <span>试试切换日期范围、清除部分筛选条件，或点击「立即实时爬取」获取最新快讯。</span>
              </div>
            )}
          </section>
        </>
      )}

      <footer className="nr-disclaimer">{feed?.disclaimer}</footer>

      {/* 事前预警事后监督：已发生重大事件结果与利好/利空 ETF 复盘弹窗 */}
      <OccurredCalendarModal
        open={occurredModalOpen}
        catalog={catalog}
        onClose={() => setOccurredModalOpen(false)}
        onFocusTarget={focusSingleTarget}
        onSupervisionUpdated={loadCalendar}
      />

      {/* 新闻详情与逐标的影响拆解弹窗 */}
      {activeDetail && (
        <div
          className="nr-modal-mask"
          role="dialog"
          aria-modal="true"
          aria-label="资讯详情与利好利空解析"
          onClick={() => setActiveDetail(null)}
        >
          <div className="nr-modal" onClick={(e) => e.stopPropagation()}>
            <div className="nr-modal-head">
              <div className="nr-modal-badges">
                <span className={`nr-pol-badge is-${activeDetail.polarity}`}>
                  {polaritySymbol(activeDetail.polarity)} {activeDetail.polarityLabel}
                </span>
                <span className={`nr-tier-badge is-${activeDetail.tier}`}>{activeDetail.tierLabel}</span>
                <span className={`nr-valid-badge ${activeDetail.effectiveNow ? 'is-active' : 'is-expired'}`}>
                  {activeDetail.validityBadge}
                </span>
                <span className="nr-pill">综合权重 {activeDetail.importanceScore}</span>
              </div>
              <button
                type="button"
                className="nr-btn nr-btn-sm"
                onClick={() => setActiveDetail(null)}
              >
                关闭
              </button>
            </div>

            <h2 className="nr-modal-title">{activeDetail.title}</h2>
            <div className="nr-modal-sub tabular-nums">
              <span>发布时间：{activeDetail.publishedAt}</span>
              <span>主来源：{activeDetail.source}</span>
              <span>时效周期：{activeDetail.validityLabel}（有效至 {activeDetail.validUntil}）</span>
              {activeDetail.corroboratedSources.length >= 2 && (
                <span>多源印证：{activeDetail.corroboratedSources.join(' / ')}</span>
              )}
            </div>

            {activeDetail.aiNote && (
              <div className="nr-modal-ai-note">
                <strong>✦ DeepSeek 传导逻辑精解：</strong>
                <span>{activeDetail.aiNote}</span>
              </div>
            )}
            {(activeDetail.t1ReturnPct != null || activeDetail.t3ReturnPct != null) && (
              <div className="nr-modal-track-box tabular-nums">
                <strong>📈 事后市场真实兑现验证（主关联标的 {activeDetail.leadEtfCode || 'ETF'}）：</strong>
                {activeDetail.t1ReturnPct != null && (
                  <span className={`nr-track-val ${activeDetail.t1ReturnPct >= 0 ? 'is-up' : 'is-down'}`}>
                    T+1 收盘 {fmtSignedPct(activeDetail.t1ReturnPct)}
                  </span>
                )}
                {activeDetail.t3ReturnPct != null && (
                  <span className={`nr-track-val ${activeDetail.t3ReturnPct >= 0 ? 'is-up' : 'is-down'}`}>
                    T+3 收盘 {fmtSignedPct(activeDetail.t3ReturnPct)}
                  </span>
                )}
              </div>
            )}
            {activeDetail.polarityReason && (
              <div className="nr-modal-reason">
                <strong>方向判定依据：</strong>
                <span>{activeDetail.polarityReason}</span>
              </div>
            )}

            {/* 逐标的利好/利空映射拆解 */}
            <div className="nr-modal-section">
              <h3 className="nr-modal-sec-title">
                受影响标的与利好/利空传导解析（{activeDetail.impacts.length} 项）
              </h3>
              {activeDetail.impacts.length > 0 ? (
                <div className="nr-modal-impacts">
                  {activeDetail.impacts.map((imp) => (
                    <div key={imp.code} className={`nr-modal-impact-row is-${imp.direction}`}>
                      <div className="nr-modal-impact-left">
                        <span className={`nr-pol-badge is-sm is-${imp.direction}`}>
                          {polaritySymbol(imp.direction)} {imp.directionLabel}
                        </span>
                        <strong>{imp.name}</strong>
                        <span className="nr-code-mono tabular-nums">{imp.code}</span>
                        <span className="nr-sector-tag">{imp.sector}</span>
                      </div>
                      <p className="nr-modal-impact-reason">{imp.reason}</p>
                      <div className="nr-modal-impact-actions">
                        <button
                          type="button"
                          className="nr-btn nr-btn-xs"
                          onClick={() => {
                            focusSingleTarget(imp.code)
                            setActiveDetail(null)
                          }}
                        >
                          只看此标的资讯
                        </button>
                        <Link
                          to={`/code-lookup?code=${imp.code}`}
                          className="nr-btn nr-btn-xs nr-btn-teal"
                          onClick={() => setActiveDetail(null)}
                        >
                          去代码查询体检 ↗
                        </Link>
                      </div>
                    </div>
                  ))}
                </div>
              ) : (
                <p className="nr-empty-inline">该条属综合/海外常态新闻，未触发单一核心 ETF 定向映射。</p>
              )}
            </div>

            <div className="nr-modal-section">
              <h3 className="nr-modal-sec-title">完整资讯正文</h3>
              <div className="nr-modal-body">
                {activeDetail.content.split('\n').map((para, i) =>
                  para.trim() ? <p key={i}>{para}</p> : null,
                )}
              </div>
            </div>

            {safeHttpUrl(activeDetail.url) && (
              <div className="nr-modal-foot">
                <a
                  href={safeHttpUrl(activeDetail.url)!}
                  target="_blank"
                  rel="noopener noreferrer"
                  className="nr-btn nr-btn-primary"
                >
                  打开媒体原文链接 ↗
                </a>
              </div>
            )}
          </div>
        </div>
      )}
    </div>
  )
}
