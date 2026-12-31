import type {
  HorizonPerformanceCell,
  SignalJournalEntryView,
  SignalTrackingDashboardView,
} from '../api/marketPulse'

export type HorizonViewMode = 'ALL' | 'SHORT' | 'SWING_MID'
export type HorizonDays = 1 | 3 | 5 | 10 | 20 | 60

export interface HorizonMeta {
  days: HorizonDays
  label: string
  group: 'SHORT' | 'SWING' | 'MID'
  groupLabel: string
  desc: string
}

export const SIGNAL_HORIZONS: readonly HorizonMeta[] = [
  { days: 1, label: 'T+1', group: 'SHORT', groupLabel: '短线兑现', desc: '次日收盘' },
  { days: 3, label: 'T+3', group: 'SHORT', groupLabel: '短线兑现', desc: '3日短线' },
  { days: 5, label: 'T+5', group: 'SHORT', groupLabel: '短线兑现', desc: '1周短线' },
  { days: 10, label: 'T+10', group: 'SWING', groupLabel: '中短波段', desc: '2周波段' },
  { days: 20, label: 'T+20', group: 'SWING', groupLabel: '中短波段', desc: '1月波段' },
  { days: 60, label: 'T+60', group: 'MID', groupLabel: '中线趋势', desc: '1季中线' },
] as const

export function filterHorizonsByViewMode<T extends { tradingDays?: number; days?: number }>(
  items: readonly T[],
  mode: HorizonViewMode,
): T[] {
  if (mode === 'ALL') return [...items]
  return items.filter(item => {
    const d = item.tradingDays ?? item.days ?? 0
    return mode === 'SHORT' ? d <= 5 : d >= 10
  })
}

/**
 * 为「估值区间对照」与「行业/ETF 排行」挑选最实用的默认焦点周期：
 * 优先选已有结算样本的最长波段/中线周期（T+20 → T+10 → T+60 → T+5 → T+3 → T+1），
 * 全部尚未结算时默认指向 T+20（匹配中长线/波段主观察窗）。
 */
export function pickDefaultFocusHorizon(
  dashboard: Pick<SignalTrackingDashboardView, 'settledCountsByHorizon'> | null | undefined,
): HorizonDays {
  const counts = dashboard?.settledCountsByHorizon
  if (!counts) return 20
  const preferredOrder: HorizonDays[] = [20, 10, 60, 5, 3, 1]
  for (const d of preferredOrder) {
    if ((counts[`T+${d}`] ?? 0) > 0) {
      return d
    }
  }
  return 20
}

export function findHorizonCell(
  horizons: readonly HorizonPerformanceCell[] | null | undefined,
  days: HorizonDays,
): HorizonPerformanceCell | null {
  if (!horizons || horizons.length === 0) return null
  return horizons.find(h => h.tradingDays === days) ?? null
}

export function entryReturnForHorizon(
  entry: SignalJournalEntryView,
  days: HorizonDays,
): number | null {
  switch (days) {
    case 1:
      return entry.t1ReturnPct
    case 3:
      return entry.t3ReturnPct
    case 5:
      return entry.t5ReturnPct
    case 10:
      return entry.t10ReturnPct
    case 20:
      return entry.t20ReturnPct
    case 60:
      return entry.t60ReturnPct
  }
}

export function entryExcessForHorizon(
  entry: SignalJournalEntryView,
  days: HorizonDays,
): number | null {
  switch (days) {
    case 1:
      return entry.t1ExcessPct
    case 3:
      return entry.t3ExcessPct
    case 5:
      return entry.t5ExcessPct
    case 10:
      return entry.t10ExcessPct
    case 20:
      return entry.t20ExcessPct
    case 60:
      return entry.t60ExcessPct
  }
}

export interface EntryFilterCriteria {
  signalType: 'ALL' | 'BULLISH' | 'BEARISH' | 'WAIT'
  sectorName: string
  valuationZone: 'ALL' | 'LOW' | 'MID' | 'HIGH' | 'UNKNOWN'
  keyword: string
}

export function filterJournalEntries(
  entries: readonly SignalJournalEntryView[],
  criteria: EntryFilterCriteria,
): SignalJournalEntryView[] {
  const kw = criteria.keyword.trim().toLowerCase()
  return entries.filter(e => {
    if (criteria.signalType !== 'ALL' && e.signalType !== criteria.signalType) return false
    if (criteria.sectorName !== 'ALL' && e.sectorName !== criteria.sectorName) return false
    if (criteria.valuationZone !== 'ALL' && e.valuationZone !== criteria.valuationZone) return false
    if (kw) {
      const hay = `${e.etfCode} ${e.etfName} ${e.sectorName} ${e.leadNewsTitle ?? ''}`.toLowerCase()
      if (!hay.includes(kw)) return false
    }
    return true
  })
}

export function formatSignedPct(val: number | null | undefined, digits = 2): string {
  if (val === null || val === undefined || !Number.isFinite(val)) return '--'
  return `${val > 0 ? '+' : ''}${val.toFixed(digits)}%`
}

export function formatRatePct(val: number | null | undefined, digits = 1): string {
  if (val === null || val === undefined || !Number.isFinite(val)) return '--'
  return `${val.toFixed(digits)}%`
}

export function signedTone(val: number | null | undefined): 'is-up' | 'is-down' | 'is-flat' {
  if (val === null || val === undefined || !Number.isFinite(val) || val === 0) return 'is-flat'
  return val > 0 ? 'is-up' : 'is-down'
}

export function formatValuationBadge(
  zone: string | null | undefined,
  basis: string | null | undefined,
  percentile: number | null | undefined,
): { label: string; tone: string } {
  const pctStr = percentile !== null && percentile !== undefined && Number.isFinite(percentile)
    ? ` ${percentile.toFixed(0)}%`
    : ''
  const isPriceOnly = basis === 'PRICE_1Y'
  switch (zone) {
    case 'LOW':
      return { label: `${isPriceOnly ? '价低' : '低估'}${pctStr}`, tone: 'is-low' }
    case 'MID':
      return { label: `${isPriceOnly ? '价中' : '适中'}${pctStr}`, tone: 'is-mid' }
    case 'HIGH':
      return { label: `${isPriceOnly ? '价高' : '高估'}${pctStr}`, tone: 'is-high' }
    default:
      return { label: '未记估值', tone: 'is-unknown' }
  }
}
