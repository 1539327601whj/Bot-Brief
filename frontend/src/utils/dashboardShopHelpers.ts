export type CockpitSliceStatus = 'loading' | 'ready' | 'empty' | 'stale' | 'error'

export interface CockpitSlice<T> {
  status: CockpitSliceStatus
  data: T | null
  cachedAt?: string | null
  error?: string | null
}

export interface CachedCockpitPayload<T> {
  savedAt: string
  data: T
}

export type ShopCompareStatus =
  | 'COMPARABLE'
  | 'MISSING_PREVIOUS'
  | 'PREVIOUS_ZERO'
  | 'MISSING_CURRENT'

export const COCKPIT_CACHE_MAX_AGE_MS = 24 * 60 * 60 * 1000

export function cockpitCacheKey(
  userId: number | null | undefined,
  isDemo: boolean,
  slot: string,
): string {
  const scope = isDemo ? 'demo' : `u_${userId ?? 'guest'}`
  return `briefmind_cockpit_v1_${scope}_${slot}`
}

export function createLoadingSlice<T>(): CockpitSlice<T> {
  return { status: 'loading', data: null, cachedAt: null, error: null }
}

export function resolveCockpitSuccess<T>(
  data: T | null | undefined,
  hasContent: (val: T) => boolean,
): CockpitSlice<T> {
  if (data != null && hasContent(data)) {
    return { status: 'ready', data, cachedAt: null, error: null }
  }
  return { status: 'empty', data: data ?? null, cachedAt: null, error: null }
}

export function resolveCockpitFailure<T>(
  cached: CachedCockpitPayload<T> | null | undefined,
  hasContent: (val: T) => boolean,
  errorMessage: string,
  maxAgeMs = COCKPIT_CACHE_MAX_AGE_MS,
  nowMs = Date.now(),
): CockpitSlice<T> {
  const safeError = errorMessage?.trim() || '数据加载失败'
  if (cached && cached.data != null && cached.savedAt) {
    const savedMs = Date.parse(cached.savedAt)
    const freshEnough = Number.isFinite(savedMs) && nowMs - savedMs >= 0 && nowMs - savedMs <= maxAgeMs
    if (freshEnough && hasContent(cached.data)) {
      return {
        status: 'stale',
        data: cached.data,
        cachedAt: cached.savedAt,
        error: safeError,
      }
    }
  }
  return {
    status: 'error',
    data: null,
    cachedAt: null,
    error: safeError,
  }
}

export function formatCachedTimeLabel(iso?: string | null): string {
  if (!iso) return ''
  const d = new Date(iso)
  if (Number.isNaN(d.getTime())) return ''
  const hh = String(d.getHours()).padStart(2, '0')
  const mm = String(d.getMinutes()).padStart(2, '0')
  return `${hh}:${mm}`
}

export function formatShopCompareHint(
  rate: number | null | undefined,
  status: ShopCompareStatus | undefined,
  metric: 'sales' | 'order',
): { text: string; tone: 'up' | 'down' | 'flat' | 'muted' } {
  if (status === 'MISSING_CURRENT') {
    return { text: '当日暂无经营数据', tone: 'muted' }
  }
  if (status === 'MISSING_PREVIOUS') {
    return { text: '前一日缺数据，暂不可比', tone: 'muted' }
  }
  if (status === 'PREVIOUS_ZERO') {
    return {
      text: metric === 'sales' ? '前一日 ¥0.00，今日新增销售' : '前一日 0 单，今日新增订单',
      tone: 'up',
    }
  }
  if (rate == null || !Number.isFinite(Number(rate))) {
    return { text: '较前一日暂不可比', tone: 'muted' }
  }
  const num = Number(rate)
  const signed = `${num > 0 ? '+' : ''}${num.toFixed(2)}%`
  return {
    text: `较前一日 ${signed}`,
    tone: num > 0 ? 'up' : num < 0 ? 'down' : 'flat',
  }
}

export interface ShopTrendDayInput {
  date: string
  hasData?: boolean | null
  salesAmount?: number | null
  orderCount?: number | null
}

export interface ShopTrendDayView {
  kind: 'missing' | 'zero' | 'data'
  heightPct: number
  tooltip: string
}

function fmtCny(v: number): string {
  return `¥${v.toLocaleString('zh-CN', { minimumFractionDigits: 2, maximumFractionDigits: 2 })}`
}

export function classifyShopTrendDay(item: ShopTrendDayInput, maxSales: number): ShopTrendDayView {
  const isMissing = item.hasData === false || item.salesAmount == null
  if (isMissing) {
    return {
      kind: 'missing',
      heightPct: 0,
      tooltip: `${item.date} 无导入数据（缺失）`,
    }
  }
  const amount = Number(item.salesAmount)
  const orders = Number(item.orderCount ?? 0)
  if (!Number.isFinite(amount) || amount <= 0) {
    return {
      kind: 'zero',
      heightPct: 2,
      tooltip: `${item.date} ¥0.00 / ${orders} 单（当日真实 0 销售）`,
    }
  }
  const denom = maxSales > 0 ? maxSales : 1
  return {
    kind: 'data',
    heightPct: Math.max(4, Math.min(100, (amount / denom) * 100)),
    tooltip: `${item.date} ${fmtCny(amount)} / ${orders} 单`,
  }
}
