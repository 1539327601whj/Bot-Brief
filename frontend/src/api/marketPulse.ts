import api from '../utils/api'
import type { AssetGroup } from '../pages/codeLookup/portfolio'

export type PulseSignal = 'BULLISH' | 'BEARISH' | 'WAIT'
export type NewsTier = 'L1' | 'L2' | 'L3'

export interface IndexCard {
  symbol: string
  code: string
  name: string
  price: number | null
  changeAmount: number | null
  pctChange: number | null
  amountYi: number | null
  quoteTime: string | null
}

export interface GlobalBenchmarkCard {
  symbol: string
  name: string
  regionTag: string
  price: number | null
  pctChange: number | null
  quoteTime: string | null
  quoteTimeBeijing?: string | null
  marketTradeDate?: string | null
  timeSourceNote?: string | null
}

export interface BreadthView {
  upCount: number | null
  downCount: number | null
  flatCount: number | null
  upRatioPct: number | null
  downRatioPct: number | null
  note: string | null
}

export interface TurnoverView {
  totalAmountYi: number | null
  bjAmountYi?: number | null
  prevAmountYi: number | null
  changeVsPrevYi: number | null
  changeDirection: 'EXPAND' | 'SHRINK' | 'FLAT' | 'UNKNOWN'
  changeLabel: string | null
  intradayEstimated: boolean
  estimatedFullDayYi?: number | null
  vsMa20Ratio?: number | null
  percentile1Y?: number | null
  temperatureCode?: string | null
  temperatureLabel?: string | null
  historicalFallback?: boolean
  referenceAmountYi?: number | null
  referenceDate?: string | null
  referenceNote?: string | null
}

export interface StyleCompareView {
  largeLabel: string
  largePctChange: number | null
  smallLabel: string
  smallPctChange: number | null
  verdictLabel: string
}

export interface PulseNewsItem {
  id: string
  title: string
  content: string
  publishedAt: string
  source: string
  url: string | null
  tags: string[]
  polarity: 'BULLISH' | 'BEARISH' | 'NEUTRAL'
  polarityLabel: string
  tier: NewsTier
  tierLabel: string
  important: boolean
  impactNote: string
}

export type NetInflowStatus = 'LIVE' | 'FALLBACK_HISTORY' | 'ALL_ZERO_INIT' | 'UNAVAILABLE'

export interface VolumeQualityMiniDay {
  tradeDate: string
  label: string
  tone: string
  verifiedByT1: boolean
  broadEtfNetYi: number | null
  organicNetYi: number | null
  totalAmountYi: number | null
  upRatioPct: number | null
}

export interface VolumeQualityBannerView {
  tradeDate: string | null
  t0Code: string | null
  t0Label: string | null
  t0Tone: string | null
  t0Summary: string | null
  coreBroadTurnoverYi: number | null
  coreBroadTurnoverSharePct: number | null
  coreBroadVsMa20: number | null
  coreBroadAvgPremiumPct: number | null
  styleSpreadPct: number | null
  lastVerifiedDate: string | null
  t1Code: string | null
  t1Label: string | null
  t1Tone: string | null
  t1Summary: string | null
  lastBroadEtfNetYi: number | null
  lastSectorEtfNetYi: number | null
  lastMarginNetYi: number | null
  lastOrganicNetYi: number | null
  relayCode: string | null
  relayLabel: string | null
  relayTone: string | null
  relaySummary: string | null
  broad5dYi: number | null
  sector5dYi: number | null
  margin5dYi: number | null
  organic5dYi: number | null
  recentDays: VolumeQualityMiniDay[]
}

export interface MarketOverview {
  indices: IndexCard[]
  globalBenchmarks: GlobalBenchmarkCard[]
  breadth: BreadthView
  turnover: TurnoverView
  netInflowYi: number | null
  netInflowDate?: string | null
  netInflowCapturedAt?: string | null
  netInflowStatus?: NetInflowStatus | string | null
  netInflowNote?: string | null
  netInflowReferenceYi?: number | null
  volumeQuality?: VolumeQualityBannerView | null
  styleCompare: StyleCompareView
  marketHeadline: string
  spotlightNews: PulseNewsItem[]
}

export interface SignalSummary {
  totalCount: number
  bullishCount: number
  bearishCount: number
  waitCount: number
}

export type QuadrantMetricBasis = 'PE_PERCENTILE' | 'PRICE_1Y' | 'NONE'

export interface ValuationQuadrantView {
  quadrantCode: 'LOW_BULLISH' | 'LOW_ACCUMULATE' | 'HIGH_HARVEST' | 'HIGH_DEFEND' | 'MID_OBSERVE' | 'UNAVAILABLE'
  quadrantLabel: string
  valuationZone: 'LOW' | 'MID' | 'HIGH' | 'UNKNOWN'
  peTtm: number | null
  pePercentile: number | null
  valuationSource: string | null
  pricePercentile1Y: number | null
  actionHint: string
  metricBasis?: QuadrantMetricBasis
  priceZone?: 'LOW' | 'MID' | 'HIGH' | 'UNKNOWN'
}

export interface PremiumRiskView {
  iopv: number | null
  premiumRatePct: number | null
  level: 'DANGER' | 'WARN' | 'DISCOUNT' | 'NORMAL' | 'UNKNOWN'
  label: string
  advice: string
}

export interface PriceVolumeVerifyView {
  verifyCode: 'FADE_WARNING' | 'CONFIRMED_STRONG' | 'PANIC_SELLING' | 'LOW_VOLUME_HOLD' | 'NORMAL_TAPE' | 'UNAVAILABLE'
  verifyLabel: string
  volumeRatio: number | null
  intradayRetainPct: number | null
  detail: string
}

export interface SignalBucketStats {
  signal: string
  triggerCount: number
  settledT1Count: number
  t1PositiveRatePct: number | null
  t1MedianReturnPct: number | null
  settledT3Count: number
  t3MedianReturnPct: number | null
  settledT5Count: number
  t5MedianReturnPct: number | null
  settledT10Count?: number
  t10MedianReturnPct?: number | null
  settledT20Count?: number
  t20MedianReturnPct?: number | null
  settledT60Count?: number
  t60MedianReturnPct?: number | null
  t1MedianExcessPct?: number | null
  t3MedianExcessPct?: number | null
  t5MedianExcessPct?: number | null
  t10MedianExcessPct?: number | null
  t20MedianExcessPct?: number | null
  t60MedianExcessPct?: number | null
}

export interface HorizonPerformanceCell {
  tradingDays: number
  label: string
  horizonGroup: 'SHORT' | 'SWING' | 'MID' | string
  settledCount: number
  excessSettledCount: number
  directionHitRatePct: number | null
  positiveRatePct: number | null
  beatBenchmarkRatePct: number | null
  medianReturnPct: number | null
  medianExcessPct: number | null
  sampleReliable: boolean
}

export interface SignalHorizonRow {
  signalType: 'BULLISH' | 'BEARISH' | 'WAIT' | string
  signalLabel: string
  triggerCount: number
  horizons: HorizonPerformanceCell[]
}

export interface ValuationZoneBreakdown {
  zoneKey: 'LOW' | 'MID' | 'HIGH' | 'UNKNOWN' | string
  zoneLabel: string
  totalCount: number
  bullish: SignalHorizonRow
  bearish: SignalHorizonRow
}

export interface SectorTrackBreakdown {
  sectorName: string
  etfCount: number
  totalSignals: number
  bullish: SignalHorizonRow
  bearish: SignalHorizonRow
}

export interface EtfTrackBreakdown {
  etfCode: string
  etfName: string
  sectorName: string
  totalSignals: number
  bullish: SignalHorizonRow
  bearish: SignalHorizonRow
}

export interface SignalJournalEntryView {
  id: number | null
  signalDate: string
  etfCode: string
  etfName: string
  sectorName: string
  signalType: 'BULLISH' | 'BEARISH' | 'WAIT' | string
  signalLabel: string
  sentimentScore: number
  basePrice: number | null
  valuationZone: 'LOW' | 'MID' | 'HIGH' | 'UNKNOWN' | string
  valuationBasis: 'PE_PERCENTILE' | 'PRICE_1Y' | 'NONE' | string
  valuationPercentile: number | null
  leadNewsTitle: string | null
  leadNewsTier: string | null
  legacy: boolean
  t1ReturnPct: number | null
  t3ReturnPct: number | null
  t5ReturnPct: number | null
  t10ReturnPct: number | null
  t20ReturnPct: number | null
  t60ReturnPct: number | null
  t1ExcessPct: number | null
  t3ExcessPct: number | null
  t5ExcessPct: number | null
  t10ExcessPct: number | null
  t20ExcessPct: number | null
  t60ExcessPct: number | null
}

export interface SignalTrackingDashboardView {
  ruleVersion: string
  cleanCutoffDate: string
  minRequiredSamples: number
  targetObservationDays: number
  benchmarkCode: string
  benchmarkName: string
  methodologyNote: string
  includeLegacy: boolean
  totalRowsInScope: number
  cleanRowsCount: number
  cleanTradingDays: number
  legacyRowsCount: number
  settledCountsByHorizon: Record<string, number>
  overallBullish: SignalHorizonRow
  overallBearish: SignalHorizonRow
  valuationBreakdowns: ValuationZoneBreakdown[]
  sectorBreakdowns: SectorTrackBreakdown[]
  etfBreakdowns: EtfTrackBreakdown[]
  recentEntries: SignalJournalEntryView[]
  disclaimer: string
}

export interface SignalTrackRecordView {
  totalRecordedDays: number
  bullishStats: SignalBucketStats
  bearishStats: SignalBucketStats
  summaryNote: string
  ruleVersion?: string | null
  cleanCutoffDate?: string | null
  cleanSampleCount?: number
  cleanSettledT1Count?: number
  minRequiredSamples?: number
  statsReliable?: boolean
  methodologyBasis?: string | null
  methodologyNote?: string | null
  legacyRowCount?: number
}

export interface ResearchEvidenceView {
  screeningStage: string
  screeningStageLabel: string
  strategyRole: string
  strategyRoleLabel: string
  diagnosisCode: string
  diagnosisLabel: string
  alignmentCode: string
  alignmentLabel: string
  longTermSummary: string
  valuationSummary: string
  catalystSummary: string
  earningsState: string
  revenueYoyPct: number | null
  profitYoyPct: number | null
  weightedRoePct: number | null
  earningsKnownWeightPct: number | null
  threeYearCagrPct: number | null
  fiveYearCagrPct: number | null
  maxDrawdown3YPct: number | null
  drawdownRecovered: boolean | null
  highlights: string[]
  risks: string[]
  dataGaps: string[]
}

export interface FlowPersistenceView {
  sectorCode: string | null
  sectorName: string | null
  sectorNet3dYi: number | null
  sectorNet5dYi: number | null
  sectorNet10dYi: number | null
  sectorStreakDays: number | null
  etfNetFlow3dYi: number | null
  etfNetFlow5dYi: number | null
  etfNetFlow10dYi: number | null
  etfFlowStreakDays: number | null
  etfFlowAsOfDate: string | null
  leaderCode: string | null
  leaderName: string | null
  leaderPctChange: number | null
  leaderSyncCode: string
  leaderSyncLabel: string
  persistenceCode: string
  persistenceLabel: string
  summary: string
}

export interface JournalAuditView {
  ruleVersion: string
  cleanCutoffDate: string
  minRequiredSamples: number
  targetObservationDays: number
  totalRows: number
  cleanRows: number
  cleanTradingDays: number
  cleanSettledT1Rows: number
  statsReady: boolean
  legacyRowsBeforeCutoff: number
  legacyNonTradingDayRows: number
  legacyPreCloseCreatedRows: number
  legacyModifiedAfterSignalDateRows: number
  methodologyBasis: string
  methodologyNote: string
  auditSummary: string
}

export interface SentinelStatusView {
  enabled: boolean
  todayTriggeredCount: number
  dailyLimit: number
  lastAlertTime: string | null
  lastAlertTitle: string | null
}

export interface EtfPulseCard {
  code: string
  symbol: string
  name: string
  fullName: string
  category: 'BROAD' | 'TECH' | 'SECTOR' | 'DIVIDEND' | 'OVERSEAS_GOLD' | 'CUSTOM'
  categoryLabel: string
  assetGroup: AssetGroup | null
  custom: boolean
  qdii: boolean
  price: number | null
  changeAmount: number | null
  pctChange: number | null
  amountYi: number | null
  scaleYi: number | null
  signal: PulseSignal
  signalLabel: string
  sentimentScore: number
  headline: string
  rationale: string
  catalysts: string[]
  quadrant: ValuationQuadrantView | null
  premiumRisk: PremiumRiskView | null
  tapeVerify: PriceVolumeVerifyView | null
  trackRecord: SignalTrackRecordView | null
  news: PulseNewsItem[]
  qualityEvidence?: ResearchEvidenceView | null
  flowPersistence?: FlowPersistenceView | null
}

export interface PulseSnapshot {
  generatedAt: string
  marketDate: string
  weekdayLabel: string
  marketStatus: string
  marketStatusLabel: string
  analysisMode: 'AI_ENHANCED' | 'RULE_BASED'
  fromCache: boolean
  overview: MarketOverview
  signalSummary: SignalSummary
  etfs: EtfPulseCard[]
  liveFeed: PulseNewsItem[]
  sentinelStatus: SentinelStatusView | null
  degradations: string[]
  disclaimer: string
  maxCustomCodes?: number
  truncatedCustomCodes?: string[]
}

export type ArchiveStatus =
  | 'SAVED'
  | 'ALREADY_FINALIZED'
  | 'NOT_CLOSED'
  | 'NON_TRADING_DAY'
  | 'DATA_NOT_READY'
  | 'FAILED'

export interface ArchiveDailyResult {
  saved: boolean
  status?: ArchiveStatus
  edition: string
  reportDate?: string
  journalRecorded?: boolean
  journalCount?: number
  message?: string
}

export interface ReportPreviewView {
  title: string
  reportDate: string
  marketStatus: string
  marketStatusLabel: string
  generatedAt: string
  summary: string
  markdown: string
  canFinalizeArchive: boolean
  archiveBlockReason: string | null
}

export interface EtfSearchCandidate {
  instrumentCode: string
  code: string
  name: string | null
  assetType: 'STOCK' | 'ETF' | 'INDEX'
  market: string | null
}

export async function fetchMarketPulse(customCodes: string[] = []) {
  const params = customCodes.length > 0 ? { codes: customCodes.join(',') } : undefined
  const res = await api.get<{ code: number; message?: string; data?: PulseSnapshot }>('/market-pulse', { params })
  return res.data
}

export async function refreshMarketPulse(customCodes: string[] = []) {
  const res = await api.post<{ code: number; message?: string; data?: PulseSnapshot }>('/market-pulse/refresh', {
    codes: customCodes,
  })
  return res.data
}

export async function archiveDailyMarketPulse() {
  const res = await api.post<{ code: number; message?: string; data?: ArchiveDailyResult }>(
    '/market-pulse/archive',
  )
  return res.data
}

export async function previewDailyMarketPulse(customCodes: string[] = []) {
  const params = customCodes.length > 0 ? { codes: customCodes.join(',') } : undefined
  const res = await api.get<{ code: number; message?: string; data?: ReportPreviewView }>(
    '/market-pulse/preview-report',
    { params },
  )
  return res.data
}

export async function fetchMarketPulseJournalAudit() {
  const res = await api.get<{ code: number; message?: string; data?: JournalAuditView }>(
    '/market-pulse/journal-audit',
  )
  return res.data
}

export async function fetchMarketPulseSignalTracking(includeLegacy = false) {
  const res = await api.get<{ code: number; message?: string; data?: SignalTrackingDashboardView }>(
    '/market-pulse/signal-tracking',
    { params: { includeLegacy } },
  )
  return res.data
}

export async function searchEtfCandidates(query: string) {
  const res = await api.get<{ code: number; data?: EtfSearchCandidate[] }>('/code-lookup/v2/search', {
    params: { q: query },
  })
  if (res.data?.code === 200 && Array.isArray(res.data.data)) {
    return res.data.data.filter(item => item.assetType === 'ETF' && /^(5|1)\d{5}$/.test(item.code))
  }
  return []
}

// =====================================================================
// ADR-039: 全球与跨市场风向全历史日 K、位置分位与趋势诊断
// =====================================================================

export type GlobalKlineRange = '3m' | '1y' | '3y' | '5y' | 'all'

export interface GlobalDailyBar {
  tradeDate: string
  open: number
  high: number
  low: number
  close: number
  volume: number | null
  pctChange: number | null
  ma5: number | null
  ma20: number | null
  ma60: number | null
  netFlowYuan?: number | null
  flowAuxValue?: number | null
}

export interface CapitalFlowMeta {
  supported: boolean
  hasData: boolean
  kind: 'ETF_SHARE_FLOW' | 'STOCK_MAIN_FLOW' | 'INDEX_MARGIN_FLOW' | 'NONE' | string
  label: string
  sourceLabel: string | null
  unitLabel: string | null
  validBars: number
  earliestDate: string | null
  latestDate: string | null
  note: string | null
}

export interface GlobalRelatedEtfLink {
  code: string
  name: string
  relationNote: string
}

export interface GlobalPositionTrendDiagnosis {
  positionKey: 'LOW' | 'NEUTRAL' | 'HIGH' | 'UNKNOWN'
  positionLabel: string
  trendKey: 'UP' | 'SIDEWAYS' | 'DOWN' | 'UNKNOWN'
  trendLabel: string
  percentile1Y: number | null
  percentile3Y: number | null
  percentile5Y: number | null
  percentileAll: number | null
  high1Y: number | null
  low1Y: number | null
  drawdownFrom1YHighPct: number | null
  reboundFrom1YLowPct: number | null
  reboundBasePrice?: number | null
  reboundBaseDate?: string | null
  reboundFromPostHigh?: boolean
  change5dPct: number | null
  change20dPct: number | null
  change60dPct: number | null
  ma5: number | null
  ma20: number | null
  ma60: number | null
  inverseChinaRisk: boolean
  directionNote: string
  summary: string
}

export interface PeHorizonWindow {
  years: number
  label: string
  percentile: number | null
  medianPe: number | null
  avgPe: number | null
  minPe: number | null
  maxPe: number | null
  sampleCount: number
  fromDate: string | null
  covered: boolean
  actualSpanYears: number | null
}

export type ValuationAnchorCode = 'PB_ROE' | 'PE_ROE' | 'PE_GROWTH' | 'NON_EQUITY'

export type PePbSignalCode =
  | 'PE_HIGH_PB_LOW'
  | 'PE_LOW_PB_HIGH'
  | 'LOW_PB_LOW_ROE'
  | 'PB_ONLY_LOW_LOSS'
  | 'BOTH_LOW_SOLID_ROE'
  | 'BOTH_HIGH'

export interface PeValuationSummary {
  available: boolean
  hasHistory: boolean
  currentPe: number | null
  asOfDate: string | null
  valuationZone: 'LOW' | 'MID' | 'HIGH' | 'DIVERGE' | 'UNKNOWN'
  valuationLabel: string
  targetIndexCode: string | null
  targetIndexName: string | null
  source: string | null
  sourceLabel: string | null
  frequency: string | null
  historyCount: number
  historyFromDate: string | null
  historyToDate: string | null
  note: string | null
  windows: PeHorizonWindow[]
  valuationAnchorCode?: ValuationAnchorCode | string | null
  valuationAnchorLabel?: string | null
  valuationAnchorNote?: string | null
  currentPb?: number | null
  pbAsOfDate?: string | null
  pbPercentile?: number | null
  pbPercentileLabel?: string | null
  pbSourceLabel?: string | null
  pbWindows?: PeHorizonWindow[] | null
  currentRoe?: number | null
  roeSourceLabel?: string | null
  roeReportDate?: string | null
  pePbSignalCode?: PePbSignalCode | string | null
  pePbSignalLabel?: string | null
  pePbSignalNote?: string | null
}

export interface GlobalBenchmarkKlineView {
  symbol: string
  name: string
  regionTag: string
  range: GlobalKlineRange
  priceScale: number
  latestPrice: number | null
  latestPctChange: number | null
  firstTradeDate: string | null
  latestDate: string | null
  liveQuoteTime: string | null
  totalStoredBars: number
  source: string
  syncedOnDemand: boolean
  diagnosis: GlobalPositionTrendDiagnosis
  peValuation?: PeValuationSummary | null
  capitalFlow?: CapitalFlowMeta | null
  relatedEtfs: GlobalRelatedEtfLink[]
  bars: GlobalDailyBar[]
  disclaimer: string
}

export interface GlobalBenchmarkSyncSummary {
  totalSymbols: number
  syncedSymbols: number
  failedSymbols: number
  totalUpsertedBars: number
  details: string[]
}

export async function fetchGlobalBenchmarkKline(symbol: string, range: GlobalKlineRange = '1y') {
  const res = await api.get<{ code: number; message?: string; data?: GlobalBenchmarkKlineView }>(
    `/market-pulse/global/${encodeURIComponent(symbol)}/kline`,
    { params: { range }, timeout: 25_000 },
  )
  return res.data
}

export async function syncAllGlobalBenchmarks(full = true) {
  const res = await api.post<{ code: number; message?: string; data?: GlobalBenchmarkSyncSummary }>(
    '/market-pulse/global/sync',
    null,
    { params: { full }, timeout: 120_000 },
  )
  return res.data
}
