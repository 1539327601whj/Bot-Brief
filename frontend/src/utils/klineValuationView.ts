import type { PeHorizonWindow, PeValuationSummary } from '../api/marketPulse'

export type ValuationBarMetric = 'pe' | 'pb'
export type ValuationBarMode = 'pe' | 'pb' | 'notice'

export interface RoeQualityBadge {
  label: string
  tone: 'is-low' | 'is-mid' | 'is-high'
}

export function hasValidHorizonWindows(windows: PeHorizonWindow[] | null | undefined): boolean {
  return Array.isArray(windows) && windows.some(w => w != null && w.percentile != null)
}

/**
 * 决定底部估值条带展示模式：
 * - PE 历史与 PB 历史均有：尊重用户原位切换 [PE | PB]；
 * - 仅有 PE 历史：固定展示 PE；
 * - 仅 PB 历史（如周期底亏损无 PE 但有多年 PB 历史）：自动切到 PB 4 栏分位，避免空横条；
 * - 两者均无历史：展示紧凑说明条（保留快照值、估值主锚与 ROE）。
 */
export function resolveValuationBarMode(
  peVal: PeValuationSummary | null | undefined,
  preferred: ValuationBarMetric,
): ValuationBarMode {
  if (!peVal) return 'notice'
  const hasPeHist = Boolean(peVal.available && peVal.hasHistory && hasValidHorizonWindows(peVal.windows))
  const hasPbHist = hasValidHorizonWindows(peVal.pbWindows)
  if (hasPeHist && hasPbHist) {
    return preferred === 'pb' ? 'pb' : 'pe'
  }
  if (hasPeHist) return 'pe'
  if (hasPbHist) return 'pb'
  return 'notice'
}

export function valuationAnchorTone(code: string | null | undefined): string {
  switch (code) {
    case 'PB_ROE':
      return 'is-pb-roe'
    case 'PE_ROE':
      return 'is-pe-roe'
    case 'PE_GROWTH':
      return 'is-pe-growth'
    case 'NON_EQUITY':
      return 'is-non-equity'
    default:
      return ''
  }
}

export function pePbSignalTone(code: string | null | undefined): string {
  switch (code) {
    case 'PE_HIGH_PB_LOW':
    case 'PE_LOW_PB_HIGH':
    case 'LOW_PB_LOW_ROE':
    case 'BOTH_HIGH':
      return 'is-warn'
    case 'BOTH_LOW_SOLID_ROE':
    case 'PB_ONLY_LOW_LOSS':
      return 'is-low'
    default:
      return ''
  }
}

export function roeQualityBadge(roe: number | null | undefined): RoeQualityBadge | null {
  if (roe === null || roe === undefined || !Number.isFinite(roe)) return null
  if (roe >= 12) return { label: '盈利质量较强', tone: 'is-low' }
  if (roe >= 6) return { label: '盈利质量中性', tone: 'is-mid' }
  return { label: 'ROE 偏低', tone: 'is-high' }
}

export function formatValuationNum(val: number | null | undefined, digits = 2): string {
  if (val === null || val === undefined || !Number.isFinite(val)) return '--'
  return val.toFixed(digits)
}

export function formatRoePct(val: number | null | undefined, digits = 1): string {
  if (val === null || val === undefined || !Number.isFinite(val)) return '--'
  return `${val.toFixed(digits)}%`
}

export function formatValuationWindowTooltip(
  metricName: 'PE(TTM)' | 'PB',
  currentVal: number | null | undefined,
  w: PeHorizonWindow,
): string {
  if (w.percentile == null) {
    const span = w.actualSpanYears != null ? `（当前仅覆盖约 ${w.actualSpanYears} 年）` : ''
    return `${w.label} ${metricName}：历史跨度或样本不足${span}`
  }
  const spanNote = w.covered
    ? `自 ${w.fromDate ?? '--'} 起`
    : `实际约 ${w.actualSpanYears ?? '--'} 年，自 ${w.fromDate ?? '--'} 起`
  return `${w.label} ${metricName}：当前 ${formatValuationNum(currentVal)} · 分位 ${w.percentile.toFixed(1)}% · 中位 ${formatValuationNum(w.medianPe)} · 均值 ${formatValuationNum(w.avgPe)} · 区间 ${formatValuationNum(w.minPe)} ~ ${formatValuationNum(w.maxPe)}（${w.sampleCount} 期，${spanNote}）`
}

export function buildAnchorSummaryTooltip(peVal: PeValuationSummary): string {
  const parts: string[] = []
  if (peVal.valuationAnchorLabel) {
    parts.push(`行业估值主锚：${peVal.valuationAnchorLabel}${peVal.valuationAnchorNote ? `（${peVal.valuationAnchorNote}）` : ''}`)
  }
  if (peVal.note) {
    parts.push(peVal.note)
  }
  if (peVal.currentPb != null) {
    const pbPct =
      peVal.pbPercentile != null
        ? `，${peVal.pbPercentileLabel || '历史分位'} ${peVal.pbPercentile.toFixed(1)}%`
        : '（历史分位待累计）'
    parts.push(
      `PB：${formatValuationNum(peVal.currentPb)}${pbPct}（${peVal.pbSourceLabel || '同源估值'}${peVal.pbAsOfDate ? ` · ${peVal.pbAsOfDate}` : ''}）`,
    )
  }
  if (peVal.currentRoe != null) {
    parts.push(
      `ROE：${formatRoePct(peVal.currentRoe, 2)}（${peVal.roeSourceLabel || '财报/估值源'}${peVal.roeReportDate ? ` · ${peVal.roeReportDate}` : ''}）`,
    )
  }
  if (peVal.pePbSignalLabel && peVal.pePbSignalNote) {
    parts.push(`交叉检验 [${peVal.pePbSignalLabel}]：${peVal.pePbSignalNote}`)
  }
  return parts.join('\n')
}
