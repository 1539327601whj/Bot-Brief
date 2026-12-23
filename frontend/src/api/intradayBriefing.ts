import api from '../utils/api'
import type { GlobalBenchmarkCard, IndexCard, TurnoverView } from './marketPulse'
import type { OvernightEventItem } from './preMarket'

export type IntradayStance = 'CATALYST_UP' | 'LOW_ABSORB' | 'OVERHEAT_WARN' | 'DEFENSIVE' | 'NEUTRAL'

export interface IntradayWindow {
  tradeDate: string
  windowStart: string
  windowEnd: string
  sessionPhase: 'PRE_OPEN' | 'MORNING' | 'MIDDAY' | 'AFTERNOON' | 'CLOSED'
  sessionPhaseLabel: string
  label: string
}

export interface PreMarketVerifyItem {
  code: string
  name: string
  preMarketHorizon: string
  preMarketHorizonLabel: string
  intradayPct: number | null
  premiumRatePct: number | null
  verifyStatus: 'REALIZED' | 'OVERHEATED' | 'DIVERGED' | 'AVOID_HIT' | 'FLAT'
  verifyLabel: string
}

export interface IntradayMarketSnapshot {
  window: IntradayWindow
  indices: IndexCard[]
  turnover: TurnoverView | null
  globalBenchmarks: GlobalBenchmarkCard[]
  preMarketVerify: PreMarketVerifyItem[]
}

export interface IntradayEtfItem {
  code: string
  name: string
  groupKey: string
  groupLabel: string
  qdii: boolean
  heldByUser: boolean
  watchedByUser: boolean
  stance: IntradayStance
  stanceLabel: string
  actionHint: string
  livePrice: number | null
  pctChange: number | null
  amountYi: number | null
  premiumRatePct: number | null
  premiumLevel: string
  pePercentile: number | null
  pricePercentile1Y: number | null
  trendKey: string
  preMarketHorizon: string | null
  preMarketHorizonLabel: string | null
  score: number
  reasons: string[]
  matchedEventTitles: string[]
}

export interface IntradayHistorySlot {
  tradeDate: string
  sessionPhase: string
  aiGenerated: boolean
  aiCheckpoint: string | null
  pushed: boolean
  newsCount: number
  catalystUpCount: number
  overheatWarnCount: number
  defensiveCount: number
  generatedAt: string
}

export interface IntradayBriefingView {
  tradeDate: string
  available: boolean
  liveComputed: boolean
  marketSummary: string | null
  snapshot: IntradayMarketSnapshot | null
  catalystUpCount: number
  lowAbsorbCount: number
  overheatWarnCount: number
  defensiveCount: number
  newNewsCount: number
  headlineEvents: OvernightEventItem[]
  etfItems: IntradayEtfItem[]
  summaryMarkdown: string | null
  aiGenerated: boolean
  aiCheckpoint: string | null
  pushed: boolean
  lastPushedAt: string | null
  generatedAt: string | null
  recentHistory: IntradayHistorySlot[]
  disclaimer: string
}

export interface IntradayPushResponse {
  tradeDate: string
  sentChannels: number
  failedChannels: number
  markdownPreview: string
}

interface ApiEnvelope<T> {
  code: number
  message?: string
  data?: T
}

export async function fetchIntradayBriefing(date?: string): Promise<ApiEnvelope<IntradayBriefingView>> {
  const res = await api.get<ApiEnvelope<IntradayBriefingView>>('/intraday-briefing/latest', {
    params: date ? { date } : undefined,
    timeout: 30_000,
  })
  return res.data
}

export async function generateIntradayBriefing(date?: string): Promise<ApiEnvelope<IntradayBriefingView>> {
  const res = await api.post<ApiEnvelope<IntradayBriefingView>>('/intraday-briefing/generate', null, {
    params: date ? { date } : undefined,
    timeout: 90_000,
  })
  return res.data
}

export async function pushIntradayBriefing(date?: string): Promise<ApiEnvelope<IntradayPushResponse>> {
  const res = await api.post<ApiEnvelope<IntradayPushResponse>>('/intraday-briefing/push', null, {
    params: date ? { date } : undefined,
    timeout: 30_000,
  })
  return res.data
}
