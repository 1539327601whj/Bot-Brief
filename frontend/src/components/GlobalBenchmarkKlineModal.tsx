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
  fetchGlobalBenchmarkKline,
  syncAllGlobalBenchmarks,
  type GlobalBenchmarkCard,
  type GlobalBenchmarkKlineView,
} from '../api/marketPulse'
import {
  buildTerminalBars,
  computeWindowIndices,
  formatCompactVol,
  formatPrice,
  formatSignedPct,
  formatSignedPrice,
  type KlineTimeframe,
  type KlineWindowPreset,
  type TerminalBar,
} from '../utils/globalKlineTransform'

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

interface Props {
  open: boolean
  symbol: string | null
  benchmarks: GlobalBenchmarkCard[]
  isAdmin: boolean
  onSelectSymbol: (symbol: string) => void
  onClose: () => void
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
  ma5: string
  ma10: string
  ma20: string
  ma40: string
  ma60: string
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

interface MaToggleSpec {
  key: 'ma5' | 'ma10' | 'ma20' | 'ma40' | 'ma60'
  label: string
  cssClass: string
}

const MA_TOGGLES: MaToggleSpec[] = [
  { key: 'ma5', label: '5', cssClass: 'is-ma5' },
  { key: 'ma10', label: '10', cssClass: 'is-ma10' },
  { key: 'ma20', label: '20', cssClass: 'is-ma20' },
  { key: 'ma40', label: '40', cssClass: 'is-ma40' },
  { key: 'ma60', label: '60', cssClass: 'is-ma60' },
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
    ma5: v('--kterm-ma5'),
    ma10: v('--kterm-ma10'),
    ma20: v('--kterm-ma20'),
    ma40: v('--kterm-ma40'),
    ma60: v('--kterm-ma60'),
    zoomFill: v('--kterm-zoom-fill'),
    zoomLine: v('--kterm-zoom-line'),
    crosshair: v('--kterm-crosshair'),
    axisLabelBg: v('--kterm-axis-label-bg'),
    onVivid: v('--kterm-on-vivid'),
  }
}

export default function GlobalBenchmarkKlineModal({
  open,
  symbol,
  benchmarks,
  isAdmin,
  onSelectSymbol,
  onClose,
}: Props) {
  const [chartTheme, setChartTheme] = useState<TerminalTheme>('dark')
  const [isMaximized, setIsMaximized] = useState(false)
  const [isFullscreen, setIsFullscreen] = useState(false)
  const [showSidebar, setShowSidebar] = useState(() =>
    typeof window !== 'undefined' ? window.innerWidth >= 900 : true,
  )
  const [showBriefing, setShowBriefing] = useState(() =>
    typeof window !== 'undefined' ? window.innerWidth >= 1320 : false,
  )
  const [searchQuery, setSearchQuery] = useState('')
  const [timeframe, setTimeframe] = useState<KlineTimeframe>('day')
  const [windowPreset, setWindowPreset] = useState<KlineWindowPreset>('1y')
  const [visibleMa, setVisibleMa] = useState<Record<MaToggleSpec['key'], boolean>>({
    ma5: true,
    ma10: true,
    ma20: true,
    ma40: true,
    ma60: true,
  })
  const [showSubPane, setShowSubPane] = useState(true)

  const [loading, setLoading] = useState(false)
  const [syncing, setSyncing] = useState(false)
  const [syncNotice, setSyncNotice] = useState('')
  const [error, setError] = useState('')
  const [data, setData] = useState<GlobalBenchmarkKlineView | null>(null)
  const [hoverIndex, setHoverIndex] = useState<number | null>(null)

  const cacheRef = useRef<Map<string, GlobalBenchmarkKlineView>>(new Map())
  const shellRef = useRef<HTMLDivElement | null>(null)
  const chartHostRef = useRef<HTMLDivElement | null>(null)
  const chartInstRef = useRef<EChartsType | null>(null)
  const barsLengthRef = useRef<number>(0)
  const hoverIndexRef = useRef<number | null>(null)
  const manualZoomRef = useRef<{ start: number; end: number } | null>(null)

  useEffect(() => {
    hoverIndexRef.current = hoverIndex
  }, [hoverIndex])

  const filteredBenchmarks = useMemo(() => {
    const q = searchQuery.trim().toLowerCase()
    if (!q) return benchmarks
    return benchmarks.filter(
      b =>
        b.name.toLowerCase().includes(q) ||
        b.symbol.toLowerCase().includes(q) ||
        b.regionTag.toLowerCase().includes(q),
    )
  }, [benchmarks, searchQuery])

  // 加载完整历史（range=all），切品种秒级读缓存，窗口缩放 100% 本地丝滑无感
  const loadSymbol = useCallback(async (sym: string, bypassCache = false) => {
    if (!bypassCache) {
      const hit = cacheRef.current.get(sym)
      if (hit) {
        setData(hit)
        setError('')
        setHoverIndex(null)
        return
      }
    }
    setLoading(true)
    setError('')
    try {
      const res = await fetchGlobalBenchmarkKline(sym, 'all')
      if (res.code === 200 && res.data) {
        cacheRef.current.set(sym, res.data)
        setData(res.data)
        setHoverIndex(null)
      } else {
        setError(res.message || '加载跨市场全历史日 K 失败')
      }
    } catch (e) {
      setError(e instanceof Error ? e.message : '加载跨市场全历史日 K 失败')
    } finally {
      setLoading(false)
    }
  }, [])

  useEffect(() => {
    if (!open || !symbol) return
    void loadSymbol(symbol, false)
  }, [open, symbol, loadSymbol])

  // 聚合为日 / 周 / 月 K 并计算 MA5/10/20/40/60
  const { bars, hasVolume } = useMemo(
    () => buildTerminalBars(data?.bars ?? [], timeframe),
    [data?.bars, timeframe],
  )

  useEffect(() => {
    barsLengthRef.current = bars.length
    manualZoomRef.current = null
    setHoverIndex(null)
  }, [bars.length, symbol, timeframe])

  const activeChip = useMemo(
    () => benchmarks.find(b => b.symbol === symbol) ?? null,
    [benchmarks, symbol],
  )
  const scale = data?.priceScale ?? (symbol === 'fx_susdcnh' ? 4 : 2)
  const latestBar: TerminalBar | null = bars.length > 0 ? bars[bars.length - 1] : null
  const activeBar: TerminalBar | null =
    hoverIndex !== null && hoverIndex >= 0 && hoverIndex < bars.length ? bars[hoverIndex] : latestBar
  const isShowingLatest = activeBar !== null && latestBar !== null && activeBar === latestBar
  const activeTfMeta = TIMEFRAMES.find(t => t.key === timeframe) ?? TIMEFRAMES[0]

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
  }, [bars.length, timeframe, windowPreset])

  const handleSyncAll = async () => {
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
        if (symbol) await loadSymbol(symbol, true)
      } else {
        setError(res.message || '同步失败')
      }
    } catch (e) {
      setError(e instanceof Error ? e.message : '同步失败')
    } finally {
      setSyncing(false)
    }
  }

  // 进入/退出浏览器原生全屏（铺满整个物理显示器，自动兼容不支持 Fullscreen API 的环境降级为 100vw×100vh）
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
        // 忽略退出异常，兜底同步状态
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
        if (reqEl.requestFullscreen) {
          await reqEl.requestFullscreen()
        } else if (reqEl.webkitRequestFullscreen) {
          await reqEl.webkitRequestFullscreen()
        }
      } catch {
        // 浏览器策略或受限容器不支持原生全屏时，仍保持 100vw×100vh 视口全屏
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
    onClose()
  }, [onClose])

  // 监听原生全屏切换（包括用户按 Esc 退出原生全屏时同步 UI 状态与 ECharts 尺寸）
  useEffect(() => {
    if (!open) return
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
  }, [open])

  // 弹窗打开时锁定底层页面滚动，避免滚轮缩放时误滚背景
  useEffect(() => {
    if (!open) return
    const prevOverflow = document.body.style.overflow
    document.body.style.overflow = 'hidden'
    return () => {
      document.body.style.overflow = prevOverflow
    }
  }, [open])

  // 全键盘看盘支持：↑/↓ 切换指标，←/→ 逐根步进十字线，F 键切换全屏，Esc 先退出全屏/放大再关闭弹窗
  useEffect(() => {
    if (!open || !symbol) return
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
        e.preventDefault()
        if (isFullscreen) {
          void toggleBrowserFullscreen()
        } else if (isMaximized) {
          setIsMaximized(false)
        } else {
          handleCloseModal()
        }
        return
      }
      if ((e.key === 'ArrowUp' || e.key === 'ArrowDown') && filteredBenchmarks.length > 1) {
        e.preventDefault()
        const idx = filteredBenchmarks.findIndex(b => b.symbol === symbol)
        const base = idx >= 0 ? idx : 0
        const nextIdx =
          e.key === 'ArrowUp'
            ? (base - 1 + filteredBenchmarks.length) % filteredBenchmarks.length
            : (base + 1) % filteredBenchmarks.length
        setSyncNotice('')
        onSelectSymbol(filteredBenchmarks[nextIdx].symbol)
        return
      }
      if ((e.key === 'ArrowLeft' || e.key === 'ArrowRight') && barsLengthRef.current > 0) {
        e.preventDefault()
        const maxIdx = barsLengthRef.current - 1
        const cur = hoverIndexRef.current ?? maxIdx
        const next = e.key === 'ArrowLeft' ? Math.max(0, cur - 1) : Math.min(maxIdx, cur + 1)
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
    open,
    symbol,
    isFullscreen,
    isMaximized,
    filteredBenchmarks,
    onSelectSymbol,
    handleCloseModal,
    toggleBrowserFullscreen,
  ])

  // ECharts 实例创建、ResizeObserver、悬停十字线与双击重置
  useEffect(() => {
    if (!open) return
    const host = chartHostRef.current
    if (!host) return

    const inst = echarts.init(host, undefined, { renderer: 'canvas' })
    chartInstRef.current = inst

    inst.on('updateAxisPointer', (evt: unknown) => {
      const e = evt as { axesInfo?: Array<{ value?: number }> }
      const idx = e?.axesInfo?.[0]?.value
      if (typeof idx === 'number' && idx >= 0 && idx < barsLengthRef.current) {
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
    const onGlobalOut = () => setHoverIndex(null)
    const onDblClick = () => {
      if (barsLengthRef.current <= 0) return
      manualZoomRef.current = null
      setWindowPreset('all')
      inst.dispatchAction({
        type: 'dataZoom',
        dataZoomIndex: 0,
        startValue: 0,
        endValue: barsLengthRef.current - 1,
      })
    }
    zr.on('globalout', onGlobalOut)
    zr.on('dblclick', onDblClick)

    const ro = new ResizeObserver(() => {
      inst.resize()
    })
    ro.observe(host)

    return () => {
      zr.off('globalout', onGlobalOut)
      zr.off('dblclick', onDblClick)
      ro.disconnect()
      inst.dispose()
      chartInstRef.current = null
    }
  }, [open])

  // 布局面板展开/收起或全屏/放大切换后触发下一帧 resize
  useEffect(() => {
    if (!open) return
    const id = requestAnimationFrame(() => {
      chartInstRef.current?.resize()
    })
    return () => cancelAnimationFrame(id)
  }, [open, isFullscreen, isMaximized, showSidebar, showBriefing, showSubPane])

  // 构建并渲染双主副图专业 K 线配置（纯语义 Token 读取，无硬编码色值）
  useEffect(() => {
    if (!open) return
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
      // ECharts candlestick 顺序：[open, close, low, high]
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
      const { startIndex, endIndex } = computeWindowIndices(bars.length, timeframe, windowPreset)
      const zoomSpan = manualZoomRef.current
        ? { start: manualZoomRef.current.start, end: manualZoomRef.current.end }
        : { startValue: startIndex, endValue: endIndex }
      const last = bars[bars.length - 1]
      const lastIsUp = (last.pctChange ?? last.close - last.open) >= 0
      const lastColor = lastIsUp ? p.up : p.down

      const grids = showSubPane
        ? [
            { left: 60, right: 64, top: 26, bottom: '28%' },
            { left: 60, right: 64, top: '76%', bottom: 52 },
          ]
        : [{ left: 60, right: 64, top: 26, bottom: 52 }]

      const xAxes = showSubPane
        ? [
            {
              type: 'category' as const,
              gridIndex: 0,
              data: dates,
              boundaryGap: true,
              axisLine: { lineStyle: { color: p.border } },
              axisTick: { show: false },
              axisLabel: { show: false },
              splitLine: { show: true, lineStyle: { color: p.grid, type: 'dashed' as const } },
              axisPointer: { label: { show: false } },
              min: 'dataMin' as const,
              max: 'dataMax' as const,
            },
            {
              type: 'category' as const,
              gridIndex: 1,
              data: dates,
              boundaryGap: true,
              axisLine: { lineStyle: { color: p.border } },
              axisTick: { show: false },
              axisLabel: { color: p.muted, fontSize: 10.5 },
              splitLine: { show: false },
              min: 'dataMin' as const,
              max: 'dataMax' as const,
            },
          ]
        : [
            {
              type: 'category' as const,
              gridIndex: 0,
              data: dates,
              boundaryGap: true,
              axisLine: { lineStyle: { color: p.border } },
              axisTick: { show: false },
              axisLabel: { color: p.muted, fontSize: 10.5 },
              splitLine: { show: true, lineStyle: { color: p.grid, type: 'dashed' as const } },
              min: 'dataMin' as const,
              max: 'dataMax' as const,
            },
          ]

      const yAxes = showSubPane
        ? [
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
                formatter: (v: number) => v.toFixed(scale === 4 ? 3 : 2),
              },
              splitLine: { show: true, lineStyle: { color: p.grid, type: 'dashed' as const } },
            },
            {
              type: 'value' as const,
              gridIndex: 1,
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
              splitLine: { show: true, lineStyle: { color: p.grid, type: 'dashed' as const } },
            },
          ]
        : [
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
                formatter: (v: number) => v.toFixed(scale === 4 ? 3 : 2),
              },
              splitLine: { show: true, lineStyle: { color: p.grid, type: 'dashed' as const } },
            },
          ]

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
            data: [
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
            ],
          },
        },
      ]

      const maLineDefs: { key: MaToggleSpec['key']; name: string; color: string }[] = [
        { key: 'ma5', name: 'MA5', color: p.ma5 },
        { key: 'ma10', name: 'MA10', color: p.ma10 },
        { key: 'ma20', name: 'MA20', color: p.ma20 },
        { key: 'ma40', name: 'MA40', color: p.ma40 },
        { key: 'ma60', name: 'MA60', color: p.ma60 },
      ]

      for (const m of maLineDefs) {
        if (!visibleMa[m.key]) continue
        series.push({
          name: m.name,
          type: 'line',
          xAxisIndex: 0,
          yAxisIndex: 0,
          data: bars.map(b => b[m.key]),
          showSymbol: false,
          smooth: false,
          lineStyle: { width: 1.15, color: m.color },
          emphasis: { disabled: true },
        })
      }

      if (showSubPane) {
        series.push(
          {
            name: hasVolume ? '成交量' : '振幅%',
            type: 'bar',
            xAxisIndex: 1,
            yAxisIndex: 1,
            data: subData,
            barMaxWidth: 12,
          },
          {
            name: hasVolume ? 'VOL-MA20' : '振幅MA20',
            type: 'line',
            xAxisIndex: 1,
            yAxisIndex: 1,
            data: subMa,
            showSymbol: false,
            smooth: false,
            lineStyle: { width: 1.1, color: p.ma10 },
            emphasis: { disabled: true },
          },
        )
      }

      const xAxisIndices = showSubPane ? [0, 1] : [0]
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
            left: 60,
            right: 64,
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
  }, [open, bars, hasVolume, scale, timeframe, windowPreset, visibleMa, showSubPane, chartTheme])

  if (!open || !symbol) return null

  const diag = data?.diagnosis
  const headPrice = data?.latestPrice ?? activeChip?.price
  const headPct = data?.latestPctChange ?? activeChip?.pctChange
  const headTime = data?.liveQuoteTime || activeChip?.quoteTime || ''
  const titleName = data?.name || activeChip?.name || symbol
  const titleRegion = data?.regionTag || activeChip?.regionTag || '跨市场'

  const isExpanded = isFullscreen || isMaximized

  const modalContent = (
    <div
      className={`mp-kterm-backdrop ${isExpanded ? 'is-fullscreen' : ''}`}
      onClick={() => {
        if (!isExpanded) handleCloseModal()
      }}
    >
      <div
        ref={shellRef}
        data-kterm={chartTheme}
        className={`mp-kterm-shell ${isExpanded ? 'is-fullscreen' : ''}`}
        onClick={e => e.stopPropagation()}
        role="dialog"
        aria-modal="true"
        aria-label="全球跨市场专业 K 线看盘终端"
      >
        {/* 左侧：可收起的 12 项跨市场品种行情列表 */}
        {showSidebar && (
          <aside className="mp-kterm-sidebar" aria-label="全球跨市场指标列表">
            <div className="mp-kterm-sb-head">
              <strong>全球跨市场</strong>
              <span>{benchmarks.length} 项</span>
            </div>
            <div className="mp-kterm-sb-search">
              <input
                type="text"
                value={searchQuery}
                onChange={e => setSearchQuery(e.target.value)}
                placeholder="搜索指标 / 代码 / 类别"
                aria-label="搜索跨市场指标"
              />
            </div>
            <div className="mp-kterm-sb-cols">
              <span>指标</span>
              <span>最新</span>
              <span>涨跌</span>
            </div>
            <div className="mp-kterm-sb-list" role="listbox" aria-label="跨市场指标切换列表">
              {filteredBenchmarks.map(b => {
                const isSelected = b.symbol === symbol
                const bScale = b.symbol === 'fx_susdcnh' ? 4 : 2
                const tone = pctTone(b.pctChange)
                return (
                  <button
                    key={b.symbol}
                    type="button"
                    role="option"
                    aria-selected={isSelected}
                    className={`mp-kterm-sb-row ${isSelected ? 'is-active' : ''}`}
                    onClick={() => {
                      setSyncNotice('')
                      onSelectSymbol(b.symbol)
                    }}
                  >
                    <div className="mp-kterm-sb-namecol">
                      <span className="mp-kterm-sb-name">{b.name}</span>
                      <span className="mp-kterm-sb-code">
                        {b.symbol} · {b.regionTag}
                      </span>
                    </div>
                    <span className={`mp-kterm-sb-price ${tone}`}>
                      {formatPrice(b.price, bScale)}
                    </span>
                    <span className={`mp-kterm-sb-pct ${tone}`}>
                      {formatSignedPct(b.pctChange)}
                    </span>
                  </button>
                )
              })}
              {filteredBenchmarks.length === 0 && (
                <div className="mp-kterm-sb-empty">未匹配到对应指标</div>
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
          {/* 顶部品种标题 + 实时大报价 + 终端控制按钮（双击顶栏可快速放大/还原） */}
          <header
            className="mp-kterm-topbar"
            onDoubleClick={e => {
              if ((e.target as HTMLElement).closest('button')) return
              setIsMaximized(v => !v)
            }}
          >
            <div className="mp-kterm-idblock">
              <div className="mp-kterm-titleline">
                <h3 className="mp-kterm-title">
                  {titleName} / {symbol}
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
                  ? `${data.firstTradeDate} ~ ${data.latestDate}（共 ${data.totalStoredBars.toLocaleString('zh-CN')} 个交易日${headTime ? ' · 含最新实时' : ''}）`
                  : '正在读取全历史日 K'}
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
                {!isFullscreen && (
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
                {isAdmin && (
                  <button
                    type="button"
                    className="mp-kterm-btn"
                    disabled={syncing}
                    onClick={handleSyncAll}
                    title="手工同步全部 12 项跨市场指标全历史日 K 入库"
                  >
                    {syncing ? '同步中...' : '同步全历史'}
                  </button>
                )}
                <button
                  type="button"
                  className="mp-kterm-btn mp-kterm-closebtn"
                  onClick={handleCloseModal}
                  aria-label="关闭 K 线终端"
                >
                  关闭
                </button>
              </div>
            </div>
          </header>

          {/* 第二行控制条：日/周/月 + 快捷视窗缩放 + 多均线/副图勾选 */}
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
              {MA_TOGGLES.map(m => (
                <label key={m.key} className="mp-kterm-ma-check">
                  <input
                    type="checkbox"
                    checked={visibleMa[m.key]}
                    onChange={e =>
                      setVisibleMa(prev => ({ ...prev, [m.key]: e.target.checked }))
                    }
                  />
                  <span className={`mp-kterm-ma-swatch ${m.cssClass}`} />
                  <span>{m.label}</span>
                </label>
              ))}
              <label className="mp-kterm-ma-check">
                <input
                  type="checkbox"
                  checked={showSubPane}
                  onChange={e => setShowSubPane(e.target.checked)}
                />
                <span className="mp-kterm-ma-swatch is-vol" />
                <span>{hasVolume ? '成交量' : '振幅%'}</span>
              </label>
            </div>
          </div>

          {/* 提示条（同步成功 / 报错） */}
          {syncNotice && <div className="mp-kterm-banner is-ok">{syncNotice}</div>}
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
                  <span className="mp-kterm-hud-item">
                    开{' '}
                    <em className={cmpPrevTone(activeBar.open, activeBar.prevClose)}>
                      {formatPrice(activeBar.open, scale)}
                    </em>
                  </span>
                  <span className="mp-kterm-hud-item">
                    高{' '}
                    <em className={cmpPrevTone(activeBar.high, activeBar.prevClose)}>
                      {formatPrice(activeBar.high, scale)}
                    </em>
                  </span>
                  <span className="mp-kterm-hud-item">
                    低{' '}
                    <em className={cmpPrevTone(activeBar.low, activeBar.prevClose)}>
                      {formatPrice(activeBar.low, scale)}
                    </em>
                  </span>
                  <span className="mp-kterm-hud-item">
                    收{' '}
                    <em className={cmpPrevTone(activeBar.close, activeBar.prevClose)}>
                      {formatPrice(activeBar.close, scale)}
                    </em>
                  </span>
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
                </div>

                <div className="mp-kterm-hud-ma-row">
                  <span className="is-ma5">MA5 {formatPrice(activeBar.ma5, scale)}</span>
                  <span className="is-ma10">MA10 {formatPrice(activeBar.ma10, scale)}</span>
                  <span className="is-ma20">MA20 {formatPrice(activeBar.ma20, scale)}</span>
                  <span className="is-ma40">MA40 {formatPrice(activeBar.ma40, scale)}</span>
                  <span className="is-ma60">MA60 {formatPrice(activeBar.ma60, scale)}</span>
                </div>
              </>
            ) : (
              <div className="mp-kterm-hud-row">
                <span className="mp-kterm-hud-muted">
                  {loading ? '正在加载全历史 K 线数据...' : '暂无可显示的 K 线数据'}
                </span>
              </div>
            )}
          </div>

          {/* 主图 + 副图 ECharts 交互画布 */}
          <div className="mp-kterm-canvas-wrap">
            <div
              ref={chartHostRef}
              className="mp-kterm-canvas"
              aria-label={`${titleName}专业 K 线与均线图`}
            />
            {showSubPane && activeBar && bars.length > 0 && (
              <div className="mp-kterm-sub-overlay" aria-hidden="true">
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
            {loading && (
              <div className="mp-kterm-overlay-state">
                正在读取全历史 K 线并计算多周期均线...
              </div>
            )}
            {!loading && bars.length === 0 && (
              <div className="mp-kterm-overlay-state">
                当前暂无该指标的历史日 K，请点击右上角「同步全历史」初始化入库。
              </div>
            )}
          </div>

          {/* 底部紧凑 6 栏统计带（仿交易终端盘口信息栏） */}
          <div className="mp-kterm-statsbar">
            <div className="mp-kterm-statcell">
              <span className="mp-kterm-statlabel">历史价格位置</span>
              <strong className={`mp-kterm-statval ${positionTone(diag?.positionKey)}`}>
                {diag?.positionLabel || '--'}
                {diag?.percentile1Y != null ? ` · 1年 ${diag.percentile1Y}%` : ''}
              </strong>
            </div>
            <div className="mp-kterm-statcell">
              <span className="mp-kterm-statlabel">多周期分位（3年 / 5年 / 全）</span>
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
            <div className="mp-kterm-statcell">
              <span className="mp-kterm-statlabel">近 1 年区间（低 ~ 高）</span>
              <strong className="mp-kterm-statval">
                {formatPrice(diag?.low1Y, scale)} ~ {formatPrice(diag?.high1Y, scale)}
              </strong>
            </div>
            <div className="mp-kterm-statcell">
              <span className="mp-kterm-statlabel">距高回撤 / 距低反弹</span>
              <strong className="mp-kterm-statval">
                <span className={pctTone(diag?.drawdownFrom1YHighPct)}>
                  {formatSignedPct(diag?.drawdownFrom1YHighPct)}
                </span>
                {' / '}
                <span className={pctTone(diag?.reboundFrom1YLowPct)}>
                  {formatSignedPct(diag?.reboundFrom1YLowPct)}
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
              滚轮缩放 · 拖拽平移 · 底部缩略条选区 · ←/→ 逐根 · ↑/↓ 换指标 · F 真全屏 · 双击画布恢复全部
            </span>
          </footer>
        </div>

        {/* 右侧：可收起的位置简报与关联 ETF 侧栏（仿模拟盘右侧面板） */}
        {showBriefing && diag && (
          <aside className="mp-kterm-briefing" aria-label="位置趋势简报与关联ETF">
            <div className="mp-kterm-br-head">
              <strong>位置趋势简报</strong>
              <span className="mp-kterm-br-code">{symbol}</span>
            </div>

            <div className="mp-kterm-br-section">
              <div className="mp-kterm-br-label">多周期历史分位水位</div>
              {[
                { label: '近 1 年', val: diag.percentile1Y },
                { label: '近 3 年', val: diag.percentile3Y },
                { label: '近 5 年', val: diag.percentile5Y },
                { label: '全部历史', val: diag.percentileAll },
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

            <div className={`mp-kterm-br-box ${diag.inverseChinaRisk ? 'is-inverse' : ''}`}>
              <div className="mp-kterm-br-label">客观结构解读</div>
              <p>{diag.summary}</p>
              <p className="mp-kterm-br-note">{diag.directionNote}</p>
            </div>

            {data && data.relatedEtfs.length > 0 && (
              <div className="mp-kterm-br-section">
                <div className="mp-kterm-br-label">关联核心 ETF（直达代码查询）</div>
                <div className="mp-kterm-br-etfs">
                  {data.relatedEtfs.map(etf => (
                    <Link
                      key={etf.code}
                      to={`/code-lookup?code=${etf.code}`}
                      className="mp-kterm-br-etf"
                      onClick={handleCloseModal}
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
    </div>
  )

  return typeof document !== 'undefined' ? createPortal(modalContent, document.body) : modalContent
}
