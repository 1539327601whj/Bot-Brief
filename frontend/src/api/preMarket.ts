import api from '../utils/api'
import type { GlobalBenchmarkCard, PulseSignal } from './marketPulse'
import type { ImpactTarget } from './newsRadar'
import type { PreMarketUsOvernightExcerpt } from './usOvernight'

export type PreMarketHorizon = 'RESONANCE' | 'SHORT_TERM' | 'LONG_TERM' | 'AVOID' | 'WATCH'
export type AuctionVerdictCode = 'RATIONAL' | 'GAP_WARN' | 'OVERHEATED' | 'GAP_DOWN'

export interface OvernightWindow {
  prevTradingDate: string
  windowStart: string
  windowEnd: string
  label: string
}

export interface YesterdayFlowContext {
  tradeDate: string | null
  totalAmountYi: number | null
  amountPct1Y: number | null
  southboundNetYiHkd: number | null
  marginNetBuyYi: number | null
  summaryNote: string | null
}

export interface CalendarAlertItem {
  id: string
  eventTime: string
  countdownLabel: string
  country: string
  title: string
  importance: number
  forecast: string | null
  affectedCodes: string[]
  affectedNames: string[]
}

export interface SectorResonanceAlert {
  code: string
  name: string
  groupLabel: string
  distinctDays: number
  eventCount: number
  hasPolicy: boolean
  hasIndustry: boolean
  hasFlowSupport: boolean
  prevPctChange: number | null
  netFlow1dYi: number | null
  summary: string
  recentTitles: string[]
}

export interface ContrarianFlowAlert {
  code: string
  name: string
  groupLabel: string
  prevPctChange: number | null
  netFlow1dYi: number | null
  netFlow5dYi: number | null
  flowTag: string
  note: string
}

export interface OvernightSnapshot {
  window: OvernightWindow
  globalBenchmarks: GlobalBenchmarkCard[]
  yesterdayFlow: YesterdayFlowContext | null
  todayCalendars: CalendarAlertItem[]
  sectorResonances?: SectorResonanceAlert[]
  contrarianFlows?: ContrarianFlowAlert[]
  usOvernight?: PreMarketUsOvernightExcerpt | null
}

export interface OvernightEventItem {
  fingerprint: string
  title: string
  source: string
  corroboratedSources: string[]
  publishedAt: string
  tier: 'L1' | 'L2' | 'L3'
  tierLabel: string
  importanceScore: number
  polarity: 'BULLISH' | 'BEARISH' | 'MIXED' | 'NEUTRAL'
  polarityLabel: string
  aiRefined: boolean
  aiNote: string | null
  url: string | null
  impacts: ImpactTarget[]
}

export interface AuctionCheckView {
  checkedAt: string
  openPrice: number | null
  gapPct: number | null
  premiumRatePct: number | null
  verdictCode: AuctionVerdictCode
  verdictLabel: string
  advice: string
}

export interface PreMarketEtfDecision {
  code: string
  name: string
  groupKey: string
  groupLabel: string
  qdii: boolean
  longTermEligible: boolean
  heldByUser: boolean
  watchedByUser: boolean
  signal: PulseSignal
  signalLabel: string
  horizon: PreMarketHorizon
  horizonLabel: string
  entryAction: string
  entryDetail: string
  shortTermNote: string
  longTermNote: string
  prevClose: number | null
  prevPctChange: number | null
  premiumRatePct: number | null
  premiumLevel: 'DANGER' | 'WARN' | 'DISCOUNT' | 'NORMAL'
  peTtm: number | null
  pePercentile: number | null
  pricePercentile1Y: number | null
  trendKey: 'UP' | 'SIDEWAYS' | 'DOWN' | 'UNKNOWN'
  cagr3Y: number | null
  netFlow1dYi: number | null
  netFlow5dYi: number | null
  score: number
  catalysts: string[]
  matchedEventTitles: string[]
  auctionCheck: AuctionCheckView | null
}

export interface PickTrackItem {
  tradeDate: string
  etfCode: string
  etfName: string
  horizon: PreMarketHorizon
  horizonLabel: string
  actionStance: string
  auctionGapPct: number | null
  auctionVerdict: string | null
  t0CloseReturnPct: number | null
  t0IntradayReturnPct: number | null
  t3ReturnPct: number | null
  t5ReturnPct: number | null
}

export interface TrackBucketSummary {
  horizon: PreMarketHorizon
  label: string
  sampleCount: number
  settledT0Count: number
  t0WinRatePct: number | null
  t0MedianPct: number | null
  settledT3Count: number
  t3WinRatePct: number | null
  t3MedianPct: number | null
  settledT5Count: number
  t5MedianPct: number | null
}

export interface PreMarketTrackStats {
  lookbackDays: number
  totalTracked: number
  buckets: TrackBucketSummary[]
  recentTracks: PickTrackItem[]
  summaryNote: string
}

export interface PreMarketHistorySlot {
  tradeDate: string
  aiGenerated: boolean
  auctionChecked: boolean
  pushed: boolean
  generatedAt: string | null
  resonanceCount: number
  shortCount: number
  longCount: number
  avoidCount: number
}

export interface PreMarketBriefingView {
  tradeDate: string
  available: boolean
  marketSummary: string | null
  overnight: OvernightSnapshot
  resonanceCount: number
  shortTermCount: number
  longTermCount: number
  avoidCount: number
  bullishCount: number
  headlineEvents: OvernightEventItem[]
  etfDecisions: PreMarketEtfDecision[]
  summaryMarkdown: string | null
  aiGenerated: boolean
  auctionChecked: boolean
  auctionCheckedAt: string | null
  pushed: boolean
  generatedAt: string | null
  recentHistory: PreMarketHistorySlot[]
  trackStats: PreMarketTrackStats | null
  disclaimer: string
}

export interface AuctionCheckResponse {
  tradeDate: string
  checkedAt: string
  checkedCount: number
  overheatedCount: number
  warnCount: number
  rationalCount: number
  checkedEtfs: PreMarketEtfDecision[]
  summary: string
}

export interface PreMarketPushResponse {
  sentChannels: number
  failedChannels: number
  title: string
  summary: string
  markdown: string
}

export async function fetchPreMarketBriefing(date?: string) {
  const params = date ? { date } : undefined
  const res = await api.get<{ code: number; message?: string; data?: PreMarketBriefingView }>(
    '/pre-market/latest',
    { params },
  )
  return res.data
}

export async function generatePreMarketBriefing(date?: string) {
  const params = date ? { date } : undefined
  const res = await api.post<{ code: number; message?: string; data?: PreMarketBriefingView }>(
    '/pre-market/generate',
    null,
    { params, timeout: 65_000 },
  )
  return res.data
}

export async function runPreMarketAuctionCheck(date?: string) {
  const params = date ? { date } : undefined
  const res = await api.post<{ code: number; message?: string; data?: AuctionCheckResponse }>(
    '/pre-market/auction-check',
    null,
    { params },
  )
  return res.data
}

export async function pushPreMarketBriefing(date?: string) {
  const params = date ? { date } : undefined
  const res = await api.post<{ code: number; message?: string; data?: PreMarketPushResponse }>(
    '/pre-market/push',
    null,
    { params },
  )
  return res.data
}
