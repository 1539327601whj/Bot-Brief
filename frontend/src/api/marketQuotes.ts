import api from '../utils/api'
import type { GlobalBenchmarkKlineView } from './marketPulse'

export type QuoteAssetType = 'INDEX' | 'ETF' | 'STOCK' | 'GLOBAL'

export interface QuoteListItem {
  code: string
  name: string
  assetType: QuoteAssetType
  groupTag: string
  market: string
  price: number | null
  pctChange: number | null
  amountYi: number | null
  marketCapYi?: number | null
  premiumRatePct: number | null
  quoteTime: string
  priceScale: number
}

export interface MarketQuotesBoardView {
  updatedAt: string
  indices: QuoteListItem[]
  etfs: QuoteListItem[]
  stocks: QuoteListItem[]
  global: QuoteListItem[]
}

export interface QuoteSearchHit {
  code: string
  name: string
  assetType: QuoteAssetType
  tag: string
  market: string
}

export interface SectorEtfHighlight {
  code: string
  name: string
  pctChange: number
}

export interface SectorEtfItem {
  code: string
  name: string
  sectorName: string
  trackName: string
  representative: boolean
  growthMainline: boolean
  price: number | null
  pctChange: number | null
  amountYi: number | null
  marketCapYi: number | null
  netFlowYi: number | null
  priceScale: number
}

export interface SectorRow {
  sectorKey: string
  sectorName: string
  growthMainline: boolean
  trackCount: number
  catalogTrackCount: number
  etfCount: number
  catalogEtfCount: number
  avgPctChange: number | null
  upCount: number
  flatCount: number
  downCount: number
  leaderEtf: SectorEtfHighlight | null
  laggardEtf: SectorEtfHighlight | null
  totalAmountYi: number | null
  totalMarketCapYi: number | null
  totalNetFlowYi: number | null
  netFlowCoveredCount: number
  items: SectorEtfItem[]
}

export interface SectorSnapshotView {
  tradeDate: string
  intradayLive: boolean
  amountEstimated: boolean
  sectorCount: number
  trackCount: number
  totalTrackCount: number
  etfCount: number
  totalEtfCount: number
  earliestDate: string | null
  latestDate: string | null
  prevTradeDate: string | null
  nextTradeDate: string | null
  availableDates: string[]
  netFlowNote: string
  updatedAt: string
  sectors: SectorRow[]
}

export interface SectorRotationCell {
  tradeDate: string
  avgPctChange: number | null
  upCount: number
  flatCount: number
  downCount: number
  trackCount: number
  intradayLive: boolean
}

export interface SectorRotationRow {
  sectorKey: string
  sectorName: string
  growthMainline: boolean
  catalogTrackCount: number
  catalogEtfCount: number
  cells: SectorRotationCell[]
  cumulativePct: number | null
  winDays: number
  lossDays: number
  flatDays: number
  latestPct: number | null
}

export interface SectorRotationView {
  days: number
  actualDays: number
  endDate: string
  earliestDate: string | null
  latestDate: string | null
  intradayIncluded: boolean
  availableDates: string[]
  dates: string[]
  rows: SectorRotationRow[]
  selectedDaySnapshot: SectorSnapshotView
}

interface ApiEnvelope<T> {
  code: number
  message?: string
  data?: T
}

export async function fetchMarketQuotesBoard(): Promise<MarketQuotesBoardView> {
  const res = await api.get<ApiEnvelope<MarketQuotesBoardView>>('/market-quotes/board')
  const body = res.data
  if (!body || body.code !== 200 || !body.data) {
    throw new Error(body?.message || '加载市场行情失败')
  }
  return body.data
}

export async function fetchMarketQuotesSectorSnapshot(date?: string): Promise<SectorSnapshotView> {
  const params = date && date.trim() ? { date: date.trim() } : undefined
  const res = await api.get<ApiEnvelope<SectorSnapshotView>>('/market-quotes/sectors/snapshot', {
    params,
  })
  const body = res.data
  if (!body || body.code !== 200 || !body.data) {
    throw new Error(body?.message || '加载板块分类行情失败')
  }
  return body.data
}

export async function fetchMarketQuotesSectorRotation(
  days = 20,
  endDate?: string,
): Promise<SectorRotationView> {
  const params: Record<string, string | number> = { days }
  if (endDate && endDate.trim()) {
    params.endDate = endDate.trim()
  }
  const res = await api.get<ApiEnvelope<SectorRotationView>>('/market-quotes/sectors/rotation', {
    params,
  })
  const body = res.data
  if (!body || body.code !== 200 || !body.data) {
    throw new Error(body?.message || '加载板块轮动数据失败')
  }
  return body.data
}

export async function searchMarketQuotes(q: string, limit = 12): Promise<QuoteSearchHit[]> {
  const res = await api.get<ApiEnvelope<QuoteSearchHit[]>>('/market-quotes/search', {
    params: { q, limit },
  })
  const body = res.data
  return body?.code === 200 && Array.isArray(body.data) ? body.data : []
}

export async function fetchUniversalKline(
  code: string,
  range: '3m' | '1y' | '3y' | '5y' | 'all' = 'all',
): Promise<ApiEnvelope<GlobalBenchmarkKlineView>> {
  const res = await api.get<ApiEnvelope<GlobalBenchmarkKlineView>>('/market-quotes/kline', {
    params: { code, range },
    timeout: 45000,
  })
  return res.data
}
