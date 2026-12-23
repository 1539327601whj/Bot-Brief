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
