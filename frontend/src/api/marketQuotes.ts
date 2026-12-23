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
  message: string
  data: T
}

export async function fetchMarketQuotesBoard(): Promise<MarketQuotesBoardView> {
  const res = (await api.get('/market-quotes/board')) as unknown as ApiEnvelope<MarketQuotesBoardView>
  if (res.code !== 200 || !res.data) {
    throw new Error(res.message || '加载市场行情失败')
  }
  return res.data
}

export async function searchMarketQuotes(q: string, limit = 12): Promise<QuoteSearchHit[]> {
  const res = (await api.get('/market-quotes/search', {
    params: { q, limit },
  })) as unknown as ApiEnvelope<QuoteSearchHit[]>
  return res.code === 200 && Array.isArray(res.data) ? res.data : []
}

export async function fetchUniversalKline(
  code: string,
  range: '3m' | '1y' | '3y' | '5y' | 'all' = 'all',
): Promise<ApiEnvelope<GlobalBenchmarkKlineView>> {
  return api.get('/market-quotes/kline', {
    params: { code, range },
    timeout: 45000,
  }) as unknown as Promise<ApiEnvelope<GlobalBenchmarkKlineView>>
}
