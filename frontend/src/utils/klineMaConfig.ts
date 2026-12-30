/**
 * K 线终端自定义均线配置与校验纯函数模块（无 React 依赖，便于独立单测与持久化复用）。
 */

export const MA_STORAGE_KEY = 'briefmind:kterm:ma-config:v1'
export const MA_MIN_PERIOD = 2
export const MA_MAX_PERIOD = 500
export const MA_MAX_COUNT = 8

export type MaColorSlot = 0 | 1 | 2 | 3 | 4 | 5 | 6 | 7

export interface MaConfigItem {
  period: number
  visible: boolean
  colorSlot: MaColorSlot
}

export interface MaColorSpec {
  slot: MaColorSlot
  cssClass: string
  paletteKey: 'ma5' | 'ma10' | 'ma20' | 'ma40' | 'ma60' | 'ma120' | 'ma250' | 'maExtra'
}

export const MA_COLOR_SPECS: readonly MaColorSpec[] = [
  { slot: 0, cssClass: 'is-ma5', paletteKey: 'ma5' },
  { slot: 1, cssClass: 'is-ma10', paletteKey: 'ma10' },
  { slot: 2, cssClass: 'is-ma20', paletteKey: 'ma20' },
  { slot: 3, cssClass: 'is-ma40', paletteKey: 'ma40' },
  { slot: 4, cssClass: 'is-ma60', paletteKey: 'ma60' },
  { slot: 5, cssClass: 'is-ma120', paletteKey: 'ma120' },
  { slot: 6, cssClass: 'is-ma250', paletteKey: 'ma250' },
  { slot: 7, cssClass: 'is-ma-extra', paletteKey: 'maExtra' },
] as const

export const MA_QUICK_PRESETS: readonly { period: number; tag?: string }[] = [
  { period: 3 },
  { period: 5 },
  { period: 10 },
  { period: 20 },
  { period: 30 },
  { period: 40 },
  { period: 60 },
  { period: 120, tag: '半年' },
  { period: 250, tag: '年线' },
]

export const DEFAULT_MA_CONFIGS: readonly MaConfigItem[] = [
  { period: 5, visible: true, colorSlot: 0 },
  { period: 10, visible: true, colorSlot: 1 },
  { period: 20, visible: true, colorSlot: 2 },
  { period: 40, visible: true, colorSlot: 3 },
  { period: 60, visible: true, colorSlot: 4 },
]

export function cloneDefaultMaConfigs(): MaConfigItem[] {
  return DEFAULT_MA_CONFIGS.map(item => ({ ...item }))
}

export function getMaColorSpec(slot: number): MaColorSpec {
  const safe = ((Math.trunc(slot) % MA_COLOR_SPECS.length) + MA_COLOR_SPECS.length) % MA_COLOR_SPECS.length
  return MA_COLOR_SPECS[safe]
}

function normalizeColorSlot(raw: unknown, usedSlots: Set<number>, fallbackIndex: number): MaColorSlot {
  if (typeof raw === 'number' && Number.isInteger(raw) && raw >= 0 && raw < MA_COLOR_SPECS.length && !usedSlots.has(raw)) {
    return raw as MaColorSlot
  }
  for (let i = 0; i < MA_COLOR_SPECS.length; i++) {
    if (!usedSlots.has(i)) return i as MaColorSlot
  }
  return (fallbackIndex % MA_COLOR_SPECS.length) as MaColorSlot
}

function pickNextFreeSlot(list: readonly MaConfigItem[]): MaColorSlot {
  const used = new Set<number>(list.map(item => item.colorSlot))
  for (let i = 0; i < MA_COLOR_SPECS.length; i++) {
    if (!used.has(i)) return i as MaColorSlot
  }
  return (list.length % MA_COLOR_SPECS.length) as MaColorSlot
}

function parseValidPeriod(raw: unknown): number | null {
  const num = typeof raw === 'number' ? raw : Number(String(raw ?? '').trim())
  if (!Number.isFinite(num) || !Number.isInteger(num)) return null
  if (num < MA_MIN_PERIOD || num > MA_MAX_PERIOD) return null
  return num
}

/** 校验并归一化持久化均线配置；遇到非法或空数据安全回退默认 5/10/20/40/60。 */
export function sanitizeMaConfigs(raw: unknown): MaConfigItem[] {
  if (!Array.isArray(raw) || raw.length === 0) {
    return cloneDefaultMaConfigs()
  }
  const seenPeriods = new Set<number>()
  const usedSlots = new Set<number>()
  const out: MaConfigItem[] = []
  for (let i = 0; i < raw.length && out.length < MA_MAX_COUNT; i++) {
    const item = raw[i] as Record<string, unknown> | null
    if (!item || typeof item !== 'object') continue
    const period = parseValidPeriod(item.period)
    if (period === null || seenPeriods.has(period)) continue
    seenPeriods.add(period)
    const slot = normalizeColorSlot(item.colorSlot, usedSlots, out.length)
    usedSlots.add(slot)
    out.push({
      period,
      visible: typeof item.visible === 'boolean' ? item.visible : true,
      colorSlot: slot,
    })
  }
  if (out.length === 0) {
    return cloneDefaultMaConfigs()
  }
  out.sort((a, b) => a.period - b.period)
  return out
}

/** 新增一条自定义周期均线；若周期已存在但处于隐藏状态，自动勾选显示。 */
export function addCustomMaPeriod(
  list: readonly MaConfigItem[],
  rawPeriod: string | number,
): { next: MaConfigItem[]; error?: string } {
  const period = parseValidPeriod(rawPeriod)
  if (period === null) {
    return {
      next: [...list],
      error: `请输入 ${MA_MIN_PERIOD}~${MA_MAX_PERIOD} 之间的整数均线周期`,
    }
  }
  const existing = list.find(item => item.period === period)
  if (existing) {
    if (!existing.visible) {
      return {
        next: list.map(item => (item.period === period ? { ...item, visible: true } : item)),
      }
    }
    return { next: [...list], error: `MA${period} 已在当前均线列表中` }
  }
  if (list.length >= MA_MAX_COUNT) {
    return {
      next: [...list],
      error: `最多同时配置 ${MA_MAX_COUNT} 条均线，请先删除不常用的均线`,
    }
  }
  const next: MaConfigItem[] = [
    ...list,
    {
      period,
      visible: true,
      colorSlot: pickNextFreeSlot(list),
    },
  ].sort((a, b) => a.period - b.period)
  return { next }
}

/** 原地修改某条均线的周期（保留其颜色槽位与勾选状态），并按周期升序重排。 */
export function updateMaPeriod(
  list: readonly MaConfigItem[],
  oldPeriod: number,
  rawNewPeriod: string | number,
): { next: MaConfigItem[]; error?: string } {
  const newPeriod = parseValidPeriod(rawNewPeriod)
  if (newPeriod === null) {
    return {
      next: [...list],
      error: `请输入 ${MA_MIN_PERIOD}~${MA_MAX_PERIOD} 之间的整数均线周期`,
    }
  }
  if (newPeriod === oldPeriod) {
    return { next: [...list] }
  }
  if (list.some(item => item.period === newPeriod)) {
    return { next: [...list], error: `MA${newPeriod} 已存在，不能重复配置` }
  }
  const next = list
    .map(item => (item.period === oldPeriod ? { ...item, period: newPeriod } : item))
    .sort((a, b) => a.period - b.period)
  return { next }
}

/** 删除一条均线（至少保留 1 条，避免清空后无法快捷切换）。 */
export function removeMaPeriod(
  list: readonly MaConfigItem[],
  period: number,
): { next: MaConfigItem[]; error?: string } {
  if (list.length <= 1) {
    return { next: [...list], error: '至少保留 1 条均线，若需裸 K 请点击「隐藏均线」' }
  }
  return { next: list.filter(item => item.period !== period) }
}

/** 快捷周期按钮：未添加则新增并显示；已存在则移除（仅剩 1 条时改为切换显示）。 */
export function toggleQuickMaPreset(
  list: readonly MaConfigItem[],
  period: number,
): { next: MaConfigItem[]; error?: string } {
  const exists = list.some(item => item.period === period)
  if (exists) {
    return removeMaPeriod(list, period)
  }
  return addCustomMaPeriod(list, period)
}

/** 切换单条均线显示状态。 */
export function setMaVisibility(
  list: readonly MaConfigItem[],
  period: number,
  visible: boolean,
): MaConfigItem[] {
  return list.map(item => (item.period === period ? { ...item, visible } : item))
}

/** 一键隐藏/恢复全部均线，记忆隐藏前的勾选集合。 */
export function toggleAllMaVisibility(
  list: readonly MaConfigItem[],
  savedVisiblePeriods: ReadonlySet<number>,
): { next: MaConfigItem[]; nextSavedPeriods: Set<number> } {
  const hasAnyVisible = list.some(item => item.visible)
  if (hasAnyVisible) {
    const remembered = new Set<number>(list.filter(item => item.visible).map(item => item.period))
    return {
      next: list.map(item => ({ ...item, visible: false })),
      nextSavedPeriods: remembered,
    }
  }
  const hasSavedInList = list.some(item => savedVisiblePeriods.has(item.period))
  return {
    next: list.map(item => ({
      ...item,
      visible: hasSavedInList ? savedVisiblePeriods.has(item.period) : true,
    })),
    nextSavedPeriods: new Set<number>(savedVisiblePeriods),
  }
}
