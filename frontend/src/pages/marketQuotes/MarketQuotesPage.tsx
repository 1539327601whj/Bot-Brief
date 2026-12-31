import { useCallback, useEffect, useMemo, useRef, useState } from 'react'
import { useSearchParams } from 'react-router-dom'
import MarketKlineTerminal, {
  type FocusTogglePayload,
  type KlineSidebarItem,
} from '../../components/MarketKlineTerminal'
import { useAuth } from '../../context/AuthContext'
import type { GlobalBenchmarkKlineView } from '../../api/marketPulse'
import {
  fetchMarketQuotesBoard,
  fetchMarketQuotesSectorSnapshot,
  searchMarketQuotes,
  type MarketQuotesBoardView,
  type QuoteAssetType,
  type QuoteListItem,
  type QuoteSearchHit,
  type SectorSnapshotView,
} from '../../api/marketQuotes'
import SectorBreakdownTable from './SectorBreakdownTable'
import SectorRotationPanel from './SectorRotationPanel'
import {
  deletePortfolioWatchlist,
  fetchPortfolioOverview,
  fetchPortfolioWatchlist,
  upsertPortfolioWatchlist,
  type HoldingView,
  type WatchlistItemView,
} from '../../api/portfolio'
import { formatPrice, formatSignedPct } from '../../utils/globalKlineTransform'
import './MarketQuotesPage.css'

type QuoteTabKey = 'holdings' | 'etfs' | 'indices' | 'stocks' | 'global' | 'focus'
type ViewMode = 'kline' | 'table' | 'sectors' | 'rotation'
type EtfSortKey = 'mcap' | 'amount' | 'pct'

const FOCUS_MAX_ITEMS = 60

function isFocusableCode(code: string | null | undefined, assetType?: QuoteAssetType): boolean {
  if (!code) return false
  if (assetType === 'INDEX' || assetType === 'GLOBAL') return false
  return /^[01345689]\d{5}$/.test(code.trim())
}

function inferEquityAssetType(code: string, requested?: QuoteAssetType): 'ETF' | 'STOCK' {
  if (requested === 'ETF' || requested === 'STOCK') return requested
  const clean = code.trim()
  if (
    clean.startsWith('51') ||
    clean.startsWith('56') ||
    clean.startsWith('58') ||
    clean.startsWith('159')
  ) {
    return 'ETF'
  }
  return 'STOCK'
}

const ETF_SECTOR_ORDER = [
  '核心宽基',
  '科技与AI',
  '新能源与制造',
  '医药医疗',
  '大消费与农业',
  '周期与基建',
  '金融与红利',
  '海外与商品债',
] as const

function formatCapYi(v: number | null | undefined): string {
  if (v === null || v === undefined || !Number.isFinite(v) || v <= 0) return ''
  return v >= 100 ? `${Math.round(v)}亿` : `${v.toFixed(1)}亿`
}

function formatAmtYi(v: number | null | undefined): string {
  if (v === null || v === undefined || !Number.isFinite(v) || v <= 0) return ''
  return v >= 10 ? `${v.toFixed(1)}亿` : `${v.toFixed(2)}亿`
}

function toSidebarItem(q: QuoteListItem, sortMode: EtfSortKey = 'mcap'): KlineSidebarItem {
  let subtitle = `${q.code} · ${q.groupTag}`
  let tooltip = `${q.name}（${q.code}）· ${q.groupTag}`
  if (q.assetType === 'ETF') {
    const cap = formatCapYi(q.marketCapYi)
    const amt = formatAmtYi(q.amountYi)
    if (sortMode === 'amount' && amt) {
      subtitle = `${q.code} · 额${amt}`
    } else if (cap) {
      subtitle = `${q.code} · ${cap}`
    } else if (amt) {
      subtitle = `${q.code} · 额${amt}`
    }
    tooltip = `${q.name}（${q.code}）· ${q.groupTag} · 市值 ${cap || '--'} · 成交额 ${amt || '--'}`
  }
  return {
    code: q.code,
    name: q.name,
    subtitle,
    tooltip,
    assetType: q.assetType,
    price: q.price,
    pctChange: q.pctChange,
    priceScale: q.priceScale,
  }
}

function holdingToSidebarItem(h: HoldingView): KlineSidebarItem {
  const pnlText =
    h.pnlPct !== null && h.pnlPct !== undefined
      ? `浮盈 ${h.pnlPct > 0 ? '+' : ''}${h.pnlPct.toFixed(1)}%`
      : h.assetGroupLabel
  return {
    code: h.rawCode,
    name: h.name,
    subtitle: `${h.rawCode} · ${pnlText}`,
    assetType: h.assetType === 'ETF' ? 'ETF' : 'STOCK',
    price: h.livePrice,
    pctChange: h.pctChange,
    priceScale: h.assetType === 'ETF' ? 3 : 2,
    costPrice: h.avgCost,
    badge: '持',
  }
}

function assetBadgeLabel(t?: QuoteAssetType): string {
  if (t === 'ETF') return 'ETF'
  if (t === 'STOCK') return '个股'
  if (t === 'INDEX') return '指数'
  if (t === 'GLOBAL') return '全球'
  return '标的'
}

function pctClass(v: number | null | undefined): string {
  if (v === null || v === undefined || !Number.isFinite(v) || v === 0) return ''
  return v > 0 ? 'is-up' : 'is-down'
}

export default function MarketQuotesPage() {
  const { user } = useAuth()
  const isAdmin = user?.role === 'ADMIN'
  const isDemoReadOnly = user?.accountType === 'DEMO' && !isAdmin
  const [searchParams, setSearchParams] = useSearchParams()
  const initialCodeParam = searchParams.get('code')?.trim() || ''
  const initialViewParam = searchParams.get('view')?.trim().toLowerCase() || ''

  const [board, setBoard] = useState<MarketQuotesBoardView | null>(null)
  const [holdings, setHoldings] = useState<HoldingView[]>([])
  const [watchlist, setWatchlist] = useState<WatchlistItemView[]>([])
  const [loading, setLoading] = useState(true)
  const [refreshing, setRefreshing] = useState(false)
  const [error, setError] = useState('')
  const [focusToast, setFocusToast] = useState<{ tone: 'ok' | 'err'; text: string } | null>(null)
  const [focusPendingCode, setFocusPendingCode] = useState<string | null>(null)

  const [activeTab, setActiveTab] = useState<QuoteTabKey>('etfs')
  const [etfSector, setEtfSector] = useState<string>('全部')
  const [growthMainlineOnly, setGrowthMainlineOnly] = useState<boolean>(false)
  const [etfSort, setEtfSort] = useState<EtfSortKey>('mcap')
  const [viewMode, setViewMode] = useState<ViewMode>(() => {
    if (initialCodeParam) return 'kline'
    if (initialViewParam === 'sectors') return 'sectors'
    if (initialViewParam === 'rotation') return 'rotation'
    if (initialViewParam === 'table') return 'table'
    return 'kline'
  })
  const [activeCode, setActiveCode] = useState<string | null>(initialCodeParam || null)
  const [pinnedItems, setPinnedItems] = useState<KlineSidebarItem[]>([])

  // 「按板块分类」独立状态与轮动视图共享刷新信号
  const [sectorDate, setSectorDate] = useState<string>('')
  const [sectorSnapshot, setSectorSnapshot] = useState<SectorSnapshotView | null>(null)
  const [sectorLoading, setSectorLoading] = useState<boolean>(false)
  const [sectorError, setSectorError] = useState<string>('')
  const [sectorRefreshSignal, setSectorRefreshSignal] = useState<number>(0)
  const [sectorAutoPollSignal, setSectorAutoPollSignal] = useState<number>(0)
  const sectorReqSeqRef = useRef(0)

  // 顶部股票/ETF代码与名称搜索框
  const [lookupInput, setLookupInput] = useState('')
  const [lookupHits, setLookupHits] = useState<QuoteSearchHit[]>([])
  const [lookupOpen, setLookupOpen] = useState(false)
  const [searching, setSearching] = useState(false)

  // 「重点关注」专属快速添加搜索框与常用速选面板
  const [focusInput, setFocusInput] = useState('')
  const [focusHits, setFocusHits] = useState<QuoteSearchHit[]>([])
  const [focusOpen, setFocusOpen] = useState(false)
  const [focusSearching, setFocusSearching] = useState(false)
  const [showQuickPicker, setShowQuickPicker] = useState(false)

  const initializedRef = useRef(false)
  const initialCodeParamRef = useRef(initialCodeParam)
  const watchlistMutationSeqRef = useRef(0)

  // 当 URL ?code= 变化（如从其他页跳转看某只标的）时直接切到该标的 K 线，无需重拉全市场板
  useEffect(() => {
    if (initialCodeParam) {
      setActiveCode(initialCodeParam)
      setViewMode('kline')
    }
  }, [initialCodeParam])

  // 「按板块分类」视图按需加载（支持指定历史日期复盘与刷新联动）
  const loadSectorSnapshot = useCallback(async (dateIso: string) => {
    const seq = ++sectorReqSeqRef.current
    setSectorLoading(true)
    setSectorError('')
    try {
      const snap = await fetchMarketQuotesSectorSnapshot(dateIso || undefined)
      if (seq !== sectorReqSeqRef.current) return
      setSectorSnapshot(snap)
    } catch (err) {
      if (seq !== sectorReqSeqRef.current) return
      setSectorError(err instanceof Error ? err.message : '加载板块分类行情失败')
    } finally {
      if (seq === sectorReqSeqRef.current) {
        setSectorLoading(false)
      }
    }
  }, [])

  useEffect(() => {
    if (viewMode !== 'sectors') return
    void loadSectorSnapshot(sectorDate)
  }, [viewMode, sectorDate, sectorRefreshSignal, loadSectorSnapshot])

  // 盘中 45s 静默轮询仅在查看「今日最新」板块时刷新，不打断用户历史日期复盘
  useEffect(() => {
    if (sectorAutoPollSignal === 0) return
    if (viewMode === 'sectors' && !sectorDate) {
      void loadSectorSnapshot('')
    }
  }, [sectorAutoPollSignal, viewMode, sectorDate, loadSectorSnapshot])

  const notifyFocus = useCallback((tone: 'ok' | 'err', text: string) => {
    setFocusToast({ tone, text })
  }, [])

  useEffect(() => {
    if (!focusToast) return
    const timer = window.setTimeout(() => setFocusToast(null), 2800)
    return () => window.clearTimeout(timer)
  }, [focusToast])

  const loadAll = useCallback(async (isRefresh = false) => {
    const wlSeqAtStart = watchlistMutationSeqRef.current
    if (isRefresh) setRefreshing(true)
    else setLoading(true)
    setError('')
    try {
      const [boardRes, pfRes, wlRes] = await Promise.allSettled([
        fetchMarketQuotesBoard(),
        fetchPortfolioOverview(),
        fetchPortfolioWatchlist(),
      ])
      let loadedBoard: MarketQuotesBoardView | null = null
      let loadedHoldings: HoldingView[] = []
      if (boardRes.status === 'fulfilled') {
        loadedBoard = boardRes.value
        setBoard(loadedBoard)
      } else {
        setError(boardRes.reason instanceof Error ? boardRes.reason.message : '加载市场行情失败')
      }
      if (pfRes.status === 'fulfilled' && Array.isArray(pfRes.value?.holdings)) {
        loadedHoldings = pfRes.value.holdings.filter(h => h.shares > 0)
        setHoldings(loadedHoldings)
      }
      if (wlRes.status === 'fulfilled' && Array.isArray(wlRes.value)) {
        if (wlSeqAtStart === watchlistMutationSeqRef.current) {
          setWatchlist(wlRes.value)
        }
      }

      if (!initializedRef.current) {
        initializedRef.current = true
        const initCode = initialCodeParamRef.current
        if (initCode) {
          setActiveCode(initCode)
        } else if (loadedBoard && loadedBoard.etfs.length > 0) {
          setActiveTab('etfs')
          setActiveCode(loadedBoard.etfs[0].code)
        } else if (loadedHoldings.length > 0) {
          setActiveTab('holdings')
          setActiveCode(loadedHoldings[0].rawCode)
        }
      }
    } finally {
      setLoading(false)
      setRefreshing(false)
    }
  }, [])

  useEffect(() => {
    void loadAll(false)
  }, [loadAll])

  // 交易日盘中自动每 45 秒静默刷新左侧实时榜单与重点关注报价（仅页面可见时触发）
  useEffect(() => {
    const timer = window.setInterval(() => {
      if (typeof document !== 'undefined' && document.visibilityState !== 'visible') return
      const now = new Date()
      const bj = new Date(now.getTime() + (now.getTimezoneOffset() + 480) * 60_000)
      const day = bj.getDay()
      if (day === 0 || day === 6) return
      const mins = bj.getHours() * 60 + bj.getMinutes()
      const inSession =
        (mins >= 9 * 60 + 20 && mins <= 11 * 60 + 35) || (mins >= 13 * 60 && mins <= 15 * 60 + 6)
      if (!inSession) return
      void fetchMarketQuotesBoard()
        .then(fresh => setBoard(fresh))
        .catch(() => {})
      const wlSeqAtPoll = watchlistMutationSeqRef.current
      void fetchPortfolioWatchlist()
        .then(list => {
          if (wlSeqAtPoll === watchlistMutationSeqRef.current) {
            setWatchlist(list)
          }
        })
        .catch(() => {})
      setSectorAutoPollSignal(n => n + 1)
    }, 45_000)
    return () => window.clearInterval(timer)
  }, [])

  // 顶部搜索联想（支持股票号、ETF 代码、名称与拼音）
  useEffect(() => {
    const q = lookupInput.trim()
    if (!q) {
      setLookupHits([])
      setSearching(false)
      return
    }
    let cancelled = false
    const timer = window.setTimeout(async () => {
      setSearching(true)
      try {
        const list = await searchMarketQuotes(q, 12)
        if (!cancelled) {
          setLookupHits(list)
          setLookupOpen(true)
        }
      } catch {
        if (!cancelled) setLookupHits([])
      } finally {
        if (!cancelled) setSearching(false)
      }
    }, 200)
    return () => {
      cancelled = true
      window.clearTimeout(timer)
    }
  }, [lookupInput])

  // 「重点关注」添加栏实时联想（仅返回 A 股个股与场内 ETF）
  useEffect(() => {
    const q = focusInput.trim()
    if (!q) {
      setFocusHits([])
      setFocusSearching(false)
      return
    }
    let cancelled = false
    const timer = window.setTimeout(async () => {
      setFocusSearching(true)
      try {
        const list = await searchMarketQuotes(q, 14)
        if (!cancelled) {
          const filtered = list.filter(h => isFocusableCode(h.code, h.assetType))
          setFocusHits(filtered)
          setFocusOpen(true)
        }
      } catch {
        if (!cancelled) setFocusHits([])
      } finally {
        if (!cancelled) setFocusSearching(false)
      }
    }, 180)
    return () => {
      cancelled = true
      window.clearTimeout(timer)
    }
  }, [focusInput])

  const focusedCodeSet = useMemo(
    () => new Set(watchlist.map(w => w.rawCode.trim().toUpperCase())),
    [watchlist],
  )

  const holdingsByCode = useMemo(() => {
    const m = new Map<string, HoldingView>()
    for (const h of holdings) {
      m.set(h.rawCode.trim().toUpperCase(), h)
    }
    return m
  }, [holdings])

  const holdingCodeSet = useMemo(() => new Set(holdingsByCode.keys()), [holdingsByCode])

  const boardItemByCode = useMemo(() => {
    const m = new Map<string, QuoteListItem>()
    for (const q of board?.etfs ?? []) m.set(q.code.trim().toUpperCase(), q)
    for (const q of board?.stocks ?? []) m.set(q.code.trim().toUpperCase(), q)
    return m
  }, [board])

  const holdingSidebarItems = useMemo<KlineSidebarItem[]>(
    () => holdings.map(holdingToSidebarItem),
    [holdings],
  )

  const focusSidebarItems = useMemo<KlineSidebarItem[]>(() => {
    return watchlist.map(w => {
      const key = w.rawCode.trim().toUpperCase()
      const holding = holdingsByCode.get(key)
      const boardRef = boardItemByCode.get(key)
      const scale = w.assetType === 'ETF' ? 3 : 2
      const livePrice = w.livePrice ?? holding?.livePrice ?? boardRef?.price ?? null
      const pctChange = w.pctChange ?? holding?.pctChange ?? boardRef?.pctChange ?? null
      let subDetail = w.assetType === 'ETF' ? '场内ETF' : 'A股个股'
      if (w.targetBuyPrice != null && w.targetBuyPrice > 0) {
        subDetail = `击球位 ${formatPrice(w.targetBuyPrice, scale)}`
      } else if (w.note) {
        subDetail = w.note
      } else if (holding && holding.pnlPct != null) {
        subDetail = `浮盈 ${holding.pnlPct > 0 ? '+' : ''}${holding.pnlPct.toFixed(1)}%`
      } else if (w.premiumRatePct != null) {
        subDetail = `溢价 ${formatSignedPct(w.premiumRatePct)}`
      }
      const tooltipParts = [`${w.name}（${w.rawCode}）`, w.assetType === 'ETF' ? 'ETF' : '个股']
      if (w.targetBuyPrice != null) tooltipParts.push(`心理击球位 ${formatPrice(w.targetBuyPrice, scale)}`)
      if (w.note) tooltipParts.push(`备注：${w.note}`)
      return {
        code: w.rawCode,
        name: w.name,
        subtitle: `${w.rawCode} · ${subDetail}`,
        tooltip: tooltipParts.join(' · '),
        assetType: w.assetType,
        price: livePrice,
        pctChange,
        priceScale: scale,
        costPrice: holding?.avgCost ?? null,
        targetBuyPrice: w.targetBuyPrice ?? null,
        badge: holding ? '持' : w.assetType === 'ETF' ? 'ETF' : '股',
      }
    })
  }, [watchlist, holdingsByCode, boardItemByCode])
  const etfSectorCounts = useMemo(() => {
    const counts = new Map<string, number>()
    for (const q of board?.etfs ?? []) {
      counts.set(q.groupTag, (counts.get(q.groupTag) ?? 0) + 1)
    }
    const ordered: { key: string; label: string; count: number }[] = [
      { key: '全部', label: '全部行业', count: board?.etfs.length ?? 0 },
    ]
    for (const sec of ETF_SECTOR_ORDER) {
      const c = counts.get(sec) ?? 0
      if (c > 0) ordered.push({ key: sec, label: sec, count: c })
    }
    for (const [sec, c] of counts.entries()) {
      if (!ETF_SECTOR_ORDER.includes(sec as (typeof ETF_SECTOR_ORDER)[number])) {
        ordered.push({ key: sec, label: sec, count: c })
      }
    }
    return ordered
  }, [board?.etfs])

  const isGrowthMainlineEtf = useCallback((q: QuoteListItem): boolean => {
    if (q.groupTag === '科技与AI' || q.groupTag === '新能源与制造' || q.groupTag === '医药医疗') {
      return true
    }
    const n = q.name || ''
    return (
      n.includes('创业板') ||
      n.includes('科创') ||
      n.includes('双创') ||
      n.includes('纳指') ||
      n.includes('恒生科技') ||
      n.includes('中概') ||
      n.includes('标普500')
    )
  }, [])

  const growthMainlineCount = useMemo(
    () => (board?.etfs ?? []).filter(isGrowthMainlineEtf).length,
    [board?.etfs, isGrowthMainlineEtf],
  )

  const filteredSortedEtfs = useMemo<QuoteListItem[]>(() => {
    const raw = board?.etfs ?? []
    const byMainline = growthMainlineOnly ? raw.filter(isGrowthMainlineEtf) : raw
    const scoped = etfSector === '全部' ? byMainline : byMainline.filter(q => q.groupTag === etfSector)
    const copy = [...scoped]
    copy.sort((a, b) => {
      if (etfSort === 'amount') {
        const diff = (b.amountYi ?? -1) - (a.amountYi ?? -1)
        if (diff !== 0) return diff
        return (b.marketCapYi ?? -1) - (a.marketCapYi ?? -1)
      }
      if (etfSort === 'pct') {
        const diff = (b.pctChange ?? -999) - (a.pctChange ?? -999)
        if (diff !== 0) return diff
        return (b.amountYi ?? -1) - (a.amountYi ?? -1)
      }
      const capDiff = (b.marketCapYi ?? -1) - (a.marketCapYi ?? -1)
      if (capDiff !== 0) return capDiff
      return (b.amountYi ?? -1) - (a.amountYi ?? -1)
    })
    return copy
  }, [board?.etfs, growthMainlineOnly, isGrowthMainlineEtf, etfSector, etfSort])

  const etfSidebarItems = useMemo<KlineSidebarItem[]>(
    () => filteredSortedEtfs.map(q => toSidebarItem(q, etfSort)),
    [filteredSortedEtfs, etfSort],
  )
  const indexSidebarItems = useMemo<KlineSidebarItem[]>(
    () => (board?.indices ?? []).map(q => toSidebarItem(q)),
    [board?.indices],
  )
  const stockSidebarItems = useMemo<KlineSidebarItem[]>(
    () => (board?.stocks ?? []).map(q => toSidebarItem(q)),
    [board?.stocks],
  )
  const globalSidebarItems = useMemo<KlineSidebarItem[]>(
    () => (board?.global ?? []).map(q => toSidebarItem(q)),
    [board?.global],
  )

  const tabBaseItems = useMemo<KlineSidebarItem[]>(() => {
    switch (activeTab) {
      case 'holdings':
        return holdingSidebarItems
      case 'focus':
        return focusSidebarItems
      case 'indices':
        return indexSidebarItems
      case 'stocks':
        return stockSidebarItems
      case 'global':
        return globalSidebarItems
      default:
        return etfSidebarItems
    }
  }, [
    activeTab,
    holdingSidebarItems,
    focusSidebarItems,
    etfSidebarItems,
    indexSidebarItems,
    stockSidebarItems,
    globalSidebarItems,
  ])

  // 把用户通过股票号/搜索框查过的标的置顶合并进当前左侧列表（「重点关注」严格只展示已关注标的，避免混淆）
  const currentSidebarItems = useMemo<KlineSidebarItem[]>(() => {
    if (activeTab === 'focus' || pinnedItems.length === 0) return tabBaseItems
    const existing = new Set(tabBaseItems.map(i => i.code.toUpperCase()))
    const extra = pinnedItems.filter(p => !existing.has(p.code.toUpperCase()))
    return [...extra, ...tabBaseItems]
  }, [activeTab, tabBaseItems, pinnedItems])

  const sidebarTitle = useMemo(() => {
    switch (activeTab) {
      case 'holdings':
        return '我的持仓'
      case 'focus':
        return '重点关注'
      case 'indices':
        return '核心指数'
      case 'stocks':
        return '龙头个股'
      case 'global':
        return '全球跨市场'
      default:
        return etfSector === '全部' ? '全行业旗舰 ETF' : `ETF · ${etfSector}`
    }
  }, [activeTab, etfSector])

  const handleSelectEtfSector = (sector: string) => {
    setEtfSector(sector)
    const raw = board?.etfs ?? []
    const scoped = sector === '全部' ? raw : raw.filter(q => q.groupTag === sector)
    if (scoped.length > 0 && !scoped.some(i => i.code === activeCode)) {
      setActiveCode(scoped[0].code)
    }
  }

  const handleSelectTab = (tab: QuoteTabKey) => {
    setActiveTab(tab)
    if ((viewMode === 'sectors' || viewMode === 'rotation') && tab !== 'etfs') {
      setViewMode('kline')
    }
    const nextList =
      tab === 'holdings'
        ? holdingSidebarItems
        : tab === 'focus'
          ? focusSidebarItems
          : tab === 'indices'
            ? indexSidebarItems
            : tab === 'stocks'
              ? stockSidebarItems
              : tab === 'global'
                ? globalSidebarItems
                : etfSidebarItems
    if (nextList.length > 0 && !nextList.some(i => i.code === activeCode)) {
      setActiveCode(nextList[0].code)
    }
  }

  const handleToggleFocus = useCallback(
    async (
      payload: FocusTogglePayload,
      opts?: { selectAfterAdd?: boolean; onlyAdd?: boolean },
    ) => {
      if (isDemoReadOnly) {
        notifyFocus('err', '公开演示账号暂不支持修改云端重点关注列表')
        return
      }
      const cleanCode = payload.code.trim()
      if (!isFocusableCode(cleanCode, payload.assetType)) {
        notifyFocus('err', '重点关注支持添加 6 位 A 股个股或场内 ETF 代码')
        return
      }
      const upper = cleanCode.toUpperCase()
      const alreadyFocused = focusedCodeSet.has(upper)

      if (alreadyFocused && opts?.onlyAdd) {
        if (opts.selectAfterAdd) {
          setActiveCode(cleanCode)
          setViewMode('kline')
        }
        notifyFocus('ok', `${payload.name || cleanCode}（${cleanCode}）已在重点关注列表中`)
        return
      }

      const mutationSeq = ++watchlistMutationSeqRef.current
      setFocusPendingCode(upper)
      try {
        if (alreadyFocused) {
          const updated = await deletePortfolioWatchlist(cleanCode)
          if (mutationSeq === watchlistMutationSeqRef.current) {
            setWatchlist(updated)
          }
          const label = payload.name && payload.name !== cleanCode ? `${payload.name}（${cleanCode}）` : cleanCode
          notifyFocus('ok', `已从重点关注移出 ${label}`)
          if (activeTab === 'focus' && activeCode?.toUpperCase() === upper) {
            setActiveCode(updated.length > 0 ? updated[0].rawCode : null)
          }
        } else {
          const assetType = inferEquityAssetType(cleanCode, payload.assetType)
          const updated = await upsertPortfolioWatchlist({
            rawCode: cleanCode,
            assetType,
            name: payload.name && payload.name !== cleanCode ? payload.name : undefined,
          })
          if (mutationSeq === watchlistMutationSeqRef.current) {
            setWatchlist(updated)
          }
          const saved = updated.find(w => w.rawCode.toUpperCase() === upper)
          const displayName = saved?.name || payload.name || cleanCode
          notifyFocus(
            'ok',
            `已将 ${displayName}（${cleanCode}）加入重点关注（已同步云端自选、资金流与日K）`,
          )
          if (opts?.selectAfterAdd) {
            setActiveCode(cleanCode)
            setViewMode('kline')
          }
        }
      } catch (err) {
        notifyFocus('err', err instanceof Error ? err.message : '更新重点关注失败，请稍后重试')
      } finally {
        setFocusPendingCode(null)
      }
    },
    [isDemoReadOnly, focusedCodeSet, activeTab, activeCode, notifyFocus],
  )

  const handleFocusPickHit = (hit: QuoteSearchHit) => {
    setFocusInput('')
    setFocusHits([])
    setFocusOpen(false)
    void handleToggleFocus(
      { code: hit.code, name: hit.name, assetType: hit.assetType },
      { selectAfterAdd: true, onlyAdd: true },
    )
  }

  const handleFocusSubmit = (e: React.FormEvent) => {
    e.preventDefault()
    if (focusHits.length > 0) {
      const firstUnstarred = focusHits.find(h => !focusedCodeSet.has(h.code.trim().toUpperCase()))
      handleFocusPickHit(firstUnstarred || focusHits[0])
      return
    }
    const raw = focusInput.trim()
    if (!raw) return
    if (!isFocusableCode(raw)) {
      notifyFocus('err', '请输入有效的 6 位 A 股或 ETF 代码，或从下拉结果中选择')
      return
    }
    setFocusInput('')
    setFocusHits([])
    setFocusOpen(false)
    void handleToggleFocus(
      { code: raw, name: raw, assetType: inferEquityAssetType(raw) },
      { selectAfterAdd: true, onlyAdd: true },
    )
  }

  const handleKlineLoaded = useCallback((view: GlobalBenchmarkKlineView, assetType?: QuoteAssetType) => {
    const sym = (view.symbol || '').trim().toUpperCase()
    const isIndexView = assetType === 'INDEX'
    const bare = isIndexView ? sym : sym.replace(/^(?:SH|SZ|BJ)/, '')
    if (!sym) return
    setPinnedItems(prev => {
      if (prev.length === 0) return prev
      let changed = false
      const next = prev.map(item => {
        const ic = item.code.trim().toUpperCase()
        const isIndexItem = item.assetType === 'INDEX'
        const matched = isIndexView || isIndexItem
          ? isIndexView === isIndexItem && ic === sym
          : ic === sym || ic.replace(/^(?:SH|SZ|BJ)/, '') === bare
        if (!matched) return item
        const nextPrice = view.latestPrice ?? item.price ?? null
        const nextPct = view.latestPctChange ?? item.pctChange ?? null
        const nextName = view.name && view.name.trim() ? view.name.trim() : item.name
        const nextScale = view.priceScale ?? item.priceScale
        if (
          nextPrice === item.price &&
          nextPct === item.pctChange &&
          nextName === item.name &&
          nextScale === item.priceScale
        ) {
          return item
        }
        changed = true
        return {
          ...item,
          name: nextName,
          price: nextPrice,
          pctChange: nextPct,
          priceScale: nextScale,
        }
      })
      return changed ? next : prev
    })
  }, [])

  const handleSelectCode = useCallback(
    (code: string, extraItem?: KlineSidebarItem) => {
      const normalized = code.trim()
      if (!normalized) return
      setActiveCode(normalized)
      if (extraItem) {
        const existsInBase = tabBaseItems.some(i => i.code.toUpperCase() === normalized.toUpperCase())
        if (!existsInBase) {
          setPinnedItems(prev => {
            const filtered = prev.filter(p => p.code.toUpperCase() !== normalized.toUpperCase())
            return [{ ...extraItem, badge: extraItem.badge || '查' }, ...filtered].slice(0, 12)
          })
        }
      }
      if (searchParams.get('code')) {
        setSearchParams({}, { replace: true })
      }
    },
    [tabBaseItems, searchParams, setSearchParams],
  )

  const handlePickLookup = (hit: QuoteSearchHit) => {
    const item: KlineSidebarItem = {
      code: hit.code,
      name: hit.name,
      subtitle: `${hit.code} · ${hit.tag}`,
      assetType: hit.assetType,
      priceScale: hit.assetType === 'ETF' ? 3 : hit.code === 'fx_susdcnh' ? 4 : 2,
      badge: assetBadgeLabel(hit.assetType),
    }
    setLookupInput('')
    setLookupHits([])
    setLookupOpen(false)
    setViewMode('kline')
    handleSelectCode(hit.code, item)
  }

  const handleLookupSubmit = (e: React.FormEvent) => {
    e.preventDefault()
    if (lookupHits.length > 0) {
      handlePickLookup(lookupHits[0])
      return
    }
    const raw = lookupInput.trim()
    if (!raw) return
    const upper = raw.toUpperCase()
    const isEtf = /^(5|1)\d{5}$/.test(upper)
    const isIndex = /^(SH000|SZ399|BJ899)\d{3}$/.test(upper)
    const assetType: QuoteAssetType = isIndex ? 'INDEX' : isEtf ? 'ETF' : 'STOCK'
    handlePickLookup({
      code: upper,
      name: upper,
      assetType,
      tag: isIndex ? '大盘指数' : isEtf ? '场内ETF' : 'A股个股',
      market: upper.startsWith('6') || upper.startsWith('5') || upper.startsWith('SH') ? 'SH' : 'SZ',
    })
  }

  const handleOpenSectorEtfKline = useCallback(
    (code: string, name: string, sectorName: string) => {
      setActiveTab('etfs')
      setEtfSector('全部')
      setGrowthMainlineOnly(false)
      handleSelectCode(code, {
        code,
        name,
        subtitle: `${code} · ${sectorName}`,
        assetType: 'ETF',
        priceScale: 3,
        badge: 'ETF',
      })
      setViewMode('kline')
    },
    [handleSelectCode],
  )

  const isSectorMode = viewMode === 'sectors' || viewMode === 'rotation'

  const tabs: { key: QuoteTabKey; label: string; count: number; isFocus?: boolean }[] = [
    ...(holdings.length > 0 ? [{ key: 'holdings' as const, label: '我的持仓', count: holdings.length }] : []),
    { key: 'etfs', label: '全行业 ETF', count: board?.etfs.length ?? 0 },
    { key: 'indices', label: '核心指数', count: indexSidebarItems.length },
    { key: 'stocks', label: '龙头个股', count: stockSidebarItems.length },
    { key: 'global', label: '全球跨市场', count: globalSidebarItems.length },
    { key: 'focus', label: '★ 重点关注', count: watchlist.length, isFocus: true },
  ]

  const quickPickStocks = useMemo(() => (board?.stocks ?? []).slice(0, 12), [board?.stocks])
  const quickPickEtfs = useMemo(() => (board?.etfs ?? []).slice(0, 10), [board?.etfs])

  const showMarketCapCol = activeTab === 'etfs' || activeTab === 'stocks'

  const currentBoardRows = useMemo(() => {
    if (activeTab === 'holdings') {
      return holdings.map(h => ({
        code: h.rawCode,
        name: h.name,
        tag: h.assetGroupLabel,
        assetType: (h.assetType === 'ETF' ? 'ETF' : 'STOCK') as QuoteAssetType,
        price: h.livePrice,
        pctChange: h.pctChange,
        marketCapLabel: '--',
        extraLabel: h.pnlPct != null ? `浮盈 ${formatSignedPct(h.pnlPct)}` : '--',
        extraSub: `成本 ${formatPrice(h.avgCost, h.assetType === 'ETF' ? 3 : 2)}`,
        scale: h.assetType === 'ETF' ? 3 : 2,
      }))
    }
    if (activeTab === 'focus') {
      return watchlist.map(w => {
        const key = w.rawCode.trim().toUpperCase()
        const holding = holdingsByCode.get(key)
        const boardRef = boardItemByCode.get(key)
        const scale = w.assetType === 'ETF' ? 3 : 2
        const targetLabel =
          w.targetBuyPrice != null && w.targetBuyPrice > 0
            ? `击球位 ${formatPrice(w.targetBuyPrice, scale)}`
            : w.note || (holding ? '已持仓' : '--')
        const subLabel =
          w.premiumRatePct != null
            ? `溢价 ${formatSignedPct(w.premiumRatePct)}`
            : w.updatedAt || '--'
        return {
          code: w.rawCode,
          name: w.name,
          tag: holding ? '已持仓 · 云端自选' : w.assetType === 'ETF' ? '场内ETF' : 'A股个股',
          assetType: w.assetType as QuoteAssetType,
          price: w.livePrice ?? holding?.livePrice ?? boardRef?.price ?? null,
          pctChange: w.pctChange ?? holding?.pctChange ?? boardRef?.pctChange ?? null,
          marketCapLabel: '--',
          extraLabel: targetLabel,
          extraSub: subLabel,
          scale,
        }
      })
    }
    const list =
      activeTab === 'indices'
        ? board?.indices ?? []
        : activeTab === 'stocks'
          ? board?.stocks ?? []
          : activeTab === 'global'
            ? board?.global ?? []
            : filteredSortedEtfs
    return list.map(q => ({
      code: q.code,
      name: q.name,
      tag: q.groupTag,
      assetType: q.assetType,
      price: q.price,
      pctChange: q.pctChange,
      marketCapLabel: formatCapYi(q.marketCapYi) || '--',
      extraLabel: q.amountYi != null ? `${q.amountYi.toFixed(2)}亿` : '--',
      extraSub: q.premiumRatePct != null ? `溢价 ${formatSignedPct(q.premiumRatePct)}` : q.quoteTime || '--',
      scale: q.priceScale,
    }))
  }, [activeTab, board, holdings, watchlist, holdingsByCode, boardItemByCode, filteredSortedEtfs])

  return (
    <div className="mq-page">
      {/* 顶部控制条：多分组切换 + 全局股票号/ETF代码/名称实时查找 + 行情列表/K线看盘切换 */}
      <header className="mq-topbar">
        <div className="mq-tabs" role="tablist" aria-label="行情分类">
          {tabs.map(t => (
            <button
              key={t.key}
              type="button"
              role="tab"
              aria-selected={activeTab === t.key}
              className={`mq-tab-btn ${t.isFocus ? 'is-focus' : ''} ${activeTab === t.key ? 'is-active' : ''}`}
              onClick={() => handleSelectTab(t.key)}
            >
              <span>{t.label}</span>
              <span className="mq-tab-count">{t.count}</span>
            </button>
          ))}
        </div>

        <div className="mq-right-tools">
          <div className="mq-search-wrap">
            <form onSubmit={handleLookupSubmit} className="mq-search-form">
              <input
                type="text"
                value={lookupInput}
                onChange={e => setLookupInput(e.target.value)}
                onFocus={() => {
                  if (lookupHits.length > 0) setLookupOpen(true)
                }}
                onBlur={() => window.setTimeout(() => setLookupOpen(false), 180)}
                placeholder="输入股票号 / ETF代码 / 名称（如 600519、510300、茅台）"
                className="mq-search-input"
                aria-label="通过股票代码或名称查找 K 线"
              />
              <button type="submit" className="mq-search-btn">
                查K线
              </button>
            </form>

            {lookupOpen && (searching || lookupHits.length > 0) && (
              <div className="mq-search-dropdown" role="listbox">
                {searching && lookupHits.length === 0 ? (
                  <div className="mq-search-empty">正在检索全市场股票与 ETF...</div>
                ) : (
                  lookupHits.map(hit => {
                    const hitKey = hit.code.trim().toUpperCase()
                    const canFocus = isFocusableCode(hit.code, hit.assetType)
                    const isFocused = focusedCodeSet.has(hitKey)
                    return (
                      <div
                        key={`${hit.assetType}-${hit.code}`}
                        className="mq-search-item-row"
                      >
                        <button
                          type="button"
                          className="mq-search-item"
                          onMouseDown={e => {
                            e.preventDefault()
                            handlePickLookup(hit)
                          }}
                        >
                          <span className="mq-hit-code">{hit.code}</span>
                          <span className="mq-hit-name">{hit.name}</span>
                          <span className="mq-hit-tag">
                            {assetBadgeLabel(hit.assetType)} · {hit.tag}
                          </span>
                        </button>
                        {canFocus && (
                          <button
                            type="button"
                            className={`mq-hit-star ${isFocused ? 'is-focused' : ''}`}
                            disabled={focusPendingCode === hitKey}
                            title={isFocused ? `取消重点关注 ${hit.name}` : `加入重点关注 ${hit.name}`}
                            onMouseDown={e => {
                              e.preventDefault()
                              e.stopPropagation()
                              void handleToggleFocus({
                                code: hit.code,
                                name: hit.name,
                                assetType: hit.assetType,
                              })
                            }}
                          >
                            {isFocused ? '★' : '☆'}
                          </button>
                        )}
                      </div>
                    )
                  })
                )}
              </div>
            )}
          </div>

          <div className="mq-view-switch" role="group" aria-label="视图切换">
            <button
              type="button"
              className={`mq-view-btn ${viewMode === 'sectors' ? 'is-active' : ''}`}
              onClick={() => {
                setActiveTab('etfs')
                setViewMode('sectors')
              }}
            >
              按板块分类
            </button>
            <button
              type="button"
              className={`mq-view-btn ${viewMode === 'rotation' ? 'is-active' : ''}`}
              onClick={() => {
                setActiveTab('etfs')
                setViewMode('rotation')
              }}
            >
              板块轮动
            </button>
            <button
              type="button"
              className={`mq-view-btn ${viewMode === 'table' ? 'is-active' : ''}`}
              onClick={() => setViewMode('table')}
            >
              行情列表
            </button>
            <button
              type="button"
              className={`mq-view-btn ${viewMode === 'kline' ? 'is-active' : ''}`}
              onClick={() => setViewMode('kline')}
            >
              K线看盘
            </button>
          </div>

          <button
            type="button"
            className="mq-refresh-btn"
            disabled={refreshing}
            onClick={() => {
              void loadAll(true)
              if (viewMode === 'sectors' || viewMode === 'rotation') {
                setSectorRefreshSignal(n => n + 1)
              }
            }}
            title={board?.updatedAt ? `最近刷新：${board.updatedAt}` : '刷新实时报价'}
          >
            {refreshing ? '刷新中...' : '刷新'}
          </button>
        </div>
      </header>

      {!isSectorMode && activeTab === 'etfs' && board && board.etfs.length > 0 && (
        <div className="mq-etf-filterbar" aria-label="ETF 行业板块筛选与排序">
          <div className="mq-sector-pills" role="group" aria-label="ETF 行业板块">
            <button
              type="button"
              className={`mq-sector-btn ${growthMainlineOnly ? 'is-active' : ''}`}
              onClick={() => {
                setGrowthMainlineOnly(v => {
                  const next = !v
                  if (next) setEtfSector('全部')
                  return next
                })
              }}
              title="一键屏蔽地产/煤炭/传统周期，仅聚焦科技与AI、新能源与高端制造、医药创新及双创/纳指/恒科等结构性成长主线"
            >
              <span>聚焦成长主线</span>
              <span className="mq-sector-count">{growthMainlineCount}</span>
            </button>
            {etfSectorCounts.map(sec => (
              <button
                key={sec.key}
                type="button"
                className={`mq-sector-btn ${!growthMainlineOnly && etfSector === sec.key ? 'is-active' : ''}`}
                onClick={() => {
                  setGrowthMainlineOnly(false)
                  handleSelectEtfSector(sec.key)
                }}
              >
                <span>{sec.label}</span>
                <span className="mq-sector-count">{sec.count}</span>
              </button>
            ))}
          </div>

          <div className="mq-sort-group" role="group" aria-label="ETF 排序方式">
            <span className="mq-sort-label">排序</span>
            {(
              [
                { key: 'mcap', label: '按市值' },
                { key: 'amount', label: '按成交额' },
                { key: 'pct', label: '按涨跌' },
              ] as const
            ).map(opt => (
              <button
                key={opt.key}
                type="button"
                className={`mq-sort-btn ${etfSort === opt.key ? 'is-active' : ''}`}
                onClick={() => setEtfSort(opt.key)}
              >
                {opt.label}
              </button>
            ))}
          </div>
        </div>
      )}

      {!isSectorMode && activeTab === 'focus' && (
        <div className="mq-focus-toolbar" aria-label="重点关注添加与管理">
          <div className="mq-focus-toolbar-top">
            <div className="mq-focus-search-wrap">
              <form onSubmit={handleFocusSubmit} className="mq-search-form">
                <input
                  type="text"
                  value={focusInput}
                  onChange={e => setFocusInput(e.target.value)}
                  onFocus={() => {
                    if (focusHits.length > 0) setFocusOpen(true)
                  }}
                  onBlur={() => window.setTimeout(() => setFocusOpen(false), 180)}
                  placeholder="搜索并添加任意 A 股或 ETF 到重点关注（代码 / 名称 / 拼音，如 600519、寒武纪、510300）"
                  className="mq-search-input"
                  aria-label="搜索添加重点关注标的"
                />
                <button
                  type="submit"
                  className="mq-focus-add-btn"
                  disabled={focusPendingCode !== null}
                >
                  + 加入重点关注
                </button>
              </form>

              {focusOpen && (focusSearching || focusHits.length > 0) && (
                <div className="mq-search-dropdown" role="listbox">
                  {focusSearching && focusHits.length === 0 ? (
                    <div className="mq-search-empty">正在检索全市场 A 股与 ETF...</div>
                  ) : (
                    focusHits.map(hit => {
                      const key = hit.code.trim().toUpperCase()
                      const isFocused = focusedCodeSet.has(key)
                      return (
                        <button
                          key={`focus-${hit.assetType}-${hit.code}`}
                          type="button"
                          className="mq-search-item"
                          onMouseDown={e => {
                            e.preventDefault()
                            handleFocusPickHit(hit)
                          }}
                        >
                          <span className="mq-hit-code">{hit.code}</span>
                          <span className="mq-hit-name">{hit.name}</span>
                          <span className="mq-hit-tag">
                            {assetBadgeLabel(hit.assetType)} · {hit.tag}
                          </span>
                          <span className={`mq-focus-pick-pill ${isFocused ? 'is-focused' : ''}`}>
                            {isFocused ? '★ 已关注' : '+ 关注'}
                          </span>
                        </button>
                      )
                    })
                  )}
                </div>
              )}
            </div>

            <div className="mq-focus-meta">
              <span className="mq-focus-meta-count">
                已关注 <strong>{watchlist.length}</strong> / {FOCUS_MAX_ITEMS} 只
              </span>
              <span className="mq-focus-meta-sep">·</span>
              <span className="mq-focus-meta-tip">同步云端自选、日K与资金流持久化</span>
              {watchlist.length > 0 && (
                <button
                  type="button"
                  className={`mq-sector-btn ${showQuickPicker ? 'is-active' : ''}`}
                  onClick={() => setShowQuickPicker(v => !v)}
                >
                  {showQuickPicker ? '收起常用速选' : '+ 常用标的速选'}
                </button>
              )}
            </div>
          </div>

          {showQuickPicker && watchlist.length > 0 && (quickPickStocks.length > 0 || quickPickEtfs.length > 0) && (
            <div className="mq-quick-picker">
              {quickPickStocks.length > 0 && (
                <div className="mq-quick-row">
                  <span className="mq-quick-label">热门个股</span>
                  <div className="mq-quick-chips">
                    {quickPickStocks.map(q => {
                      const key = q.code.toUpperCase()
                      const isFocused = focusedCodeSet.has(key)
                      return (
                        <button
                          key={`qp-s-${q.code}`}
                          type="button"
                          className={`mq-quick-chip ${isFocused ? 'is-focused' : ''}`}
                          disabled={focusPendingCode === key}
                          onClick={() =>
                            void handleToggleFocus(
                              { code: q.code, name: q.name, assetType: 'STOCK' },
                              { selectAfterAdd: !isFocused },
                            )
                          }
                        >
                          <span>{isFocused ? '★' : '+'}</span>
                          <span>{q.name}</span>
                          <em className="mq-quick-code">{q.code}</em>
                        </button>
                      )
                    })}
                  </div>
                </div>
              )}
              {quickPickEtfs.length > 0 && (
                <div className="mq-quick-row">
                  <span className="mq-quick-label">旗舰 ETF</span>
                  <div className="mq-quick-chips">
                    {quickPickEtfs.map(q => {
                      const key = q.code.toUpperCase()
                      const isFocused = focusedCodeSet.has(key)
                      return (
                        <button
                          key={`qp-e-${q.code}`}
                          type="button"
                          className={`mq-quick-chip ${isFocused ? 'is-focused' : ''}`}
                          disabled={focusPendingCode === key}
                          onClick={() =>
                            void handleToggleFocus(
                              { code: q.code, name: q.name, assetType: 'ETF' },
                              { selectAfterAdd: !isFocused },
                            )
                          }
                        >
                          <span>{isFocused ? '★' : '+'}</span>
                          <span>{q.name}</span>
                          <em className="mq-quick-code">{q.code}</em>
                        </button>
                      )
                    })}
                  </div>
                </div>
              )}
            </div>
          )}
        </div>
      )}

      {focusToast && (
        <div className={`mq-focus-toast ${focusToast.tone === 'err' ? 'is-err' : 'is-ok'}`}>
          {focusToast.text}
        </div>
      )}

      {error && <div className="mq-error-banner">{error}</div>}

      {loading && !board && !isSectorMode ? (
        <div className="mq-loading-box">正在加载全市场行情列表与实时报价...</div>
      ) : viewMode === 'sectors' ? (
        <SectorBreakdownTable
          snapshot={sectorSnapshot}
          loading={sectorLoading}
          error={sectorError}
          mode="standalone"
          selectedDate={sectorDate}
          onChangeDate={setSectorDate}
          holdingCodes={holdingCodeSet}
          focusedCodes={focusedCodeSet}
          focusPendingCode={focusPendingCode}
          onToggleFocus={item => void handleToggleFocus(item)}
          onOpenKline={handleOpenSectorEtfKline}
        />
      ) : viewMode === 'rotation' ? (
        <SectorRotationPanel
          holdingCodes={holdingCodeSet}
          focusedCodes={focusedCodeSet}
          focusPendingCode={focusPendingCode}
          refreshSignal={sectorRefreshSignal}
          autoPollSignal={sectorAutoPollSignal}
          onToggleFocus={item => void handleToggleFocus(item)}
          onOpenKline={handleOpenSectorEtfKline}
        />
      ) : activeTab === 'focus' && watchlist.length === 0 ? (
        <section className="mq-focus-empty" aria-label="重点关注空状态引导">
          <div className="mq-focus-empty-title">尚未添加「重点关注」标的</div>
          <p className="mq-focus-empty-desc">
            可在上方搜索框输入任意 A 股代码 / 名称 / 拼音加入重点关注，或在任意 K 线看盘页点击右上角「☆ 重点关注」一键收藏；加入后自动同步至云端自选观察池，并开启收盘日 K 与资金流持久化跟踪。
          </p>
          {(quickPickStocks.length > 0 || quickPickEtfs.length > 0) && (
            <div className="mq-quick-picker is-inline">
              {quickPickStocks.length > 0 && (
                <div className="mq-quick-row">
                  <span className="mq-quick-label">速选龙头个股</span>
                  <div className="mq-quick-chips">
                    {quickPickStocks.map(q => (
                      <button
                        key={`empty-s-${q.code}`}
                        type="button"
                        className="mq-quick-chip"
                        disabled={focusPendingCode === q.code.toUpperCase()}
                        onClick={() =>
                          void handleToggleFocus(
                            { code: q.code, name: q.name, assetType: 'STOCK' },
                            { selectAfterAdd: true, onlyAdd: true },
                          )
                        }
                      >
                        <span>+</span>
                        <span>{q.name}</span>
                        <em className="mq-quick-code">{q.code}</em>
                      </button>
                    ))}
                  </div>
                </div>
              )}
              {quickPickEtfs.length > 0 && (
                <div className="mq-quick-row">
                  <span className="mq-quick-label">速选旗舰 ETF</span>
                  <div className="mq-quick-chips">
                    {quickPickEtfs.map(q => (
                      <button
                        key={`empty-e-${q.code}`}
                        type="button"
                        className="mq-quick-chip"
                        disabled={focusPendingCode === q.code.toUpperCase()}
                        onClick={() =>
                          void handleToggleFocus(
                            { code: q.code, name: q.name, assetType: 'ETF' },
                            { selectAfterAdd: true, onlyAdd: true },
                          )
                        }
                      >
                        <span>+</span>
                        <span>{q.name}</span>
                        <em className="mq-quick-code">{q.code}</em>
                      </button>
                    ))}
                  </div>
                </div>
              )}
            </div>
          )}
        </section>
      ) : viewMode === 'kline' ? (
        <div className="mq-terminal-host">
          <MarketKlineTerminal
            mode="embedded"
            activeCode={activeCode}
            items={currentSidebarItems}
            sidebarTitle={sidebarTitle}
            sidebarPlaceholder={
              activeTab === 'focus'
                ? '过滤已关注列表或搜全市场股票/ETF'
                : '过滤当前列表或输 6 位股票/ETF代码'
            }
            enableRemoteSearch={true}
            showGlobalSync={activeTab === 'global'}
            isAdmin={isAdmin}
            focusedCodes={focusedCodeSet}
            focusPendingCode={focusPendingCode}
            onToggleFocus={item => void handleToggleFocus(item)}
            onStrikeSaved={
              isDemoReadOnly
                ? undefined
                : updated => {
                    watchlistMutationSeqRef.current += 1
                    setWatchlist(updated)
                  }
            }
            onKlineLoaded={handleKlineLoaded}
            onSelectCode={handleSelectCode}
          />
        </div>
      ) : (
        <section className="mq-table-card" aria-label="行情列表视图">
          <div className="mq-table-head">
            <strong>{sidebarTitle}</strong>
            <span>共 {currentBoardRows.length} 项 · 点击任意一行直接进入专业 K 线看盘</span>
          </div>
          <div className="mq-table-wrap">
            <table className="mq-table">
              <thead>
                <tr>
                  <th>代码</th>
                  <th>名称</th>
                  <th>分类 / 类型</th>
                  <th className="mq-num">最新价</th>
                  <th className="mq-num">今日涨跌</th>
                  {showMarketCapCol && <th className="mq-num">市值规模</th>}
                  <th className="mq-num">
                    {activeTab === 'holdings'
                      ? '累计浮盈'
                      : activeTab === 'focus'
                        ? '心理击球位 / 备注'
                        : '成交额'}
                  </th>
                  <th className="mq-num">{activeTab === 'holdings' ? '成本价' : '溢价 / 时间'}</th>
                  <th className="mq-num">操作</th>
                </tr>
              </thead>
              <tbody>
                {currentBoardRows.map(row => {
                  const rowKey = row.code.trim().toUpperCase()
                  const canFocus = isFocusableCode(row.code, row.assetType)
                  const isFocused = focusedCodeSet.has(rowKey)
                  return (
                    <tr
                      key={row.code}
                      className={row.code === activeCode ? 'is-selected' : ''}
                      onClick={() => {
                        setActiveCode(row.code)
                        setViewMode('kline')
                      }}
                    >
                      <td className="mq-code">{row.code}</td>
                      <td className="mq-name">{row.name}</td>
                      <td>
                        <span className="mq-tag">{assetBadgeLabel(row.assetType)}</span>
                        <span className="mq-subtag">{row.tag}</span>
                      </td>
                      <td className={`mq-num mq-bold ${pctClass(row.pctChange)}`}>
                        {formatPrice(row.price, row.scale)}
                      </td>
                      <td className={`mq-num mq-bold ${pctClass(row.pctChange)}`}>
                        {formatSignedPct(row.pctChange)}
                      </td>
                      {showMarketCapCol && <td className="mq-num mq-bold">{row.marketCapLabel}</td>}
                      <td className="mq-num">{row.extraLabel}</td>
                      <td className="mq-num mq-muted">{row.extraSub}</td>
                      <td className="mq-num">
                        <div className="mq-row-actions">
                          {canFocus && (
                            <button
                              type="button"
                              className={`mq-row-focus-btn ${isFocused ? 'is-focused' : ''}`}
                              disabled={focusPendingCode === rowKey}
                              onClick={e => {
                                e.stopPropagation()
                                void handleToggleFocus({
                                  code: row.code,
                                  name: row.name,
                                  assetType: row.assetType,
                                })
                              }}
                              title={isFocused ? '从重点关注中移出' : '加入重点关注'}
                            >
                              {activeTab === 'focus'
                                ? '移出'
                                : isFocused
                                  ? '★ 已关注'
                                  : '☆ 关注'}
                            </button>
                          )}
                          <button
                            type="button"
                            className="mq-row-btn"
                            onClick={e => {
                              e.stopPropagation()
                              setActiveCode(row.code)
                              setViewMode('kline')
                            }}
                          >
                            看K线
                          </button>
                        </div>
                      </td>
                    </tr>
                  )
                })}
              </tbody>
            </table>
          </div>
        </section>
      )}

      <footer className="mq-disclaimer" role="note">
        数据与口径声明：本页行情、历史前复权 K 线、官方 PE 估值分位与资金流均汇总自免费公开数据源，仅用于客观行情观察与历史统计复核，不预测涨跌、不承诺收益、不设目标价，不构成任何投资建议或买卖依据。
      </footer>
    </div>
  )
}
