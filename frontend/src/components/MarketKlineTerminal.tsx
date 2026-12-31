import { useCallback, useEffect, useMemo, useRef, useState } from 'react'
import { createPortal } from 'react-dom'
import { Link } from 'react-router-dom'
import * as echarts from 'echarts/core'
import type { EChartsType } from 'echarts/core'
import type { EChartsOption, SeriesOption } from 'echarts'
import { BarChart, CandlestickChart, LineChart } from 'echarts/charts'
import {
  AxisPointerComponent,
  DataZoomComponent,
  GridComponent,
  MarkLineComponent,
  MarkPointComponent,
  TooltipComponent,
} from 'echarts/components'
import { CanvasRenderer } from 'echarts/renderers'
import {
  syncAllGlobalBenchmarks,
  type GlobalBenchmarkKlineView,
} from '../api/marketPulse'
import {
  fetchUniversalKline,
  searchMarketQuotes,
  type QuoteAssetType,
  type QuoteSearchHit,
} from '../api/marketQuotes'
import {
  togglePortfolioAlert,
  upsertPortfolioWatchlist,
  type WatchlistItemView,
} from '../api/portfolio'
import {
  canonicalKlineIdentity,
  type CanonicalKlineIdentity,
} from '../utils/marketWatchHelpers'
import {
  buildTerminalBars,
  alignDualFlowAxisBounds,
  computeBetweenBarsStats,
  computeHorizonRangeStats,
  computeMaSeriesMap,
  computePriceDistance,
  computeSinceBarStats,
  computeTightFlowAxisBounds,
  computeWindowIndices,
  formatCompactFlowYuan,
  formatCompactVol,
  formatPrice,
  formatSignedPct,
  formatSignedPrice,
  formatSignedUnits,
  invertSignedSqrt,
  signedSqrtTransform,
  type FlowScaleMode,
  type KlineTimeframe,
  type KlineWindowPreset,
  type TerminalBar,
} from '../utils/globalKlineTransform'
import {
  MA_MAX_COUNT,
  MA_MAX_PERIOD,
  MA_MIN_PERIOD,
  MA_QUICK_PRESETS,
  MA_STORAGE_KEY,
  addCustomMaPeriod,
  cloneDefaultMaConfigs,
  getMaColorSpec,
  removeMaPeriod,
  sanitizeMaConfigs,
  setMaVisibility,
  toggleAllMaVisibility,
  toggleQuickMaPreset,
  updateMaPeriod,
  type MaConfigItem,
} from '../utils/klineMaConfig'
import {
  buildAnchorSummaryTooltip,
  formatRoePct,
  formatValuationNum,
  formatValuationWindowTooltip,
  hasValidHorizonWindows,
  pePbSignalTone,
  resolveValuationBarMode,
  roeQualityBadge,
  valuationAnchorTone,
  type ValuationBarMetric,
} from '../utils/klineValuationView'
import { safeGetJson, safeSetItem } from '../utils/safeStorage'
import './MarketKlineTerminal.css'

echarts.use([
  CandlestickChart,
  LineChart,
  BarChart,
  GridComponent,
  TooltipComponent,
  AxisPointerComponent,
  DataZoomComponent,
  MarkLineComponent,
  MarkPointComponent,
  CanvasRenderer,
])

export interface KlineSidebarItem {
  code: string
  name: string
  subtitle?: string
  tooltip?: string
  assetType?: QuoteAssetType
  price?: number | null
  pctChange?: number | null
  priceScale?: number
  costPrice?: number | null
  targetBuyPrice?: number | null
  badge?: string
}

export interface FocusTogglePayload {
  code: string
  name: string
  assetType?: QuoteAssetType
}

interface Props {
  mode: 'modal' | 'embedded'
  open?: boolean
  activeCode: string | null
  items: KlineSidebarItem[]
  sidebarTitle?: string
  sidebarPlaceholder?: string
  enableRemoteSearch?: boolean
  showGlobalSync?: boolean
  isAdmin?: boolean
  focusedCodes?: ReadonlySet<string>
  focusPendingCode?: string | null
  onToggleFocus?: (item: FocusTogglePayload) => void
  onStrikeSaved?: (updatedWatchlist: WatchlistItemView[]) => void
  onKlineLoaded?: (view: GlobalBenchmarkKlineView, assetType?: QuoteAssetType) => void
  onSelectCode: (code: string, extraItem?: KlineSidebarItem) => void
  onClose?: () => void
}

type TerminalTheme = 'dark' | 'light'

interface TerminalPalette {
  bgCanvas: string
  border: string
  borderStrong: string
  grid: string
  text: string
  text2: string
  muted: string
  up: string
  down: string
  amber: string
  ma5: string
  ma10: string
  ma20: string
  ma40: string
  ma60: string
  ma120: string
  ma250: string
  maExtra: string
  zoomFill: string
  zoomLine: string
  crosshair: string
  axisLabelBg: string
  onVivid: string
}

const TIMEFRAMES: { key: KlineTimeframe; label: string; unit: string; shortTag: string }[] = [
  { key: 'day', label: '日', unit: '日', shortTag: '日K' },
  { key: 'week', label: '周', unit: '周', shortTag: '周K' },
  { key: 'month', label: '月', unit: '月', shortTag: '月K' },
]

const WINDOW_PRESETS: { key: KlineWindowPreset; label: string }[] = [
  { key: 'all', label: '全部' },
  { key: '5y', label: '5年' },
  { key: '3y', label: '3年' },
  { key: '2y', label: '2年' },
  { key: '1y', label: '1年' },
  { key: '120', label: '120根' },
]

function pctTone(v: number | null | undefined): string {
  if (v === null || v === undefined || !Number.isFinite(v) || v === 0) return 'is-flat'
  return v > 0 ? 'is-up' : 'is-down'
}

function cmpPrevTone(v: number | null | undefined, prev: number | null | undefined): string {
  if (v === null || v === undefined || prev === null || prev === undefined) return ''
  if (v > prev) return 'is-up'
  if (v < prev) return 'is-down'
  return ''
}

function positionTone(key: string | undefined): string {
  if (key === 'LOW') return 'is-low'
  if (key === 'HIGH') return 'is-high'
  if (key === 'NEUTRAL') return 'is-mid'
  return ''
}

function trendTone(key: string | undefined): string {
  if (key === 'UP') return 'is-up'
  if (key === 'DOWN') return 'is-down'
  return 'is-mid'
}

function pePercentileTone(val: number | null | undefined): string {
  if (val === null || val === undefined || !Number.isFinite(val)) return ''
  if (val <= 30) return 'is-low'
  if (val >= 70) return 'is-high'
  return 'is-mid'
}

function peZoneTone(zone: string | undefined): string {
  if (zone === 'LOW') return 'is-low'
  if (zone === 'HIGH') return 'is-high'
  if (zone === 'DIVERGE') return 'is-diverge'
  if (zone === 'MID') return 'is-mid'
  return ''
}

function formatPe(val: number | null | undefined, digits = 2): string {
  if (val === null || val === undefined || !Number.isFinite(val)) return '--'
  return val.toFixed(digits)
}

function isChinaIntradayNow(): boolean {
  const now = new Date()
  // 换算至北京时间（UTC+8）
  const bj = new Date(now.getTime() + (now.getTimezoneOffset() + 480) * 60_000)
  const day = bj.getDay()
  if (day === 0 || day === 6) return false
  const mins = bj.getHours() * 60 + bj.getMinutes()
  return (mins >= 9 * 60 + 20 && mins <= 11 * 60 + 35) || (mins >= 13 * 60 && mins <= 15 * 60 + 6)
}

function guessPriceScale(item: KlineSidebarItem | null, data: GlobalBenchmarkKlineView | null): number {
  if (data?.priceScale) return data.priceScale
  if (item?.priceScale) return item.priceScale
  if (item?.code === 'fx_susdcnh') return 4
  if (item?.assetType === 'ETF') return 3
  return 2
}

function assetTypeLabel(type?: QuoteAssetType): string {
  if (type === 'ETF') return 'ETF'
  if (type === 'STOCK') return '个股'
  if (type === 'INDEX') return '指数'
  if (type === 'GLOBAL') return '全球'
  return '标的'
}

function isFocusableEquityCode(code: string | null | undefined, assetType?: QuoteAssetType): boolean {
  const id = canonicalKlineIdentity(code, assetType)
  return Boolean(id && id.bareEquityCode && (id.assetType === 'STOCK' || id.assetType === 'ETF'))
}

function readTerminalPalette(el: HTMLElement): TerminalPalette {
  const cs = getComputedStyle(el)
  const v = (name: string) => cs.getPropertyValue(name).trim()
  return {
    bgCanvas: v('--kterm-bg-canvas'),
    border: v('--kterm-border'),
    borderStrong: v('--kterm-border-strong'),
    grid: v('--kterm-grid'),
    text: v('--kterm-text'),
    text2: v('--kterm-text-2'),
    muted: v('--kterm-muted'),
    up: v('--kterm-up'),
    down: v('--kterm-down'),
    amber: v('--kterm-amber'),
    ma5: v('--kterm-ma5'),
    ma10: v('--kterm-ma10'),
    ma20: v('--kterm-ma20'),
    ma40: v('--kterm-ma40'),
    ma60: v('--kterm-ma60'),
    ma120: v('--kterm-ma120'),
    ma250: v('--kterm-ma250'),
    maExtra: v('--kterm-ma-extra'),
    zoomFill: v('--kterm-zoom-fill'),
    zoomLine: v('--kterm-zoom-line'),
    crosshair: v('--kterm-crosshair'),
    axisLabelBg: v('--kterm-axis-label-bg'),
    onVivid: v('--kterm-on-vivid'),
  }
}

export default function MarketKlineTerminal({
  mode,
  open = true,
  activeCode,
  items,
  sidebarTitle = '行情列表',
  sidebarPlaceholder = '搜索代码 / 名称 / 拼音',
  enableRemoteSearch = true,
  showGlobalSync = false,
  isAdmin = false,
  focusedCodes,
  focusPendingCode = null,
  onToggleFocus,
  onStrikeSaved,
  onKlineLoaded,
  onSelectCode,
  onClose,
}: Props) {
  const isVisible = mode === 'embedded' ? true : open && activeCode !== null
  const [chartTheme, setChartTheme] = useState<TerminalTheme>('dark')
  const [isMaximized, setIsMaximized] = useState(false)
  const [isFullscreen, setIsFullscreen] = useState(false)
  const [showSidebar, setShowSidebar] = useState(() =>
    typeof window !== 'undefined' ? window.innerWidth >= 900 : true,
  )
  const [showBriefing, setShowBriefing] = useState(() =>
    typeof window !== 'undefined' ? window.innerWidth >= 1340 : false,
  )
  const [searchQuery, setSearchQuery] = useState('')
  const [remoteHits, setRemoteHits] = useState<QuoteSearchHit[]>([])
  const [searchingRemote, setSearchingRemote] = useState(false)
  const [timeframe, setTimeframe] = useState<KlineTimeframe>('day')
  const [windowPreset, setWindowPreset] = useState<KlineWindowPreset>('1y')
  const [maConfigs, setMaConfigs] = useState<MaConfigItem[]>(() =>
    sanitizeMaConfigs(safeGetJson<MaConfigItem[]>(MA_STORAGE_KEY)),
  )
  const savedVisibleMaPeriodsRef = useRef<Set<number>>(
    new Set(maConfigs.filter(m => m.visible).map(m => m.period)),
  )
  const [maEditorOpen, setMaEditorOpen] = useState(false)
  const [newMaInput, setNewMaInput] = useState('')
  const [maEditDrafts, setMaEditDrafts] = useState<Record<number, string>>({})
  const [maEditorError, setMaEditorError] = useState('')
  const maEditorWrapRef = useRef<HTMLDivElement | null>(null)

  useEffect(() => {
    safeSetItem(MA_STORAGE_KEY, JSON.stringify(maConfigs))
  }, [maConfigs])

  useEffect(() => {
    if (!maEditorOpen) return
    const onDocDown = (e: MouseEvent) => {
      const t = e.target as Node | null
      if (maEditorWrapRef.current?.contains(t)) return
      setMaEditorOpen(false)
      setMaEditorError('')
      setMaEditDrafts({})
    }
    document.addEventListener('mousedown', onDocDown)
    return () => document.removeEventListener('mousedown', onDocDown)
  }, [maEditorOpen])

  const anyMaVisible = maConfigs.some(m => m.visible)
  const handleToggleAllMa = useCallback(() => {
    setMaConfigs(prev => {
      const { next, nextSavedPeriods } = toggleAllMaVisibility(prev, savedVisibleMaPeriodsRef.current)
      savedVisibleMaPeriodsRef.current = nextSavedPeriods
      return next
    })
  }, [])
  const handleAddCustomMa = useCallback(() => {
    const res = addCustomMaPeriod(maConfigs, newMaInput)
    if (res.error) {
      setMaEditorError(res.error)
      return
    }
    setMaConfigs(res.next)
    setNewMaInput('')
    setMaEditorError('')
  }, [maConfigs, newMaInput])
  const handleCommitMaPeriodEdit = useCallback(
    (oldPeriod: number) => {
      const draft = maEditDrafts[oldPeriod]
      if (draft === undefined) return
      const res = updateMaPeriod(maConfigs, oldPeriod, draft)
      if (res.error) {
        setMaEditorError(res.error)
        return
      }
      setMaConfigs(res.next)
      setMaEditorError('')
      setMaEditDrafts(prev => {
        const copy = { ...prev }
        delete copy[oldPeriod]
        return copy
      })
    },
    [maConfigs, maEditDrafts],
  )
  const handleRemoveMa = useCallback(
    (period: number) => {
      const res = removeMaPeriod(maConfigs, period)
      if (res.error) {
        setMaEditorError(res.error)
        return
      }
      setMaConfigs(res.next)
      setMaEditorError('')
    },
    [maConfigs],
  )
  const handleTogglePresetMa = useCallback(
    (period: number) => {
      const res = toggleQuickMaPreset(maConfigs, period)
      if (res.error) {
        setMaEditorError(res.error)
        return
      }
      setMaConfigs(res.next)
      setMaEditorError('')
    },
    [maConfigs],
  )
  const handleResetDefaultMa = useCallback(() => {
    const defaults = cloneDefaultMaConfigs()
    setMaConfigs(defaults)
    savedVisibleMaPeriodsRef.current = new Set(defaults.map(d => d.period))
    setMaEditDrafts({})
    setNewMaInput('')
    setMaEditorError('')
  }, [])
  const [showSubPane, setShowSubPane] = useState(true)
  const [showFlowPane, setShowFlowPane] = useState(true)
  const [flowScaleMode, setFlowScaleMode] = useState<FlowScaleMode>('compress')
  const [showCostLine, setShowCostLine] = useState(true)
  const [showStrikeLine, setShowStrikeLine] = useState(true)
  const [showPeBand, setShowPeBand] = useState(false)
  const [valBarMetric, setValBarMetric] = useState<ValuationBarMetric>('pe')
  const [localStrikeByCode, setLocalStrikeByCode] = useState<Record<string, number>>({})
  const [savingStrike, setSavingStrike] = useState(false)
  const [disabledAlertPrompt, setDisabledAlertPrompt] = useState<{
    alertId: number | null
    code: string
    priceText: string
    message: string
    externalPushNote: string | null
  } | null>(null)
  const [enablingDisabledAlert, setEnablingDisabledAlert] = useState(false)

  const [loading, setLoading] = useState(false)
  const [syncing, setSyncing] = useState(false)
  const [syncNotice, setSyncNotice] = useState('')
  const [error, setError] = useState('')
  const [loadedRecord, setLoadedRecord] = useState<{
    key: string
    view: GlobalBenchmarkKlineView
  } | null>(null)
  const [hoverIndex, setHoverIndex] = useState<number | null>(null)
  const [hoverPrice, setHoverPrice] = useState<number | null>(null)
  const [pinnedAnchor, setPinnedAnchor] = useState<{
    index: number
    price: number
    sourceLabel: string
  } | null>(null)

  const cacheRef = useRef<Map<string, { data: GlobalBenchmarkKlineView; fetchedAt: number }>>(new Map())
  const loadReqSeqRef = useRef<number>(0)
  const activeKeyRef = useRef<string | null>(null)
  const hoverMoveRafRef = useRef<number | null>(null)
  const pendingHoverPriceRef = useRef<number | null>(null)
  const flowRetrySetRef = useRef<Set<string>>(new Set())
  const shellRef = useRef<HTMLDivElement | null>(null)
  const chartHostRef = useRef<HTMLDivElement | null>(null)
  const chartInstRef = useRef<EChartsType | null>(null)
  const barsRef = useRef<TerminalBar[]>([])
  const barsLengthRef = useRef<number>(0)
  const hoverIndexRef = useRef<number | null>(null)
  const hoverPriceRef = useRef<number | null>(null)
  const pinnedAnchorRef = useRef<{ index: number; price: number; sourceLabel: string } | null>(null)
  const latestPriceRef = useRef<number | null>(null)
  const scaleRef = useRef<number>(2)
  const dragStartRef = useRef<{ x: number; y: number } | null>(null)
  const manualZoomRef = useRef<{ start: number; end: number } | null>(null)

  useEffect(() => {
    hoverIndexRef.current = hoverIndex
  }, [hoverIndex])

  useEffect(() => {
    hoverPriceRef.current = hoverPrice
  }, [hoverPrice])

  useEffect(() => {
    pinnedAnchorRef.current = pinnedAnchor
  }, [pinnedAnchor])

  const filteredItems = useMemo(() => {
    const q = searchQuery.trim().toLowerCase()
    if (!q) return items
    return items.filter(
      b =>
        b.name.toLowerCase().includes(q) ||
        b.code.toLowerCase().includes(q) ||
        (b.subtitle ?? '').toLowerCase().includes(q),
    )
  }, [items, searchQuery])

  // 左侧栏全市场远程股票/ETF/指数查找（防抖 220ms）
  useEffect(() => {
    if (!isVisible || !enableRemoteSearch) {
      setRemoteHits([])
      return
    }
    const q = searchQuery.trim()
    if (!q) {
      setRemoteHits([])
      setSearchingRemote(false)
      return
    }
    let cancelled = false
    const timer = window.setTimeout(async () => {
      setSearchingRemote(true)
      try {
        const list = await searchMarketQuotes(q, 10)
        if (!cancelled) {
          const localSet = new Set(filteredItems.map(it => it.code.toUpperCase()))
          setRemoteHits(list.filter(h => !localSet.has(h.code.toUpperCase())))
        }
      } catch {
        if (!cancelled) setRemoteHits([])
      } finally {
        if (!cancelled) setSearchingRemote(false)
      }
    }, 220)
    return () => {
      cancelled = true
      window.clearTimeout(timer)
    }
  }, [isVisible, enableRemoteSearch, searchQuery, filteredItems])

  const activeItem = useMemo(() => {
    if (!activeCode) return null
    const targetUpper = activeCode.trim().toUpperCase()
    const exactMatch = items.find(b => b.code.trim().toUpperCase() === targetUpper)
    if (exactMatch) return exactMatch
    const targetId = canonicalKlineIdentity(activeCode)
    if (!targetId) return null
    return (
      items.find(b => canonicalKlineIdentity(b.code, b.assetType)?.key === targetId.key) ?? null
    )
  }, [items, activeCode])

  const activeIdentity = useMemo(
    () => canonicalKlineIdentity(activeCode, activeItem?.assetType),
    [activeCode, activeItem?.assetType],
  )
  const activeKey = activeIdentity?.key ?? null

  useEffect(() => {
    activeKeyRef.current = activeKey
  }, [activeKey])

  const dataMatchesActive = Boolean(activeKey && loadedRecord && loadedRecord.key === activeKey)
  const data: GlobalBenchmarkKlineView | null = dataMatchesActive ? loadedRecord!.view : null

  const loadCode = useCallback(
    async (identity: CanonicalKlineIdentity, bypassCache = false, silent = false) => {
      const reqSeq = ++loadReqSeqRef.current
      const ttlMs = isChinaIntradayNow() ? 20_000 : 5 * 60_000
      if (!silent) {
        setDisabledAlertPrompt(null)
      }
      if (!bypassCache) {
        const hit = cacheRef.current.get(identity.key)
        if (hit && Date.now() - hit.fetchedAt < ttlMs) {
          setLoadedRecord({ key: identity.key, view: hit.data })
          onKlineLoaded?.(hit.data, identity.assetType)
          setError('')
          setLoading(false)
          if (!silent) {
            setHoverIndex(null)
            setHoverPrice(null)
            setPinnedAnchor(null)
          }
          return
        }
      }
      if (!silent) {
        // 切换标的且未命中缓存时立即隔离旧标的画布、读数与锚点，杜绝串标展示或错写击球价
        setLoadedRecord(prev => (prev?.key === identity.key ? prev : null))
        setHoverIndex(null)
        setHoverPrice(null)
        setPinnedAnchor(null)
        setLoading(true)
        setError('')
      }
      try {
        const res = await fetchUniversalKline(identity.queryCode, 'all')
        if (reqSeq !== loadReqSeqRef.current || activeKeyRef.current !== identity.key) return
        if (res.code === 200 && res.data) {
          cacheRef.current.set(identity.key, { data: res.data, fetchedAt: Date.now() })
          setLoadedRecord({ key: identity.key, view: res.data })
          onKlineLoaded?.(res.data, identity.assetType)
          setError('')
          if (!silent) setHoverIndex(null)
        } else if (!silent) {
          setLoadedRecord(null)
          setPinnedAnchor(null)
          setError(res.message || '加载标的 K 线失败')
        }
      } catch (e) {
        if (reqSeq !== loadReqSeqRef.current || activeKeyRef.current !== identity.key) return
        if (!silent) {
          setLoadedRecord(null)
          setPinnedAnchor(null)
          setError(e instanceof Error ? e.message : '加载标的 K 线失败')
        }
      } finally {
        if (!silent && reqSeq === loadReqSeqRef.current) setLoading(false)
      }
    },
    [onKlineLoaded],
  )

  useEffect(() => {
    if (!isVisible || !activeIdentity) return
    activeKeyRef.current = activeIdentity.key
    void loadCode(activeIdentity, false, false)
  }, [isVisible, activeIdentity, loadCode])

  // 交易日盘中（09:20–11:35 / 13:00–15:06）每 30 秒静默刷新当前 K 线当日实时柱（不打断缩放与十字星）
  useEffect(() => {
    if (!isVisible || !activeIdentity) return
    const timer = window.setInterval(() => {
      if (typeof document !== 'undefined' && document.visibilityState !== 'visible') return
      if (!isChinaIntradayNow()) return
      void loadCode(activeIdentity, true, true)
    }, 30_000)
    return () => window.clearInterval(timer)
  }, [isVisible, activeIdentity, loadCode])

  const { bars, hasVolume, hasCapitalFlow } = useMemo(
    () => buildTerminalBars(data?.bars ?? [], timeframe),
    [data?.bars, timeframe],
  )
  const maSeriesMap = useMemo(
    () => computeMaSeriesMap(bars, maConfigs.map(m => m.period)),
    [bars, maConfigs],
  )
  const capitalFlow = data?.capitalFlow ?? null
  const flowSupported = Boolean(capitalFlow?.supported)
  const renderFlowPane = flowSupported && showFlowPane
  const latestFlowBar = useMemo(() => {
    for (let i = bars.length - 1; i >= 0; i--) {
      if (bars[i].netFlowYuan !== null) return bars[i]
    }
    return null
  }, [bars])

  // 当后端对该标的支持资金流且本地空白或滞后（后端已触发后台温和回补）时，自动静默刷新一次
  useEffect(() => {
    if (!isVisible || !activeIdentity || !dataMatchesActive) return
    if (!capitalFlow?.supported) return
    const prevTradingDate = bars.length >= 2 ? bars[bars.length - 2].tradeDate : null
    const isStale =
      !capitalFlow.hasData ||
      (prevTradingDate !== null &&
        (!capitalFlow.latestDate || capitalFlow.latestDate < prevTradingDate))
    if (!isStale) return
    if (flowRetrySetRef.current.has(activeIdentity.key)) return
    flowRetrySetRef.current.add(activeIdentity.key)
    const timer = window.setTimeout(() => {
      void loadCode(activeIdentity, true, true)
    }, capitalFlow.hasData ? 8_000 : 5_000)
    return () => window.clearTimeout(timer)
  }, [
    isVisible,
    activeIdentity,
    dataMatchesActive,
    capitalFlow?.supported,
    capitalFlow?.hasData,
    capitalFlow?.latestDate,
    bars,
    loadCode,
  ])

  useEffect(() => {
    barsRef.current = bars
  }, [bars])

  useEffect(() => {
    barsLengthRef.current = bars.length
    manualZoomRef.current = null
    setHoverIndex(null)
    setHoverPrice(null)
    setPinnedAnchor(null)
  }, [bars.length, activeKey, timeframe])

  useEffect(() => {
    setValBarMetric('pe')
  }, [activeKey])

  const scale = guessPriceScale(activeItem, data)
  const costPrice = activeItem?.costPrice != null && activeItem.costPrice > 0 ? activeItem.costPrice : null
  const activeCodeUpper = (activeIdentity?.bareEquityCode ?? activeCode ?? '').trim().toUpperCase()
  const strikePrice = useMemo(() => {
    const localVal = activeCodeUpper ? localStrikeByCode[activeCodeUpper] : undefined
    if (localVal != null && localVal > 0) return localVal
    return activeItem?.targetBuyPrice != null && activeItem.targetBuyPrice > 0 ? activeItem.targetBuyPrice : null
  }, [activeCodeUpper, localStrikeByCode, activeItem?.targetBuyPrice])

  // 静态 EPS 反推 PE 估值参考价格带（优先取近 5 年/10 年覆盖窗口，亏损/极端高 PE 自动隐藏）
  const peBandLines = useMemo(() => {
    const pv = data?.peValuation
    const curPrice = bars.length > 0 ? bars[bars.length - 1]?.close : data?.latestPrice
    if (!pv || !pv.available || !pv.hasHistory || !pv.currentPe || pv.currentPe <= 0 || pv.currentPe > 300) {
      return null
    }
    if (!curPrice || !Number.isFinite(curPrice) || curPrice <= 0) return null
    const windows = pv.windows ?? []
    const win =
      windows.find(w => w.years === 5 && w.covered && w.medianPe && w.minPe) ??
      windows.find(w => w.years === 10 && w.covered && w.medianPe && w.minPe) ??
      windows.find(w => w.covered && w.medianPe && w.minPe)
    if (!win || !win.medianPe || !win.minPe || win.medianPe <= 0 || win.minPe <= 0) return null
    const medianPrice = curPrice * (win.medianPe / pv.currentPe)
    const lowPe = win.minPe + (win.medianPe - win.minPe) * 0.45
    const lowPrice = curPrice * (lowPe / pv.currentPe)
    if (
      !Number.isFinite(medianPrice) ||
      !Number.isFinite(lowPrice) ||
      medianPrice < curPrice * 0.25 ||
      medianPrice > curPrice * 3.0 ||
      lowPrice < curPrice * 0.2
    ) {
      return null
    }
    return {
      windowLabel: win.label || `${win.years}年`,
      medianPe: win.medianPe,
      lowPe,
      medianPrice,
      lowPrice,
    }
  }, [data?.peValuation, data?.latestPrice, bars])

  const latestBar: TerminalBar | null = bars.length > 0 ? bars[bars.length - 1] : null
  const pinnedIndex: number | null =
    pinnedAnchor !== null &&
    Number.isInteger(pinnedAnchor.index) &&
    pinnedAnchor.index >= 0 &&
    pinnedAnchor.index < bars.length
      ? pinnedAnchor.index
      : null
  const safeHoverIndex: number | null =
    hoverIndex !== null && Number.isInteger(hoverIndex) && hoverIndex >= 0 && hoverIndex < bars.length
      ? hoverIndex
      : null
  const activeIndex: number =
    safeHoverIndex !== null
      ? safeHoverIndex
      : pinnedIndex !== null
        ? pinnedIndex
        : bars.length - 1
  const activeBar: TerminalBar | null =
    activeIndex >= 0 && activeIndex < bars.length ? bars[activeIndex] : latestBar
  const activeMaValues = useMemo(() => {
    const out = new Map<number, number | null>()
    for (const m of maConfigs) {
      const series = maSeriesMap.get(m.period)
      const val = series && activeIndex >= 0 && activeIndex < series.length ? series[activeIndex] : null
      out.set(m.period, val ?? null)
    }
    return out
  }, [maConfigs, maSeriesMap, activeIndex])
  const isShowingLatest = activeBar !== null && latestBar !== null && activeIndex === bars.length - 1
  const activeTfMeta = TIMEFRAMES.find(t => t.key === timeframe) ?? TIMEFRAMES[0]
  const pinnedBar: TerminalBar | null =
    pinnedIndex !== null ? bars[pinnedIndex] : null

  const handleSetPinnedAsStrike = useCallback(async () => {
    // 严格校验图表数据与当前选中标的完全匹配，禁止串标写入击球价与提醒
    if (!dataMatchesActive || !data || !activeIdentity || !activeIdentity.bareEquityCode || !pinnedAnchor || savingStrike) {
      return
    }
    if (activeIdentity.assetType !== 'ETF' && activeIdentity.assetType !== 'STOCK') {
      return
    }
    const clean = activeIdentity.bareEquityCode
    const target = Number(pinnedAnchor.price.toFixed(scale >= 3 ? 4 : 2))
    if (!Number.isFinite(target) || target <= 0) return
    setSavingStrike(true)
    setDisabledAlertPrompt(null)
    setSyncNotice('')
    setError('')
    try {
      const assetType: 'ETF' | 'STOCK' = activeIdentity.assetType === 'ETF' ? 'ETF' : 'STOCK'
      const updated = await upsertPortfolioWatchlist({
        rawCode: clean,
        assetType,
        name: data.name || activeItem?.name || clean,
        targetBuyPrice: target,
        createPriceAlert: true,
        note: `K线锚定击球位（${pinnedBar?.tradeDate ?? ''}）`,
      })
      setLocalStrikeByCode(prev => ({ ...prev, [clean.toUpperCase()]: target }))
      setShowStrikeLine(true)
      onStrikeSaved?.(updated)

      const savedItem = updated.find(w => w.rawCode.toUpperCase() === clean.toUpperCase())
      const alertStatus = savedItem?.priceAlertStatus
      const pushSuffix =
        savedItem?.externalPushReady === false && savedItem.externalPushNote
          ? `（${savedItem.externalPushNote}）`
          : ''

      if (alertStatus === 'CREATED') {
        setSyncNotice(`已将 ${formatPrice(target, scale)} 设为「心理击球位」并建立现价跌破提醒 ✓${pushSuffix}`)
      } else if (alertStatus === 'ALREADY_ACTIVE') {
        setSyncNotice(
          `已将 ${formatPrice(target, scale)} 设为「心理击球位」（该价位已存在生效中的提醒，无需重复创建）${pushSuffix}`,
        )
      } else if (alertStatus === 'EXISTING_DISABLED') {
        setDisabledAlertPrompt({
          alertId: savedItem?.priceAlertId ?? null,
          code: clean,
          priceText: formatPrice(target, scale),
          message:
            savedItem?.priceAlertMessage ||
            `击球价 ${formatPrice(target, scale)} 已保存，但该价位已有一条已停用的提醒，目前不会触发通知`,
          externalPushNote:
            savedItem?.externalPushReady === false ? (savedItem.externalPushNote ?? null) : null,
        })
      } else {
        setError(
          savedItem?.priceAlertMessage ||
            `击球价 ${formatPrice(target, scale)} 已保存，但到价提醒创建失败，请前往「我的持仓」手动核对`,
        )
      }
    } catch (err) {
      setError(err instanceof Error ? err.message : '设置击球位失败（请确认已登录正式账号）')
    } finally {
      setSavingStrike(false)
    }
  }, [
    dataMatchesActive,
    data,
    activeIdentity,
    activeItem?.name,
    pinnedAnchor,
    pinnedBar?.tradeDate,
    scale,
    savingStrike,
    onStrikeSaved,
  ])

  const handleEnableDisabledStrikeAlert = useCallback(async () => {
    if (!disabledAlertPrompt?.alertId || enablingDisabledAlert) return
    setEnablingDisabledAlert(true)
    setError('')
    try {
      await togglePortfolioAlert(disabledAlertPrompt.alertId, true)
      const pushSuffix = disabledAlertPrompt.externalPushNote
        ? `（${disabledAlertPrompt.externalPushNote}）`
        : ''
      setSyncNotice(
        `已重新启用 ${disabledAlertPrompt.code} 在 ${disabledAlertPrompt.priceText} 的到价提醒 ✓${pushSuffix}`,
      )
      setDisabledAlertPrompt(null)
    } catch (err) {
      setError(err instanceof Error ? err.message : '重新启用提醒失败，请前往「我的持仓」手动启用')
    } finally {
      setEnablingDisabledAlert(false)
    }
  }, [disabledAlertPrompt, enablingDisabledAlert])
  // 与主图最右侧现价虚线标签 100% 统一使用最新一根 K 线收盘/实时价，杜绝测距分母与图上现价错位
  const latestChartPrice: number | null =
    latestBar && Number.isFinite(latestBar.close) && latestBar.close > 0
      ? latestBar.close
      : data?.latestPrice && Number.isFinite(data.latestPrice) && data.latestPrice > 0
        ? data.latestPrice
        : null

  useEffect(() => {
    latestPriceRef.current = latestChartPrice
    scaleRef.current = scale
  }, [latestChartPrice, scale])

  const activeCompareBase = useMemo(() => {
    if (hoverPrice !== null && Number.isFinite(hoverPrice) && hoverPrice > 0) {
      return { price: hoverPrice, label: '点位' }
    }
    if (pinnedAnchor !== null && activeIndex === pinnedAnchor.index && pinnedAnchor.price > 0) {
      return { price: pinnedAnchor.price, label: pinnedAnchor.sourceLabel }
    }
    if (activeBar && Number.isFinite(activeBar.close) && activeBar.close > 0) {
      return { price: activeBar.close, label: '收盘' }
    }
    return null
  }, [hoverPrice, pinnedAnchor, activeIndex, activeBar])

  const sinceLatestStats = useMemo(
    () =>
      computeSinceBarStats(
        bars,
        activeIndex,
        latestChartPrice,
        activeCompareBase?.price ?? null,
        activeCompareBase?.label ?? '收盘',
      ),
    [bars, activeIndex, latestChartPrice, activeCompareBase],
  )
  const horizonRange = useMemo(
    () => computeHorizonRangeStats(data?.bars ?? [], windowPreset, latestChartPrice),
    [data?.bars, windowPreset, latestChartPrice],
  )
  const latestCursorStats = useMemo(
    () =>
      isShowingLatest && hoverPrice !== null && latestChartPrice !== null
        ? computePriceDistance(latestChartPrice, hoverPrice)
        : null,
    [isShowingLatest, hoverPrice, latestChartPrice],
  )
  const betweenPinnedStats = useMemo(() => {
    if (pinnedAnchor === null || hoverIndex === null) return null
    if (hoverIndex < 0 || hoverIndex >= bars.length) return null
    const targetPrice =
      hoverPrice !== null && Number.isFinite(hoverPrice) && hoverPrice > 0
        ? hoverPrice
        : bars[hoverIndex].close
    return computeBetweenBarsStats(
      bars,
      pinnedAnchor.index,
      hoverIndex,
      pinnedAnchor.price,
      targetPrice,
    )
  }, [bars, pinnedAnchor, hoverIndex, hoverPrice])

  const handlePinOhlcPrice = useCallback(
    (price: number | null | undefined, sourceLabel: string) => {
      if (price === null || price === undefined || !Number.isFinite(price) || price <= 0) return
      if (activeIndex < 0 || activeIndex >= bars.length) return
      const pow = Math.pow(10, scale)
      const rounded = Math.round(price * pow) / pow
      setPinnedAnchor(prev =>
        prev &&
        prev.index === activeIndex &&
        Math.abs(prev.price - rounded) < 1 / (pow * 10) &&
        prev.sourceLabel === sourceLabel
          ? null
          : { index: activeIndex, price: rounded, sourceLabel },
      )
    },
    [activeIndex, bars.length, scale],
  )

  const applyZoomPreset = useCallback(
    (preset: KlineWindowPreset) => {
      manualZoomRef.current = null
      setWindowPreset(preset)
      const inst = chartInstRef.current
      if (!inst || bars.length === 0) return
      const { startIndex, endIndex } = computeWindowIndices(bars.length, timeframe, preset)
      inst.dispatchAction({
        type: 'dataZoom',
        dataZoomIndex: 0,
        startValue: startIndex,
        endValue: endIndex,
      })
    },
    [bars.length, timeframe],
  )

  const handleJumpLatest = useCallback(() => {
    manualZoomRef.current = null
    const inst = chartInstRef.current
    if (!inst || bars.length === 0) return
    const { startIndex, endIndex } = computeWindowIndices(bars.length, timeframe, windowPreset)
    inst.dispatchAction({
      type: 'dataZoom',
      dataZoomIndex: 0,
      startValue: startIndex,
      endValue: endIndex,
    })
    setHoverIndex(null)
    setHoverPrice(null)
    setPinnedAnchor(null)
  }, [bars.length, timeframe, windowPreset])

  const handleSyncGlobalAll = async () => {
    if (!isAdmin || syncing) return
    setSyncing(true)
    setSyncNotice('')
    setError('')
    try {
      const res = await syncAllGlobalBenchmarks(true)
      if (res.code === 200 && res.data) {
        cacheRef.current.clear()
        setSyncNotice(
          `全量日 K 同步完成：成功 ${res.data.syncedSymbols}/${res.data.totalSymbols} 项，写入 ${res.data.totalUpsertedBars.toLocaleString('zh-CN')} 根。`,
        )
        if (activeIdentity) await loadCode(activeIdentity, true)
      } else {
        setError(res.message || '同步失败')
      }
    } catch (e) {
      setError(e instanceof Error ? e.message : '同步失败')
    } finally {
      setSyncing(false)
    }
  }

  const toggleBrowserFullscreen = useCallback(async () => {
    const shell = shellRef.current
    const doc = document as Document & {
      webkitFullscreenElement?: Element | null
      webkitExitFullscreen?: () => Promise<void>
    }
    const activeFsEl = doc.fullscreenElement ?? doc.webkitFullscreenElement ?? null

    if (activeFsEl) {
      try {
        if (doc.exitFullscreen) await doc.exitFullscreen()
        else if (doc.webkitExitFullscreen) await doc.webkitExitFullscreen()
      } catch {
        // 忽略退出异常
      }
      setIsFullscreen(false)
      return
    }

    if (isFullscreen) {
      setIsFullscreen(false)
      return
    }

    setShowBriefing(false)
    setIsFullscreen(true)
    if (shell) {
      const reqEl = shell as HTMLDivElement & {
        webkitRequestFullscreen?: () => Promise<void>
      }
      try {
        if (reqEl.requestFullscreen) await reqEl.requestFullscreen()
        else if (reqEl.webkitRequestFullscreen) await reqEl.webkitRequestFullscreen()
      } catch {
        // 降级为 100vw×100vh 视口全屏
      }
    }
  }, [isFullscreen])

  const handleCloseModal = useCallback(() => {
    const doc = document as Document & {
      webkitFullscreenElement?: Element | null
      webkitExitFullscreen?: () => Promise<void>
    }
    if (doc.fullscreenElement && doc.exitFullscreen) {
      void doc.exitFullscreen().catch(() => {})
    } else if (doc.webkitFullscreenElement && doc.webkitExitFullscreen) {
      void doc.webkitExitFullscreen().catch(() => {})
    }
    setIsFullscreen(false)
    setIsMaximized(false)
    onClose?.()
  }, [onClose])

  useEffect(() => {
    if (!isVisible) return
    const onFsChange = () => {
      const doc = document as Document & { webkitFullscreenElement?: Element | null }
      const active = Boolean(doc.fullscreenElement ?? doc.webkitFullscreenElement)
      setIsFullscreen(active)
      requestAnimationFrame(() => chartInstRef.current?.resize())
    }
    document.addEventListener('fullscreenchange', onFsChange)
    document.addEventListener('webkitfullscreenchange', onFsChange)
    return () => {
      document.removeEventListener('fullscreenchange', onFsChange)
      document.removeEventListener('webkitfullscreenchange', onFsChange)
    }
  }, [isVisible])

  useEffect(() => {
    if (mode !== 'modal' || !isVisible) return
    const prevOverflow = document.body.style.overflow
    document.body.style.overflow = 'hidden'
    return () => {
      document.body.style.overflow = prevOverflow
    }
  }, [mode, isVisible])

  useEffect(() => {
    if (!isVisible || !activeCode) return
    const onKeyDown = (e: KeyboardEvent) => {
      const tag = (e.target as HTMLElement | null)?.tagName?.toLowerCase()
      if (tag === 'input' || tag === 'textarea') {
        if (e.key === 'Escape') (e.target as HTMLElement).blur()
        return
      }
      if ((e.key === 'f' || e.key === 'F') && !e.ctrlKey && !e.metaKey && !e.altKey) {
        e.preventDefault()
        void toggleBrowserFullscreen()
        return
      }
      if (e.key === 'Escape') {
        if (maEditorOpen) {
          e.preventDefault()
          setMaEditorOpen(false)
          setMaEditorError('')
          setMaEditDrafts({})
        } else if (pinnedAnchorRef.current !== null) {
          e.preventDefault()
          setPinnedAnchor(null)
        } else if (isFullscreen) {
          e.preventDefault()
          void toggleBrowserFullscreen()
        } else if (isMaximized) {
          e.preventDefault()
          setIsMaximized(false)
        } else if (mode === 'modal') {
          e.preventDefault()
          handleCloseModal()
        }
        return
      }
      if ((e.key === 'ArrowUp' || e.key === 'ArrowDown') && filteredItems.length > 1) {
        e.preventDefault()
        const idx = filteredItems.findIndex(b => {
          const bid = canonicalKlineIdentity(b.code, b.assetType)
          return activeKey ? bid?.key === activeKey : b.code.toUpperCase() === activeCode.toUpperCase()
        })
        const base = idx >= 0 ? idx : 0
        const nextIdx =
          e.key === 'ArrowUp'
            ? (base - 1 + filteredItems.length) % filteredItems.length
            : (base + 1) % filteredItems.length
        setSyncNotice('')
        onSelectCode(filteredItems[nextIdx].code, filteredItems[nextIdx])
        return
      }
      if ((e.key === 'ArrowLeft' || e.key === 'ArrowRight') && barsLengthRef.current > 0) {
        e.preventDefault()
        const maxIdx = barsLengthRef.current - 1
        const cur = hoverIndexRef.current ?? pinnedAnchorRef.current?.index ?? maxIdx
        const next = e.key === 'ArrowLeft' ? Math.max(0, cur - 1) : Math.min(maxIdx, cur + 1)
        setHoverPrice(null)
        setHoverIndex(next)
        chartInstRef.current?.dispatchAction({
          type: 'showTip',
          seriesIndex: 0,
          dataIndex: next,
        })
      }
    }
    window.addEventListener('keydown', onKeyDown)
    return () => window.removeEventListener('keydown', onKeyDown)
  }, [
    isVisible,
    activeCode,
    activeKey,
    mode,
    maEditorOpen,
    isFullscreen,
    isMaximized,
    filteredItems,
    onSelectCode,
    handleCloseModal,
    toggleBrowserFullscreen,
  ])

  useEffect(() => {
    if (!isVisible) return
    const host = chartHostRef.current
    if (!host) return

    const inst = echarts.init(host, undefined, { renderer: 'canvas' })
    chartInstRef.current = inst

    inst.on('updateAxisPointer', (evt: unknown) => {
      const e = evt as {
        axesInfo?: Array<{ axisDim?: string; axisIndex?: number; value?: number }>
      }
      // 严禁回退到 axesInfo[0]：鼠标移近纵轴时 axesInfo[0] 可能是 Y 轴价位浮点值（如 0.502），
      // 误写入 hoverIndex 会导致 bars[0.502] 为 undefined、整条 OHLC 与均线价格 HUD 消失。
      const xInfo = e?.axesInfo?.find(a => a.axisDim === 'x')
      const idx = xInfo?.value
      if (typeof idx === 'number' && Number.isInteger(idx) && idx >= 0 && idx < barsLengthRef.current) {
        setHoverIndex(idx)
      }
    })

    inst.on('datazoom', () => {
      const opt = inst.getOption() as { dataZoom?: Array<{ start?: number; end?: number }> }
      const dz = opt?.dataZoom?.[0]
      if (dz && typeof dz.start === 'number' && typeof dz.end === 'number') {
        manualZoomRef.current = { start: dz.start, end: dz.end }
      }
    })

    const zr = inst.getZr()
    const readMainPanePrice = (offsetX: number, offsetY: number): number | null => {
      if (barsLengthRef.current === 0) return null
      try {
        if (!inst.containPixel({ gridIndex: 0 }, [offsetX, offsetY])) return null
        const rawY = inst.convertFromPixel({ yAxisIndex: 0 }, offsetY)
        if (typeof rawY !== 'number' || !Number.isFinite(rawY) || rawY <= 0) return null
        const pow = Math.pow(10, scaleRef.current)
        return Math.round(rawY * pow) / pow
      } catch {
        return null
      }
    }
    const onMouseMove = (evt: { offsetX: number; offsetY: number }) => {
      const p = readMainPanePrice(evt.offsetX, evt.offsetY)
      if (p === hoverPriceRef.current && p === pendingHoverPriceRef.current) return
      pendingHoverPriceRef.current = p
      if (hoverMoveRafRef.current === null) {
        hoverMoveRafRef.current = requestAnimationFrame(() => {
          hoverMoveRafRef.current = null
          const next = pendingHoverPriceRef.current
          if (next !== hoverPriceRef.current) {
            setHoverPrice(next)
          }
        })
      }
    }
    const onGlobalOut = () => {
      if (hoverMoveRafRef.current !== null) {
        cancelAnimationFrame(hoverMoveRafRef.current)
        hoverMoveRafRef.current = null
      }
      pendingHoverPriceRef.current = null
      setHoverIndex(null)
      setHoverPrice(null)
    }
    const onMouseDown = (evt: { offsetX: number; offsetY: number }) => {
      dragStartRef.current = { x: evt.offsetX, y: evt.offsetY }
    }
    const onZrClick = (evt: { offsetX: number; offsetY: number }) => {
      if (barsLengthRef.current < 1) return
      const start = dragStartRef.current
      if (start && Math.hypot(evt.offsetX - start.x, evt.offsetY - start.y) > 5) return
      if (!inst.containPixel({ gridIndex: 0 }, [evt.offsetX, evt.offsetY])) return
      let idx: number | null = null
      try {
        const converted = inst.convertFromPixel({ xAxisIndex: 0 }, evt.offsetX)
        if (typeof converted === 'number' && Number.isFinite(converted)) {
          idx = Math.round(converted)
        }
      } catch {
        // 降级使用当前十字线索引
      }
      if (idx === null || idx < 0 || idx >= barsLengthRef.current) {
        idx = hoverIndexRef.current
      }
      if (idx === null || idx < 0 || idx >= barsLengthRef.current) return
      const clickedPrice = readMainPanePrice(evt.offsetX, evt.offsetY) ?? barsRef.current[idx]?.close
      if (clickedPrice === undefined || !Number.isFinite(clickedPrice) || clickedPrice <= 0) return
      const prev = pinnedAnchorRef.current
      const eps = Math.pow(10, -scaleRef.current) * 2
      if (prev && prev.index === idx && Math.abs(prev.price - clickedPrice) <= eps) {
        setPinnedAnchor(null)
      } else {
        setPinnedAnchor({ index: idx, price: clickedPrice, sourceLabel: '点位' })
      }
    }
    const onDblClick = () => {
      if (barsLengthRef.current <= 0) return
      manualZoomRef.current = null
      setPinnedAnchor(null)
      setWindowPreset('all')
      inst.dispatchAction({
        type: 'dataZoom',
        dataZoomIndex: 0,
        startValue: 0,
        endValue: barsLengthRef.current - 1,
      })
    }
    zr.on('mousemove', onMouseMove)
    zr.on('globalout', onGlobalOut)
    zr.on('mousedown', onMouseDown)
    zr.on('click', onZrClick)
    zr.on('dblclick', onDblClick)

    const ro = new ResizeObserver(() => {
      inst.resize()
    })
    ro.observe(host)

    return () => {
      if (hoverMoveRafRef.current !== null) {
        cancelAnimationFrame(hoverMoveRafRef.current)
        hoverMoveRafRef.current = null
      }
      zr.off('mousemove', onMouseMove)
      zr.off('globalout', onGlobalOut)
      zr.off('mousedown', onMouseDown)
      zr.off('click', onZrClick)
      zr.off('dblclick', onDblClick)
      ro.disconnect()
      inst.dispose()
      chartInstRef.current = null
    }
  }, [isVisible])

  useEffect(() => {
    if (!isVisible) return
    const id = requestAnimationFrame(() => {
      chartInstRef.current?.resize()
    })
    return () => cancelAnimationFrame(id)
  }, [isVisible, isFullscreen, isMaximized, showSidebar, showBriefing, showSubPane, renderFlowPane])

  useEffect(() => {
    if (!isVisible) return
    const inst = chartInstRef.current
    const shell = shellRef.current
    if (!inst || !shell) return

    if (bars.length === 0) {
      inst.clear()
      return
    }

    const rafId = requestAnimationFrame(() => {
      const p = readTerminalPalette(shell)
      const dates = bars.map(b => b.tradeDate)
      const ohlc = bars.map(b => [b.open, b.close, b.low, b.high])
      const subData = bars.map(b => {
        const val = hasVolume ? b.volume ?? 0 : b.amplitudePct ?? 0
        const up = b.close >= b.open
        return {
          value: val,
          itemStyle: {
            color: up ? p.up : p.down,
            opacity: 0.78,
          },
        }
      })
      const subMa = bars.map(b => b.subMa20)
      const isCompressFlow = flowScaleMode === 'compress'
      const toFlowPlotVal = (v: number) => (isCompressFlow ? signedSqrtTransform(v) : v)
      const fromFlowPlotVal = (v: number) => (isCompressFlow ? invertSignedSqrt(v) : v)

      const flowData = bars.map(b => {
        if (b.netFlowYuan === null) return null
        if (b.netFlowYuan === 0) {
          // 配合 barMinHeight：严格 0 变动保持透明，避免 ECharts 把 0 画成向上假红柱
          return {
            value: 0,
            itemStyle: {
              color: 'transparent',
              opacity: 0,
            },
          }
        }
        const isInflow = b.netFlowYuan > 0
        return {
          value: toFlowPlotVal(b.netFlowYuan),
          itemStyle: {
            color: isInflow ? p.up : p.down,
            opacity: 0.88,
          },
        }
      })
      const flowCum5Data = bars.map(b =>
        b.flowCum5 === null ? null : toFlowPlotVal(b.flowCum5),
      )
      const { startIndex, endIndex } = computeWindowIndices(bars.length, timeframe, windowPreset)
      const zoomSpan = manualZoomRef.current
        ? { start: manualZoomRef.current.start, end: manualZoomRef.current.end }
        : { startValue: startIndex, endValue: endIndex }
      const last = bars[bars.length - 1]
      const lastIsUp = (last.pctChange ?? last.close - last.open) >= 0
      const lastColor = lastIsUp ? p.up : p.down

      const hasThreePanes = showSubPane && renderFlowPane
      const volGridIdx = showSubPane ? 1 : -1
      const flowGridIdx = renderFlowPane ? (showSubPane ? 2 : 1) : -1
      const bottomGridIdx = hasThreePanes ? 2 : showSubPane || renderFlowPane ? 1 : 0

      const grids = hasThreePanes
        ? [
            { left: 78, right: 74, top: 24, bottom: '47%' },
            { left: 78, right: 74, top: '57%', bottom: '31%' },
            { left: 78, right: 74, top: '74%', bottom: 48 },
          ]
        : showSubPane || renderFlowPane
          ? [
              { left: 78, right: 74, top: 26, bottom: '28%' },
              { left: 78, right: 74, top: '76%', bottom: 48 },
            ]
          : [{ left: 78, right: 74, top: 26, bottom: 48 }]

      const makeXAxis = (gridIndex: number, isMain: boolean) => {
        const isBottom = gridIndex === bottomGridIdx
        return {
          type: 'category' as const,
          gridIndex,
          data: dates,
          boundaryGap: true,
          axisLine: { lineStyle: { color: p.border } },
          axisTick: { show: false },
          axisLabel: isBottom
            ? { color: p.muted, fontSize: 10.5, hideOverlap: true }
            : { show: false },
          splitLine: isMain
            ? { show: true, lineStyle: { color: p.grid, type: 'dashed' as const } }
            : { show: false },
          ...(isBottom ? {} : { axisPointer: { label: { show: false } } }),
          min: 'dataMin' as const,
          max: 'dataMax' as const,
        }
      }

      const xAxes = grids.map((_, idx) => makeXAxis(idx, idx === 0))

      const yAxes: NonNullable<EChartsOption['yAxis']> = [
        {
          type: 'value' as const,
          gridIndex: 0,
          scale: true,
          position: 'left' as const,
          axisLine: { show: false },
          axisTick: { show: false },
          axisLabel: {
            color: p.muted,
            fontSize: 10.5,
            formatter: (v: number) => v.toFixed(scale >= 3 ? 3 : 2),
          },
          axisPointer: {
            label: {
              lineHeight: 14,
              formatter: ({ value }: { value: unknown }) => {
                if (typeof value !== 'number' || !Number.isFinite(value) || value <= 0) return ''
                const s = scaleRef.current
                const pow = Math.pow(10, s)
                const rounded = Math.round(value * pow) / pow
                const priceTxt = rounded.toFixed(s)
                const pin = pinnedAnchorRef.current
                const latest = latestPriceRef.current
                const hIdx = hoverIndexRef.current
                const lastIdx = barsLengthRef.current - 1
                if (pin && pin.price > 0) {
                  const pct = ((rounded - pin.price) / pin.price) * 100
                  return `${priceTxt}\n较起点${pct > 0 ? '+' : ''}${pct.toFixed(2)}%`
                }
                if (latest && latest > 0) {
                  if (hIdx !== null && lastIdx >= 0 && hIdx < lastIdx) {
                    const pct = ((latest - rounded) / rounded) * 100
                    return `${priceTxt}\n至今${pct > 0 ? '+' : ''}${pct.toFixed(2)}%`
                  }
                  const pct = ((rounded - latest) / latest) * 100
                  return `${priceTxt}\n较现价${pct > 0 ? '+' : ''}${pct.toFixed(2)}%`
                }
                return priceTxt
              },
            },
          },
          splitLine: { show: true, lineStyle: { color: p.grid, type: 'dashed' as const } },
        },
      ]

      if (volGridIdx >= 0) {
        yAxes.push({
          type: 'value' as const,
          gridIndex: volGridIdx,
          scale: true,
          splitNumber: 2,
          position: 'left' as const,
          axisLine: { show: false },
          axisTick: { show: false },
          axisLabel: {
            color: p.muted,
            fontSize: 10,
            formatter: (v: number) => (hasVolume ? formatCompactVol(v) : `${v.toFixed(1)}%`),
          },
          axisPointer: {
            label: {
              formatter: ({ value }: { value: unknown }) =>
                typeof value === 'number'
                  ? hasVolume
                    ? formatCompactVol(value)
                    : `${value.toFixed(1)}%`
                  : '',
            },
          },
          splitLine: { show: true, lineStyle: { color: p.grid, type: 'dashed' as const } },
        })
      }

      let flowBarYAxisIdx = -1
      let flowCumYAxisIdx = -1
      if (flowGridIdx >= 0) {
        // 基于当前初始可视区间计算左右双纵轴对齐后的 0 线上下限，消除单日柱与 5 日累计线 0 轴错位
        let visStart = startIndex
        let visEnd = endIndex
        if (manualZoomRef.current && bars.length > 0) {
          visStart = Math.max(0, Math.floor((manualZoomRef.current.start / 100) * (bars.length - 1)))
          visEnd = Math.min(bars.length - 1, Math.ceil((manualZoomRef.current.end / 100) * (bars.length - 1)))
        }
        let lMin = 0
        let lMax = 0
        let rMin = 0
        let rMax = 0
        for (let i = visStart; i <= visEnd; i++) {
          const b = bars[i]
          if (!b) continue
          if (b.netFlowYuan !== null) {
            const v = toFlowPlotVal(b.netFlowYuan)
            if (v < lMin) lMin = v
            if (v > lMax) lMax = v
          }
          if (b.flowCum5 !== null) {
            const v = toFlowPlotVal(b.flowCum5)
            if (v < rMin) rMin = v
            if (v > rMax) rMax = v
          }
        }
        const alignedFlow = hasCapitalFlow
          ? alignDualFlowAxisBounds(lMin, lMax, rMin, rMax, flowScaleMode)
          : { left: { min: -1, max: 1 }, right: { min: -1, max: 1 } }

        flowBarYAxisIdx = yAxes.length
        yAxes.push({
          type: 'value' as const,
          gridIndex: flowGridIdx,
          scale: true,
          splitNumber: 3,
          min: alignedFlow.left.min,
          max: alignedFlow.left.max,
          position: 'left' as const,
          axisLine: { show: false },
          axisTick: { show: false },
          axisLabel: {
            color: p.muted,
            fontSize: 10,
            formatter: (v: number) =>
              hasCapitalFlow ? formatCompactFlowYuan(fromFlowPlotVal(v), true) : v === 0 ? '0' : '',
          },
          axisPointer: {
            label: {
              formatter: ({ value }: { value: unknown }) =>
                typeof value === 'number' && hasCapitalFlow
                  ? formatCompactFlowYuan(fromFlowPlotVal(value), true)
                  : '0',
            },
          },
          splitLine: { show: true, lineStyle: { color: p.grid, type: 'dashed' as const } },
        })
        flowCumYAxisIdx = yAxes.length
        yAxes.push({
          type: 'value' as const,
          gridIndex: flowGridIdx,
          scale: true,
          splitNumber: 3,
          min: alignedFlow.right.min,
          max: alignedFlow.right.max,
          position: 'right' as const,
          axisLine: { show: false },
          axisTick: { show: false },
          axisLabel: {
            color: p.amber,
            fontSize: 9.5,
            formatter: (v: number) =>
              hasCapitalFlow ? formatCompactFlowYuan(fromFlowPlotVal(v), true) : '',
          },
          axisPointer: { show: false },
          splitLine: { show: false },
        })
      }

      const markLineData: Array<Record<string, unknown>> = [
        {
          yAxis: last.close,
          lineStyle: { color: lastColor, type: 'dashed', width: 1, opacity: 0.72 },
          label: {
            show: true,
            position: 'end',
            formatter: formatPrice(last.close, scale),
            backgroundColor: lastColor,
            color: p.onVivid,
            padding: [3, 6],
            borderRadius: 3,
            fontSize: 11,
            fontWeight: 700,
          },
        },
      ]

      if (costPrice !== null && showCostLine) {
        markLineData.push({
          yAxis: costPrice,
          lineStyle: { color: p.amber, type: 'dotted', width: 1.4, opacity: 0.9 },
          label: {
            show: true,
            position: 'insideEndTop',
            formatter: `成本 ${formatPrice(costPrice, scale)}`,
            color: p.amber,
            fontSize: 10.5,
            fontWeight: 700,
          },
        })
      }

      if (strikePrice !== null && showStrikeLine) {
        markLineData.push({
          yAxis: strikePrice,
          lineStyle: { color: p.down, type: 'dashed', width: 1.5, opacity: 0.92 },
          label: {
            show: true,
            position: 'insideStartTop',
            formatter: `击球位 ${formatPrice(strikePrice, scale)}`,
            color: p.down,
            fontSize: 10.5,
            fontWeight: 700,
          },
        })
      }

      if (peBandLines && showPeBand) {
        markLineData.push(
          {
            yAxis: peBandLines.medianPrice,
            lineStyle: { color: p.ma20, type: 'dotted', width: 1.2, opacity: 0.78 },
            label: {
              show: true,
              position: 'insideEndBottom',
              formatter: `中位PE(${peBandLines.medianPe.toFixed(1)}x · 静态EPS) ${formatPrice(peBandLines.medianPrice, scale)}`,
              color: p.ma20,
              fontSize: 10,
            },
          },
          {
            yAxis: peBandLines.lowPrice,
            lineStyle: { color: p.ma60, type: 'dotted', width: 1.2, opacity: 0.78 },
            label: {
              show: true,
              position: 'insideEndBottom',
              formatter: `偏低PE(${peBandLines.lowPe.toFixed(1)}x · 静态EPS) ${formatPrice(peBandLines.lowPrice, scale)}`,
              color: p.ma60,
              fontSize: 10,
            },
          },
        )
      }

      if (pinnedBar && pinnedAnchor) {
        markLineData.push(
          {
            xAxis: pinnedBar.tradeDate,
            lineStyle: { color: p.amber, type: 'dashed', width: 1.2, opacity: 0.85 },
            label: {
              show: true,
              position: 'insideEndTop',
              formatter: `锚定 ${pinnedBar.tradeDate}`,
              backgroundColor: p.amber,
              color: p.onVivid,
              padding: [2, 6],
              borderRadius: 3,
              fontSize: 10,
              fontWeight: 700,
            },
          },
          {
            yAxis: pinnedAnchor.price,
            lineStyle: { color: p.amber, type: 'dashed', width: 1.1, opacity: 0.85 },
            label: {
              show: true,
              position: 'insideStartTop',
              formatter: `${pinnedAnchor.sourceLabel} ${formatPrice(pinnedAnchor.price, scale)}`,
              backgroundColor: p.amber,
              color: p.onVivid,
              padding: [2, 6],
              borderRadius: 3,
              fontSize: 10,
              fontWeight: 700,
            },
          },
        )
      }

      const series: SeriesOption[] = [
        {
          name: 'K线',
          type: 'candlestick',
          xAxisIndex: 0,
          yAxisIndex: 0,
          data: ohlc,
          barMaxWidth: 14,
          barMinWidth: 1,
          itemStyle: {
            color: p.up,
            color0: p.down,
            borderColor: p.up,
            borderColor0: p.down,
            borderWidth: 1,
          },
          markPoint: {
            symbol: 'circle',
            symbolSize: 4,
            animation: false,
            data: [
              {
                name: '区间最高',
                type: 'max',
                valueDim: 'highest',
                itemStyle: { color: p.up },
                label: {
                  position: 'top',
                  distance: 4,
                  color: p.up,
                  fontSize: 10.5,
                  fontWeight: 600,
                  formatter: param =>
                    typeof param.value === 'number' ? formatPrice(param.value, scale) : '',
                },
              },
              {
                name: '区间最低',
                type: 'min',
                valueDim: 'lowest',
                itemStyle: { color: p.down },
                label: {
                  position: 'bottom',
                  distance: 4,
                  color: p.down,
                  fontSize: 10.5,
                  fontWeight: 600,
                  formatter: param =>
                    typeof param.value === 'number' ? formatPrice(param.value, scale) : '',
                },
              },
            ],
          },
          markLine: {
            symbol: ['none', 'none'],
            silent: true,
            animation: false,
            data: markLineData as NonNullable<NonNullable<Extract<SeriesOption, { type?: 'candlestick' }>['markLine']>['data']>,
          },
        },
      ]

      for (const m of maConfigs) {
        if (!m.visible) continue
        const colorSpec = getMaColorSpec(m.colorSlot)
        const maValues = maSeriesMap.get(m.period) ?? []
        series.push({
          name: `MA${m.period}`,
          type: 'line',
          xAxisIndex: 0,
          yAxisIndex: 0,
          data: maValues,
          showSymbol: false,
          smooth: false,
          lineStyle: { width: 1.15, color: p[colorSpec.paletteKey] },
          emphasis: { disabled: true },
        })
      }

      if (volGridIdx >= 0) {
        series.push(
          {
            name: hasVolume ? '成交量' : '振幅%',
            type: 'bar',
            xAxisIndex: volGridIdx,
            yAxisIndex: volGridIdx,
            data: subData,
            barMaxWidth: 12,
          },
          {
            name: hasVolume ? 'VOL-MA20' : '振幅MA20',
            type: 'line',
            xAxisIndex: volGridIdx,
            yAxisIndex: volGridIdx,
            data: subMa,
            showSymbol: false,
            smooth: false,
            lineStyle: { width: 1.1, color: p.ma10 },
            emphasis: { disabled: true },
          },
        )
      }

      if (flowGridIdx >= 0 && flowBarYAxisIdx >= 0 && flowCumYAxisIdx >= 0) {
        series.push(
          {
            name: capitalFlow?.label || '资金净流',
            type: 'bar',
            xAxisIndex: flowGridIdx,
            yAxisIndex: flowBarYAxisIdx,
            data: flowData,
            barMaxWidth: 12,
            barMinHeight: 3,
            markLine: {
              symbol: ['none', 'none'],
              silent: true,
              animation: false,
              lineStyle: { color: p.borderStrong, type: 'solid', width: 1 },
              label: { show: false },
              data: [{ yAxis: 0 }],
            },
          },
          {
            name: `5${activeTfMeta.unit}累计`,
            type: 'line',
            xAxisIndex: flowGridIdx,
            yAxisIndex: flowCumYAxisIdx,
            data: flowCum5Data,
            showSymbol: false,
            smooth: false,
            connectNulls: false,
            lineStyle: { width: 1.25, color: p.amber, opacity: 0.9 },
            emphasis: { disabled: true },
          },
        )
      }

      const xAxisIndices = grids.map((_, idx) => idx)
      const option: EChartsOption = {
        animation: false,
        backgroundColor: p.bgCanvas,
        grid: grids,
        axisPointer: {
          link: [{ xAxisIndex: 'all' }],
          lineStyle: { color: p.crosshair, type: 'dashed', width: 1 },
          label: {
            backgroundColor: p.axisLabelBg,
            color: p.onVivid,
            fontSize: 10.5,
            padding: [3, 6],
          },
        },
        tooltip: {
          trigger: 'axis',
          axisPointer: {
            type: 'cross',
            crossStyle: { color: p.crosshair, type: 'dashed', width: 1 },
          },
          backgroundColor: 'transparent',
          borderWidth: 0,
          padding: 0,
          extraCssText: 'box-shadow:none;pointer-events:none;',
          formatter: () => '',
        },
        xAxis: xAxes,
        yAxis: yAxes,
        dataZoom: [
          {
            type: 'inside',
            xAxisIndex: xAxisIndices,
            ...zoomSpan,
            zoomOnMouseWheel: true,
            moveOnMouseMove: true,
            moveOnMouseWheel: false,
          },
          {
            type: 'slider',
            xAxisIndex: xAxisIndices,
            ...zoomSpan,
            height: 26,
            bottom: 6,
            left: 78,
            right: 74,
            borderColor: p.borderStrong,
            backgroundColor: p.bgCanvas,
            fillerColor: p.zoomFill,
            handleStyle: { color: p.zoomLine, borderColor: p.zoomLine },
            moveHandleStyle: { color: p.zoomLine },
            dataBackground: {
              lineStyle: { color: p.zoomLine, width: 1, opacity: 0.7 },
              areaStyle: { color: p.zoomFill },
            },
            selectedDataBackground: {
              lineStyle: { color: p.zoomLine, width: 1.2 },
              areaStyle: { color: p.zoomFill },
            },
            textStyle: { color: p.muted, fontSize: 10 },
          },
        ],
        series,
      }

      inst.setOption(option, true)
    })

    return () => cancelAnimationFrame(rafId)
  }, [
    isVisible,
    bars,
    hasVolume,
    scale,
    costPrice,
    showCostLine,
    strikePrice,
    showStrikeLine,
    peBandLines,
    showPeBand,
    timeframe,
    windowPreset,
    maConfigs,
    maSeriesMap,
    showSubPane,
    renderFlowPane,
    flowScaleMode,
    hasCapitalFlow,
    capitalFlow?.label,
    activeTfMeta.unit,
    chartTheme,
    pinnedBar,
    pinnedAnchor,
  ])

  if (!isVisible) return null

  const diag = data?.diagnosis
  const peVal = data?.peValuation ?? null
  const hasPeHistory = Boolean(
    peVal?.available && peVal.hasHistory && hasValidHorizonWindows(peVal.windows),
  )
  const hasPbHistory = hasValidHorizonWindows(peVal?.pbWindows)
  const valBarMode = resolveValuationBarMode(peVal, valBarMetric)
  const activeValWindows = valBarMode === 'pb' ? (peVal?.pbWindows ?? []) : (peVal?.windows ?? [])
  const isNonEquityValuation = peVal?.valuationAnchorCode === 'NON_EQUITY'
  const roeBadge = roeQualityBadge(peVal?.currentRoe)
  const anchorTooltip = peVal ? buildAnchorSummaryTooltip(peVal) : undefined
  const headPrice = data?.latestPrice ?? activeItem?.price
  const headPct = data?.latestPctChange ?? activeItem?.pctChange
  const headTime = data?.liveQuoteTime || ''
  const titleName = data?.name || activeItem?.name || activeCode || '未选择标的'
  const titleRegion = data?.regionTag || activeItem?.subtitle || '市场行情'
  const isExpanded = isFullscreen || isMaximized
  const activeAssetType: QuoteAssetType | undefined = activeIdentity?.assetType ?? activeItem?.assetType
  const canToggleActiveFocus = Boolean(
    onToggleFocus && activeIdentity?.bareEquityCode && isFocusableEquityCode(activeIdentity.bareEquityCode, activeAssetType),
  )
  const normalizedActiveCode = (activeIdentity?.bareEquityCode ?? activeCode ?? '').trim().toUpperCase()
  const isActiveFocused = Boolean(normalizedActiveCode && focusedCodes?.has(normalizedActiveCode))
  const isActiveFocusPending = Boolean(
    normalizedActiveCode && focusPendingCode?.toUpperCase() === normalizedActiveCode,
  )

  const handlePickRemoteHit = (hit: QuoteSearchHit) => {
    const item: KlineSidebarItem = {
      code: hit.code,
      name: hit.name,
      subtitle: `${hit.code} · ${hit.tag}`,
      assetType: hit.assetType,
      priceScale: hit.assetType === 'ETF' ? 3 : hit.code === 'fx_susdcnh' ? 4 : 2,
      badge: assetTypeLabel(hit.assetType),
    }
    setSearchQuery('')
    setRemoteHits([])
    onSelectCode(hit.code, item)
  }

  const terminalShell = (
    <div
      ref={shellRef}
      data-kterm={chartTheme}
      className={`mp-kterm-shell ${mode === 'embedded' ? 'is-embedded' : ''} ${isExpanded ? 'is-fullscreen' : ''}`}
      onClick={e => e.stopPropagation()}
      role={mode === 'modal' ? 'dialog' : 'region'}
      aria-modal={mode === 'modal' ? true : undefined}
      aria-label="专业 K 线看盘终端"
    >
      {/* 左侧：可收起的同组标的列表 + 全市场股票/ETF代码查找 */}
      {showSidebar && (
        <aside className="mp-kterm-sidebar" aria-label={sidebarTitle}>
          <div className="mp-kterm-sb-head">
            <strong>{sidebarTitle}</strong>
            <span>{items.length} 项</span>
          </div>
          <div className="mp-kterm-sb-search">
            <input
              type="text"
              value={searchQuery}
              onChange={e => setSearchQuery(e.target.value)}
              onKeyDown={e => {
                if (e.key === 'Enter') {
                  if (remoteHits.length > 0) {
                    e.preventDefault()
                    handlePickRemoteHit(remoteHits[0])
                  } else if (filteredItems.length > 0) {
                    e.preventDefault()
                    onSelectCode(filteredItems[0].code, filteredItems[0])
                  } else if (/^\d{6}$/.test(searchQuery.trim())) {
                    e.preventDefault()
                    const raw = searchQuery.trim()
                    const etfLike = raw.startsWith('5') || raw.startsWith('1')
                    handlePickRemoteHit({
                      code: raw,
                      name: raw,
                      assetType: etfLike ? 'ETF' : 'STOCK',
                      tag: etfLike ? '场内ETF' : 'A股个股',
                      market: raw.startsWith('5') || raw.startsWith('6') ? 'SH' : 'SZ',
                    })
                  }
                }
              }}
              placeholder={sidebarPlaceholder}
              aria-label="搜索代码或名称"
            />
          </div>
          <div className="mp-kterm-sb-cols">
            <span>标的</span>
            <span>最新</span>
            <span>涨跌</span>
          </div>
          <div className="mp-kterm-sb-list" role="listbox" aria-label="标的切换列表">
            {filteredItems.map(b => {
              const rowId = canonicalKlineIdentity(b.code, b.assetType)
              const normCode = (rowId?.bareEquityCode ?? b.code).trim().toUpperCase()
              const isSelected = Boolean(
                (activeKey && rowId && rowId.key === activeKey) ||
                  (!activeKey && b.code.trim().toUpperCase() === (activeCode ?? '').trim().toUpperCase()),
              )
              const cachedLive = rowId
                ? (loadedRecord?.key === rowId.key
                  ? loadedRecord.view
                  : cacheRef.current.get(rowId.key)?.data ?? null)
                : null
              const rowPrice = b.price ?? cachedLive?.latestPrice ?? null
              const rowPct = b.pctChange ?? cachedLive?.latestPctChange ?? null
              const rowName = b.name && b.name.trim() !== b.code.trim()
                ? b.name
                : (cachedLive?.name || b.name)
              const bScale = b.priceScale ?? cachedLive?.priceScale ?? (b.code === 'fx_susdcnh' ? 4 : b.assetType === 'ETF' ? 3 : 2)
              const tone = pctTone(rowPct)
              const rowFocusable = Boolean(onToggleFocus && rowId?.bareEquityCode && isFocusableEquityCode(rowId.bareEquityCode, b.assetType))
              const rowFocused = Boolean(focusedCodes?.has(normCode))
              const rowFocusPending = focusPendingCode?.toUpperCase() === normCode
              return (
                <div
                  key={rowId?.key ?? b.code}
                  role="option"
                  tabIndex={0}
                  aria-selected={isSelected}
                  className={`mp-kterm-sb-row ${isSelected ? 'is-active' : ''}`}
                  title={b.tooltip}
                  onClick={() => {
                    setSyncNotice('')
                    onSelectCode(b.code, b)
                  }}
                  onKeyDown={e => {
                    if (e.key === 'Enter' || e.key === ' ') {
                      e.preventDefault()
                      setSyncNotice('')
                      onSelectCode(b.code, b)
                    }
                  }}
                >
                  <div className="mp-kterm-sb-namecol">
                    <div className="mp-kterm-sb-nameline">
                      {rowFocusable && (
                        <button
                          type="button"
                          className={`mp-kterm-sb-star ${rowFocused ? 'is-focused' : ''}`}
                          disabled={rowFocusPending}
                          title={rowFocused ? `取消重点关注 ${rowName}` : `加入重点关注 ${rowName}`}
                          aria-label={rowFocused ? `取消重点关注 ${rowName}` : `加入重点关注 ${rowName}`}
                          onClick={e => {
                            e.stopPropagation()
                            onToggleFocus?.({
                              code: b.code,
                              name: rowName,
                              assetType: b.assetType,
                            })
                          }}
                        >
                          {rowFocused ? '★' : '☆'}
                        </button>
                      )}
                      <span className="mp-kterm-sb-name">{rowName}</span>
                      {b.badge && <span className="mp-kterm-sb-badge">{b.badge}</span>}
                    </div>
                    <span className="mp-kterm-sb-code">{b.subtitle || b.code}</span>
                  </div>
                  <span className={`mp-kterm-sb-price ${tone}`}>
                    {formatPrice(rowPrice, bScale)}
                  </span>
                  <span className={`mp-kterm-sb-pct ${tone}`}>
                    {formatSignedPct(rowPct)}
                  </span>
                </div>
              )
            })}

            {enableRemoteSearch && searchQuery.trim() && (
              <>
                <div className="mp-kterm-sb-divider">
                  {searchingRemote ? '正在检索全市场股票/ETF...' : '全市场代码查找结果（点击直看 K 线）'}
                </div>
                {remoteHits.map(hit => {
                  const hitCode = hit.code.trim().toUpperCase()
                  const hitFocusable = Boolean(onToggleFocus && isFocusableEquityCode(hit.code, hit.assetType))
                  const hitFocused = Boolean(focusedCodes?.has(hitCode))
                  return (
                    <div
                      key={`${hit.assetType}-${hit.code}`}
                      role="option"
                      tabIndex={0}
                      aria-selected={false}
                      className="mp-kterm-sb-row is-remote"
                      onClick={() => handlePickRemoteHit(hit)}
                      onKeyDown={e => {
                        if (e.key === 'Enter' || e.key === ' ') {
                          e.preventDefault()
                          handlePickRemoteHit(hit)
                        }
                      }}
                    >
                      <div className="mp-kterm-sb-namecol">
                        <div className="mp-kterm-sb-nameline">
                          {hitFocusable && (
                            <button
                              type="button"
                              className={`mp-kterm-sb-star is-visible ${hitFocused ? 'is-focused' : ''}`}
                              disabled={focusPendingCode?.toUpperCase() === hitCode}
                              title={hitFocused ? `取消重点关注 ${hit.name}` : `加入重点关注 ${hit.name}`}
                              aria-label={hitFocused ? `取消重点关注 ${hit.name}` : `加入重点关注 ${hit.name}`}
                              onClick={e => {
                                e.stopPropagation()
                                onToggleFocus?.({
                                  code: hit.code,
                                  name: hit.name,
                                  assetType: hit.assetType,
                                })
                              }}
                            >
                              {hitFocused ? '★' : '☆'}
                            </button>
                          )}
                          <span className="mp-kterm-sb-name">{hit.name}</span>
                          <span className="mp-kterm-sb-badge">{assetTypeLabel(hit.assetType)}</span>
                        </div>
                        <span className="mp-kterm-sb-code">
                          {hit.code} · {hit.tag}
                        </span>
                      </div>
                      <span className="mp-kterm-sb-code">看K线 →</span>
                    </div>
                  )
                })}
                {!searchingRemote && remoteHits.length === 0 && filteredItems.length === 0 && (
                  <div className="mp-kterm-sb-empty">
                    未找到匹配项；可直接输 6 位股票/ETF 代码按回车查 K 线
                  </div>
                )}
              </>
            )}

            {!enableRemoteSearch && filteredItems.length === 0 && (
              <div className="mp-kterm-sb-empty">未匹配到对应标的</div>
            )}
          </div>
          <div className="mp-kterm-sb-foot">
            <span>点击立即切换</span>
            <span>↑/↓ 键快速翻看</span>
          </div>
        </aside>
      )}

      {/* 中间主看盘区 */}
      <div className="mp-kterm-main">
        <header
          className="mp-kterm-topbar"
          onDoubleClick={e => {
            if ((e.target as HTMLElement).closest('button, a')) return
            if (mode === 'modal') setIsMaximized(v => !v)
            else void toggleBrowserFullscreen()
          }}
        >
          <div className="mp-kterm-idblock">
            <div className="mp-kterm-titleline">
              <h3 className="mp-kterm-title">
                {titleName} {activeCode ? `/ ${activeCode}` : ''}
              </h3>
              <span className="mp-kterm-tag">{titleRegion}</span>
              {diag?.inverseChinaRisk && (
                <span className="mp-kterm-tag is-inverse" title={diag.directionNote}>
                  反向风向
                </span>
              )}
            </div>
            <div className="mp-kterm-subline">
              {titleRegion} · {activeTfMeta.shortTag} ·{' '}
              {data && data.totalStoredBars > 0
                ? `${data.firstTradeDate} ~ ${data.latestDate}（共 ${data.totalStoredBars.toLocaleString('zh-CN')} 个交易日${
                    headTime
                      ? data.latestDate &&
                        /^\d{4}-\d{2}-\d{2}/.test(headTime) &&
                        headTime.slice(0, 10) > data.latestDate
                        ? ' · 日K待补齐'
                        : ' · 含最新实时'
                      : ''
                  }）`
                : activeCode
                  ? error
                    ? '当前标的 K 线加载失败，已隔离旧图表数据'
                    : '正在读取全历史 K 线...'
                  : '请在左侧选择或输入股票/ETF代码'}
            </div>
          </div>

          <div className="mp-kterm-topright">
            <div className="mp-kterm-livebox">
              <span className={`mp-kterm-liveprice ${pctTone(headPct)}`}>
                {formatPrice(headPrice, scale)}
              </span>
              <span className={`mp-kterm-livepct ${pctTone(headPct)}`}>
                {formatSignedPct(headPct)}
                {headTime ? ` · ${headTime.slice(Math.max(0, headTime.length - 8))}` : ''}
              </span>
            </div>

            <div className="mp-kterm-actions">
              {canToggleActiveFocus && activeIdentity?.bareEquityCode && (
                <button
                  type="button"
                  className={`mp-kterm-btn ${isActiveFocused ? 'is-amber' : ''}`}
                  disabled={isActiveFocusPending}
                  onClick={() =>
                    onToggleFocus?.({
                      code: activeIdentity.bareEquityCode!,
                      name: titleName,
                      assetType: activeAssetType,
                    })
                  }
                  title={
                    isActiveFocused
                      ? '已加入「重点关注」（同步云端自选、日K与资金流持久化），点击移出'
                      : '将当前标的加入「重点关注」（同步云端自选观察池）'
                  }
                >
                  {isActiveFocusPending
                    ? '保存中...'
                    : isActiveFocused
                      ? '★ 已重点关注'
                      : '☆ 重点关注'}
                </button>
              )}
              <button
                type="button"
                className="mp-kterm-btn"
                onClick={() => setChartTheme(t => (t === 'dark' ? 'light' : 'dark'))}
                title="独立切换 K 线终端深色 / 浅色画布"
              >
                {chartTheme === 'dark' ? '浅色' : '深色'}
              </button>
              <button
                type="button"
                className="mp-kterm-btn"
                onClick={() => setShowSidebar(v => !v)}
              >
                {showSidebar ? '隐藏列表' : '展开列表'}
              </button>
              <button
                type="button"
                className={`mp-kterm-btn ${showBriefing ? 'is-active' : ''}`}
                onClick={() => setShowBriefing(v => !v)}
              >
                {showBriefing ? '收起简报' : '位置简报'}
              </button>
              {mode === 'modal' && !isFullscreen && (
                <button
                  type="button"
                  className={`mp-kterm-btn ${isMaximized ? 'is-active' : ''}`}
                  onClick={() => setIsMaximized(v => !v)}
                  title="铺满整个浏览器窗口（保留顶部标签栏），也可双击标题栏切换"
                >
                  {isMaximized ? '⤡ 还原窗口' : '⤢ 放大窗口'}
                </button>
              )}
              <button
                type="button"
                className={`mp-kterm-btn ${isFullscreen ? 'is-active' : 'is-amber'}`}
                onClick={() => void toggleBrowserFullscreen()}
                title="进入/退出真正全屏看盘（快捷键 F，按 Esc 退出全屏）"
              >
                {isFullscreen ? '⛶ 退出全屏 (Esc)' : '⛶ 全屏看盘'}
              </button>
              {showGlobalSync && isAdmin && (
                <button
                  type="button"
                  className="mp-kterm-btn"
                  disabled={syncing}
                  onClick={handleSyncGlobalAll}
                  title="手工同步全部 12 项跨市场指标全历史日 K 入库"
                >
                  {syncing ? '同步中...' : '同步全历史'}
                </button>
              )}
              {mode === 'modal' && (
                <button
                  type="button"
                  className="mp-kterm-btn mp-kterm-closebtn"
                  onClick={handleCloseModal}
                  aria-label="关闭 K 线终端"
                >
                  关闭
                </button>
              )}
            </div>
          </div>
        </header>

        {/* 第二行控制条：日/周/月 + 快捷视窗缩放 + 多均线/副图/成本线勾选 */}
        <div className="mp-kterm-controls">
          <div className="mp-kterm-ctrl-left">
            <div className="mp-kterm-seg" role="group" aria-label="K线周期">
              {TIMEFRAMES.map(tf => (
                <button
                  key={tf.key}
                  type="button"
                  className={`mp-kterm-seg-btn ${timeframe === tf.key ? 'is-active' : ''}`}
                  onClick={() => setTimeframe(tf.key)}
                >
                  {tf.label}
                </button>
              ))}
            </div>

            <div className="mp-kterm-seg" role="group" aria-label="快捷时间窗口">
              {WINDOW_PRESETS.map(wp => (
                <button
                  key={wp.key}
                  type="button"
                  className={`mp-kterm-seg-btn ${windowPreset === wp.key ? 'is-active' : ''}`}
                  onClick={() => applyZoomPreset(wp.key)}
                >
                  {wp.key === 'all' && bars.length > 0
                    ? `全部(${bars.length}${activeTfMeta.unit})`
                    : wp.label}
                </button>
              ))}
            </div>

            <button
              type="button"
              className="mp-kterm-seg-btn mp-kterm-latest-btn"
              onClick={handleJumpLatest}
              title="定位回最新交易日"
            >
              回到最新
            </button>
          </div>

          <div className="mp-kterm-ctrl-right">
            <button
              type="button"
              className={`mp-kterm-seg-btn mp-kterm-ma-all-btn ${!anyMaVisible ? 'is-naked' : ''}`}
              onClick={handleToggleAllMa}
              title={
                anyMaVisible
                  ? `一键隐藏当前 ${maConfigs.map(m => m.period).join('/')} 全部均线（切换为裸 K 视图，记忆当前勾选）`
                  : '一键恢复之前勾选的均线'
              }
            >
              {anyMaVisible ? '隐藏均线' : '恢复均线'}
            </button>
            {maConfigs.map(m => {
              const colorSpec = getMaColorSpec(m.colorSlot)
              const maVal = activeMaValues.get(m.period) ?? null
              const dist = activeBar && maVal !== null ? computePriceDistance(activeBar.close, maVal) : null
              const tip =
                maVal !== null
                  ? `MA${m.period}（${m.period}${activeTfMeta.unit}均线）：${formatPrice(maVal, scale)}${dist ? `（较该${activeTfMeta.unit}收盘 ${formatSignedPct(dist.pctChange)}）` : ''}`
                  : `MA${m.period}（${m.period}${activeTfMeta.unit}均线）：历史根数不足 ${m.period} 根`
              return (
                <label key={m.period} className="mp-kterm-ma-check" title={tip}>
                  <input
                    type="checkbox"
                    checked={m.visible}
                    onChange={e =>
                      setMaConfigs(prev => setMaVisibility(prev, m.period, e.target.checked))
                    }
                  />
                  <span className={`mp-kterm-ma-swatch ${colorSpec.cssClass}`} />
                  <span>{m.period}</span>
                </label>
              )
            })}
            <div ref={maEditorWrapRef} className="mp-kterm-ma-custom-wrap">
              <button
                type="button"
                className={`mp-kterm-seg-btn mp-kterm-ma-custom-btn ${maEditorOpen ? 'is-active' : ''}`}
                onClick={() => {
                  setMaEditorOpen(v => !v)
                  setMaEditorError('')
                  setMaEditDrafts({})
                }}
                aria-expanded={maEditorOpen}
                aria-haspopup="dialog"
                title="自定义均线周期（可新增/修改/删除，支持 2~500 周期并自动保存）"
              >
                ⚙ 自定义
              </button>
              {maEditorOpen && (
                <div
                  className="mp-kterm-ma-popover"
                  role="dialog"
                  aria-label="自定义均线周期设置"
                >
                  <div className="mp-kterm-ma-pop-head">
                    <strong>
                      自定义均线（{maConfigs.length}/{MA_MAX_COUNT}）
                    </strong>
                    <button
                      type="button"
                      className="mp-kterm-ma-pop-reset"
                      onMouseDown={e => e.preventDefault()}
                      onClick={handleResetDefaultMa}
                    >
                      恢复默认
                    </button>
                  </div>

                  <div className="mp-kterm-ma-pop-list">
                    {maConfigs.map(m => {
                      const colorSpec = getMaColorSpec(m.colorSlot)
                      const val = activeMaValues.get(m.period) ?? null
                      const draftVal = maEditDrafts[m.period] ?? String(m.period)
                      return (
                        <div key={m.period} className="mp-kterm-ma-pop-row">
                          <input
                            type="checkbox"
                            checked={m.visible}
                            onChange={e =>
                              setMaConfigs(prev => setMaVisibility(prev, m.period, e.target.checked))
                            }
                            aria-label={`显示 MA${m.period}`}
                          />
                          <span className={`mp-kterm-ma-swatch ${colorSpec.cssClass}`} />
                          <span className={`mp-kterm-ma-pop-prefix ${colorSpec.cssClass}`}>MA</span>
                          <input
                            type="number"
                            min={MA_MIN_PERIOD}
                            max={MA_MAX_PERIOD}
                            step={1}
                            className="mp-kterm-ma-pop-input tabular-nums"
                            value={draftVal}
                            onChange={e => {
                              setMaEditorError('')
                              setMaEditDrafts(prev => ({ ...prev, [m.period]: e.target.value }))
                            }}
                            onBlur={() => handleCommitMaPeriodEdit(m.period)}
                            onKeyDown={e => {
                              if (e.key === 'Enter') {
                                e.preventDefault()
                                handleCommitMaPeriodEdit(m.period)
                              } else if (e.key === 'Escape') {
                                e.preventDefault()
                                setMaEditDrafts(prev => {
                                  const copy = { ...prev }
                                  delete copy[m.period]
                                  return copy
                                })
                              }
                            }}
                            aria-label={`编辑 MA${m.period} 周期`}
                          />
                          <span className="mp-kterm-ma-pop-unit">{activeTfMeta.unit}</span>
                          <span
                            className={`mp-kterm-ma-pop-price tabular-nums ${colorSpec.cssClass}`}
                            title={
                              activeBar
                                ? `${activeBar.tradeDate} MA${m.period} 均线价格`
                                : `MA${m.period} 均线价格`
                            }
                          >
                            {formatPrice(val, scale)}
                          </span>
                          <button
                            type="button"
                            className="mp-kterm-ma-pop-del"
                            disabled={maConfigs.length <= 1}
                            onMouseDown={e => e.preventDefault()}
                            onClick={() => handleRemoveMa(m.period)}
                            title={maConfigs.length <= 1 ? '至少保留 1 条均线' : `删除 MA${m.period}`}
                            aria-label={`删除 MA${m.period}`}
                          >
                            ×
                          </button>
                        </div>
                      )
                    })}
                  </div>

                  <form
                    className="mp-kterm-ma-pop-add"
                    onSubmit={e => {
                      e.preventDefault()
                      handleAddCustomMa()
                    }}
                  >
                    <input
                      type="number"
                      min={MA_MIN_PERIOD}
                      max={MA_MAX_PERIOD}
                      step={1}
                      value={newMaInput}
                      onChange={e => {
                        setMaEditorError('')
                        setNewMaInput(e.target.value)
                      }}
                      placeholder={`新增周期 (${MA_MIN_PERIOD}~${MA_MAX_PERIOD}，如 120 / 250)`}
                      className="mp-kterm-ma-pop-add-input tabular-nums"
                      aria-label="新增自定义均线周期"
                    />
                    <button
                      type="submit"
                      className="mp-kterm-ma-pop-add-btn"
                      disabled={maConfigs.length >= MA_MAX_COUNT || !newMaInput.trim()}
                    >
                      + 添加
                    </button>
                  </form>

                  <div className="mp-kterm-ma-pop-presets">
                    <span className="mp-kterm-ma-pop-preset-lbl">常用快捷：</span>
                    {MA_QUICK_PRESETS.map(pr => {
                      const active = maConfigs.some(m => m.period === pr.period)
                      return (
                        <button
                          key={pr.period}
                          type="button"
                          className={`mp-kterm-ma-preset-chip tabular-nums ${active ? 'is-active' : ''}`}
                          onClick={() => handleTogglePresetMa(pr.period)}
                          title={active ? `点击移除 MA${pr.period}` : `点击添加 MA${pr.period}`}
                        >
                          {pr.period}
                          {pr.tag ? `(${pr.tag})` : ''}
                        </button>
                      )
                    })}
                  </div>

                  {maEditorError && <div className="mp-kterm-ma-pop-err">{maEditorError}</div>}
                  <div className="mp-kterm-ma-pop-tip">
                    自动保存在本机浏览器，日 / 周 / 月 K 线同步生效
                  </div>
                </div>
              )}
            </div>
            <label className="mp-kterm-ma-check">
              <input
                type="checkbox"
                checked={showSubPane}
                onChange={e => setShowSubPane(e.target.checked)}
              />
              <span className="mp-kterm-ma-swatch is-vol" />
              <span>{hasVolume ? '成交量' : '振幅%'}</span>
            </label>
            {flowSupported && (
              <label
                className="mp-kterm-ma-check"
                title={capitalFlow?.note || '显示成交量下方的资金流动副图'}
              >
                <input
                  type="checkbox"
                  checked={showFlowPane}
                  onChange={e => setShowFlowPane(e.target.checked)}
                />
                <span className="mp-kterm-ma-swatch is-flow" />
                <span>资金流</span>
              </label>
            )}
            {costPrice !== null && (
              <label className="mp-kterm-ma-check" title={`显示我的持仓成本线：${formatPrice(costPrice, scale)}`}>
                <input
                  type="checkbox"
                  checked={showCostLine}
                  onChange={e => setShowCostLine(e.target.checked)}
                />
                <span className="mp-kterm-ma-swatch is-cost" />
                <span>成本线</span>
              </label>
            )}
            {strikePrice !== null && (
              <label className="mp-kterm-ma-check" title={`显示心理击球位参考线：${formatPrice(strikePrice, scale)}`}>
                <input
                  type="checkbox"
                  checked={showStrikeLine}
                  onChange={e => setShowStrikeLine(e.target.checked)}
                />
                <span className="mp-kterm-ma-swatch is-ma10" />
                <span>击球位</span>
              </label>
            )}
            {peBandLines && (
              <label
                className="mp-kterm-ma-check"
                title={`按当前静态 EPS 与${peBandLines.windowLabel}历史中位/低位 PE 推算参考价格带（仅作静态估值锚，盈利变化时参考价会同步变化）`}
              >
                <input
                  type="checkbox"
                  checked={showPeBand}
                  onChange={e => setShowPeBand(e.target.checked)}
                />
                <span className="mp-kterm-ma-swatch is-ma60" />
                <span>PE估值带</span>
              </label>
            )}
          </div>
        </div>

        {syncNotice && <div className="mp-kterm-banner is-ok">{syncNotice}</div>}
        {disabledAlertPrompt && (
          <div className="mp-kterm-banner is-warn" role="status">
            <span>
              ⚠️ {disabledAlertPrompt.message}
              {disabledAlertPrompt.externalPushNote ? `（${disabledAlertPrompt.externalPushNote}）` : ''}
            </span>
            <span className="mp-kterm-banner-actions">
              {disabledAlertPrompt.alertId != null && (
                <button
                  type="button"
                  className="mp-kterm-btn is-amber"
                  disabled={enablingDisabledAlert}
                  onClick={() => void handleEnableDisabledStrikeAlert()}
                >
                  {enablingDisabledAlert ? '启用中...' : '重新启用提醒'}
                </button>
              )}
              <button
                type="button"
                className="mp-kterm-btn"
                onClick={() => setDisabledAlertPrompt(null)}
              >
                保持关闭
              </button>
            </span>
          </div>
        )}
        {error && <div className="mp-kterm-banner is-err">{error}</div>}

        {/* 第三行：实时十字线 OHLCV + MA(5,10,20,40,60) 读数条 */}
        <div className="mp-kterm-hud">
          {activeBar ? (
            <>
              <div className="mp-kterm-hud-row">
                <strong className="mp-kterm-hud-date">{activeBar.tradeDate}</strong>
                <span className="mp-kterm-hud-tf">{activeTfMeta.shortTag}</span>
                {isShowingLatest && headTime && (
                  <span className="mp-kterm-hud-live">实时</span>
                )}
                <button
                  type="button"
                  className={`mp-kterm-hud-ohlc-btn ${
                    pinnedAnchor?.index === activeIndex && pinnedAnchor.sourceLabel === '开盘'
                      ? 'is-pinned'
                      : ''
                  }`}
                  onClick={() => handlePinOhlcPrice(activeBar.open, '开盘')}
                  title={`点击精准锚定该日开盘价 ${formatPrice(activeBar.open, scale)} 作为测距起点`}
                >
                  开{' '}
                  <em className={cmpPrevTone(activeBar.open, activeBar.prevClose)}>
                    {formatPrice(activeBar.open, scale)}
                  </em>
                </button>
                <button
                  type="button"
                  className={`mp-kterm-hud-ohlc-btn ${
                    pinnedAnchor?.index === activeIndex && pinnedAnchor.sourceLabel === '最高'
                      ? 'is-pinned'
                      : ''
                  }`}
                  onClick={() => handlePinOhlcPrice(activeBar.high, '最高')}
                  title={`点击精准锚定该日最高价 ${formatPrice(activeBar.high, scale)} 作为测距起点`}
                >
                  高{' '}
                  <em className={cmpPrevTone(activeBar.high, activeBar.prevClose)}>
                    {formatPrice(activeBar.high, scale)}
                  </em>
                </button>
                <button
                  type="button"
                  className={`mp-kterm-hud-ohlc-btn ${
                    pinnedAnchor?.index === activeIndex && pinnedAnchor.sourceLabel === '最低'
                      ? 'is-pinned'
                      : ''
                  }`}
                  onClick={() => handlePinOhlcPrice(activeBar.low, '最低')}
                  title={`点击精准锚定该日最低价 ${formatPrice(activeBar.low, scale)} 作为测距起点`}
                >
                  低{' '}
                  <em className={cmpPrevTone(activeBar.low, activeBar.prevClose)}>
                    {formatPrice(activeBar.low, scale)}
                  </em>
                </button>
                <button
                  type="button"
                  className={`mp-kterm-hud-ohlc-btn ${
                    pinnedAnchor?.index === activeIndex && pinnedAnchor.sourceLabel === '收盘'
                      ? 'is-pinned'
                      : ''
                  }`}
                  onClick={() => handlePinOhlcPrice(activeBar.close, '收盘')}
                  title={`点击精准锚定该日收盘价 ${formatPrice(activeBar.close, scale)} 作为测距起点`}
                >
                  收{' '}
                  <em className={cmpPrevTone(activeBar.close, activeBar.prevClose)}>
                    {formatPrice(activeBar.close, scale)}
                  </em>
                </button>
                <span className={`mp-kterm-hud-chg ${pctTone(activeBar.pctChange)}`}>
                  {formatSignedPrice(activeBar.changeAmt, scale)} /{' '}
                  {formatSignedPct(activeBar.pctChange)}
                </span>
                <span className="mp-kterm-hud-item">
                  振幅 <em>{activeBar.amplitudePct !== null ? `${activeBar.amplitudePct.toFixed(2)}%` : '--'}</em>
                </span>
                {hasVolume && (
                  <span className="mp-kterm-hud-item">
                    VOL <em>{formatCompactVol(activeBar.volume)}</em>
                  </span>
                )}
                {sinceLatestStats && (
                  <span
                    className={`mp-kterm-hud-since ${pctTone(sinceLatestStats.pctChange)}`}
                    title={`以 ${sinceLatestStats.fromDate} ${sinceLatestStats.baseLabel} ${formatPrice(sinceLatestStats.basePrice, scale)} 为起点 → 最新 ${sinceLatestStats.toDate} 现价 ${formatPrice(sinceLatestStats.toPrice, scale)}（历经 ${sinceLatestStats.barCount} 根${activeTfMeta.shortTag}${sinceLatestStats.calendarDays !== null ? ` / ${sinceLatestStats.calendarDays} 天` : ''}）。上下移动鼠标可自由切换任意价位测距，点击画布或点击开/高/低/收可精确锚定起点。`}
                  >
                    <span className="mp-kterm-hud-since-lbl">
                      {sinceLatestStats.baseLabel} {formatPrice(sinceLatestStats.basePrice, scale)}→现价
                    </span>
                    <strong>
                      {formatSignedPrice(sinceLatestStats.changeAmt, scale)} /{' '}
                      {formatSignedPct(sinceLatestStats.pctChange)}
                    </strong>
                    <span className="mp-kterm-hud-since-span">
                      ({sinceLatestStats.barCount}{activeTfMeta.unit})
                    </span>
                  </span>
                )}
                {!sinceLatestStats && latestCursorStats && (
                  <span
                    className={`mp-kterm-hud-since ${pctTone(latestCursorStats.pctChange)}`}
                    title={`当前现价 ${formatPrice(latestCursorStats.basePrice, scale)} 到光标点位 ${formatPrice(latestCursorStats.targetPrice, scale)} 的涨跌幅度`}
                  >
                    <span className="mp-kterm-hud-since-lbl">
                      现价→点位 {formatPrice(latestCursorStats.targetPrice, scale)}
                    </span>
                    <strong>
                      {formatSignedPrice(latestCursorStats.changeAmt, scale)} /{' '}
                      {formatSignedPct(latestCursorStats.pctChange)}
                    </strong>
                  </span>
                )}
                {betweenPinnedStats && (
                  <span
                    className={`mp-kterm-hud-span ${pctTone(betweenPinnedStats.pctChange)}`}
                    title={`${betweenPinnedStats.fromDate} (${formatPrice(betweenPinnedStats.fromPrice, scale)}) → ${betweenPinnedStats.toDate} (${formatPrice(betweenPinnedStats.toPrice, scale)})${betweenPinnedStats.calendarDays !== null && betweenPinnedStats.barCount > 0 ? `，历经 ${betweenPinnedStats.barCount} 根${activeTfMeta.shortTag} / ${betweenPinnedStats.calendarDays} 天` : ''}`}
                  >
                    <span className="mp-kterm-hud-since-lbl">
                      测距 {formatPrice(betweenPinnedStats.fromPrice, scale)}→{formatPrice(betweenPinnedStats.toPrice, scale)}
                    </span>
                    <strong>
                      {formatSignedPrice(betweenPinnedStats.changeAmt, scale)} /{' '}
                      {formatSignedPct(betweenPinnedStats.pctChange)}
                    </strong>
                    <span className="mp-kterm-hud-since-span">
                      ({betweenPinnedStats.barCount === 0 ? '同日' : `${betweenPinnedStats.barCount}${activeTfMeta.unit}`})
                    </span>
                  </span>
                )}
                {pinnedBar && pinnedAnchor && dataMatchesActive && (
                  <span className="mp-kterm-hud-pin">
                    锚定 {pinnedBar.tradeDate.slice(5)} {pinnedAnchor.sourceLabel} {formatPrice(pinnedAnchor.price, scale)}
                    {activeIdentity?.bareEquityCode && isFocusableEquityCode(activeIdentity.bareEquityCode, activeAssetType) && (
                      <button
                        type="button"
                        className="mp-kterm-hud-ohlc-btn"
                        style={{ marginLeft: 6 }}
                        disabled={savingStrike}
                        onClick={() => void handleSetPinnedAsStrike()}
                        title="将该锚定价位写入云端自选心理击球位，并同步检查/建立跌破到价提醒"
                      >
                        {savingStrike ? '保存中…' : '🎯 设为击球价并建提醒'}
                      </button>
                    )}
                    <button
                      type="button"
                      className="mp-kterm-hud-pin-clear"
                      onClick={() => setPinnedAnchor(null)}
                      title="取消锚定该点位（或按 Esc）"
                    >
                      ×
                    </button>
                  </span>
                )}
              </div>

              <div className="mp-kterm-hud-ma-row">
                {anyMaVisible ? (
                  maConfigs
                    .filter(m => m.visible)
                    .map(m => {
                      const colorSpec = getMaColorSpec(m.colorSlot)
                      const val = activeMaValues.get(m.period) ?? null
                      const dist =
                        val !== null ? computePriceDistance(activeBar.close, val) : null
                      const label = `MA${m.period}`
                      const isPinnedThis =
                        pinnedAnchor?.index === activeIndex && pinnedAnchor.sourceLabel === label
                      return (
                        <button
                          key={m.period}
                          type="button"
                          className={`mp-kterm-hud-ma-btn ${colorSpec.cssClass} ${isPinnedThis ? 'is-pinned' : ''}`}
                          disabled={val === null}
                          onClick={() => handlePinOhlcPrice(val, label)}
                          title={
                            val !== null
                              ? `${activeBar.tradeDate} ${label}（${m.period}${activeTfMeta.unit}均线）：${formatPrice(val, scale)}${dist ? `（较该${activeTfMeta.unit}收盘 ${formatSignedPct(dist.pctChange)}）` : ''}；点击可锚定该均线价位测距或设击球位`
                              : `${label}：截至 ${activeBar.tradeDate} 历史根数不足 ${m.period} 根`
                          }
                        >
                          <span className={`mp-kterm-ma-swatch ${colorSpec.cssClass}`} />
                          <span>{label}</span>
                          <strong className="tabular-nums">{formatPrice(val, scale)}</strong>
                        </button>
                      )
                    })
                ) : (
                  <span className="mp-kterm-hud-muted">均线已隐藏（点击「恢复均线」显示对应均线价格）</span>
                )}
                {sinceLatestStats && (
                  <span
                    className="mp-kterm-hud-extrema"
                    title={`次日起至最新（不含 ${sinceLatestStats.fromDate} 当日收盘前自身影线）相对于起点 ${formatPrice(sinceLatestStats.basePrice, scale)} 的后续最高与最低点`}
                  >
                    后续区间 最高{' '}
                    <em className={pctTone(sinceLatestStats.periodHighPct)}>
                      {formatPrice(sinceLatestStats.periodHigh, scale)} ({formatSignedPct(sinceLatestStats.periodHighPct)})
                    </em>
                    {' · '}最低{' '}
                    <em className={pctTone(sinceLatestStats.periodLowPct)}>
                      {formatPrice(sinceLatestStats.periodLow, scale)} ({formatSignedPct(sinceLatestStats.periodLowPct)})
                    </em>
                  </span>
                )}
              </div>
            </>
          ) : (
            <div className="mp-kterm-hud-row">
              <span className="mp-kterm-hud-muted">
                {loading ? '正在加载全历史前复权 K 线数据...' : '请在左侧列表选择标的或输入 6 位代码检索'}
              </span>
            </div>
          )}
        </div>

        {/* 主图 + 副图 ECharts 交互画布 */}
        <div className={`mp-kterm-canvas-wrap ${showSubPane && renderFlowPane ? 'has-three-panes' : ''}`}>
          <div
            ref={chartHostRef}
            className="mp-kterm-canvas"
            aria-label={`${titleName}专业 K 线与均线图`}
          />
          {showSubPane && activeBar && bars.length > 0 && (
            <div
              className="mp-kterm-sub-overlay"
              style={renderFlowPane ? { top: 'calc(57% - 17px)' } : undefined}
              aria-hidden="true"
            >
              <span className="mp-kterm-sub-title">{hasVolume ? 'VOL' : '振幅%'}</span>
              <span className={pctTone(activeBar.close - activeBar.open)}>
                {hasVolume
                  ? `VOL ${formatCompactVol(activeBar.volume)}`
                  : `振幅 ${activeBar.amplitudePct !== null ? `${activeBar.amplitudePct.toFixed(2)}%` : '--'}`}
              </span>
              <span className="is-ma10">
                MA20{' '}
                {hasVolume
                  ? formatCompactVol(activeBar.subMa20)
                  : activeBar.subMa20 !== null
                    ? `${activeBar.subMa20.toFixed(2)}%`
                    : '--'}
              </span>
            </div>
          )}
          {renderFlowPane && activeBar && bars.length > 0 && capitalFlow && (
            <div
              className="mp-kterm-flow-overlay"
              style={{ top: showSubPane ? 'calc(74% - 17px)' : 'calc(76% - 17px)' }}
            >
              <span className="mp-kterm-sub-title">{capitalFlow.label}</span>
              {activeBar.netFlowYuan !== null ? (
                <>
                  <span className={pctTone(activeBar.netFlowYuan)}>
                    {timeframe === 'day' ? '净流 ' : `本${activeTfMeta.unit} `}
                    {formatCompactFlowYuan(activeBar.netFlowYuan, true)}
                  </span>
                  {activeBar.flowCum5 !== null && (
                    <span className="is-flow-cum">
                      5{activeTfMeta.unit}累计 {formatCompactFlowYuan(activeBar.flowCum5, true)}
                    </span>
                  )}
                  {activeBar.flowAuxValue !== null && capitalFlow.kind === 'ETF_SHARE_FLOW' && (
                    <span className="mp-kterm-flow-aux">
                      份额 {formatSignedUnits(activeBar.flowAuxValue)}
                    </span>
                  )}
                  {activeBar.flowAuxValue !== null && capitalFlow.kind === 'STOCK_MAIN_FLOW' && (
                    <span className="mp-kterm-flow-aux">
                      超大单 {formatCompactFlowYuan(activeBar.flowAuxValue, true)}
                    </span>
                  )}
                  {capitalFlow.sourceLabel && (
                    <span className="mp-kterm-flow-src">· {capitalFlow.sourceLabel}</span>
                  )}
                </>
              ) : capitalFlow.hasData ? (
                <span className="mp-kterm-flow-src">
                  {timeframe === 'day' &&
                  isShowingLatest &&
                  (capitalFlow.kind === 'ETF_SHARE_FLOW' || capitalFlow.kind === 'INDEX_MARGIN_FLOW')
                    ? `今日官方数据次日早间(T+1)披露（已覆盖 ${capitalFlow.earliestDate} ~ ${capitalFlow.latestDate}，共 ${capitalFlow.validBars} 日）`
                    : `该${activeTfMeta.unit}暂无资金流（已覆盖 ${capitalFlow.earliestDate} ~ ${capitalFlow.latestDate}，共 ${capitalFlow.validBars} 日）`}
                </span>
              ) : (
                <span className="mp-kterm-flow-src">
                  正在后台温和回补历史资金流（{capitalFlow.sourceLabel || '官方源'}），稍后自动更新…
                </span>
              )}
              {hasCapitalFlow && (
                <button
                  type="button"
                  className={`mp-kterm-flow-scale-btn ${flowScaleMode === 'compress' ? 'is-active' : ''}`}
                  onClick={() =>
                    setFlowScaleMode(m => (m === 'compress' ? 'linear' : 'compress'))
                  }
                  title={
                    flowScaleMode === 'compress'
                      ? '当前：柔和均显纵轴（自动按标的规模与可视区间缩紧，中小额与巨量尖峰同图清晰可见；点击切换为严格线性比例）'
                      : '当前：严格线性纵轴（按标的规模与可视区间自动紧凑定标；点击切换回柔和均显防尖峰压扁）'
                  }
                >
                  {flowScaleMode === 'compress' ? '纵轴:均显' : '纵轴:线性'}
                </button>
              )}
            </div>
          )}
          {loading && (
            <div className="mp-kterm-overlay-state">
              正在加载全历史前复权 K 线并计算多周期均线与分位...
            </div>
          )}
          {!loading && bars.length === 0 && (
            <div className="mp-kterm-overlay-state">
              {error || '当前暂无可显示的 K 线数据，请切换其他标的或稍后重试。'}
            </div>
          )}
        </div>

        {/* 底部多周期估值条带（PE / PB 原位切换 + 行业估值主锚 + PB / ROE 紧凑透出，不挤压主图高度） */}
        {peVal && (valBarMode === 'pe' || valBarMode === 'pb') && (
          <div className="mp-kterm-pebar" aria-label="多周期估值与历史分位">
            <div className="mp-kterm-pecell is-anchor" title={anchorTooltip}>
              <div className="mp-kterm-petop">
                <span className="mp-kterm-statlabel">
                  {valBarMode === 'pb' ? '当前 PB' : '当前 PE(TTM)'}
                </span>
                <div className="mp-kterm-petop-right">
                  {hasPeHistory && hasPbHistory && (
                    <span className="mp-kterm-val-switch" role="tablist" aria-label="切换 PE 或 PB 多周期分位">
                      <button
                        type="button"
                        role="tab"
                        aria-selected={valBarMode === 'pe'}
                        className={`mp-kterm-val-swbtn ${valBarMode === 'pe' ? 'is-active' : ''}`}
                        onClick={() => setValBarMetric('pe')}
                      >
                        PE
                      </button>
                      <button
                        type="button"
                        role="tab"
                        aria-selected={valBarMode === 'pb'}
                        className={`mp-kterm-val-swbtn ${valBarMode === 'pb' ? 'is-active' : ''}`}
                        onClick={() => setValBarMetric('pb')}
                      >
                        PB
                      </button>
                    </span>
                  )}
                  {peVal.valuationAnchorLabel ? (
                    <span
                      className={`mp-kterm-anchor-pill ${valuationAnchorTone(peVal.valuationAnchorCode)}`}
                      title={peVal.valuationAnchorNote || undefined}
                    >
                      {peVal.valuationAnchorLabel}
                    </span>
                  ) : (
                    peVal.targetIndexName && (
                      <span className="mp-kterm-peindex">跟踪 {peVal.targetIndexName}</span>
                    )
                  )}
                </div>
              </div>

              <div className="mp-kterm-peanchor-main">
                {valBarMode === 'pb' ? (
                  <>
                    <strong className="mp-kterm-peanchor-num">
                      {formatValuationNum(peVal.currentPb)}
                    </strong>
                    <span className={`mp-kterm-pezone ${pePercentileTone(peVal.pbPercentile)}`}>
                      {peVal.pbPercentile != null
                        ? `${peVal.pbPercentileLabel || 'PB分位'} ${peVal.pbPercentile.toFixed(1)}%`
                        : 'PB参考'}
                    </span>
                  </>
                ) : (
                  <>
                    <strong className="mp-kterm-peanchor-num">{formatPe(peVal.currentPe)}</strong>
                    <span className={`mp-kterm-pezone ${peZoneTone(peVal.valuationZone)}`}>
                      {peVal.valuationLabel}
                    </span>
                  </>
                )}
                {peVal.pePbSignalLabel && (
                  <span
                    className={`mp-kterm-signal-pill ${pePbSignalTone(peVal.pePbSignalCode)}`}
                    title={peVal.pePbSignalNote || undefined}
                  >
                    {peVal.pePbSignalLabel}
                  </span>
                )}
              </div>

              <span className="mp-kterm-pesub">
                {valBarMode === 'pb' ? (
                  <>
                    {peVal.available && peVal.currentPe != null
                      ? `PE ${formatPe(peVal.currentPe)} (${peVal.valuationLabel})`
                      : 'PE 暂无/亏损'}
                    {peVal.currentRoe != null ? ` · ROE ${formatRoePct(peVal.currentRoe)}` : ''}
                    {peVal.currentRoe == null && peVal.pbSourceLabel ? ` · ${peVal.pbSourceLabel}` : ''}
                  </>
                ) : peVal.currentPb != null || peVal.currentRoe != null ? (
                  <>
                    {peVal.currentPb != null
                      ? `PB ${formatValuationNum(peVal.currentPb)}${
                          peVal.pbPercentile != null ? ` (${peVal.pbPercentile.toFixed(1)}%)` : ''
                        }`
                      : 'PB --'}
                    {peVal.currentRoe != null ? ` · ROE ${formatRoePct(peVal.currentRoe)}` : ''}
                    {peVal.targetIndexName && peVal.currentRoe == null ? ` · ${peVal.targetIndexName}` : ''}
                  </>
                ) : (
                  <>
                    {peVal.sourceLabel || '同源估值'}
                    {peVal.asOfDate ? ` · ${peVal.asOfDate}` : ''}
                  </>
                )}
              </span>
            </div>

            {activeValWindows.map(w => {
              const tone = pePercentileTone(w.percentile)
              const metricTag = valBarMode === 'pb' ? 'PB' : 'PE'
              const rangeDigits = valBarMode === 'pb' ? 2 : 1
              return (
                <div
                  key={`${valBarMode}-${w.years}`}
                  className="mp-kterm-pecell"
                  title={formatValuationWindowTooltip(
                    valBarMode === 'pb' ? 'PB' : 'PE(TTM)',
                    valBarMode === 'pb' ? peVal.currentPb : peVal.currentPe,
                    w,
                  )}
                >
                  <div className="mp-kterm-petop">
                    <span className="mp-kterm-statlabel">
                      {w.label} {metricTag}
                      {!w.covered && w.percentile != null && w.actualSpanYears != null && (
                        <em className="mp-kterm-pepartial">仅{w.actualSpanYears}年</em>
                      )}
                    </span>
                    {w.minPe != null && w.maxPe != null && (
                      <span className="mp-kterm-perange">
                        {formatPe(w.minPe, rangeDigits)}~{formatPe(w.maxPe, rangeDigits)}
                      </span>
                    )}
                  </div>

                  {w.percentile != null ? (
                    <>
                      <div className="mp-kterm-pemain">
                        <strong className={`mp-kterm-pepct ${tone}`}>
                          {metricTag}分位 {w.percentile.toFixed(1)}%
                        </strong>
                        <span className="mp-kterm-pemed">中位 {formatPe(w.medianPe)}</span>
                      </div>
                      <div className="mp-kterm-pebar-track" aria-hidden="true">
                        <div
                          className={`mp-kterm-pebar-fill ${tone}`}
                          style={{ width: `${Math.max(2, Math.min(100, w.percentile))}%` }}
                        />
                      </div>
                    </>
                  ) : (
                    <div className="mp-kterm-pemain is-missing">
                      <span>--</span>
                      <span className="mp-kterm-pemed">
                        {w.actualSpanYears != null ? `历史仅 ${w.actualSpanYears} 年` : '样本不足'}
                      </span>
                    </div>
                  )}
                </div>
              )
            })}
          </div>
        )}

        {peVal && valBarMode === 'notice' && (
          <div className="mp-kterm-pebar-notice" aria-label="估值口径说明">
            {peVal.valuationAnchorLabel ? (
              <span
                className={`mp-kterm-anchor-pill ${valuationAnchorTone(peVal.valuationAnchorCode)}`}
                title={peVal.valuationAnchorNote || undefined}
              >
                {peVal.valuationAnchorLabel}
              </span>
            ) : (
              <span className="mp-kterm-pebar-tag">PE(TTM) 估值</span>
            )}
            {peVal.available && peVal.currentPe != null && (
              <strong className="mp-kterm-pebar-snap">PE {formatPe(peVal.currentPe)}</strong>
            )}
            {!isNonEquityValuation && peVal.currentPb != null && (
              <strong
                className="mp-kterm-pebar-snap"
                title={peVal.pbSourceLabel ? `${peVal.pbSourceLabel}${peVal.pbAsOfDate ? ` · ${peVal.pbAsOfDate}` : ''}` : undefined}
              >
                PB {formatValuationNum(peVal.currentPb)}
                {peVal.pbPercentile != null ? ` (${peVal.pbPercentile.toFixed(1)}%)` : ''}
              </strong>
            )}
            {!isNonEquityValuation && peVal.currentRoe != null && (
              <strong
                className="mp-kterm-pebar-snap"
                title={peVal.roeSourceLabel ? `${peVal.roeSourceLabel}${peVal.roeReportDate ? ` · ${peVal.roeReportDate}` : ''}` : undefined}
              >
                ROE {formatRoePct(peVal.currentRoe)}
              </strong>
            )}
            {peVal.pePbSignalLabel && (
              <span
                className={`mp-kterm-signal-pill ${pePbSignalTone(peVal.pePbSignalCode)}`}
                title={peVal.pePbSignalNote || undefined}
              >
                {peVal.pePbSignalLabel}
              </span>
            )}
            <span className="mp-kterm-pebar-msg">
              {peVal.note || '当前标的暂无 1/3/5/10 年历史 PE 口径，下方已保留多周期价格分位参考。'}
            </span>
          </div>
        )}

        {/* 底部紧凑 6 栏价格与趋势统计带 */}
        <div className="mp-kterm-statsbar">
          <div className="mp-kterm-statcell">
            <span className="mp-kterm-statlabel">历史价格位置</span>
            <strong className={`mp-kterm-statval ${positionTone(diag?.positionKey)}`}>
              {diag?.positionLabel || '--'}
              {diag?.percentile1Y != null ? ` · 1年价位 ${diag.percentile1Y}%` : ''}
            </strong>
          </div>
          <div className="mp-kterm-statcell">
            <span className="mp-kterm-statlabel">多周期价格分位（3年 / 5年 / 全）</span>
            <strong className="mp-kterm-statval">
              {diag?.percentile3Y != null ? `${diag.percentile3Y}%` : '--'} /{' '}
              {diag?.percentile5Y != null ? `${diag.percentile5Y}%` : '--'} /{' '}
              {diag?.percentileAll != null ? `${diag.percentileAll}%` : '--'}
            </strong>
          </div>
          <div className="mp-kterm-statcell">
            <span className="mp-kterm-statlabel">均线趋势结构</span>
            <strong className={`mp-kterm-statval ${trendTone(diag?.trendKey)}`}>
              {diag?.trendLabel || '--'}
            </strong>
          </div>
          <div
            className="mp-kterm-statcell"
            title={
              horizonRange
                ? `${horizonRange.windowLabel}区间（${horizonRange.fromDate} ~ ${horizonRange.toDate}${horizonRange.truncatedToAll ? '，按实际可用全部交易日' : ''}）：最低 ${formatPrice(horizonRange.low, scale)}（${horizonRange.lowDate}），最高 ${formatPrice(horizonRange.high, scale)}（${horizonRange.highDate}）${horizonRange.lockedFromShortPreset ? '。当前为 120 根短窗，底栏锚点锁定近 1 年以过滤短期杂波' : ''}`
                : undefined
            }
          >
            <span className="mp-kterm-statlabel">
              {horizonRange ? `${horizonRange.windowLabel}价格区间（低 ~ 高）` : '近 1 年价格区间（低 ~ 高）'}
            </span>
            <strong className="mp-kterm-statval">
              {formatPrice(horizonRange?.low ?? diag?.low1Y, scale)} ~{' '}
              {formatPrice(horizonRange?.high ?? diag?.high1Y, scale)}
            </strong>
          </div>
          <div
            className="mp-kterm-statcell"
            title={
              horizonRange
                ? `${horizonRange.windowLabel}独立极值口径：最高 ${formatPrice(horizonRange.high, scale)}（${horizonRange.highDate}），距高回撤 ${formatSignedPct(horizonRange.drawdownFromHighPct)}；最低 ${formatPrice(horizonRange.low, scale)}（${horizonRange.lowDate}），${horizonRange.lowAfterHigh ? '距低反弹' : '高于低点'} ${formatSignedPct(horizonRange.aboveLowPct)}（${horizonRange.lowAfterHigh ? '低点在高点之后' : '低点早于高点，反映相对起涨底部的偏离'}）${horizonRange.lockedFromShortPreset ? '。当前为 120 根短窗，底栏锁定近 1 年锚点' : ''}`
                : undefined
            }
          >
            <span className="mp-kterm-statlabel">
              {horizonRange
                ? `距高回撤 / ${horizonRange.lowAfterHigh ? '距低反弹' : '高于低点'}`
                : diag?.reboundFromPostHigh
                  ? '距高回撤 / 距低反弹'
                  : '距高回撤 / 高于低点'}
            </span>
            <strong className="mp-kterm-statval">
              <span className={pctTone(horizonRange?.drawdownFromHighPct ?? diag?.drawdownFrom1YHighPct)}>
                {formatSignedPct(horizonRange?.drawdownFromHighPct ?? diag?.drawdownFrom1YHighPct)}
              </span>
              {' / '}
              <span className={pctTone(horizonRange?.aboveLowPct ?? diag?.reboundFrom1YLowPct)}>
                {formatSignedPct(horizonRange?.aboveLowPct ?? diag?.reboundFrom1YLowPct)}
              </span>
            </strong>
          </div>
          <div className="mp-kterm-statcell">
            <span className="mp-kterm-statlabel">近期节奏（5日 / 20日 / 60日）</span>
            <strong className="mp-kterm-statval">
              <span className={pctTone(diag?.change5dPct)}>
                {formatSignedPct(diag?.change5dPct)}
              </span>
              {' / '}
              <span className={pctTone(diag?.change20dPct)}>
                {formatSignedPct(diag?.change20dPct)}
              </span>
              {' / '}
              <span className={pctTone(diag?.change60dPct)}>
                {formatSignedPct(diag?.change60dPct)}
              </span>
            </strong>
          </div>
        </div>

        {/* 底部微状态栏 */}
        <footer className="mp-kterm-footbar">
          <span>
            {activeTfMeta.shortTag} 共 {bars.length.toLocaleString('zh-CN')} 根
            {data?.firstTradeDate && data?.latestDate
              ? `（${data.firstTradeDate} ~ ${data.latestDate}）`
              : ''}
            {data?.source ? ` · 数据源：${data.source}` : ''}
          </span>
          <span className="mp-kterm-hints">
            滚轮缩放 · 拖拽平移 · 十字线自由测距 · 点击画布或开高低收锚定任意价位 · ←/→ 逐根 · ↑/↓ 换标的 · F 全屏 · 双击复位
          </span>
        </footer>
      </div>

      {/* 右侧：可收起的位置简报与直达研判侧栏 */}
      {showBriefing && diag && (
        <aside className="mp-kterm-briefing" aria-label="位置趋势简报与关联标的">
          <div className="mp-kterm-br-head">
            <strong>位置趋势简报</strong>
            <span className="mp-kterm-br-code">{activeCode}</span>
          </div>

          {costPrice !== null && (
            <div className="mp-kterm-cost-card">
              <span>我的持仓成本价</span>
              <strong>{formatPrice(costPrice, scale)}</strong>
            </div>
          )}

          {peVal && peVal.valuationAnchorLabel && (
            <div className="mp-kterm-br-section">
              <div className="mp-kterm-br-pehead">
                <span className="mp-kterm-br-label">估值主锚 · PB 与 ROE</span>
                <span
                  className={`mp-kterm-anchor-pill ${valuationAnchorTone(peVal.valuationAnchorCode)}`}
                >
                  {peVal.valuationAnchorLabel}
                </span>
              </div>
              {peVal.valuationAnchorNote && (
                <p className="mp-kterm-br-penote">{peVal.valuationAnchorNote}</p>
              )}

              {!isNonEquityValuation && (
                <div className="mp-kterm-br-pbroe-grid">
                  <div className="mp-kterm-br-metric-card">
                    <span className="mp-kterm-br-metric-lbl">市净率 PB</span>
                    <strong className="mp-kterm-br-metric-val">
                      {formatValuationNum(peVal.currentPb)}
                    </strong>
                    {peVal.pbPercentile != null ? (
                      <>
                        <div className="mp-kterm-br-metric-sub">
                          <span className={pePercentileTone(peVal.pbPercentile)}>
                            {peVal.pbPercentileLabel || '历史分位'} {peVal.pbPercentile.toFixed(1)}%
                          </span>
                        </div>
                        <div className="mp-kterm-pctbar-track">
                          <div
                            className={`mp-kterm-pctbar-fill ${pePercentileTone(peVal.pbPercentile)}`}
                            style={{ width: `${Math.max(2, Math.min(100, peVal.pbPercentile))}%` }}
                          />
                        </div>
                      </>
                    ) : (
                      <span className="mp-kterm-br-metric-sub">
                        {peVal.currentPb != null
                          ? peVal.pbSourceLabel?.includes('补齐中')
                            ? '历史 PB 分位后台补齐中，稍后刷新可切多周期'
                            : '历史分位待累计'
                          : '暂无免费 PB 源'}
                      </span>
                    )}
                    <span className="mp-kterm-br-metric-src">
                      {peVal.pbSourceLabel || '口径缺失留空'}
                      {peVal.pbAsOfDate ? ` · ${peVal.pbAsOfDate}` : ''}
                    </span>
                  </div>

                  <div className="mp-kterm-br-metric-card">
                    <span className="mp-kterm-br-metric-lbl">净资产收益率 ROE</span>
                    <strong className="mp-kterm-br-metric-val">
                      {formatRoePct(peVal.currentRoe, 2)}
                    </strong>
                    {roeBadge ? (
                      <span className={`mp-kterm-roe-badge ${roeBadge.tone}`}>
                        {roeBadge.label}
                      </span>
                    ) : (
                      <span className="mp-kterm-br-metric-sub">暂无免费 ROE 源</span>
                    )}
                    <span className="mp-kterm-br-metric-src">
                      {peVal.roeSourceLabel || '口径缺失留空'}
                      {peVal.roeReportDate ? ` · ${peVal.roeReportDate}` : ''}
                    </span>
                  </div>
                </div>
              )}

              {peVal.pePbSignalLabel && peVal.pePbSignalNote && (
                <div
                  className={`mp-kterm-br-signal-box ${pePbSignalTone(peVal.pePbSignalCode)}`}
                >
                  <strong>PE×PB×ROE 交叉检验 · {peVal.pePbSignalLabel}</strong>
                  <p>{peVal.pePbSignalNote}</p>
                </div>
              )}
            </div>
          )}

          {peVal && (
            <div className="mp-kterm-br-section">
              <div className="mp-kterm-br-pehead">
                <span className="mp-kterm-br-label">PE(TTM) 多周期分位（1/3/5/10年）</span>
                {peVal.available && (
                  <strong
                    className={`mp-kterm-pezone ${peZoneTone(peVal.valuationZone)}`}
                    title={peVal.note || undefined}
                  >
                    {formatPe(peVal.currentPe)} · {peVal.valuationLabel}
                  </strong>
                )}
              </div>

              {peVal.available && peVal.hasHistory ? (
                <>
                  {peVal.windows.map(w => {
                    const tone = pePercentileTone(w.percentile)
                    return (
                      <div key={w.years} className="mp-kterm-pctbar-row">
                        <div className="mp-kterm-pctbar-meta">
                          <span>
                            {w.label} PE分位
                            {!w.covered && w.percentile != null && w.actualSpanYears != null
                              ? `（仅${w.actualSpanYears}年）`
                              : ''}
                          </span>
                          <strong className={tone}>
                            {w.percentile != null ? `${w.percentile.toFixed(1)}%` : '历史不足'}
                          </strong>
                        </div>
                        <div className="mp-kterm-pctbar-track">
                          <div
                            className={`mp-kterm-pctbar-fill ${tone}`}
                            style={{ width: `${Math.max(0, Math.min(100, w.percentile ?? 0))}%` }}
                          />
                        </div>
                        {w.percentile != null && (
                          <div className="mp-kterm-br-pesub">
                            <span>中位 {formatPe(w.medianPe)}</span>
                            <span>
                              区间 {formatPe(w.minPe)} ~ {formatPe(w.maxPe)}
                            </span>
                          </div>
                        )}
                      </div>
                    )
                  })}
                  {peVal.note && <p className="mp-kterm-br-penote">{peVal.note}</p>}
                </>
              ) : (
                <p className="mp-kterm-br-penote">
                  {peVal.note || '当前标的暂无历史 PE 口径，可参考下方多周期价格分位。'}
                </p>
              )}
            </div>
          )}

          <div className="mp-kterm-br-section">
            <div className="mp-kterm-br-label">多周期历史价格分位水位</div>
            {[
              { label: '近 1 年价格分位', val: diag.percentile1Y },
              { label: '近 3 年价格分位', val: diag.percentile3Y },
              { label: '近 5 年价格分位', val: diag.percentile5Y },
              { label: '全部历史价格分位', val: diag.percentileAll },
            ].map(item => (
              <div key={item.label} className="mp-kterm-pctbar-row">
                <div className="mp-kterm-pctbar-meta">
                  <span>{item.label}</span>
                  <strong>{item.val != null ? `${item.val}%` : '--'}</strong>
                </div>
                <div className="mp-kterm-pctbar-track">
                  <div
                    className={`mp-kterm-pctbar-fill ${
                      item.val == null
                        ? ''
                        : item.val <= 25
                          ? 'is-low'
                          : item.val >= 75
                            ? 'is-high'
                            : 'is-mid'
                    }`}
                    style={{ width: `${Math.max(0, Math.min(100, item.val ?? 0))}%` }}
                  />
                </div>
              </div>
            ))}
          </div>

          {capitalFlow && capitalFlow.supported && (
            <div className="mp-kterm-br-section">
              <div className="mp-kterm-br-pehead">
                <span className="mp-kterm-br-label">资金流向（{capitalFlow.label}）</span>
                <span className="mp-kterm-pezone">
                  {capitalFlow.hasData ? `已覆盖 ${capitalFlow.validBars} 日` : '后台回补中'}
                </span>
              </div>
              {latestFlowBar && (
                <div className="mp-kterm-br-flowrow">
                  <span>最新（{latestFlowBar.tradeDate}）</span>
                  <strong className={pctTone(latestFlowBar.netFlowYuan)}>
                    {formatCompactFlowYuan(latestFlowBar.netFlowYuan, true)}
                  </strong>
                  {latestFlowBar.flowCum5 !== null && (
                    <span className="mp-kterm-br-flowcum">
                      5{activeTfMeta.unit}累计 {formatCompactFlowYuan(latestFlowBar.flowCum5, true)}
                    </span>
                  )}
                </div>
              )}
              <p className="mp-kterm-br-penote">
                {capitalFlow.sourceLabel ? `口径：${capitalFlow.sourceLabel}` : ''}
                {capitalFlow.earliestDate && capitalFlow.latestDate
                  ? `（${capitalFlow.earliestDate} ~ ${capitalFlow.latestDate}）`
                  : ''}
                {capitalFlow.note ? `。${capitalFlow.note}` : ''}
              </p>
            </div>
          )}

          <div className={`mp-kterm-br-box ${diag.inverseChinaRisk ? 'is-inverse' : ''}`}>
            <div className="mp-kterm-br-label">客观结构解读</div>
            <p>{diag.summary}</p>
            {peVal?.pePbSignalLabel && peVal.pePbSignalNote && (
              <p className={`mp-kterm-br-signal-inline ${pePbSignalTone(peVal.pePbSignalCode)}`}>
                <strong>估值交叉提示（{peVal.pePbSignalLabel}）：</strong>
                {peVal.pePbSignalNote}
              </p>
            )}
            <p className="mp-kterm-br-note">{diag.directionNote}</p>
          </div>

          {data && data.relatedEtfs.length > 0 && (
            <div className="mp-kterm-br-section">
              <div className="mp-kterm-br-label">深度研判与关联标的</div>
              <div className="mp-kterm-br-etfs">
                {data.relatedEtfs.map(etf => (
                  <Link
                    key={etf.code}
                    to={`/code-lookup?code=${etf.code}`}
                    className="mp-kterm-br-etf"
                    onClick={() => {
                      if (mode === 'modal') handleCloseModal()
                    }}
                  >
                    <div className="mp-kterm-br-etftop">
                      <strong>{etf.name}</strong>
                      <span>{etf.code}</span>
                    </div>
                    <small>{etf.relationNote}</small>
                  </Link>
                ))}
              </div>
            </div>
          )}

          <div className="mp-kterm-br-disclaimer">{data?.disclaimer}</div>
        </aside>
      )}
    </div>
  )

  if (mode === 'embedded') {
    return terminalShell
  }

  const modalContent = (
    <div
      className={`mp-kterm-backdrop ${isExpanded ? 'is-fullscreen' : ''}`}
      onClick={() => {
        if (!isExpanded) handleCloseModal()
      }}
    >
      {terminalShell}
    </div>
  )

  return typeof document !== 'undefined' ? createPortal(modalContent, document.body) : modalContent
}
