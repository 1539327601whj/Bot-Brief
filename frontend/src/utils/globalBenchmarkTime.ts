import type { GlobalBenchmarkCard } from '../api/marketPulse'

/**
 * 全球与跨市场风向指标的时间规范化与滞后校验工具（纯函数，无 React 依赖）。
 *
 * 目标：让用户一眼看清每只全球指标对应的真实日期与北京时间（并显式标注美股隔夜的美东交易日），
 * 杜绝「以为看到的是昨夜最新数据，实则数据源停留在前天晚上」的误判。
 */

export type GlobalMarketGroup = 'US' | 'HK' | 'JP' | 'FX_FUTURES'

export interface GlobalChipTimeMeta {
  group: GlobalMarketGroup
  /** 统一北京时间 ISO 日期 YYYY-MM-DD（无法解析时为 null） */
  beijingDate: string | null
  /** 统一北京时间 HH:mm（无法解析时为 null） */
  beijingHm: string | null
  /** 市场当地交易日 YYYY-MM-DD（美股为美东日期，其余为北京日期） */
  marketDate: string | null
  /** 芯片右侧紧凑展示文案，如 "12-30 06:15" / "12-29 18:31" / "时间缺失" */
  shortLabel: string
  /** 悬停完整时间说明 */
  fullTimeLabel: string
  /** 是否早于该市场最近预期更新日（可能休市或数据源滞后） */
  stale: boolean
  /** 滞后原因提示 */
  staleReason: string | null
  /** 时间戳缺失 */
  missing: boolean
}

export interface GlobalStripFreshnessSummary {
  /** 美股隔夜摘要（如 "美股隔夜：美东 12-29（北京 12-30 06:16）"） */
  usLabel: string | null
  usStale: boolean
  usTooltip: string | null
  /** 港股 / 亚太 / 期汇简要日期汇总 */
  otherLabel: string | null
  /** 滞后或缺失时间的指标清单 */
  staleItems: Array<{ symbol: string; name: string; label: string; reason: string }>
}

interface ParsedDt {
  year: number
  month: number
  day: number
  hour: number
  minute: number
  second: number
  hasTime: boolean
}

const ISO_DT_RE = /^(\d{4})[-/](\d{2})[-/](\d{2})(?:[ T](\d{2}):(\d{2})(?::(\d{2}))?)?/

function pad2(n: number): string {
  return n < 10 ? `0${n}` : String(n)
}

function parseDt(raw: string | null | undefined): ParsedDt | null {
  if (!raw) return null
  const m = raw.trim().match(ISO_DT_RE)
  if (!m) return null
  const year = Number(m[1])
  const month = Number(m[2])
  const day = Number(m[3])
  if (!Number.isFinite(year) || month < 1 || month > 12 || day < 1 || day > 31) return null
  const hasTime = m[4] !== undefined && m[5] !== undefined
  return {
    year,
    month,
    day,
    hour: hasTime ? Number(m[4]) : 0,
    minute: hasTime ? Number(m[5]) : 0,
    second: m[6] !== undefined ? Number(m[6]) : 0,
    hasTime,
  }
}

function formatDate(d: { year: number; month: number; day: number }): string {
  return `${d.year}-${pad2(d.month)}-${pad2(d.day)}`
}

function formatMmDd(isoDate: string): string {
  return isoDate.length >= 10 ? isoDate.slice(5, 10) : isoDate
}

/** 计算某年份 3 月第 2 个周日与 11 月第 1 个周日（美东夏令时 EDT = UTC-4，否则 EST = UTC-5）。 */
function isUsEasternDst(year: number, month: number, day: number, hour: number): boolean {
  if (month < 3 || month > 11) return false
  if (month > 3 && month < 11) return true
  if (month === 3) {
    const firstDow = new Date(Date.UTC(year, 2, 1)).getUTCDay() // 0=Sun
    const secondSun = 1 + ((7 - firstDow) % 7) + 7
    return day > secondSun || (day === secondSun && hour >= 2)
  }
  // month === 11
  const firstDow = new Date(Date.UTC(year, 10, 1)).getUTCDay()
  const firstSun = 1 + ((7 - firstDow) % 7)
  return day < firstSun || (day === firstSun && hour < 2)
}

/** 将美东本地时间换算为北京时间（仅用于旧缓存缺少 quoteTimeBeijing 时的兜底）。 */
function convertUsEasternToBeijing(dt: ParsedDt): ParsedDt {
  const offsetHours = isUsEasternDst(dt.year, dt.month, dt.day, dt.hour) ? 12 : 13
  const utcMs =
    Date.UTC(dt.year, dt.month - 1, dt.day, dt.hour, dt.minute, dt.second) + offsetHours * 3600_000
  const d = new Date(utcMs)
  return {
    year: d.getUTCFullYear(),
    month: d.getUTCMonth() + 1,
    day: d.getUTCDate(),
    hour: d.getUTCHours(),
    minute: d.getUTCMinutes(),
    second: d.getUTCSeconds(),
    hasTime: dt.hasTime,
  }
}

/** 将北京时间反推为美东日期（用于旧缓存缺少 marketTradeDate 的 gb_sox 兜底）。 */
function convertBeijingToUsEasternDate(dt: ParsedDt): string {
  // 先按冬令时 -13h 粗算，再按美东规则精确修正夏令时 -12h
  const probeMs = Date.UTC(dt.year, dt.month - 1, dt.day, dt.hour, dt.minute, dt.second) - 13 * 3600_000
  const p = new Date(probeMs)
  const dst = isUsEasternDst(p.getUTCFullYear(), p.getUTCMonth() + 1, p.getUTCDate(), p.getUTCHours())
  const exactMs =
    Date.UTC(dt.year, dt.month - 1, dt.day, dt.hour, dt.minute, dt.second) - (dst ? 12 : 13) * 3600_000
  const ny = new Date(exactMs)
  return `${ny.getUTCFullYear()}-${pad2(ny.getUTCMonth() + 1)}-${pad2(ny.getUTCDate())}`
}

export function classifyGlobalMarketGroup(symbol: string): GlobalMarketGroup {
  const s = (symbol || '').trim()
  if (s.startsWith('us') || s.startsWith('gb_')) return 'US'
  if (s.startsWith('hk')) return 'HK'
  if (s.startsWith('znb_')) return 'JP'
  return 'FX_FUTURES'
}

/** 获取当前（或指定 Date 的）北京时间分解字段。 */
export function toBeijingClock(now: Date = new Date()): {
  isoDate: string
  dayOfWeek: number // 0=周日 .. 6=周六
  minutesOfDay: number
} {
  const bj = new Date(now.getTime() + 8 * 3600_000)
  const year = bj.getUTCFullYear()
  const month = bj.getUTCMonth() + 1
  const day = bj.getUTCDate()
  return {
    isoDate: `${year}-${pad2(month)}-${pad2(day)}`,
    dayOfWeek: bj.getUTCDay(),
    minutesOfDay: bj.getUTCHours() * 60 + bj.getUTCMinutes(),
  }
}

function shiftIsoDate(isoDate: string, deltaDays: number): string {
  const p = parseDt(isoDate)
  if (!p) return isoDate
  const ms = Date.UTC(p.year, p.month - 1, p.day) + deltaDays * 86_400_000
  const d = new Date(ms)
  return `${d.getUTCFullYear()}-${pad2(d.getUTCMonth() + 1)}-${pad2(d.getUTCDate())}`
}

/**
 * 计算某跨市场分组在当前北京时刻下，最近一次预期应更新到的北京时间最低日期（YYYY-MM-DD）。
 * 严格考虑周末与各市场开收盘时差，避免盘前/周末误报滞后。
 */
export function expectedMinBeijingDate(
  group: GlobalMarketGroup,
  now: Date = new Date(),
): string {
  const { isoDate, dayOfWeek, minutesOfDay } = toBeijingClock(now)

  if (group === 'US') {
    // 美股周一~周五美东收盘对应北京时间周二~周六 04:00~06:16
    if (dayOfWeek >= 2 && dayOfWeek <= 5) {
      // 周二~周五：06:30 后应已更新至北京今晨（昨夜美股收盘）；06:30 前允许为昨夜或上一美股收盘日
      if (minutesOfDay >= 6 * 60 + 30) return isoDate
      return dayOfWeek === 2 ? shiftIsoDate(isoDate, -3) : shiftIsoDate(isoDate, -1)
    }
    if (dayOfWeek === 6) {
      // 周六：06:30 后应为周六晨（美东周五收盘）；06:30 前允许周五晨
      return minutesOfDay >= 6 * 60 + 30 ? isoDate : shiftIsoDate(isoDate, -1)
    }
    if (dayOfWeek === 0) {
      // 周日：最近美股收盘是周六晨
      return shiftIsoDate(isoDate, -1)
    }
    // 周一全天：美股周六/周日休市，最近一次收盘是上周六晨（-2 天）
    return shiftIsoDate(isoDate, -2)
  }

  if (group === 'HK') {
    // 港股周一~周五 09:30~16:10（北京时间）
    if (dayOfWeek === 0) return shiftIsoDate(isoDate, -2)
    if (dayOfWeek === 6) return shiftIsoDate(isoDate, -1)
    if (minutesOfDay >= 10 * 60) return isoDate
    return dayOfWeek === 1 ? shiftIsoDate(isoDate, -3) : shiftIsoDate(isoDate, -1)
  }

  if (group === 'JP') {
    // 日经周一~周五 08:00~14:30（北京时间）
    if (dayOfWeek === 0) return shiftIsoDate(isoDate, -2)
    if (dayOfWeek === 6) return shiftIsoDate(isoDate, -1)
    if (minutesOfDay >= 8 * 60 + 45) return isoDate
    return dayOfWeek === 1 ? shiftIsoDate(isoDate, -3) : shiftIsoDate(isoDate, -1)
  }

  // FX_FUTURES（A50 / 原油 / 黄金 / 美元 / 离岸人民币：周一~周五连续交易，周六凌晨收夜盘）
  if (dayOfWeek === 0) return shiftIsoDate(isoDate, -2) // 周五或周六晨皆可，下限周五
  if (dayOfWeek === 6) return shiftIsoDate(isoDate, -1)
  if (minutesOfDay >= 9 * 60) return isoDate
  return dayOfWeek === 1 ? shiftIsoDate(isoDate, -3) : shiftIsoDate(isoDate, -1)
}

function staleReasonFor(group: GlobalMarketGroup): string {
  switch (group) {
    case 'US':
      return '更新时间早于最近美股收盘（可能美股休市或数据源延迟，请注意核对日期）'
    case 'HK':
      return '更新时间早于最近港股交易时段（可能港股休市或数据源延迟）'
    case 'JP':
      return '更新时间早于最近日股交易时段（可能日股休市或数据源延迟）'
    default:
      return '更新时间早于最近国际期汇更新时段（可能休市或数据源延迟）'
  }
}

export function formatGlobalChipTime(
  card: GlobalBenchmarkCard,
  now: Date = new Date(),
): GlobalChipTimeMeta {
  const group = classifyGlobalMarketGroup(card.symbol)
  const bjParsed = parseDt(card.quoteTimeBeijing)
  const rawParsed = parseDt(card.quoteTime)

  let effectiveBj: ParsedDt | null = bjParsed
  let marketDate: string | null = card.marketTradeDate?.trim() || null

  if (!effectiveBj && rawParsed) {
    if (card.symbol.startsWith('us')) {
      effectiveBj = convertUsEasternToBeijing(rawParsed)
      if (!marketDate) marketDate = formatDate(rawParsed)
    } else {
      effectiveBj = rawParsed
      if (!marketDate) {
        marketDate = card.symbol.startsWith('gb_')
          ? convertBeijingToUsEasternDate(rawParsed)
          : formatDate(rawParsed)
      }
    }
  } else if (effectiveBj && !marketDate) {
    marketDate =
      group === 'US' ? convertBeijingToUsEasternDate(effectiveBj) : formatDate(effectiveBj)
  }

  if (!effectiveBj) {
    return {
      group,
      beijingDate: null,
      beijingHm: null,
      marketDate,
      shortLabel: '时间缺失',
      fullTimeLabel: card.quoteTime ? `原始时间：${card.quoteTime}（缺少日期）` : '数据源未返回报价时间',
      stale: false,
      staleReason: '数据源未返回完整日期，请谨慎核对时效',
      missing: true,
    }
  }

  const beijingDate = formatDate(effectiveBj)
  const beijingHm = effectiveBj.hasTime ? `${pad2(effectiveBj.hour)}:${pad2(effectiveBj.minute)}` : null
  const shortLabel = beijingHm ? `${formatMmDd(beijingDate)} ${beijingHm}` : formatMmDd(beijingDate)

  const expectedMin = expectedMinBeijingDate(group, now)
  const stale = beijingDate < expectedMin
  const staleReason = stale ? staleReasonFor(group) : null

  const fullTimeLabel = card.timeSourceNote
    ? card.timeSourceNote
    : group === 'US' && marketDate
      ? `美东交易日 ${marketDate}（北京时间 ${beijingDate}${beijingHm ? ` ${beijingHm}` : ''}）`
      : `北京时间 ${beijingDate}${beijingHm ? ` ${beijingHm}` : ''}`

  return {
    group,
    beijingDate,
    beijingHm,
    marketDate,
    shortLabel,
    fullTimeLabel,
    stale,
    staleReason,
    missing: false,
  }
}

export function summarizeGlobalFreshness(
  cards: GlobalBenchmarkCard[],
  now: Date = new Date(),
): GlobalStripFreshnessSummary {
  const usCards: Array<{ card: GlobalBenchmarkCard; meta: GlobalChipTimeMeta }> = []
  const hkDates = new Set<string>()
  let latestOtherBj = ''
  const staleItems: GlobalStripFreshnessSummary['staleItems'] = []

  for (const card of cards) {
    const meta = formatGlobalChipTime(card, now)
    if (meta.stale || meta.missing) {
      staleItems.push({
        symbol: card.symbol,
        name: card.name,
        label: meta.shortLabel,
        reason: meta.staleReason || '时间信息缺失',
      })
    }
    if (meta.group === 'US') {
      usCards.push({ card, meta })
    } else if (meta.group === 'HK') {
      if (meta.beijingDate) hkDates.add(meta.beijingDate)
    } else if (meta.beijingDate) {
      const stamp = `${meta.beijingDate} ${meta.beijingHm || ''}`.trim()
      if (stamp > latestOtherBj) latestOtherBj = stamp
    }
  }

  let usLabel: string | null = null
  let usStale = false
  let usTooltip: string | null = null

  const usWithDates = usCards.filter(x => x.meta.marketDate && x.meta.beijingDate)
  if (usWithDates.length > 0) {
    const marketDates = Array.from(new Set(usWithDates.map(x => x.meta.marketDate!))).sort()
    const bjStamps = usWithDates
      .map(x => `${x.meta.beijingDate} ${x.meta.beijingHm || ''}`.trim())
      .sort()
    const latestBj = bjStamps[bjStamps.length - 1]
    const anyUsStale = usWithDates.some(x => x.meta.stale)
    const inconsistent = marketDates.length > 1

    if (inconsistent) {
      usStale = true
      usLabel = `美股隔夜：美东 ${formatMmDd(marketDates[0])}~${formatMmDd(marketDates[marketDates.length - 1])}（日期不一致）`
      usTooltip = usWithDates
        .map(x => `${x.card.name}：${x.meta.fullTimeLabel}`)
        .join('；')
    } else {
      const md = marketDates[0]
      const bjDisplay = latestBj.length >= 16 ? latestBj.slice(5, 16) : formatMmDd(latestBj)
      usStale = anyUsStale
      usLabel = anyUsStale
        ? `美股隔夜：美东 ${formatMmDd(md)}（北京 ${bjDisplay} · 非最新收盘）`
        : `美股隔夜：美东 ${formatMmDd(md)}（北京 ${bjDisplay}）`
      usTooltip = usWithDates
        .map(x => `${x.card.name}：${x.meta.fullTimeLabel}`)
        .join('；')
    }
  }

  const otherParts: string[] = []
  if (hkDates.size > 0) {
    const sortedHk = Array.from(hkDates).sort()
    otherParts.push(`港股 ${formatMmDd(sortedHk[sortedHk.length - 1])}`)
  }
  if (latestOtherBj) {
    const disp = latestOtherBj.length >= 16 ? latestOtherBj.slice(5, 16) : formatMmDd(latestOtherBj)
    otherParts.push(`亚太/期汇 ${disp}`)
  }

  return {
    usLabel,
    usStale,
    usTooltip,
    otherLabel: otherParts.length > 0 ? otherParts.join(' · ') : null,
    staleItems,
  }
}
