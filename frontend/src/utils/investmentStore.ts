import {
  emptyPortfolio,
  GROUPS,
  inferAssetGroup,
  readPortfolio,
  type AssetGroup,
  type Portfolio,
} from '../pages/codeLookup/portfolio'
import type { CoreView } from '../pages/codeLookup/types'
import { safeGetJson, safeSetItem } from './safeStorage'

export const INVESTMENT_SYNC_EVENT = 'briefmind:investment-sync'

export interface CompareEntry {
  code: string
  name?: string | null
  assetType?: string | null
}

export interface RecentLookupEntry {
  code: string
  name?: string | null
  assetType?: string | null
}

export interface InvestmentBackupPayload {
  schema: 'briefmind-investment-backup-v1'
  exportedAt: string
  portfolio: Portfolio
  watchlistEtfs: string[]
  compareBasket: CompareEntry[]
}

const RECENT_CODES_KEY = 'brief.codeLookup.recent'
const RECENT_META_KEY = 'brief.codeLookup.recentMeta'
const ETF_6_PATTERN = /^(5|1)\d{5}$/

export function watchlistStorageKey(userId?: number | null): string {
  return `briefmind_pulse_custom_etfs_${userId ?? 'guest'}`
}

export function portfolioStorageKey(userId?: number | null): string {
  return `briefmind_etf_portfolio_v1_${userId ?? 0}`
}

export function compareStorageKey(userId?: number | null): string {
  return `briefmind_compare_basket_${userId ?? 'guest'}`
}

function notifySync() {
  if (typeof window !== 'undefined') {
    window.dispatchEvent(new CustomEvent(INVESTMENT_SYNC_EVENT))
  }
}

export function isValidEtfCode(code: string): boolean {
  return ETF_6_PATTERN.test(code.trim())
}

// =====================================================================
// 1. 市场观察自选 ETF 跨模块读写
// =====================================================================

export function readWatchlistEtfs(userId?: number | null): string[] {
  const saved = safeGetJson<unknown>(watchlistStorageKey(userId))
  if (!Array.isArray(saved)) return []
  return Array.from(
    new Set(saved.filter((c): c is string => typeof c === 'string' && ETF_6_PATTERN.test(c.trim())).map(c => c.trim())),
  ).slice(0, 15)
}

export function isInWatchlistEtf(userId: number | null | undefined, code: string): boolean {
  const c = code.trim()
  if (!ETF_6_PATTERN.test(c)) return false
  return readWatchlistEtfs(userId).includes(c)
}

export function toggleWatchlistEtf(
  userId: number | null | undefined,
  code: string,
): { added: boolean; list: string[]; limitReached?: boolean } {
  const c = code.trim()
  const current = readWatchlistEtfs(userId)
  if (!ETF_6_PATTERN.test(c)) {
    return { added: false, list: current }
  }
  if (current.includes(c)) {
    const next = current.filter(item => item !== c)
    safeSetItem(watchlistStorageKey(userId), JSON.stringify(next))
    notifySync()
    return { added: false, list: next }
  }
  if (current.length >= 15) {
    return { added: false, list: current, limitReached: true }
  }
  const next = [...current, c]
  safeSetItem(watchlistStorageKey(userId), JSON.stringify(next))
  notifySync()
  return { added: true, list: next }
}

// =====================================================================
// 2. 同赛道 / 跨标的 PK 对比篮子（最多 4 只）
// =====================================================================

export function readCompareBasket(userId?: number | null): CompareEntry[] {
  const saved = safeGetJson<unknown>(compareStorageKey(userId))
  if (!Array.isArray(saved)) return []
  const seen = new Set<string>()
  const out: CompareEntry[] = []
  for (const raw of saved) {
    if (!raw || typeof raw !== 'object') continue
    const rec = raw as Record<string, unknown>
    const code = typeof rec.code === 'string' ? rec.code.trim().toUpperCase() : ''
    if (!code || seen.has(code)) continue
    seen.add(code)
    out.push({
      code,
      name: typeof rec.name === 'string' ? rec.name : null,
      assetType: typeof rec.assetType === 'string' ? rec.assetType : null,
    })
    if (out.length >= 4) break
  }
  return out
}

export function isInCompareBasket(userId: number | null | undefined, code: string): boolean {
  const norm = code.trim().toUpperCase()
  return readCompareBasket(userId).some(item => item.code === norm)
}

export function setCompareBasket(userId: number | null | undefined, entries: CompareEntry[]): CompareEntry[] {
  const seen = new Set<string>()
  const clean: CompareEntry[] = []
  for (const item of entries) {
    const code = item.code.trim().toUpperCase()
    if (!code || seen.has(code)) continue
    seen.add(code)
    clean.push({ code, name: item.name ?? null, assetType: item.assetType ?? null })
    if (clean.length >= 4) break
  }
  safeSetItem(compareStorageKey(userId), JSON.stringify(clean))
  notifySync()
  return clean
}

export function toggleCompareEntry(
  userId: number | null | undefined,
  entry: CompareEntry,
): { added: boolean; list: CompareEntry[]; limitReached?: boolean } {
  const code = entry.code.trim().toUpperCase()
  const current = readCompareBasket(userId)
  if (!code) return { added: false, list: current }
  if (current.some(item => item.code === code)) {
    const next = current.filter(item => item.code !== code)
    safeSetItem(compareStorageKey(userId), JSON.stringify(next))
    notifySync()
    return { added: false, list: next }
  }
  if (current.length >= 4) {
    return { added: false, list: current, limitReached: true }
  }
  const next = [...current, { code, name: entry.name ?? null, assetType: entry.assetType ?? null }]
  safeSetItem(compareStorageKey(userId), JSON.stringify(next))
  notifySync()
  return { added: true, list: next }
}

export function clearCompareBasket(userId?: number | null) {
  safeSetItem(compareStorageKey(userId), JSON.stringify([]))
  notifySync()
}

// =====================================================================
// 3. 组合代表 ETF 快捷绑定
// =====================================================================

export function assignPortfolioBenchmark(
  userId: number | null | undefined,
  etfCode: string,
  group: AssetGroup,
): { ok: boolean; groupLabel: string; message: string } {
  const code = etfCode.trim()
  const groupLabel = GROUPS.find(g => g.key === group)?.label ?? group
  if (!/^\d{6}$/.test(code)) {
    return { ok: false, groupLabel, message: '代表 ETF 需为 6 位代码' }
  }
  const key = portfolioStorageKey(userId)
  const current = readPortfolio(key)
  const allocations = { ...current.allocations }
  for (const g of GROUPS) {
    if (g.key !== group && allocations[g.key].benchmark === code) {
      allocations[g.key] = { ...allocations[g.key], benchmark: '' }
    }
  }
  allocations[group] = { ...allocations[group], benchmark: code }
  safeSetItem(key, JSON.stringify({ ...current, allocations }))
  if (typeof window !== 'undefined') {
    window.dispatchEvent(new StorageEvent('storage', { key }))
  }
  notifySync()
  return { ok: true, groupLabel, message: `已将 ${code} 设为「${groupLabel}」类别代表 ETF` }
}

export function inferCorePortfolioGroup(core: CoreView | null): AssetGroup | undefined {
  if (!core || core.assetType !== 'ETF') return undefined
  return inferAssetGroup(core)
}

// =====================================================================
// 4. 带名称的最近查询记录（向后兼容旧字符串数组）
// =====================================================================

export function readRecentLookupEntries(): RecentLookupEntry[] {
  const meta = safeGetJson<unknown>(RECENT_META_KEY)
  const metaMap = new Map<string, RecentLookupEntry>()
  if (Array.isArray(meta)) {
    for (const item of meta) {
      if (item && typeof item === 'object' && typeof (item as { code?: unknown }).code === 'string') {
        const rec = item as RecentLookupEntry
        metaMap.set(rec.code.toUpperCase(), rec)
      }
    }
  }
  const codes = safeGetJson<unknown>(RECENT_CODES_KEY)
  if (Array.isArray(codes) && codes.length > 0) {
    const out: RecentLookupEntry[] = []
    for (const raw of codes) {
      if (typeof raw !== 'string' || !raw.trim()) continue
      const c = raw.trim()
      const hit = metaMap.get(c.toUpperCase())
      out.push({ code: c, name: hit?.name ?? null, assetType: hit?.assetType ?? null })
      if (out.length >= 8) break
    }
    return out
  }
  return Array.from(metaMap.values()).slice(0, 8)
}

export function rememberRecentLookup(entry: RecentLookupEntry) {
  const code = entry.code.trim()
  if (!code) return
  const prev = readRecentLookupEntries()
  const existing = prev.find(item => item.code.toUpperCase() === code.toUpperCase())
  const merged: RecentLookupEntry = {
    code,
    name: entry.name || existing?.name || null,
    assetType: entry.assetType || existing?.assetType || null,
  }
  const next = [merged, ...prev.filter(item => item.code.toUpperCase() !== code.toUpperCase())].slice(0, 8)
  safeSetItem(RECENT_CODES_KEY, JSON.stringify(next.map(i => i.code)))
  safeSetItem(RECENT_META_KEY, JSON.stringify(next))
}

// =====================================================================
// 5. 一键导出 / 导入 JSON 备份（防清缓存丢失组合持仓与自选）
// =====================================================================

export function buildInvestmentBackup(userId?: number | null): InvestmentBackupPayload {
  return {
    schema: 'briefmind-investment-backup-v1',
    exportedAt: new Date().toISOString(),
    portfolio: readPortfolio(portfolioStorageKey(userId)),
    watchlistEtfs: readWatchlistEtfs(userId),
    compareBasket: readCompareBasket(userId),
  }
}

export function restoreInvestmentBackup(userId: number | null | undefined, jsonText: string): {
  holdingsCount: number
  watchlistCount: number
} {
  let parsed: unknown
  try {
    parsed = JSON.parse(jsonText)
  } catch {
    throw new Error('备份文件不是有效的 JSON 格式')
  }
  if (!parsed || typeof parsed !== 'object') {
    throw new Error('备份文件内容为空或结构无效')
  }
  const obj = parsed as Record<string, unknown>
  if (obj.schema !== 'briefmind-investment-backup-v1') {
    throw new Error('不支持的备份版本（需为 briefmind-investment-backup-v1）')
  }

  // 校验并写入组合
  const pKey = portfolioStorageKey(userId)
  const rawPortfolio = obj.portfolio as Partial<Portfolio> | undefined
  if (rawPortfolio && typeof rawPortfolio === 'object') {
    const capital = typeof rawPortfolio.capital === 'number' && rawPortfolio.capital >= 0 ? rawPortfolio.capital : 0
    const allocations = { ...emptyPortfolio.allocations }
    if (rawPortfolio.allocations && typeof rawPortfolio.allocations === 'object') {
      for (const { key } of GROUPS) {
        const src = (rawPortfolio.allocations as Record<string, unknown>)[key] as
          | { weight?: unknown; floor?: unknown; benchmark?: unknown }
          | undefined
        if (src && typeof src === 'object') {
          const weight = typeof src.weight === 'number' && src.weight >= 0 && src.weight <= 100 ? src.weight : 0
          const floor = typeof src.floor === 'number' && src.floor >= 1 && src.floor <= 10 ? src.floor : 1
          const benchmark = typeof src.benchmark === 'string' && /^\d{6}$/.test(src.benchmark.trim()) ? src.benchmark.trim() : ''
          allocations[key] = { weight, floor, benchmark }
        }
      }
    }
    const holdings = Array.isArray(rawPortfolio.holdings)
      ? rawPortfolio.holdings.filter(
          h =>
            h &&
            typeof h.code === 'string' &&
            /^\d{6}$/.test(h.code) &&
            typeof h.shares === 'number' &&
            h.shares > 0 &&
            typeof h.cost === 'number' &&
            h.cost > 0 &&
            GROUPS.some(g => g.key === h.group),
        )
      : []
    safeSetItem(pKey, JSON.stringify({ capital, allocations, holdings }))
    if (typeof window !== 'undefined') {
      window.dispatchEvent(new StorageEvent('storage', { key: pKey }))
    }
  }

  // 校验并写入自选 ETF
  const rawWatch = Array.isArray(obj.watchlistEtfs) ? obj.watchlistEtfs : []
  const cleanWatch = Array.from(
    new Set(rawWatch.filter((c): c is string => typeof c === 'string' && ETF_6_PATTERN.test(c.trim())).map(c => c.trim())),
  ).slice(0, 15)
  safeSetItem(watchlistStorageKey(userId), JSON.stringify(cleanWatch))

  // 校验并写入对比篮子
  if (Array.isArray(obj.compareBasket)) {
    setCompareBasket(userId, obj.compareBasket as CompareEntry[])
  } else {
    notifySync()
  }

  const finalPortfolio = readPortfolio(pKey)
  return {
    holdingsCount: finalPortfolio.holdings.length,
    watchlistCount: cleanWatch.length,
  }
}
