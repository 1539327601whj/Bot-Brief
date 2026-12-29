/**
 * 市场行情「按板块分类」与「板块轮动」纯前端展示与排序工具函数（无 React 依赖，便于独立单测）。
 */

export type HeatTierClass =
  | 'is-empty'
  | 'is-flat'
  | 'is-up-1'
  | 'is-up-2'
  | 'is-up-3'
  | 'is-up-4'
  | 'is-down-1'
  | 'is-down-2'
  | 'is-down-3'
  | 'is-down-4'

export type SectorTableSortKey = 'avgPct' | 'breadth' | 'amount' | 'netFlow' | 'name'
export type SectorChildSortKey = 'pct' | 'amount' | 'netFlow'
export type RotationSortKey = 'cumulative' | 'latest' | 'winDays'

/**
 * 将板块日均涨跌幅（%）映射为 4 档红/绿热力色阶，兼顾深浅主题下的对比度可读性。
 */
export function heatCellTier(pct: number | null | undefined): HeatTierClass {
  if (pct === null || pct === undefined || !Number.isFinite(pct)) return 'is-empty'
  const rounded = Math.round(pct * 100) / 100
  if (rounded === 0) return 'is-flat'
  const abs = Math.abs(rounded)
  if (rounded > 0) {
    if (abs >= 2.0) return 'is-up-4'
    if (abs >= 1.0) return 'is-up-3'
    if (abs >= 0.4) return 'is-up-2'
    return 'is-up-1'
  }
  if (abs >= 2.0) return 'is-down-4'
  if (abs >= 1.0) return 'is-down-3'
  if (abs >= 0.4) return 'is-down-2'
  return 'is-down-1'
}

/** YYYY-MM-DD -> MM-DD（热力图紧凑日期表头） */
export function formatShortDateLabel(iso: string | null | undefined): string {
  if (!iso) return '—'
  const trimmed = iso.trim()
  if (/^\d{4}-\d{2}-\d{2}$/.test(trimmed)) {
    return trimmed.slice(5)
  }
  return trimmed
}

/** 格式化亿元金额（可选带正负号），缺失一律返回 '—'。 */
export function formatYiMetric(
  val: number | null | undefined,
  opts?: { signed?: boolean; digits?: number },
): string {
  if (val === null || val === undefined || !Number.isFinite(val)) return '—'
  const digits = opts?.digits ?? (Math.abs(val) >= 100 ? 1 : 2)
  const sign = opts?.signed && val > 0 ? '+' : ''
  return `${sign}${val.toFixed(digits)}亿`
}

/** 格式化热力图与板块涨跌幅百分比（缺失返回 '—'）。 */
export function formatSectorPct(val: number | null | undefined): string {
  if (val === null || val === undefined || !Number.isFinite(val)) return '—'
  const rounded = Math.round(val * 100) / 100
  if (Object.is(rounded, -0) || rounded === 0) return '0.00%'
  const sign = rounded > 0 ? '+' : ''
  return `${sign}${rounded.toFixed(2)}%`
}

/** 计算水平涨/平/跌分布条三段宽度百分比，总计 100%（空样本返回全 0）。 */
export function computeBreadthWidths(
  up: number,
  flat: number,
  down: number,
): { upPct: number; flatPct: number; downPct: number } {
  const safeUp = Math.max(0, up || 0)
  const safeFlat = Math.max(0, flat || 0)
  const safeDown = Math.max(0, down || 0)
  const total = safeUp + safeFlat + safeDown
  if (total <= 0) {
    return { upPct: 0, flatPct: 0, downPct: 0 }
  }
  const upPct = (safeUp / total) * 100
  const flatPct = (safeFlat / total) * 100
  const downPct = Math.max(0, 100 - upPct - flatPct)
  return { upPct, flatPct, downPct }
}

/** 计算板块上涨家数占比（0~1），用于按涨跌分布排序。 */
export function breadthUpRatio(up: number, flat: number, down: number): number {
  const total = Math.max(0, up) + Math.max(0, flat) + Math.max(0, down)
  if (total <= 0) return -1
  return up / total
}

/** 通用数值比较器：null/undefined 始终沉底（无论升序还是降序）。 */
export function compareNullableNumber(
  a: number | null | undefined,
  b: number | null | undefined,
  dir: 'asc' | 'desc',
): number {
  const aValid = a !== null && a !== undefined && Number.isFinite(a)
  const bValid = b !== null && b !== undefined && Number.isFinite(b)
  if (!aValid && !bValid) return 0
  if (!aValid) return 1
  if (!bValid) return -1
  return dir === 'desc' ? b - a : a - b
}
