import api from '../utils/api'

export interface MarketFlowPoint {
  tradeDate: string
  shAmount: number | null
  szAmount: number | null
  bjAmount: number | null
  totalAmount: number | null
  totalAmountMa20: number | null
  totalVolume: number | null
  shClose: number | null
  shPctChange: number | null
  szClose: number | null
  szPctChange: number | null
  upCount: number | null
  downCount: number | null
  flatCount: number | null
  upRatioPct: number | null
  mainNetInflow: number | null
  marginBalance: number | null
  marginFinanceBalance: number | null
  marginBuyAmount: number | null
  marginBuyRatioPct: number | null
  marginNetBuy: number | null
  southboundNetInflow: number | null
  southboundShNet: number | null
  southboundSzNet: number | null
  southboundDealAmount: number | null
  hs300Close: number | null
  csi1000Close: number | null
  styleRatio: number | null
  broadEtfNetFlow: number | null
  top5IndustrySharePct: number | null
}

export interface RegimeSignalItem {
  dimension: string
  label: string
  valueText: string
  tone: 'hot' | 'warm' | 'cold' | 'neutral' | string
}

export interface MarketOverview {
  earliestTurnoverDate: string | null
  latestTurnoverDate: string | null
  latestTotalAmount: number | null
  prevTotalAmount: number | null
  amountDelta: number | null
  amountDeltaPct: number | null
  totalAmountMa20: number | null
  vsMa20Ratio: number | null
  turnoverPercentile1Y: number | null
  turnoverPercentileAll: number | null
  turnoverHistoryDays: number
  temperatureCode: string
  temperatureLabel: string
  latestTotalVolume: number | null
  latestBjAmount: number | null
  upCount: number | null
  downCount: number | null
  flatCount: number | null
  latestUpRatioPct: number | null
  mainNetInflow: number | null
  latestMarginDate: string | null
  latestMarginBalance: number | null
  latestMarginFinanceBalance: number | null
  latestMarginBuyRatioPct: number | null
  latestMarginNetBuy: number | null
  marginNetBuy5D: number | null
  marginNetBuy20D: number | null
  latestSouthboundDate: string | null
  latestSouthboundNet: number | null
  southboundNet5D: number | null
  southboundNet20D: number | null
  broadEtfNetFlow5D: number | null
  regimeSignals: RegimeSignalItem[]
  series: MarketFlowPoint[]
}

export type EtfFundBucket = 'SECTOR_THEME' | 'BROAD_SUPPORT' | 'SAFE_HAVEN'

export interface EtfFlowItem {
  etfCode: string
  etfName: string | null
  exchange: string
  category: string
  categoryLabel: string
  indexName: string | null
  inCorePool: boolean
  tradeDate: string
  totalUnits: number
  unitsDelta1D: number | null
  refPrice: number | null
  estNetFlow1D: number | null
  estNetFlow5D: number | null
  estNetFlow20D: number | null
  streakDays: number
  turnoverAmount: number | null
  historyDays: number
  source: string
  bucket?: EtfFundBucket | string
  bucketLabel?: string
  coreSupportBroad?: boolean
  next1dPctChange?: number | null
  next5dPctChange?: number | null
}

export interface EtfBucketSummary {
  bucket: EtfFundBucket | string
  bucketLabel: string
  etfCount: number
  estNetFlow1D: number | null
  estNetFlow5D: number | null
  estNetFlow20D: number | null
  totalTurnover1D: number | null
}

export interface EtfDailyRankingView {
  tradeDate: string | null
  latestAvailableDate: string | null
  bucket: string
  window: string
  trackedCount: number
  validFlowCount: number
  availableDates: string[]
  bucketSummaries: EtfBucketSummary[]
  topInflows: EtfFlowItem[]
  topOutflows: EtfFlowItem[]
}

export interface RelayTrendView {
  code: string
  label: string
  tone: 'organic' | 'resonance' | 'support' | 'exit' | 'calm' | string
  summary: string
}

export interface VolumeQualityDay {
  tradeDate: string
  totalAmount: number | null
  amountDelta: number | null
  vsMa20Ratio: number | null
  shPctChange: number | null
  upRatioPct: number | null
  hs300PctChange: number | null
  csi1000PctChange: number | null
  styleSpreadPct: number | null
  coreBroadTurnover: number | null
  coreBroadTurnoverSharePct: number | null
  coreBroadVsMa20: number | null
  coreBroadAvgPremiumPct: number | null
  broadEtfNetFlow: number | null
  sectorEtfNetFlow: number | null
  safeHavenEtfNetFlow: number | null
  marginNetBuy: number | null
  organicNetFlow: number | null
  t0Code: string
  t0Label: string
  t0Tone: string
  t0Summary: string
  t1Code: string | null
  t1Label: string | null
  t1Tone: string | null
  t1Summary: string | null
  effectiveCode: string
  effectiveLabel: string
  effectiveTone: string
  effectiveSummary: string
  verifiedByT1: boolean
}

export interface VolumeQualityOverview {
  latest: VolumeQualityDay | null
  latestVerified: VolumeQualityDay | null
  relay: RelayTrendView | null
  broadEtfNetFlow5D: number | null
  sectorEtfNetFlow5D: number | null
  safeHavenEtfNetFlow5D: number | null
  marginNetBuy5D: number | null
  organicNetFlow5D: number | null
  broadEtfNetFlow20D: number | null
  sectorEtfNetFlow20D: number | null
  safeHavenEtfNetFlow20D: number | null
  marginNetBuy20D: number | null
  organicNetFlow20D: number | null
  recentDays: VolumeQualityDay[]
  series: VolumeQualityDay[]
}

export interface EtfCategoryFlowSummary {
  category: string
  categoryLabel: string
  etfCount: number
  estNetFlow1D: number | null
  estNetFlow5D: number | null
  estNetFlow20D: number | null
  totalTurnover1D: number | null
}

export interface EtfFlowOverview {
  latestTradeDate: string | null
  sseLatestDate: string | null
  szseLatestDate: string | null
  trackedCount: number
  validFlowCount1D: number
  totalEstNetFlow1D: number | null
  totalEstNetFlow5D: number | null
  categorySummaries: EtfCategoryFlowSummary[]
  topInflows: EtfFlowItem[]
  topOutflows: EtfFlowItem[]
  items: EtfFlowItem[]
}

export interface EtfFlowHistoryPoint {
  tradeDate: string
  totalUnits: number
  unitsDelta: number | null
  refPrice: number | null
  estNetFlow: number | null
  turnoverAmount: number | null
  source: string
}

export interface EtfFlowHistoryView {
  etfCode: string
  etfName: string | null
  exchange: string
  points: EtfFlowHistoryPoint[]
}

export interface SectorCrowdingItem {
  scope: string
  sectorName: string
  tradeDate: string
  constituentCount: number
  totalAmount: number
  amountSharePct: number
  shareMa20Pct: number | null
  shareDeltaVsMa20: number | null
  sharePercentile: number | null
  historyDays: number
  crowdingCode: string
  crowdingLabel: string
  avgTurnoverRate: number | null
  avgPctChange: number | null
  upCount: number | null
  downCount: number | null
}

export interface SectorCrowdingOverview {
  scope: string
  scopeLabel: string
  latestTradeDate: string | null
  historyDays: number
  topCrowded: SectorCrowdingItem[]
  topCold: SectorCrowdingItem[]
  items: SectorCrowdingItem[]
}

export interface SectorTrendPoint {
  tradeDate: string
  totalAmount: number
  amountSharePct: number
  avgPctChange: number | null
  constituentCount: number
}

export interface SectorTrendView {
  scope: string
  sectorName: string
  points: SectorTrendPoint[]
}

export interface LedgerStatus {
  generatedAt: string
  marketDaysCount: number
  etfFlowDaysCount: number
  industrySectorDaysCount: number
  etfCategoryDaysCount: number
  hasAnyData: boolean
  notes: string[]
}

export interface LedgerDashboard {
  market: MarketOverview
  etfFlows: EtfFlowOverview
  industryCrowding: SectorCrowdingOverview
  etfCategoryCrowding: SectorCrowdingOverview
  status: LedgerStatus
  disclaimer: string
  volumeQuality?: VolumeQualityOverview | null
}

export interface SyncReport {
  runAt: string
  backfill: boolean
  turnoverDaysWritten: number
  breadthUpdated: boolean
  marginDaysWritten: number
  southboundDaysWritten: number
  sseEtfRowsWritten: number
  szseEtfRowsWritten: number
  etfFlowRecomputed: number
  industrySectorRowsWritten: number
  etfCategorySectorRowsWritten: number
  notes: string[]
}

export async function fetchMarketFlowDashboard(days = 120): Promise<LedgerDashboard> {
  const res = await api.get<{ code: number; message: string; data: LedgerDashboard }>('/market-flow/dashboard', {
    params: { days },
  })
  if (res.data.code !== 200 || !res.data.data) {
    throw new Error(res.data.message || '读取成交与资金流账本失败')
  }
  return res.data.data
}

export async function fetchMarketFlowOverview(days = 120): Promise<MarketOverview> {
  const res = await api.get<{ code: number; message: string; data: MarketOverview }>('/market-flow/market', {
    params: { days },
  })
  if (res.data.code !== 200 || !res.data.data) {
    throw new Error(res.data.message || '读取成交量区间数据失败')
  }
  return res.data.data
}

export async function fetchVolumeQuality(days = 120): Promise<VolumeQualityOverview> {
  const res = await api.get<{ code: number; message: string; data: VolumeQualityOverview }>(
    '/market-flow/volume-quality',
    { params: { days } },
  )
  if (res.data.code !== 200 || !res.data.data) {
    throw new Error(res.data.message || '读取量能成色历史失败')
  }
  return res.data.data
}

export async function fetchEtfDailyRanking(params: {
  date?: string
  bucket?: string
  window?: string
  limit?: number
}): Promise<EtfDailyRankingView> {
  const res = await api.get<{ code: number; message: string; data: EtfDailyRankingView }>(
    '/market-flow/etf/ranking',
    {
      params: {
        ...(params.date ? { date: params.date } : {}),
        bucket: params.bucket || 'SECTOR_THEME',
        window: params.window || '1d',
        limit: params.limit ?? 20,
      },
    },
  )
  if (res.data.code !== 200 || !res.data.data) {
    throw new Error(res.data.message || '读取历史 ETF 净流入排行榜失败')
  }
  return res.data.data
}

export async function fetchEtfFlowHistory(code: string, days = 90): Promise<EtfFlowHistoryView> {
  const res = await api.get<{ code: number; message: string; data: EtfFlowHistoryView }>(
    `/market-flow/etf/${encodeURIComponent(code)}/history`,
    { params: { days } },
  )
  if (res.data.code !== 200 || !res.data.data) {
    throw new Error(res.data.message || '读取 ETF 净申赎历史失败')
  }
  return res.data.data
}

export async function fetchSectorCrowdingTrend(
  scope: string,
  sector: string,
  days = 120,
): Promise<SectorTrendView> {
  const res = await api.get<{ code: number; message: string; data: SectorTrendView }>('/market-flow/sector/trend', {
    params: { scope, sector, days },
  })
  if (res.data.code !== 200 || !res.data.data) {
    throw new Error(res.data.message || '读取行业成交占比走势失败')
  }
  return res.data.data
}

export async function syncMarketFlow(backfill = false): Promise<SyncReport> {
  const res = await api.post<{ code: number; message: string; data: SyncReport }>('/market-flow/sync', null, {
    params: { backfill },
    timeout: backfill ? 240000 : 120000,
  })
  if (res.data.code !== 200 || !res.data.data) {
    throw new Error(res.data.message || '同步成交与资金流账本失败')
  }
  return res.data.data
}
