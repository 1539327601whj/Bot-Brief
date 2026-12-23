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
}

function rollingSma(values: (number | null)[], window: number): (number | null)[] {
  const n = values.length
  const out: (number | null)[] = new Array(n).fill(null)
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

/**
 * 将全历史日 K 按「日 / 周 / 月」聚合，并在全序列上一次性计算
 * MA5 / MA10 / MA20 / MA40 / MA60、涨跌额、振幅及副图 20 周期均线。
 */
export function buildTerminalBars(
  dailyBars: GlobalDailyBar[],
  timeframe: KlineTimeframe,
): { bars: TerminalBar[]; hasVolume: boolean } {
  if (!dailyBars || dailyBars.length === 0) {
    return { bars: [], hasVolume: false }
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
      })
    }
  } else {
    let curKey = ''
    let cur: RawAggBar | null = null
    for (const b of dailyBars) {
      const key = timeframe === 'week' ? weekBucketKey(b.tradeDate) : monthBucketKey(b.tradeDate)
      const vol = b.volume !== null && b.volume !== undefined && b.volume > 0 ? b.volume : null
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
        }
      } else {
        cur.tradeDate = b.tradeDate
        if (b.high > cur.high) cur.high = b.high
        if (b.low < cur.low) cur.low = b.low
        cur.close = b.close
        if (vol !== null) {
          cur.volume = (cur.volume ?? 0) + vol
        }
      }
    }
    if (cur !== null) aggregated.push(cur)
  }

  let volCount = 0
  for (const b of aggregated) {
    if (b.volume !== null && b.volume > 0) volCount++
  }
  const hasVolume = volCount >= Math.max(5, Math.floor(aggregated.length * 0.25))

  const closes = aggregated.map(b => b.close)
  const ma5 = rollingSma(closes, 5)
  const ma10 = rollingSma(closes, 10)
  const ma20 = rollingSma(closes, 20)
  const ma40 = rollingSma(closes, 40)
  const ma60 = rollingSma(closes, 60)

  const amps: (number | null)[] = []
  const vols: (number | null)[] = []
  const prevCloses: (number | null)[] = []
  for (let i = 0; i < aggregated.length; i++) {
    const b = aggregated[i]
    const prev = i > 0 ? aggregated[i - 1].close : null
    prevCloses.push(prev)
    const base = prev && prev > 0 ? prev : b.open > 0 ? b.open : null
    amps.push(base ? ((b.high - b.low) / base) * 100 : null)
    vols.push(b.volume)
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
    }
  })

  return { bars, hasVolume }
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
  fromClose: number
  toPrice: number
  changeAmt: number
  pctChange: number
  barCount: number
  calendarDays: number | null
  periodHigh: number
  periodLow: number
  periodHighPct: number
  periodLowPct: number
}

export interface BetweenBarsStats {
  fromDate: string
  toDate: string
  fromClose: number
  toClose: number
  changeAmt: number
  pctChange: number
  barCount: number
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

/**
 * 计算选中的历史某根 K 线收盘价到最新交易日（或盘中实时价）的累计涨跌额、涨跌幅、
 * 历经周期根数及期间最高/最低极值。
 */
export function computeSinceBarStats(
  bars: TerminalBar[],
  fromIndex: number,
  latestPriceOverride?: number | null,
): SinceBarStats | null {
  if (!bars || bars.length < 2) return null
  const lastIdx = bars.length - 1
  if (fromIndex < 0 || fromIndex >= lastIdx) return null

  const fromBar = bars[fromIndex]
  const lastBar = bars[lastIdx]
  if (!fromBar || !lastBar || !Number.isFinite(fromBar.close) || fromBar.close <= 0) {
    return null
  }

  const toPrice =
    latestPriceOverride !== null &&
    latestPriceOverride !== undefined &&
    Number.isFinite(latestPriceOverride) &&
    latestPriceOverride > 0
      ? latestPriceOverride
      : lastBar.close

  if (!Number.isFinite(toPrice) || toPrice <= 0) return null

  let periodHigh = Math.max(fromBar.high, toPrice)
  let periodLow = Math.min(fromBar.low, toPrice)
  for (let i = fromIndex + 1; i <= lastIdx; i++) {
    const b = bars[i]
    if (b.high > periodHigh) periodHigh = b.high
    if (b.low < periodLow) periodLow = b.low
  }

  const changeAmt = toPrice - fromBar.close
  const pctChange = (changeAmt / fromBar.close) * 100
  const periodHighPct = ((periodHigh - fromBar.close) / fromBar.close) * 100
  const periodLowPct = ((periodLow - fromBar.close) / fromBar.close) * 100

  return {
    fromDate: fromBar.tradeDate,
    toDate: lastBar.tradeDate,
    fromClose: fromBar.close,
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

/** 计算任意两根 K 线之间按时间先后顺序的区间涨跌（供点击锚定某日后与另一日对比）。 */
export function computeBetweenBarsStats(
  bars: TerminalBar[],
  anchorIndex: number,
  targetIndex: number,
): BetweenBarsStats | null {
  if (!bars || bars.length < 2) return null
  if (
    anchorIndex < 0 ||
    targetIndex < 0 ||
    anchorIndex >= bars.length ||
    targetIndex >= bars.length ||
    anchorIndex === targetIndex
  ) {
    return null
  }
  const startIdx = Math.min(anchorIndex, targetIndex)
  const endIdx = Math.max(anchorIndex, targetIndex)
  const startBar = bars[startIdx]
  const endBar = bars[endIdx]
  if (!startBar || !endBar || !Number.isFinite(startBar.close) || startBar.close <= 0) {
    return null
  }
  const changeAmt = endBar.close - startBar.close
  const pctChange = (changeAmt / startBar.close) * 100
  return {
    fromDate: startBar.tradeDate,
    toDate: endBar.tradeDate,
    fromClose: startBar.close,
    toClose: endBar.close,
    changeAmt,
    pctChange,
    barCount: endIdx - startIdx,
  }
}

export function formatCompactVol(v: number | null | undefined): string {
  if (v === null || v === undefined || !Number.isFinite(v) || v <= 0) return '--'
  const abs = Math.abs(v)
  if (abs >= 1e8) return `${(v / 1e8).toFixed(2)}亿`
  if (abs >= 1e4) return `${(v / 1e4).toFixed(abs >= 1e6 ? 0 : 1)}万`
  return Math.round(v).toLocaleString('zh-CN')
}
