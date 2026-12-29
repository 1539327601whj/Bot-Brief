import api from '../utils/api'

export interface ApiEnvelope<T> {
  code: number
  message?: string
  data?: T
}

export interface AssetGroupMeta {
  key: string
  label: string
}

export interface AccountSettingsView {
  brokerName: string
  cashBalance: number
  targetAllocations: Record<string, number>
  maxSingleWeightPct: number
  maxGroupWeightPct: number
  premiumWarnPct: number
  stopLossWarnPct: number
  takeProfitWarnPct: number
  pushEnabled: boolean
  pushChannelIds: number[]
  syncSource: string
  lastSyncAt: string | null
  lastHealthPushDate: string | null
  quietHoursEnabled?: boolean
  quietStartHour?: number
  quietEndHour?: number
}

export interface UpdateSettingsRequest {
  brokerName?: string
  cashBalance?: number
  targetAllocations?: Record<string, number>
  maxSingleWeightPct?: number
  maxGroupWeightPct?: number
  premiumWarnPct?: number
  stopLossWarnPct?: number
  takeProfitWarnPct?: number
  pushEnabled?: boolean
  pushChannelIds?: number[]
  quietHoursEnabled?: boolean
  quietStartHour?: number
  quietEndHour?: number
}

export interface HoldingDiagnosisView {
  positionKey: 'LOW' | 'NEUTRAL' | 'HIGH' | 'UNKNOWN'
  positionLabel: string
  trendKey: 'UP' | 'SIDEWAYS' | 'DOWN' | 'UNKNOWN'
  trendLabel: string
  peTtm: number | null
  pePercentile: number | null
  pricePercentile: number | null
  industry: string | null
  pulseQuadrantCode: string | null
  pulseQuadrantLabel: string | null
  riskTags: string[]
  observationHint: string
}

export interface HoldingView {
  id: number
  instrumentCode: string
  rawCode: string
  assetType: 'STOCK' | 'ETF'
  market: string | null
  name: string
  assetGroup: string
  assetGroupLabel: string
  shares: number
  availableShares: number | null
  avgCost: number
  totalCost: number
  livePrice: number | null
  prevClose: number | null
  pctChange: number | null
  iopv: number | null
  premiumRatePct: number | null
  marketValue: number
  pnl: number | null
  pnlPct: number | null
  todayPnl: number | null
  weightPct: number
  source: string
  note: string | null
  syncedAt: string | null
  diagnosis: HoldingDiagnosisView | null
}

export interface UpsertHoldingRequest {
  code: string
  name?: string
  assetGroup?: string
  shares: number
  availableShares?: number | null
  avgCost: number
  totalCost?: number | null
  note?: string
  skipTradeLog?: boolean
}

export interface ImportCodeCandidate {
  rawCode: string
  name: string
  assetType: string | null
  market: string | null
  livePrice: number | null
  priceDiffPct: number | null
}

export interface ImportPreviewRow {
  rowNo: number
  rawCode: string | null
  instrumentCode: string | null
  assetType: string | null
  market: string | null
  name: string
  assetGroup: string
  shares: number | null
  availableShares: number | null
  avgCost: number | null
  totalCost: number | null
  brokerMarketValue: number | null
  status: 'READY' | 'WARNING' | 'ERROR'
  message: string
  nameResolvedByDict: boolean
  screenshotPrice?: number | null
  matchedLivePrice?: number | null
  priceDiffPct?: number | null
  candidates?: ImportCodeCandidate[]
}

export interface ImportPreviewResponse {
  source: string
  detectedFormat: string
  detectedCashBalance: number | null
  readyCount: number
  warningCount: number
  errorCount: number
  skippedZeroCount: number
  notices: string[]
  rows: ImportPreviewRow[]
}

export interface ImportConfirmRow {
  rawCode: string
  name: string
  assetGroup: string
  shares: number
  availableShares?: number | null
  avgCost: number
  totalCost?: number | null
  brokerMarketValue?: number | null
  note?: string
}

export interface ImportConfirmRequest {
  source: string
  syncMode: 'REPLACE' | 'MERGE'
  updateCashBalance: boolean
  cashBalance?: number | null
  rows: ImportConfirmRow[]
  skipTradeLog?: boolean
}

export interface ImportConfirmResponse {
  syncLogId: number | null
  importedCount: number
  totalHoldings: number
  totalCost: number
  summary: string
}

export interface PortfolioAlertView {
  id: string
  severity: 'HIGH' | 'WARN' | 'INFO'
  category: string
  rawCode: string | null
  name: string | null
  title: string
  detail: string
  suggestion: string
}

export interface AllocationSliceView {
  groupKey: string
  groupLabel: string
  marketValue: number
  actualPct: number
  targetPct: number
  diffPct: number
  suggestedDeltaAmount: number
}

export interface PortfolioHealthView {
  score: number
  gradeLabel: string
  diversificationScore: number
  positionDisciplineScore: number
  valuationMarginScore: number
  riskControlScore: number
  checklist: string[]
}

export interface SyncLogView {
  id: number
  syncSource: string
  syncMode: string
  holdingsCount: number
  totalCost: number
  totalMarketValue: number | null
  summary: string
  createdAt: string | null
}

export interface ScreenshotOcrCapabilityView {
  visionApiConfigured: boolean
  localOcrAvailable: boolean
  activeMode: 'VISION_API' | 'LOCAL_OCR' | 'TEXT_PASTE_ONLY'
  tip: string
}

export interface PortfolioOverviewView {
  demoMode: boolean
  readOnly: boolean
  account: AccountSettingsView
  totalAssets: number
  totalMarketValue: number
  totalCost: number
  cashBalance: number
  positionRatioPct: number
  totalPnl: number
  totalPnlPct: number | null
  todayPnl: number | null
  todayPnlPct: number | null
  pricedCount: number
  totalCount: number
  quoteSource: string
  quoteAsOf: string | null
  health: PortfolioHealthView
  alerts: PortfolioAlertView[]
  allocations: AllocationSliceView[]
  holdings: HoldingView[]
  syncLogs: SyncLogView[]
  assetGroups: AssetGroupMeta[]
  ocrCapability: ScreenshotOcrCapabilityView
  disclaimer: string
}

export interface PushReportResponse {
  sentChannels: number
  failedChannels: number
  title: string
  summary: string
  markdownPreview: string
}

export interface ReclassifyResponse {
  updatedCount: number
  details: string[]
  overview: PortfolioOverviewView
}

export interface BackfillHistoryResponse {
  totalChecked: number
  backfilledCount: number
  alreadyReadyCount: number
  skippedOrFailedCount: number
  details: string[]
  overview: PortfolioOverviewView
}

export interface CorrelationPairView {
  codeA: string
  nameA: string
  codeB: string
  nameB: string
  correlation: number
  overlapDays: number
  riskLevel: 'HIGH' | 'MEDIUM' | 'LOW'
}

export interface StyleExposureView {
  growthPct: number
  defensePct: number
  balancedPct: number
  styleLabel: string
}

export interface PortfolioAiDiagnosisResponse {
  aiGenerated: boolean
  generatedAt: string
  styleExposure: StyleExposureView
  highCorrelationPairs: CorrelationPairView[]
  matrixCodes: string[]
  matrixNames: string[]
  correlationMatrix: (number | null)[][]
  markdownReport: string
  fallbackNote: string | null
  disclaimer: string
}

export type BriefingSessionType = 'PRE_MARKET' | 'MIDDAY' | 'POST_MARKET'

export interface BriefingEventItem {
  id: string
  title: string
  source: string
  publishedAt: string | null
  tier: string
  tierLabel: string
  polarity: 'POSITIVE' | 'NEGATIVE' | 'NEUTRAL'
  polarityLabel: string
  affectedCodes: string[]
  affectedNames: string[]
  url: string | null
}

export interface HoldingBriefingImpact {
  rawCode: string
  name: string
  assetType: string
  assetGroupLabel: string
  weightPct: number | null
  pctChange: number | null
  pnlPct: number | null
  premiumRatePct: number | null
  pePercentile: number | null
  pricePercentile: number | null
  impactKey: 'BULLISH' | 'BEARISH' | 'MIXED' | 'NEUTRAL'
  impactLabel: string
  impactReason: string
  matchedHeadlines: string[]
  fundamentalBrief: string
  shortTermStance: string
  shortTermDetail: string
  longTermStance: string
  longTermDetail: string
}

export interface EtfOpportunityPick {
  code: string
  name: string
  categoryLabel: string
  track: 'SHORT_TERM' | 'LONG_TERM'
  trackLabel: string
  livePrice: number | null
  pctChange: number | null
  premiumRatePct: number | null
  peTtm: number | null
  pePercentile: number | null
  pricePercentile: number | null
  complementTag: string
  shortTermView: string
  longTermView: string
  rationale: string
}

export interface BriefingHistorySlot {
  id: number
  tradeDate: string
  sessionType: BriefingSessionType
  sessionLabel: string
  aiGenerated: boolean
  pushed: boolean
  generatedAt: string | null
}

export interface BriefingReportView {
  id: number | null
  tradeDate: string
  sessionType: BriefingSessionType
  sessionLabel: string
  marketSummary: string | null
  bullishCount: number
  bearishCount: number
  mixedCount: number
  neutralCount: number
  headlineEvents: BriefingEventItem[]
  holdingImpacts: HoldingBriefingImpact[]
  etfPicks: EtfOpportunityPick[]
  summaryMarkdown: string | null
  aiGenerated: boolean
  pushed: boolean
  generatedAt: string | null
  recentHistory: BriefingHistorySlot[]
  disclaimer: string
}

export interface UserPushChannelOption {
  id: number
  name: string
  channelType: string
  enabled: boolean
}

function unwrap<T>(payload: ApiEnvelope<T>, fallbackMsg: string): T {
  if (payload.code !== 200 || payload.data === undefined) {
    throw new Error(payload.message || fallbackMsg)
  }
  return payload.data
}

export async function fetchPortfolioOverview(): Promise<PortfolioOverviewView> {
  const res = await api.get<ApiEnvelope<PortfolioOverviewView>>('/portfolio/overview')
  return unwrap(res.data, '加载个人持仓总览失败')
}

export async function updatePortfolioSettings(
  req: UpdateSettingsRequest,
): Promise<AccountSettingsView> {
  const res = await api.put<ApiEnvelope<AccountSettingsView>>('/portfolio/settings', req)
  return unwrap(res.data, '保存监控设置失败')
}

export async function upsertPortfolioHolding(
  req: UpsertHoldingRequest,
): Promise<PortfolioOverviewView> {
  const res = await api.post<ApiEnvelope<PortfolioOverviewView>>('/portfolio/holdings', req)
  return unwrap(res.data, '保存持仓失败')
}

export async function deletePortfolioHolding(rawCode: string): Promise<PortfolioOverviewView> {
  const res = await api.delete<ApiEnvelope<PortfolioOverviewView>>(
    `/portfolio/holdings/${encodeURIComponent(rawCode)}`,
  )
  return unwrap(res.data, '删除持仓失败')
}

export async function previewTonghuashunFile(file: File): Promise<ImportPreviewResponse> {
  const form = new FormData()
  form.append('file', file)
  const res = await api.post<ApiEnvelope<ImportPreviewResponse>>('/portfolio/import/file', form, {
    headers: { 'Content-Type': 'multipart/form-data' },
  })
  return unwrap(res.data, '解析同花顺文件失败')
}

export async function previewTonghuashunText(
  text: string,
  source = 'THS_TEXT',
): Promise<ImportPreviewResponse> {
  const res = await api.post<ApiEnvelope<ImportPreviewResponse>>('/portfolio/import/text', {
    text,
    source,
  })
  return unwrap(res.data, '解析持仓文本失败')
}

export async function previewTonghuashunScreenshot(file: File): Promise<ImportPreviewResponse> {
  const form = new FormData()
  form.append('file', file)
  const res = await api.post<ApiEnvelope<ImportPreviewResponse>>(
    '/portfolio/import/screenshot',
    form,
    { headers: { 'Content-Type': 'multipart/form-data' } },
  )
  return unwrap(res.data, '识别持仓截图失败')
}

export async function confirmPortfolioImport(
  req: ImportConfirmRequest,
): Promise<ImportConfirmResponse> {
  const res = await api.post<ApiEnvelope<ImportConfirmResponse>>('/portfolio/import/confirm', req)
  return unwrap(res.data, '确认导入持仓失败')
}

export async function pushPortfolioReportNow(): Promise<PushReportResponse> {
  const res = await api.post<ApiEnvelope<PushReportResponse>>('/portfolio/push-now')
  return unwrap(res.data, '发送持仓体检报告失败')
}

export async function reclassifyPortfolioHoldings(): Promise<ReclassifyResponse> {
  const res = await api.post<ApiEnvelope<ReclassifyResponse>>('/portfolio/reclassify')
  return unwrap(res.data, '智能校准持仓分类失败')
}

export async function backfillPortfolioHistory(): Promise<BackfillHistoryResponse> {
  const res = await api.post<ApiEnvelope<BackfillHistoryResponse>>('/portfolio/backfill-history')
  return unwrap(res.data, '一键补齐持仓历史数据失败')
}

export async function runPortfolioAiDiagnosis(): Promise<PortfolioAiDiagnosisResponse> {
  const res = await api.post<ApiEnvelope<PortfolioAiDiagnosisResponse>>('/portfolio/ai-diagnosis')
  return unwrap(res.data, '执行 DeepSeek 持仓深度诊断失败')
}

export async function fetchPortfolioBriefing(
  sessionType?: BriefingSessionType,
  date?: string,
): Promise<BriefingReportView> {
  const res = await api.get<ApiEnvelope<BriefingReportView>>('/portfolio/briefing', {
    params: {
      ...(sessionType ? { sessionType } : {}),
      ...(date ? { date } : {}),
    },
  })
  return unwrap(res.data, '加载持仓三时段研判失败')
}

export async function generatePortfolioBriefing(
  sessionType: BriefingSessionType,
  date?: string,
): Promise<BriefingReportView> {
  const res = await api.post<ApiEnvelope<BriefingReportView>>('/portfolio/briefing/generate', null, {
    params: {
      sessionType,
      ...(date ? { date } : {}),
    },
  })
  return unwrap(res.data, '生成持仓时段研判失败')
}

export async function pushPortfolioBriefing(
  sessionType: BriefingSessionType,
  date?: string,
): Promise<PushReportResponse> {
  const res = await api.post<ApiEnvelope<PushReportResponse>>('/portfolio/briefing/push', null, {
    params: {
      sessionType,
      ...(date ? { date } : {}),
    },
  })
  return unwrap(res.data, '推送持仓时段研判失败')
}

export async function fetchUserPushChannels(): Promise<UserPushChannelOption[]> {
  try {
    const res = await api.get<ApiEnvelope<UserPushChannelOption[]>>('/channels')
    if (res.data?.code === 200 && Array.isArray(res.data.data)) {
      return res.data.data
    }
    return []
  } catch {
    return []
  }
}

export async function downloadSampleCsv(): Promise<void> {
  const res = await api.get('/portfolio/sample-csv', { responseType: 'blob' })
  const blob = new Blob([res.data], { type: 'text/csv;charset=utf-8' })
  const url = URL.createObjectURL(blob)
  const a = document.createElement('a')
  a.href = url
  a.download = 'tonghuashun-portfolio-template.csv'
  document.body.appendChild(a)
  a.click()
  a.remove()
  URL.revokeObjectURL(url)
}

// ------------------------------------------------------------------
// 实盘复盘分析（净值曲线对比沪深300）、自动交易流水、单标的条件预警与 What-If 调仓沙盘（ADR-028）
// ------------------------------------------------------------------

export interface DailySnapshotPoint {
  tradeDate: string
  totalAssets: number
  marketValue: number
  cashBalance: number
  totalCost: number
  totalPnl: number
  totalPnlPct: number
  dayPnl: number | null
  portfolioCumReturnPct: number
  csi300CumReturnPct: number | null
  excessReturnPct: number | null
  holdingsCount: number
  healthScore: number
}

export interface PnlContributionItem {
  rawCode: string
  name: string
  assetGroupLabel: string
  weightPct: number
  pnlAmount: number
  pnlPct: number
  dayPnl: number | null
}

export interface TradeLogItem {
  id: number
  tradeDate: string
  rawCode: string
  assetType: string
  name: string
  actionType: 'BUY_NEW' | 'ADD' | 'REDUCE' | 'SELL_ALL' | string
  actionLabel: string
  deltaShares: number
  beforeShares: number
  afterShares: number
  refPrice: number | null
  estAmount: number | null
  beforeAvgCost: number | null
  afterAvgCost: number | null
  syncSource: string
  note: string | null
  createdAt: string
}

export interface PriceAlertView {
  id: number
  rawCode: string
  name: string
  conditionType: string
  conditionLabel: string
  thresholdValue: number
  note: string | null
  enabled: boolean
  lastTriggeredDate: string | null
  triggeredCount: number
  currentMetricValue: number | null
  currentlyTriggered: boolean
  statusText: string
}

export interface CreatePriceAlertRequest {
  rawCode: string
  name?: string
  conditionType: string
  thresholdValue: number
  note?: string
}

export interface PortfolioAnalyticsView {
  snapshotDays: number
  latestPortfolioReturnPct: number | null
  latestCsi300ReturnPct: number | null
  latestExcessReturnPct: number | null
  maxDrawdownPct: number | null
  navCurve: DailySnapshotPoint[]
  pnlContributions: PnlContributionItem[]
  tradeLogs: TradeLogItem[]
  alerts: PriceAlertView[]
}

export interface WhatIfAdjustment {
  rawCode: string
  name?: string
  assetGroup?: string
  deltaShares?: number | null
  deltaAmountYuan?: number | null
}

export interface WhatIfGroupShift {
  groupKey: string
  groupLabel: string
  beforePct: number
  afterPct: number
  deltaPct: number
}

export interface WhatIfSnapshotSummary {
  totalAssets: number
  marketValue: number
  cashBalance: number
  positionRatioPct: number
  holdingsCount: number
  healthScore: number
  maxSingleWeightPct: number
  topSingleName: string
  styleExposure: StyleExposureView
  highCorrelationPairCount: number
}

export interface WhatIfComparisonView {
  before: WhatIfSnapshotSummary
  after: WhatIfSnapshotSummary
  healthScoreDelta: number
  cashDelta: number
  groupShifts: WhatIfGroupShift[]
  summaryNotes: string[]
}

export async function fetchPortfolioAnalytics(days = 90): Promise<PortfolioAnalyticsView> {
  const res = await api.get<ApiEnvelope<PortfolioAnalyticsView>>('/portfolio/analytics', { params: { days } })
  return unwrap(res.data, '加载实盘复盘分析失败')
}

export async function createPortfolioAlert(req: CreatePriceAlertRequest): Promise<PriceAlertView[]> {
  const res = await api.post<ApiEnvelope<PriceAlertView[]>>('/portfolio/alerts', req)
  return unwrap(res.data, '创建条件预警失败')
}

export async function togglePortfolioAlert(id: number, enabled: boolean): Promise<void> {
  const res = await api.put<ApiEnvelope<string>>(`/portfolio/alerts/${id}/toggle`, null, { params: { enabled } })
  unwrap(res.data, '切换预警开关失败')
}

export async function deletePortfolioAlert(id: number): Promise<void> {
  const res = await api.delete<ApiEnvelope<string>>(`/portfolio/alerts/${id}`)
  unwrap(res.data, '删除预警失败')
}

export async function deletePortfolioTradeLog(id: number): Promise<number> {
  const res = await api.delete<ApiEnvelope<number>>(`/portfolio/trade-logs/${id}`)
  return unwrap(res.data, '删除交易流水失败')
}

export async function deletePortfolioTradeLogs(opts: {
  ids?: number[]
  date?: string
  clearAll?: boolean
}): Promise<number> {
  const params: Record<string, string | boolean> = {}
  if (opts.ids && opts.ids.length > 0) params.ids = opts.ids.join(',')
  if (opts.date) params.date = opts.date
  if (opts.clearAll) params.clearAll = true
  const res = await api.delete<ApiEnvelope<number>>('/portfolio/trade-logs', { params })
  return unwrap(res.data, '清理交易流水失败')
}

export interface WeeklyReviewView {
  weekLabel: string
  fromDate: string
  toDate: string
  snapshotDays: number
  weekReturnPct: number | null
  csi300WeekReturnPct: number | null
  excessReturnPct: number | null
  maxDrawdownPct: number | null
  latestTotalAssets: number | null
  totalPnl: number | null
  totalPnlPct: number | null
  healthScore: number
  topWinners: PnlContributionItem[]
  topLosers: PnlContributionItem[]
  weekTrades: TradeLogItem[]
  upcomingMacroAlerts: string[]
  summaryMarkdown: string
  aiGenerated: boolean
  generatedAt: string
  disclaimer: string
}

export async function simulatePortfolioWhatIf(adjustments: WhatIfAdjustment[]): Promise<WhatIfComparisonView> {
  const res = await api.post<ApiEnvelope<WhatIfComparisonView>>('/portfolio/what-if', { adjustments })
  return unwrap(res.data, '调仓沙盘推演失败')
}

export async function fetchPortfolioWeeklyReview(ai = false): Promise<WeeklyReviewView> {
  const res = await api.get<ApiEnvelope<WeeklyReviewView>>('/portfolio/weekly-review', {
    params: { ai },
    timeout: 45_000,
  })
  return unwrap(res.data, '生成实盘复盘周报失败')
}

export async function pushPortfolioWeeklyReview(): Promise<PushReportResponse> {
  const res = await api.post<ApiEnvelope<PushReportResponse>>('/portfolio/weekly-review/push', {}, { timeout: 45_000 })
  return unwrap(res.data, '推送实盘复盘周报失败')
}

// =====================================================================
// ADR-034: 底层重仓股穿透、云端自选观察池与巨潮官方公告防雷雷达
// =====================================================================

export interface SourceContributionView {
  holdingCode: string
  holdingName: string
  weightInHoldingPct: number
  effectiveValueYuan: number
  effectivePortfolioPct: number
}

export interface UnderlyingStockExposureView {
  stockCode: string
  stockName: string
  effectiveValueYuan: number
  portfolioWeightPct: number
  sourceCount: number
  overlapped: boolean
  contributions: SourceContributionView[]
}

export interface HiddenOverlapWarningView {
  groupLabel: string
  holdingCodes: string[]
  holdingNames: string[]
  combinedWeightPct: number
  correlation60d: number | null
  reason: string
}

export interface LookthroughResponse {
  totalAssets: number
  totalHoldingsCount: number
  penetratedHoldingsCount: number
  penetratedAssetsPct: number
  identifiedAssetsPct: number
  overlapStockCount: number
  topUnderlyings: UnderlyingStockExposureView[]
  unpenetratedHoldings: string[]
  hiddenOverlaps?: HiddenOverlapWarningView[]
  summaryNote: string
}

export type WatchlistPriceAlertStatus =
  | 'CREATED'
  | 'ALREADY_ACTIVE'
  | 'EXISTING_DISABLED'
  | 'FAILED'

export interface WatchlistItemView {
  id: number
  rawCode: string
  assetType: 'ETF' | 'STOCK'
  name: string
  note: string | null
  targetBuyPrice: number | null
  livePrice: number | null
  pctChange: number | null
  premiumRatePct: number | null
  distanceToTargetPct: number | null
  reachedTarget: boolean
  updatedAt: string | null
  priceAlertStatus?: WatchlistPriceAlertStatus | null
  priceAlertMessage?: string | null
  priceAlertId?: number | null
  externalPushReady?: boolean | null
  externalPushNote?: string | null
}

export interface UpsertWatchlistRequest {
  rawCode: string
  assetType?: 'ETF' | 'STOCK'
  name?: string
  note?: string
  targetBuyPrice?: number | null
  createPriceAlert?: boolean
}

export interface AnnouncementItemView {
  announcementId: string
  secCode: string
  secName: string
  title: string
  category: string
  importance: string
  polarity: 'BULLISH' | 'BEARISH' | 'NEUTRAL'
  polarityLabel: string
  publishTime: string
  publishDate: string
  pdfUrl: string | null
  relationTag: string
}

export interface AnnouncementRadarResponse {
  trackedStockCount: number
  totalCount: number
  riskAlertCount: number
  bullishCount: number
  items: AnnouncementItemView[]
  note: string
}

export async function fetchPortfolioLookthrough(): Promise<LookthroughResponse> {
  const res = await api.get<ApiEnvelope<LookthroughResponse>>('/portfolio/lookthrough')
  return unwrap(res.data, '加载持仓底层重仓股穿透失败')
}

export async function fetchPortfolioWatchlist(): Promise<WatchlistItemView[]> {
  const res = await api.get<ApiEnvelope<WatchlistItemView[]>>('/portfolio/watchlist')
  return unwrap(res.data, '加载云端自选观察池失败')
}

export async function upsertPortfolioWatchlist(req: UpsertWatchlistRequest): Promise<WatchlistItemView[]> {
  const res = await api.post<ApiEnvelope<WatchlistItemView[]>>('/portfolio/watchlist', req)
  return unwrap(res.data, '保存云端自选标的失败')
}

export async function batchSyncPortfolioWatchlist(items: UpsertWatchlistRequest[]): Promise<WatchlistItemView[]> {
  const res = await api.post<ApiEnvelope<WatchlistItemView[]>>('/portfolio/watchlist/batch', items)
  return unwrap(res.data, '批量同步自选观察池失败')
}

export async function deletePortfolioWatchlist(rawCode: string): Promise<WatchlistItemView[]> {
  const res = await api.delete<ApiEnvelope<WatchlistItemView[]>>(`/portfolio/watchlist/${encodeURIComponent(rawCode)}`)
  return unwrap(res.data, '删除云端自选标的失败')
}

export async function fetchPortfolioAnnouncements(days = 30, refresh = false): Promise<AnnouncementRadarResponse> {
  const res = await api.get<ApiEnvelope<AnnouncementRadarResponse>>('/portfolio/announcements', {
    params: { days, refresh },
    timeout: 45_000,
  })
  return unwrap(res.data, '加载巨潮官方公告失败')
}

// ------------------------------------------------------------------
// V33: 交易纪律（买入逻辑 / 补仓跌幅台阶 / 冷静期）与出入金/分红/已实现盈亏账本
// ------------------------------------------------------------------

export interface HoldingDisciplineItem {
  rawCode: string
  name: string
  thesis: string | null
  addStepPct: number
  minAddIntervalDays: number
  maxWeightPct: number | null
  lastBuyDate: string | null
  lastBuyPrice: number | null
  daysSinceLastBuy: number | null
  dropFromLastBuyPct: number | null
  inCooldown: boolean
  cooldownNotice: string
  updatedAt: string | null
}

export interface CashflowItemView {
  id: number
  flowDate: string
  flowType: 'DEPOSIT' | 'WITHDRAW' | 'DIVIDEND' | 'REALIZED_PNL' | string
  flowTypeLabel: string
  rawCode: string | null
  name: string | null
  amount: number
  note: string | null
  createdAt: string
}

export interface LedgerSummary {
  totalDeposit: number
  totalWithdraw: number
  netCashIn: number
  totalDividend: number
  totalRealizedPnl: number
  currentUnrealizedPnl: number
  trueTotalReturnYuan: number
}

export interface DisciplineDashboardView {
  plans: HoldingDisciplineItem[]
  cashflows: CashflowItemView[]
  summary: LedgerSummary
}

export interface UpsertHoldingPlanRequest {
  rawCode: string
  name?: string
  thesis?: string
  addStepPct?: number
  minAddIntervalDays?: number
  maxWeightPct?: number | null
}

export interface CreateCashflowRequest {
  flowDate?: string
  flowType: 'DEPOSIT' | 'WITHDRAW' | 'DIVIDEND' | 'REALIZED_PNL'
  rawCode?: string
  name?: string
  amount: number
  note?: string
}

export async function fetchPortfolioDiscipline(): Promise<DisciplineDashboardView> {
  const res = await api.get<ApiEnvelope<DisciplineDashboardView>>('/portfolio/discipline')
  return unwrap(res.data, '加载实盘交易纪律与账本失败')
}

export async function upsertPortfolioHoldingPlan(req: UpsertHoldingPlanRequest): Promise<DisciplineDashboardView> {
  const res = await api.put<ApiEnvelope<DisciplineDashboardView>>('/portfolio/discipline/plan', req)
  return unwrap(res.data, '保存交易纪律计划失败')
}

export async function addPortfolioCashflow(req: CreateCashflowRequest): Promise<DisciplineDashboardView> {
  const res = await api.post<ApiEnvelope<DisciplineDashboardView>>('/portfolio/discipline/cashflow', req)
  return unwrap(res.data, '登记资金/分红账本失败')
}

export async function deletePortfolioCashflow(id: number): Promise<DisciplineDashboardView> {
  const res = await api.delete<ApiEnvelope<DisciplineDashboardView>>(`/portfolio/discipline/cashflow/${id}`)
  return unwrap(res.data, '删除账本记录失败')
}
