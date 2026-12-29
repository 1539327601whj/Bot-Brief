import type { QuoteAssetType } from '../api/marketQuotes'
import type { HoldingView, WatchlistItemView } from '../api/portfolio'

const GLOBAL_SYMBOLS = new Set<string>([
  'usIXIC',
  'usINX',
  'gb_sox',
  'usHXC',
  'hkHSI',
  'hkHSTECH',
  'znb_NKY',
  'hf_CHA50CFD',
  'hf_OIL',
  'hf_GC',
  'DINIW',
  'fx_susdcnh',
])

export interface CanonicalKlineIdentity {
  /** 唯一资产归属键（资产类型 + 规范化代码），杜绝 SH000001 与 SZ000001/000001 冲突 */
  key: string
  assetType: QuoteAssetType
  /** 发往 /market-quotes/kline 的规范化代码 */
  queryCode: string
  /** 仅当为 A 股个股或场内 ETF 时非空，严格为 6 位裸代码 */
  bareEquityCode: string | null
  market: 'SH' | 'SZ' | 'BJ' | 'GLOBAL' | null
}

function isExchangeIndexCode(prefix: string | undefined, bare6: string): boolean {
  if (prefix === 'SH') return bare6.startsWith('000')
  if (prefix === 'SZ') return bare6.startsWith('399')
  if (prefix === 'BJ') return bare6.startsWith('899')
  return false
}

function inferEquityMarket(bare6: string): 'SH' | 'SZ' | 'BJ' {
  if (bare6.startsWith('5') || bare6.startsWith('6')) return 'SH'
  if (bare6.startsWith('4') || bare6.startsWith('8') || bare6.startsWith('9')) return 'BJ'
  return 'SZ'
}

/**
 * 将任意标的输入规范化为「资产类型 + 代码」唯一身份。
 * - 全球指标保留原大小写键（GLOBAL:usIXIC 等）
 * - A 股指数保留交易所前缀（INDEX:SH000001 等）
 * - A 股个股/ETF 剥离 sh/sz/bj 前缀为 6 位裸代码（STOCK:000001 / ETF:510300），避免 SH000001 与 SZ000001 混淆
 */
export function canonicalKlineIdentity(
  code: string | null | undefined,
  explicitType?: QuoteAssetType,
): CanonicalKlineIdentity | null {
  if (!code) return null
  const trimmed = code.trim()
  if (!trimmed) return null

  if (explicitType === 'GLOBAL' || GLOBAL_SYMBOLS.has(trimmed)) {
    return {
      key: `GLOBAL:${trimmed}`,
      assetType: 'GLOBAL',
      queryCode: trimmed,
      bareEquityCode: null,
      market: 'GLOBAL',
    }
  }

  const upper = trimmed.toUpperCase()
  const prefixed6 = /^(SH|SZ|BJ)(\d{6})$/.exec(upper)
  if (prefixed6) {
    const [, prefix, bare6] = prefixed6
    if (explicitType === 'INDEX' || isExchangeIndexCode(prefix, bare6)) {
      return {
        key: `INDEX:${prefix}${bare6}`,
        assetType: 'INDEX',
        queryCode: `${prefix}${bare6}`,
        bareEquityCode: null,
        market: prefix as 'SH' | 'SZ' | 'BJ',
      }
    }
    const resolvedType: QuoteAssetType =
      explicitType === 'ETF' || explicitType === 'STOCK'
        ? explicitType
        : bare6.startsWith('5') || bare6.startsWith('1')
          ? 'ETF'
          : 'STOCK'
    return {
      key: `${resolvedType}:${bare6}`,
      assetType: resolvedType,
      queryCode: bare6,
      bareEquityCode: /^[01345689]\d{5}$/.test(bare6) ? bare6 : null,
      market: prefix as 'SH' | 'SZ' | 'BJ',
    }
  }

  if (explicitType === 'INDEX' || /^(CSI|H3|93|399|899)/.test(upper)) {
    const market: 'SH' | 'SZ' | 'BJ' | null = upper.startsWith('SZ') || upper.startsWith('399')
      ? 'SZ'
      : upper.startsWith('BJ') || upper.startsWith('899')
        ? 'BJ'
        : upper.startsWith('SH')
          ? 'SH'
          : null
    return {
      key: `INDEX:${upper}`,
      assetType: 'INDEX',
      queryCode: upper,
      bareEquityCode: null,
      market,
    }
  }

  if (/^[01345689]\d{5}$/.test(upper)) {
    const resolvedType: QuoteAssetType =
      explicitType === 'ETF' || explicitType === 'STOCK'
        ? explicitType
        : upper.startsWith('5') || upper.startsWith('1')
          ? 'ETF'
          : 'STOCK'
    return {
      key: `${resolvedType}:${upper}`,
      assetType: resolvedType,
      queryCode: upper,
      bareEquityCode: upper,
      market: inferEquityMarket(upper),
    }
  }

  const fallbackType: QuoteAssetType = explicitType ?? 'STOCK'
  return {
    key: `${fallbackType}:${upper}`,
    assetType: fallbackType,
    queryCode: trimmed,
    bareEquityCode: null,
    market: null,
  }
}

export interface NormalizedSectorLeader {
  bareCode: string
  market: 'SH' | 'SZ' | 'BJ' | null
  assetType: 'STOCK'
}

/**
 * 规范化新浪行业资金流返回的领涨代表股代码（如 sh600036 / sz002104 / bj830799 -> 6 位裸代码 + 市场），
 * 排除指数或非法格式，确保接入 MarketKlineTerminal 后可正常使用重点关注、击球价与持仓成本线。
 */
export function normalizeSectorLeaderSymbol(
  rawSymbol: string | null | undefined,
): NormalizedSectorLeader | null {
  if (!rawSymbol) return null
  const upper = rawSymbol.trim().toUpperCase()
  const match = /^(SH|SZ|BJ)?([01345689]\d{5})$/.exec(upper)
  if (!match) return null
  const [, prefix, bare] = match
  if (isExchangeIndexCode(prefix, bare)) return null
  const market = (prefix as 'SH' | 'SZ' | 'BJ' | undefined) ?? inferEquityMarket(bare)
  return {
    bareCode: bare,
    market,
    assetType: 'STOCK',
  }
}

export type BeijingTradingPhase =
  | 'WEEKEND'
  | 'PRE_OPEN'
  | 'MORNING'
  | 'LUNCH_BREAK'
  | 'AFTERNOON'
  | 'POST_CLOSE'

/** 按北京时间（UTC+8）划分交易阶段，不依赖浏览器本地时区。 */
export function getBeijingTradingPhase(now: Date): BeijingTradingPhase {
  const bj = new Date(now.getTime() + (now.getTimezoneOffset() + 480) * 60_000)
  const dow = bj.getDay()
  if (dow === 0 || dow === 6) return 'WEEKEND'
  const mins = bj.getHours() * 60 + bj.getMinutes()
  if (mins < 9 * 60 + 25) return 'PRE_OPEN'
  if (mins <= 11 * 60 + 32) return 'MORNING'
  if (mins < 12 * 60 + 58) return 'LUNCH_BREAK'
  if (mins <= 15 * 60 + 5) return 'AFTERNOON'
  return 'POST_CLOSE'
}

export function isBeijingContinuousTrading(now: Date): boolean {
  const phase = getBeijingTradingPhase(now)
  return phase === 'MORNING' || phase === 'AFTERNOON'
}

export interface AutoRefreshDecisionInput {
  now: Date
  prevPhase: BeijingTradingPhase | null
  lastFetchAtMs: number
  intervalMs: number
  minVisibilityGapMs: number
  trigger: 'timer' | 'visibility'
  isVisible: boolean
  autoRefresh: boolean
  inFlight: boolean
  rateLimited: boolean
}

export interface AutoRefreshDecision {
  shouldRefresh: boolean
  nextPhase: BeijingTradingPhase
  reason: 'session_opened' | 'lunch_resumed' | 'interval_due' | 'visibility_catchup' | 'skip'
}

/**
 * 市场观察自动刷新决策纯函数：
 * - 盘前/午休打开页面后进入 09:25 早盘或 12:58/13:00 午盘时立即补刷，不再被旧 snapshot.marketStatus 锁死；
 * - 页面从后台切回可见时按最小节流间隔补刷；
 * - 休市、限流或请求在途时不重复发起。
 */
export function evaluateAutoRefreshTick(input: AutoRefreshDecisionInput): AutoRefreshDecision {
  const nextPhase = getBeijingTradingPhase(input.now)
  if (!input.autoRefresh || !input.isVisible || input.inFlight || input.rateLimited) {
    return { shouldRefresh: false, nextPhase, reason: 'skip' }
  }
  const isActive = nextPhase === 'MORNING' || nextPhase === 'AFTERNOON'
  if (!isActive) {
    return { shouldRefresh: false, nextPhase, reason: 'skip' }
  }

  const elapsed = input.now.getTime() - input.lastFetchAtMs
  if (input.prevPhase === 'PRE_OPEN' && nextPhase === 'MORNING' && elapsed >= 15_000) {
    return { shouldRefresh: true, nextPhase, reason: 'session_opened' }
  }
  if (input.prevPhase === 'LUNCH_BREAK' && nextPhase === 'AFTERNOON' && elapsed >= 15_000) {
    return { shouldRefresh: true, nextPhase, reason: 'lunch_resumed' }
  }
  if (input.trigger === 'visibility') {
    if (elapsed >= input.minVisibilityGapMs) {
      return { shouldRefresh: true, nextPhase, reason: 'visibility_catchup' }
    }
    return { shouldRefresh: false, nextPhase, reason: 'skip' }
  }
  if (elapsed >= input.intervalMs) {
    return { shouldRefresh: true, nextPhase, reason: 'interval_due' }
  }
  return { shouldRefresh: false, nextPhase, reason: 'skip' }
}

export interface SnapshotCommitCandidate {
  userId: string
  codesSignature: string
  generatedAt: string
  reqSeq?: number
  taskRunId?: number
  taskStartedAt?: number
}

export interface SnapshotCommitState {
  currentUserId: string
  currentCodesSignature: string
  codesChangedAt: number
  committedReqSeq: number
  committedTaskRunId: number
  committedGeneratedAt: string
  committedCodesSignature: string
}

/**
 * 统一快照提交门禁：收敛手动刷新、自动刷新、后台任务回写与缓存写入四条路径，
 * 严禁旧用户、旧自选集合、旧序号或更旧时间的快照覆写当前状态。
 */
export function shouldCommitPulseSnapshot(
  candidate: SnapshotCommitCandidate,
  state: SnapshotCommitState,
): boolean {
  if (candidate.userId !== state.currentUserId) return false
  if (candidate.codesSignature !== state.currentCodesSignature) return false

  if (candidate.reqSeq !== undefined && candidate.reqSeq < state.committedReqSeq) {
    return false
  }
  if (candidate.taskRunId !== undefined && candidate.taskRunId <= state.committedTaskRunId) {
    return false
  }
  if (candidate.taskStartedAt !== undefined && candidate.taskStartedAt < state.codesChangedAt) {
    return false
  }

  // 同一自选集合下，防止更旧的 generatedAt 覆写较新快照
  if (
    state.committedCodesSignature === candidate.codesSignature &&
    state.committedGeneratedAt &&
    candidate.generatedAt &&
    candidate.generatedAt < state.committedGeneratedAt
  ) {
    return false
  }
  return true
}

export type CloudHoldingsLoadState = 'idle' | 'loading' | 'loaded' | 'error'

export interface PrioritizedRequestCodesInput {
  cloudState: CloudHoldingsLoadState
  cloudHoldingCodes: string[]
  cloudWatchCodes: string[]
  localCustomCodes: string[]
  legacyLocalHoldings: string[]
  legacyBenchmarks: string[]
  /** 来自后端最近快照的非 custom ETF 代码集，避免前端硬编码默认池 */
  knownDefaultPoolCodes?: ReadonlySet<string>
  maxCustomLimit?: number
}

export interface PrioritizedRequestCodesResult {
  /** 发往后端的有序候选列表（不硬编码截断默认池，由后端作为唯一事实源剔除默认池后限 15 只） */
  requestCodes: string[]
  /** 按已知默认池排除后的非默认候选（用于本地精准提示超限） */
  nonDefaultCandidates: string[]
  /** 按已知默认池计算的本地预估超限代码 */
  estimatedOverflowCodes: string[]
}

const ETF_CODE_RE = /^(5|1)\d{5}$/

/**
 * 构造优先级明确的 ETF 研判请求列表：
 * 1) 真实云端持仓永远排最前；其次云端自选；再次页面本地自选；
 * 2) 仅在云端持仓未接入或请求失败时才回退 localStorage 旧组合（云端成功返回空持仓表示已清仓，严禁复活过期本地持仓）；
 * 3) 不在前端硬编码默认 16 只池，优先剔除后端快照中已知默认池后交由后端权威截断。
 */
export function buildPrioritizedRequestCodes(
  input: PrioritizedRequestCodesInput,
): PrioritizedRequestCodesResult {
  const limit = input.maxCustomLimit ?? 15
  const knownDefaults = input.knownDefaultPoolCodes ?? new Set<string>()
  const merged: string[] = []
  const seen = new Set<string>()

  const pushCodes = (list: string[]) => {
    for (const raw of list) {
      const c = (raw ?? '').trim()
      if (!ETF_CODE_RE.test(c) || seen.has(c)) continue
      seen.add(c)
      merged.push(c)
    }
  }

  // 最高优先：真实云端持仓
  pushCodes(input.cloudHoldingCodes)
  // 第二优先：云端自选 ETF
  pushCodes(input.cloudWatchCodes)
  // 第三优先：页面手动添加的本地自选 ETF
  pushCodes(input.localCustomCodes)

  // 仅当云端未启用（idle）或加载失败（error）时才兼容历史 localStorage 组合；
  // 一旦云端明确加载成功（loaded），哪怕 0 持仓（已清仓）也绝不复活本地旧持仓
  if (input.cloudState === 'idle' || input.cloudState === 'error') {
    pushCodes(input.legacyLocalHoldings)
    pushCodes(input.legacyBenchmarks)
  }

  const nonDefaultCandidates = merged.filter(c => !knownDefaults.has(c))
  const estimatedOverflowCodes =
    knownDefaults.size > 0 && nonDefaultCandidates.length > limit
      ? nonDefaultCandidates.slice(limit)
      : []

  // 若已知默认池，先去重默认池再发给后端（最多保留 60 个，让后端仍能感知并回传截断清单）
  const requestCodes = (knownDefaults.size > 0 ? nonDefaultCandidates : merged).slice(0, 60)

  return {
    requestCodes,
    nonDefaultCandidates,
    estimatedOverflowCodes,
  }
}

export interface PersonalWatchRow {
  rawCode: string
  name: string
  assetType: 'STOCK' | 'ETF'
  isHeld: boolean
  isWatched: boolean
  livePrice: number | null
  pctChange: number | null
  shares: number | null
  avgCost: number | null
  marketValue: number | null
  pnl: number | null
  pnlPct: number | null
  todayPnl: number | null
  weightPct: number | null
  targetBuyPrice: number | null
  distanceToTargetPct: number | null
  reachedTarget: boolean
  premiumRatePct: number | null
  note: string | null
  positionKey: string | null
  positionLabel: string | null
  trendKey: string | null
  trendLabel: string | null
  pePercentile: number | null
  riskTags: string[]
  anomalyScore: number
}

/**
 * 合并云端实盘持仓与云端自选观察池（股票 + ETF 统一展示、同代码去重合并），
 * 复用已有 portfolio overview 与 watchlist 字段，零额外外部请求。
 */
export function mergePersonalStocksAndEtfs(
  holdings: HoldingView[],
  watchlist: WatchlistItemView[],
): PersonalWatchRow[] {
  const byCode = new Map<string, PersonalWatchRow>()

  for (const h of holdings) {
    if (!h.rawCode || h.shares <= 0) continue
    const code = h.rawCode.trim()
    const assetType: 'STOCK' | 'ETF' = h.assetType === 'ETF' ? 'ETF' : 'STOCK'
    byCode.set(code, {
      rawCode: code,
      name: h.name || code,
      assetType,
      isHeld: true,
      isWatched: false,
      livePrice: h.livePrice,
      pctChange: h.pctChange,
      shares: h.shares,
      avgCost: h.avgCost,
      marketValue: h.marketValue,
      pnl: h.pnl,
      pnlPct: h.pnlPct,
      todayPnl: h.todayPnl,
      weightPct: h.weightPct,
      targetBuyPrice: null,
      distanceToTargetPct: null,
      reachedTarget: false,
      premiumRatePct: h.premiumRatePct,
      note: h.note,
      positionKey: h.diagnosis?.positionKey ?? null,
      positionLabel: h.diagnosis?.positionLabel ?? null,
      trendKey: h.diagnosis?.trendKey ?? null,
      trendLabel: h.diagnosis?.trendLabel ?? null,
      pePercentile: h.diagnosis?.pePercentile ?? null,
      riskTags: h.diagnosis?.riskTags ?? [],
      anomalyScore: 0,
    })
  }

  for (const w of watchlist) {
    if (!w.rawCode) continue
    const code = w.rawCode.trim()
    const existing = byCode.get(code)
    if (existing) {
      existing.isWatched = true
      existing.targetBuyPrice = w.targetBuyPrice
      existing.distanceToTargetPct = w.distanceToTargetPct
      existing.reachedTarget = w.reachedTarget
      if (existing.livePrice == null && w.livePrice != null) existing.livePrice = w.livePrice
      if (existing.pctChange == null && w.pctChange != null) existing.pctChange = w.pctChange
      if (existing.premiumRatePct == null && w.premiumRatePct != null) {
        existing.premiumRatePct = w.premiumRatePct
      }
      if (!existing.note && w.note) existing.note = w.note
    } else {
      const assetType: 'STOCK' | 'ETF' = w.assetType === 'ETF' ? 'ETF' : 'STOCK'
      byCode.set(code, {
        rawCode: code,
        name: w.name || code,
        assetType,
        isHeld: false,
        isWatched: true,
        livePrice: w.livePrice,
        pctChange: w.pctChange,
        shares: null,
        avgCost: null,
        marketValue: null,
        pnl: null,
        pnlPct: null,
        todayPnl: null,
        weightPct: null,
        targetBuyPrice: w.targetBuyPrice,
        distanceToTargetPct: w.distanceToTargetPct,
        reachedTarget: w.reachedTarget,
        premiumRatePct: w.premiumRatePct,
        note: w.note,
        positionKey: null,
        positionLabel: null,
        trendKey: null,
        trendLabel: null,
        pePercentile: null,
        riskTags: [],
        anomalyScore: 0,
      })
    }
  }

  const rows = Array.from(byCode.values())
  for (const r of rows) {
    let score = 0
    if (r.reachedTarget) score += 100
    else if (r.distanceToTargetPct != null && r.distanceToTargetPct <= 3 && r.distanceToTargetPct >= 0) {
      score += 55
    }
    if (r.pctChange != null) score += Math.min(40, Math.abs(r.pctChange) * 8)
    if (r.premiumRatePct != null && r.premiumRatePct >= 2.5) score += 30
    if (r.riskTags.length > 0) score += 20
    if (r.livePrice == null) score += 12
    if (r.isHeld) score += 8
    r.anomalyScore = Number(score.toFixed(2))
  }

  return rows
}
