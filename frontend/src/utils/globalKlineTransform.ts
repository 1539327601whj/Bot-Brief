import type { GlobalDailyBar } from '../api/marketPulse'

export type KlineTimeframe = 'day' | 'week' | 'month'
export type KlineWindowPreset = 'all' | '5y' | '3y' | '2y' | '1y' | '120'

export interface TerminalBar {
  tradeDate: string
  open: number
  high: number
  low: number
  close: number
  volume: number | null
  prevClose: number | null
  changeAmt: number | null
  pctChange: number | null
  amplitudePct: number | null
  ma5: number | null
  ma10: number | null
  ma20: number | null
  ma40: number | null
  ma60: number | null
  subMa20: number | null
  netFlowYuan: number | null
  flowAuxValue: number | null
  flowCum5: number | null
}

/** 计算给定日期所在自然周的周一日期键（YYYY-MM-DD），纯字符串/UTC 日历计算避免时区偏移。 */
function weekBucketKey(isoDate: string): string {
  const parts = isoDate.split('-')
  if (parts.length !== 3) return isoDate
  const y = Number(parts[0])
  const m = Number(parts[1])
  const d = Number(parts[2])
  if (!Number.isFinite(y) || !Number.isFinite(m) || !Number.isFinite(d)) return isoDate
  const dt = new Date(Date.UTC(y, m - 1, d))
  const dayOfWeek = dt.getUTCDay() // 0=Sun, 1=Mon..6=Sat
  const offset = dayOfWeek === 0 ? -6 : 1 - dayOfWeek
  dt.setUTCDate(dt.getUTCDate() + offset)
  const wy = dt.getUTCFullYear()
  const wm = String(dt.getUTCMonth() + 1).padStart(2, '0')
  const wd = String(dt.getUTCDate()).padStart(2, '0')
  return `${wy}-${wm}-${wd}`
}

function monthBucketKey(isoDate: string): string {
  return isoDate.length >= 7 ? isoDate.slice(0, 7) : isoDate
}

interface RawAggBar {
  tradeDate: string
  open: number
  high: number
  low: number
  close: number
  volume: number | null
  netFlowYuan: number | null
  flowAuxValue: number | null
}

function finiteOrNull(v: number | null | undefined): number | null {
  return v !== null && v !== undefined && Number.isFinite(v) ? v : null
}

export function rollingSma(values: (number | null)[], window: number): (number | null)[] {
  const n = values.length
  const out: (number | null)[] = new Array(n).fill(null)
  if (!Number.isInteger(window) || window < 1 || n === 0) return out
  let sum = 0
  let validCount = 0
  for (let i = 0; i < n; i++) {
    const cur = values[i]
    if (cur !== null && Number.isFinite(cur)) {
      sum += cur
      validCount++
    }
    if (i >= window) {
      const old = values[i - window]
      if (old !== null && Number.isFinite(old)) {
        sum -= old
        validCount--
      }
    }
    if (i >= window - 1 && validCount === window) {
      out[i] = sum / window
    }
  }
  return out
}

/** 按用户自定义均线周期集合一次性计算全部均线序列（O(N) 滑动窗口，适用于日/周/月 K）。 */
export function computeMaSeriesMap(
  bars: readonly Pick<TerminalBar, 'close'>[],
  periods: readonly number[],
): Map<number, (number | null)[]> {
  const out = new Map<number, (number | null)[]>()
  if (!bars || bars.length === 0 || !periods || periods.length === 0) {
    return out
  }
  const closes = bars.map(b => b.close)
  const uniquePeriods = Array.from(
    new Set(periods.filter(p => Number.isInteger(p) && p >= 2 && p <= 500)),
  )
  for (const p of uniquePeriods) {
    out.set(p, rollingSma(closes, p))
  }
  return out
}

/**
 * 将全历史日 K 按「日 / 周 / 月」聚合，并在全序列上一次性计算
 * MA5 / MA10 / MA20 / MA40 / MA60、涨跌额、振幅及副图 20 周期均线。
 */
export function buildTerminalBars(
  dailyBars: GlobalDailyBar[],
  timeframe: KlineTimeframe,
): { bars: TerminalBar[]; hasVolume: boolean; hasCapitalFlow: boolean } {
  if (!dailyBars || dailyBars.length === 0) {
    return { bars: [], hasVolume: false, hasCapitalFlow: false }
  }

  const aggregated: RawAggBar[] = []
  if (timeframe === 'day') {
    for (const b of dailyBars) {
      aggregated.push({
        tradeDate: b.tradeDate,
        open: b.open,
        high: b.high,
        low: b.low,
        close: b.close,
        volume: b.volume !== null && b.volume !== undefined && b.volume > 0 ? b.volume : null,
        netFlowYuan: finiteOrNull(b.netFlowYuan),
        flowAuxValue: finiteOrNull(b.flowAuxValue),
      })
    }
  } else {
    let curKey = ''
    let cur: RawAggBar | null = null
    for (const b of dailyBars) {
      const key = timeframe === 'week' ? weekBucketKey(b.tradeDate) : monthBucketKey(b.tradeDate)
      const vol = b.volume !== null && b.volume !== undefined && b.volume > 0 ? b.volume : null
      const nf = finiteOrNull(b.netFlowYuan)
      const aux = finiteOrNull(b.flowAuxValue)
      if (cur === null || key !== curKey) {
        if (cur !== null) aggregated.push(cur)
        curKey = key
        cur = {
          tradeDate: b.tradeDate,
          open: b.open,
          high: b.high,
          low: b.low,
          close: b.close,
          volume: vol,
          netFlowYuan: nf,
          flowAuxValue: aux,
        }
      } else {
        cur.tradeDate = b.tradeDate
        if (b.high > cur.high) cur.high = b.high
        if (b.low < cur.low) cur.low = b.low
        cur.close = b.close
        if (vol !== null) {
          cur.volume = (cur.volume ?? 0) + vol
        }
        if (nf !== null) {
          cur.netFlowYuan = (cur.netFlowYuan ?? 0) + nf
        }
        if (aux !== null) {
          cur.flowAuxValue = (cur.flowAuxValue ?? 0) + aux
        }
      }
    }
    if (cur !== null) aggregated.push(cur)
  }

  let volCount = 0
  let flowCount = 0
  for (const b of aggregated) {
    if (b.volume !== null && b.volume > 0) volCount++
    if (b.netFlowYuan !== null) flowCount++
  }
  const hasVolume = volCount >= Math.max(5, Math.floor(aggregated.length * 0.25))
  const hasCapitalFlow = flowCount > 0

  const closes = aggregated.map(b => b.close)
  const ma5 = rollingSma(closes, 5)
  const ma10 = rollingSma(closes, 10)
  const ma20 = rollingSma(closes, 20)
  const ma40 = rollingSma(closes, 40)
  const ma60 = rollingSma(closes, 60)

  const amps: (number | null)[] = []
  const vols: (number | null)[] = []
  const prevCloses: (number | null)[] = []
  const flowCum5: (number | null)[] = new Array(aggregated.length).fill(null)
  for (let i = 0; i < aggregated.length; i++) {
    const b = aggregated[i]
    const prev = i > 0 ? aggregated[i - 1].close : null
    prevCloses.push(prev)
    const base = prev && prev > 0 ? prev : b.open > 0 ? b.open : null
    amps.push(base ? ((b.high - b.low) / base) * 100 : null)
    vols.push(b.volume)
    if (b.netFlowYuan !== null) {
      let sum = 0
      const start = Math.max(0, i - 4)
      for (let j = start; j <= i; j++) {
        const v = aggregated[j].netFlowYuan
        if (v !== null) sum += v
      }
      flowCum5[i] = sum
    }
  }

  const subMa20 = rollingSma(hasVolume ? vols : amps, 20)

  const bars: TerminalBar[] = aggregated.map((b, i) => {
    const prev = prevCloses[i]
    const changeAmt = prev !== null ? b.close - prev : null
    const pctChange = prev !== null && prev > 0 ? ((b.close - prev) / prev) * 100 : null
    return {
      tradeDate: b.tradeDate,
      open: b.open,
      high: b.high,
      low: b.low,
      close: b.close,
      volume: b.volume,
      prevClose: prev,
      changeAmt,
      pctChange,
      amplitudePct: amps[i],
      ma5: ma5[i],
      ma10: ma10[i],
      ma20: ma20[i],
      ma40: ma40[i],
      ma60: ma60[i],
      subMa20: subMa20[i],
      netFlowYuan: b.netFlowYuan,
      flowAuxValue: b.flowAuxValue,
      flowCum5: flowCum5[i],
    }
  })

  return { bars, hasVolume, hasCapitalFlow }
}

/** 计算指定快捷窗口对应的起止索引（基于全序列无缝缩略缩放，不丢历史）。 */
export function computeWindowIndices(
  total: number,
  timeframe: KlineTimeframe,
  preset: KlineWindowPreset,
): { startIndex: number; endIndex: number } {
  if (total <= 0) return { startIndex: 0, endIndex: 0 }
  const endIndex = total - 1
  if (preset === 'all') return { startIndex: 0, endIndex }

  const perYear = timeframe === 'day' ? 252 : timeframe === 'week' ? 52 : 12
  const count =
    preset === '5y'
      ? perYear * 5
      : preset === '3y'
        ? perYear * 3
        : preset === '2y'
          ? perYear * 2
          : preset === '1y'
            ? perYear
            : 120
  const startIndex = Math.max(0, total - count)
  return { startIndex, endIndex }
}

export function formatPrice(v: number | null | undefined, scale = 2): string {
  if (v === null || v === undefined || !Number.isFinite(v)) return '--'
  return v.toFixed(scale)
}

export function formatSignedPrice(v: number | null | undefined, scale = 2): string {
  if (v === null || v === undefined || !Number.isFinite(v)) return '--'
  return `${v > 0 ? '+' : ''}${v.toFixed(scale)}`
}

export function formatSignedPct(v: number | null | undefined): string {
  if (v === null || v === undefined || !Number.isFinite(v)) return '--'
  return `${v > 0 ? '+' : ''}${v.toFixed(2)}%`
}

export interface SinceBarStats {
  fromDate: string
  toDate: string
  /** 本次计算实际使用的起点价格（可能是鼠标自由价位、锚定精确价位或该日收盘价） */
  basePrice: number
  /** 兼容旧字段别名，等同于 basePrice */
  fromClose: number
  /** 起点来源说明（如「点位」「最低」「最高」「收盘」） */
  baseLabel: string
  toPrice: number
  changeAmt: number
  pctChange: number
  barCount: number
  calendarDays: number | null
  /** 严格从 fromIndex 之后（次根 K 线至最新，含最新价）的真实后续区间极值 */
  periodHigh: number
  periodLow: number
  periodHighPct: number
  periodLowPct: number
}

export interface BetweenBarsStats {
  fromDate: string
  toDate: string
  fromPrice: number
  toPrice: number
  /** 兼容旧字段别名 */
  fromClose: number
  toClose: number
  changeAmt: number
  pctChange: number
  barCount: number
  calendarDays: number | null
}

export interface PriceDistanceStats {
  basePrice: number
  targetPrice: number
  changeAmt: number
  pctChange: number
}

function diffCalendarDays(fromIso: string, toIso: string): number | null {
  const parse = (s: string) => {
    const p = s.split('-')
    if (p.length !== 3) return NaN
    return Date.UTC(Number(p[0]), Number(p[1]) - 1, Number(p[2]))
  }
  const a = parse(fromIso)
  const b = parse(toIso)
  if (!Number.isFinite(a) || !Number.isFinite(b)) return null
  return Math.max(0, Math.round((b - a) / 86_400_000))
}

/** 计算任意起点价位到目标价位的精确涨跌额与涨跌幅百分比。 */
export function computePriceDistance(
  basePrice: number | null | undefined,
  targetPrice: number | null | undefined,
): PriceDistanceStats | null {
  if (
    basePrice === null ||
    basePrice === undefined ||
    targetPrice === null ||
    targetPrice === undefined ||
    !Number.isFinite(basePrice) ||
    !Number.isFinite(targetPrice) ||
    basePrice <= 0 ||
    targetPrice <= 0
  ) {
    return null
  }
  const changeAmt = targetPrice - basePrice
  const pctChange = (changeAmt / basePrice) * 100
  return {
    basePrice,
    targetPrice,
    changeAmt,
    pctChange,
  }
}

/**
 * 计算历史某根 K 线上指定价格点位（可为鼠标任意 Y 轴价位、锚定精确价位或该日收盘价）
 * 到最新交易日价格的累计涨跌额、涨跌幅、历经周期根数，以及【次根 K 线至最新】的真实后续极值。
 *
 * <p>为什么后续极值从 {@code fromIndex + 1} 起算而不是包含 {@code fromIndex} 当日自身高低点：
 * 若基准点是当日收盘价或尾盘价位，当日早盘已发生过的影线极值属于过去而非“此后的涨幅/回撤”，
 * 混入会导致明明后续未再跌破却误显示负回撤。
 */
export function computeSinceBarStats(
  bars: TerminalBar[],
  fromIndex: number,
  latestPriceOverride?: number | null,
  basePriceOverride?: number | null,
  baseLabel = '收盘',
): SinceBarStats | null {
  if (!bars || bars.length < 2) return null
  const lastIdx = bars.length - 1
  if (fromIndex < 0 || fromIndex >= lastIdx) return null

  const fromBar = bars[fromIndex]
  const lastBar = bars[lastIdx]
  if (!fromBar || !lastBar) return null

  const basePrice =
    basePriceOverride !== null &&
    basePriceOverride !== undefined &&
    Number.isFinite(basePriceOverride) &&
    basePriceOverride > 0
      ? basePriceOverride
      : fromBar.close

  if (!Number.isFinite(basePrice) || basePrice <= 0) return null

  const toPrice =
    latestPriceOverride !== null &&
    latestPriceOverride !== undefined &&
    Number.isFinite(latestPriceOverride) &&
    latestPriceOverride > 0
      ? latestPriceOverride
      : lastBar.close

  if (!Number.isFinite(toPrice) || toPrice <= 0) return null

  let periodHigh = toPrice
  let periodLow = toPrice
  for (let i = fromIndex + 1; i <= lastIdx; i++) {
    const b = bars[i]
    if (Number.isFinite(b.high) && b.high > periodHigh) periodHigh = b.high
    if (Number.isFinite(b.low) && b.low > 0 && b.low < periodLow) periodLow = b.low
  }

  const changeAmt = toPrice - basePrice
  const pctChange = (changeAmt / basePrice) * 100
  const periodHighPct = ((periodHigh - basePrice) / basePrice) * 100
  const periodLowPct = ((periodLow - basePrice) / basePrice) * 100

  return {
    fromDate: fromBar.tradeDate,
    toDate: lastBar.tradeDate,
    basePrice,
    fromClose: basePrice,
    baseLabel,
    toPrice,
    changeAmt,
    pctChange,
    barCount: lastIdx - fromIndex,
    calendarDays: diffCalendarDays(fromBar.tradeDate, lastBar.tradeDate),
    periodHigh,
    periodLow,
    periodHighPct,
    periodLowPct,
  }
}

/**
 * 计算任意两个【日期 + 精确价位】点之间的涨跌额与涨跌幅（按时间先后排序；支持同一天不同价位测距）。
 */
export function computeBetweenBarsStats(
  bars: TerminalBar[],
  anchorIndex: number,
  targetIndex: number,
  anchorPriceOverride?: number | null,
  targetPriceOverride?: number | null,
): BetweenBarsStats | null {
  if (!bars || bars.length === 0) return null
  if (
    anchorIndex < 0 ||
    targetIndex < 0 ||
    anchorIndex >= bars.length ||
    targetIndex >= bars.length
  ) {
    return null
  }
  const anchorBar = bars[anchorIndex]
  const targetBar = bars[targetIndex]
  if (!anchorBar || !targetBar) return null

  const resolvedAnchorPrice =
    anchorPriceOverride !== null &&
    anchorPriceOverride !== undefined &&
    Number.isFinite(anchorPriceOverride) &&
    anchorPriceOverride > 0
      ? anchorPriceOverride
      : anchorBar.close
  const resolvedTargetPrice =
    targetPriceOverride !== null &&
    targetPriceOverride !== undefined &&
    Number.isFinite(targetPriceOverride) &&
    targetPriceOverride > 0
      ? targetPriceOverride
      : targetBar.close

  if (
    !Number.isFinite(resolvedAnchorPrice) ||
    resolvedAnchorPrice <= 0 ||
    !Number.isFinite(resolvedTargetPrice) ||
    resolvedTargetPrice <= 0
  ) {
    return null
  }

  // 同一根 K 线且价位完全一致时无需重复展示测距条
  if (anchorIndex === targetIndex && Math.abs(resolvedTargetPrice - resolvedAnchorPrice) < 1e-9) {
    return null
  }

  const forward = anchorIndex <= targetIndex
  const startBar = forward ? anchorBar : targetBar
  const endBar = forward ? targetBar : anchorBar
  const fromPrice = forward ? resolvedAnchorPrice : resolvedTargetPrice
  const toPrice = forward ? resolvedTargetPrice : resolvedAnchorPrice

  const changeAmt = toPrice - fromPrice
  const pctChange = (changeAmt / fromPrice) * 100
  return {
    fromDate: startBar.tradeDate,
    toDate: endBar.tradeDate,
    fromPrice,
    toPrice,
    fromClose: fromPrice,
    toClose: toPrice,
    changeAmt,
    pctChange,
    barCount: Math.abs(targetIndex - anchorIndex),
    calendarDays: diffCalendarDays(startBar.tradeDate, endBar.tradeDate),
  }
}

export function formatCompactVol(v: number | null | undefined): string {
  if (v === null || v === undefined || !Number.isFinite(v) || v <= 0) return '--'
  const abs = Math.abs(v)
  if (abs >= 1e8) return `${(v / 1e8).toFixed(2)}亿`
  if (abs >= 1e4) return `${(v / 1e4).toFixed(abs >= 1e6 ? 0 : 1)}万`
  return Math.round(v).toLocaleString('zh-CN')
}

/** 格式化资金净流入/流出金额（元 -> 带符号 亿 / 万 / 元）。 */
export function formatCompactFlowYuan(v: number | null | undefined, signed = true): string {
  if (v === null || v === undefined || !Number.isFinite(v)) return '--'
  if (v === 0) return '0'
  const sign = signed ? (v > 0 ? '+' : '-') : v < 0 ? '-' : ''
  const abs = Math.abs(v)
  if (abs >= 1e8) return `${sign}${(abs / 1e8).toFixed(abs >= 1e10 ? 1 : 2)}亿`
  if (abs >= 1e4) return `${sign}${(abs / 1e4).toFixed(abs >= 1e6 ? 0 : 1)}万`
  return `${sign}${Math.round(abs).toLocaleString('zh-CN')}元`
}

/** 格式化 ETF 份额变动（份 -> 带符号 亿份 / 万份 / 份）。 */
export function formatSignedUnits(v: number | null | undefined): string {
  if (v === null || v === undefined || !Number.isFinite(v)) return '--'
  if (v === 0) return '0份'
  const sign = v > 0 ? '+' : '-'
  const abs = Math.abs(v)
  if (abs >= 1e8) return `${sign}${(abs / 1e8).toFixed(2)}亿份`
  if (abs >= 1e4) return `${sign}${(abs / 1e4).toFixed(abs >= 1e6 ? 0 : 1)}万份`
  return `${sign}${Math.round(abs).toLocaleString('zh-CN')}份`
}

export type FlowScaleMode = 'compress' | 'linear'

/** 带符号平方根压缩：保留正负方向与大小顺序，同时让巨量尖峰与中小额净申赎同图清晰可见。 */
export function signedSqrtTransform(v: number): number {
  if (!Number.isFinite(v) || v === 0) return 0
  return (v > 0 ? 1 : -1) * Math.sqrt(Math.abs(v))
}

/** 将带符号平方根坐标反算回真实资金金额（元），供纵坐标刻度与十字线读数使用。 */
export function invertSignedSqrt(v: number): number {
  if (!Number.isFinite(v) || v === 0) return 0
  return (v > 0 ? 1 : -1) * v * v
}

const FINE_NICE_STEPS = [1, 1.2, 1.5, 1.8, 2, 2.5, 3, 3.5, 4, 4.5, 5, 6, 7, 8, 9, 10]

function ceilFineNice(val: number): number {
  if (!Number.isFinite(val) || val <= 0) return 0
  const exp = Math.floor(Math.log10(val))
  const mag = Math.pow(10, exp)
  const norm = val / mag
  for (const s of FINE_NICE_STEPS) {
    if (norm <= s + 1e-9) return s * mag
  }
  return 10 * mag
}

/**
 * 为资金流纵轴计算按「当前标的规模 + 当前可视缩放窗口」自适应的紧凑上下限，
 * 避免 ECharts 默认把 +135亿 向上凑整到 +200亿 或 +600亿 导致大量留白、压扁中小额净申赎柱子。
 */
export function computeTightFlowAxisBounds(
  minVal: number,
  maxVal: number,
  mode: FlowScaleMode,
): { min: number; max: number } {
  const pos = Number.isFinite(maxVal) && maxVal > 0 ? maxVal : 0
  const neg = Number.isFinite(minVal) && minVal < 0 ? -minVal : 0
  const peak = Math.max(pos, neg)
  if (peak <= 0) {
    return { min: -1, max: 1 }
  }
  if (mode === 'compress') {
    const top = Math.max(pos * 1.1, peak * 0.12)
    const bottom = Math.max(neg * 1.1, peak * 0.12)
    return { min: -bottom, max: top }
  }
  const top = pos > 0 ? ceilFineNice(pos * 1.08) : ceilFineNice(peak * 0.12)
  const bottom = neg > 0 ? ceilFineNice(neg * 1.08) : ceilFineNice(peak * 0.12)
  return { min: -bottom, max: top }
}

/**
 * 对齐资金流副图左右双纵轴（左轴单日净流、右轴 5 日累计）的 0 刻度线：
 * 保留各自独立量纲不压扁单日柱子，同时保证两轴负半区占比严格一致，使 0 轴在视觉上完全重合。
 */
export function alignDualFlowAxisBounds(
  leftMin: number,
  leftMax: number,
  rightMin: number,
  rightMax: number,
  mode: FlowScaleMode,
): { left: { min: number; max: number }; right: { min: number; max: number } } {
  const lb = computeTightFlowAxisBounds(leftMin, leftMax, mode)
  const rb = computeTightFlowAxisBounds(rightMin, rightMax, mode)
  const lSpan = lb.max - lb.min
  const rSpan = rb.max - rb.min
  if (lSpan <= 0 || rSpan <= 0) {
    return { left: lb, right: rb }
  }
  const lNegFrac = Math.max(0.08, Math.min(0.92, -lb.min / lSpan))
  const rNegFrac = Math.max(0.08, Math.min(0.92, -rb.min / rSpan))
  // 取两者偏居中且能覆盖两轴极值的统一零线比例
  const negFrac = Math.max(0.12, Math.min(0.88, (lNegFrac + rNegFrac) / 2))
  const posFrac = 1 - negFrac

  const expand = (b: { min: number; max: number }) => {
    const reqSpan = Math.max(b.max / posFrac, -b.min / negFrac)
    return {
      min: -(reqSpan * negFrac),
      max: reqSpan * posFrac,
    }
  }
  return { left: expand(lb), right: expand(rb) }
}

export interface HorizonRangeStats {
  /** 区间展示前缀：近 1 年 / 近 2 年 / 近 3 年 / 近 5 年 / 全部历史 */
  windowLabel: string
  /** 当切换至 120 根短窗口时锁定按近 1 年计算，屏蔽短期噪音 */
  lockedFromShortPreset: boolean
  /** 标的上市交易日不足目标年限时为 true（已退回可用全部历史） */
  truncatedToAll: boolean
  fromDate: string
  toDate: string
  high: number
  highDate: string
  low: number
  lowDate: string
  drawdownFromHighPct: number
  aboveLowPct: number
  /** true = 先顶后底（低点在高点之后 -> 距低反弹）；false = 先底后顶（低点早于高点 -> 高于低点） */
  lowAfterHigh: boolean
}

const HORIZON_TRADING_DAYS_1Y = 252

/**
 * 基于全历史日 K 按选定中长期窗口（1年 / 2年 / 3年 / 5年 / 全部历史）独立统计高低点区间与距高回撤 / 高于低点幅度。
 * 当用户切换至 120 根短窗时刻意锁定为「近 1 年（252 交易日）」，防止近期小波段噪声替换长周期参考锚。
 */
export function computeHorizonRangeStats(
  dailyBars: Pick<GlobalDailyBar, 'tradeDate' | 'high' | 'low' | 'close'>[],
  preset: KlineWindowPreset,
  latestPriceOverride?: number | null,
): HorizonRangeStats | null {
  if (!dailyBars || dailyBars.length === 0) return null

  const lockedFromShortPreset = preset === '120'
  let targetBars: number
  let windowLabel: string
  switch (preset) {
    case 'all':
      targetBars = dailyBars.length
      windowLabel = '全部历史'
      break
    case '5y':
      targetBars = HORIZON_TRADING_DAYS_1Y * 5
      windowLabel = '近 5 年'
      break
    case '3y':
      targetBars = HORIZON_TRADING_DAYS_1Y * 3
      windowLabel = '近 3 年'
      break
    case '2y':
      targetBars = HORIZON_TRADING_DAYS_1Y * 2
      windowLabel = '近 2 年'
      break
    case '1y':
    case '120':
    default:
      targetBars = HORIZON_TRADING_DAYS_1Y
      windowLabel = '近 1 年'
      break
  }

  const startIdx = Math.max(0, dailyBars.length - targetBars)
  const truncatedToAll = preset !== 'all' && dailyBars.length < targetBars
  const lastBar = dailyBars[dailyBars.length - 1]
  const latest =
    latestPriceOverride !== null &&
    latestPriceOverride !== undefined &&
    Number.isFinite(latestPriceOverride) &&
    latestPriceOverride > 0
      ? latestPriceOverride
      : lastBar.close
  if (!Number.isFinite(latest) || latest <= 0) return null

  let high = -Infinity
  let highIdx = startIdx
  let low = Infinity
  let lowIdx = startIdx
  for (let i = startIdx; i < dailyBars.length; i++) {
    const b = dailyBars[i]
    if (Number.isFinite(b.high) && b.high >= high) {
      high = b.high
      highIdx = i
    }
    if (Number.isFinite(b.low) && b.low > 0 && b.low <= low) {
      low = b.low
      lowIdx = i
    }
  }
  if (!Number.isFinite(high) || high <= 0 || !Number.isFinite(low) || low <= 0) {
    return null
  }

  return {
    windowLabel,
    lockedFromShortPreset,
    truncatedToAll,
    fromDate: dailyBars[startIdx].tradeDate,
    toDate: lastBar.tradeDate,
    high,
    highDate: dailyBars[highIdx].tradeDate,
    low,
    lowDate: dailyBars[lowIdx].tradeDate,
    drawdownFromHighPct: ((latest - high) / high) * 100,
    aboveLowPct: ((latest - low) / low) * 100,
    lowAfterHigh: lowIdx > highIdx,
  }
}
