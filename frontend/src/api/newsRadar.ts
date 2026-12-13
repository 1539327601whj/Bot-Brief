import api from '../utils/api'

interface ApiEnvelope<T> {
  code: number
  message?: string
  data?: T
}

function unwrap<T>(resp: { data: ApiEnvelope<T> }, fallbackMsg: string): T {
  const body = resp?.data
  if (!body || body.code !== 200 || body.data === undefined) {
    throw new Error(body?.message || fallbackMsg)
  }
  return body.data
}

export type NewsPolarity = 'BULLISH' | 'BEARISH' | 'MIXED' | 'NEUTRAL'
export type NewsTier = 'L1' | 'L2' | 'L3'
export type DateRangePreset = 'today' | '3d' | '7d' | 'all'

export interface ImpactTarget {
  code: string
  name: string
  sector: string
  direction: 'BULLISH' | 'BEARISH' | 'NEUTRAL'
  directionLabel: string
  reason: string
  relevanceScore: number
}

export interface NewsItemView {
  id: number | null
  fingerprint: string
  title: string
  content: string
  source: string
  corroboratedSources: string[]
  url: string | null
  publishedAt: string
  publishDate: string
  timeAgoLabel: string
  tier: NewsTier
  tierLabel: string
  importanceScore: number
  sourceImportant: boolean
  polarity: NewsPolarity
  polarityLabel: string
  polarityReason: string | null
  validityHours: number
  validUntil: string
  effectiveNow: boolean
  validityBadge: string
  validityLabel: string
  impacts: ImpactTarget[]
  rawTags: string[]
  hitsUserHolding: boolean
  matchedHoldingNames: string[]
  aiRefined: boolean
  aiNote: string | null
  stockCodes: string[]
  leadEtfCode: string | null
  t1ReturnPct: number | null
  t3ReturnPct: number | null
}

export interface TargetCatalogItem {
  code: string
  name: string
  groupKey: string
  groupLabel: string
  inUserPortfolio: boolean
  holdingName: string | null
  canonicalCode: string | null
}

export interface TargetHeatItem {
  code: string
  name: string
  sector: string
  totalCount: number
  bullishCount: number
  bearishCount: number
  neutralCount: number
  inUserPortfolio: boolean
}

export interface CrawlSourceStatus {
  sourceName: string
  healthy: boolean
  lastFetchedCount: number
  lastCrawledAt: string | null
  note: string | null
}

export interface FeedStats {
  totalMatched: number
  importantEffectiveCount: number
  effectiveCount: number
  bullishCount: number
  bearishCount: number
  mixedCount: number
  neutralCount: number
  totalStoredInDb: number
  filteredNoiseCount?: number
}

export interface CatalogResponse {
  targets: TargetCatalogItem[]
  userHoldings: TargetCatalogItem[]
  availableDates: string[]
  sources: string[]
  lastCrawledAt: string | null
  totalStoredCount: number
  sourceStatuses: CrawlSourceStatus[]
}

export interface NewsRadarFeedResponse {
  generatedAt: string
  lastCrawledAt: string | null
  autoBootstrapped: boolean
  readOnlyDemo: boolean
  stats: FeedStats
  hotTargets: TargetHeatItem[]
  importantEffective: NewsItemView[]
  timeline: NewsItemView[]
  hasMoreTimeline: boolean
  timelineTotal: number
  sourceStatuses: CrawlSourceStatus[]
  disclaimer: string
}

export interface CrawlResultResponse {
  crawledAt: string
  fetchedRawCount: number
  insertedCount: number
  updatedCount: number
  focusTarget: string | null
  sourceStatuses: CrawlSourceStatus[]
  message: string
}

export interface AiSummaryRequest {
  date?: string | null
  range?: DateRangePreset
  targets?: string[]
  onlyHoldings?: boolean
  polarity?: string
  tier?: string
  keyword?: string | null
  highValueOnly?: boolean
}

export interface AiSummaryResponse {
  scopeLabel: string
  analyzedCount: number
  aiGenerated: boolean
  summaryMarkdown: string
  generatedAt: string
  disclaimer: string
}

export interface AiRefineResponse {
  candidateCount: number
  refinedCount: number
  remainingDailyQuota: number
  message: string
}

export interface MacroCalendarEvent {
  id: string
  eventTime: string
  eventDate: string
  countdownLabel: string
  country: string
  countryCode: string
  title: string
  importance: number
  actual: string
  forecast: string
  previous: string
  unit: string
  foresight: string
  affectedCodes: string[]
  affectedNames: string[]
  hitsUserHolding: boolean
  matchedHoldingNames: string[]
}

export interface MacroCalendarResponse {
  generatedAt: string
  days: number
  events: MacroCalendarEvent[]
  holdingHitCount: number
  note: string | null
  occurredCount: number
  settledCount: number
  pendingResultCount: number
  lastMonitoredAt: string | null
}

export interface RelatedEventNews {
  title: string
  source: string
  publishedAt: string
  url: string | null
  polarityLabel: string
}

export interface OccurredCalendarEvent {
  id: number | null
  eventKey: string
  calendarType: string
  calendarTypeLabel: string
  eventTime: string
  eventDate: string
  elapsedLabel: string
  country: string
  countryCode: string | null
  title: string
  importance: number
  actual: string
  forecast: string
  previous: string
  unit: string
  surpriseLabel: string | null
  monitorStatus: 'SETTLED' | 'PENDING_RESULT'
  monitorStatusLabel: string
  resultSummary: string
  resultSource: string
  resultUrl: string | null
  stockPolarity: NewsPolarity
  stockPolarityLabel: string
  stockImpactReason: string
  bullishEtfs: ImpactTarget[]
  bearishEtfs: ImpactTarget[]
  neutralEtfs: ImpactTarget[]
  relatedNews: RelatedEventNews[]
  aiAnalyzed: boolean
  hitsUserHolding: boolean
  matchedHoldingNames: string[]
  monitoredAt: string | null
}

export interface OccurredCalendarResponse {
  generatedAt: string
  days: number
  lastMonitoredAt: string | null
  readOnlyDemo: boolean
  totalCount: number
  settledCount: number
  pendingCount: number
  bullishCount: number
  bearishCount: number
  mixedCount: number
  neutralCount: number
  holdingHitCount: number
  events: OccurredCalendarEvent[]
  availableDates: string[]
  etfOptions: TargetHeatItem[]
  disclaimer: string
}

export interface CalendarMonitorResultResponse {
  monitoredAt: string
  syncedUpcomingCount: number
  scannedOccurredCount: number
  newlySettledCount: number
  aiRefinedCount: number
  pendingCount: number
  message: string
}

export interface TrackBackfillResponse {
  scannedCount: number
  updatedCount: number
  message: string
}

export interface TrackTargetStat {
  code: string
  name: string
  sampleCount: number
  t1PositiveRatioPct: number | null
  avgT1Pct: number | null
  t3PositiveRatioPct: number | null
  avgT3Pct: number | null
}

export interface TrackStatsResponse {
  days: number
  totalSettledCount: number
  bullishCount: number
  bullishT1RealizedPct: number | null
  bullishAvgT1Pct: number | null
  bullishT3RealizedPct: number | null
  bullishAvgT3Pct: number | null
  bearishCount: number
  bearishT1RealizedPct: number | null
  bearishAvgT1Pct: number | null
  topTargets: TrackTargetStat[]
  note: string
}

export interface FeedQueryParams {
  date?: string
  range?: DateRangePreset
  targets?: string[]
  onlyHoldings?: boolean
  includeWatchlist?: boolean
  polarity?: string
  tier?: string
  source?: string
  effectiveOnly?: boolean
  highValueOnly?: boolean
  keyword?: string
  limit?: number
  offset?: number
}

export interface KeywordWatchView {
  id: number
  keyword: string
  label: string | null
  recentHitCount: number
}

export async function fetchNewsRadarCatalog(): Promise<CatalogResponse> {
  const resp = await api.get<ApiEnvelope<CatalogResponse>>('/news-radar/catalog')
  return unwrap(resp, '加载实时资讯目录失败')
}

export async function fetchNewsRadarFeed(params: FeedQueryParams): Promise<NewsRadarFeedResponse> {
  const qs = new URLSearchParams()
  if (params.date) qs.set('date', params.date)
  if (params.range) qs.set('range', params.range)
  if (params.targets && params.targets.length > 0) qs.set('targets', params.targets.join(','))
  if (params.onlyHoldings) qs.set('onlyHoldings', 'true')
  if (params.includeWatchlist) qs.set('includeWatchlist', 'true')
  if (params.polarity && params.polarity !== 'ALL') qs.set('polarity', params.polarity)
  if (params.tier && params.tier !== 'ALL') qs.set('tier', params.tier)
  if (params.source && params.source !== 'ALL') qs.set('source', params.source)
  if (params.effectiveOnly) qs.set('effectiveOnly', 'true')
  if (params.highValueOnly !== undefined) qs.set('highValueOnly', String(params.highValueOnly))
  if (params.keyword && params.keyword.trim()) qs.set('keyword', params.keyword.trim())
  if (params.limit != null) qs.set('limit', String(params.limit))
  if (params.offset != null) qs.set('offset', String(params.offset))
  const resp = await api.get<ApiEnvelope<NewsRadarFeedResponse>>(`/news-radar/feed?${qs.toString()}`)
  return unwrap(resp, '加载实时资讯失败')
}

export async function triggerNewsRadarCrawl(targetCode?: string, deep = false): Promise<CrawlResultResponse> {
  const qs = new URLSearchParams()
  if (targetCode) qs.set('targetCode', targetCode)
  if (deep) qs.set('deep', 'true')
  const suffix = qs.toString() ? `?${qs.toString()}` : ''
  const resp = await api.post<ApiEnvelope<CrawlResultResponse>>(`/news-radar/crawl${suffix}`, {}, { timeout: 45_000 })
  return unwrap(resp, '触发实时抓取失败')
}

export async function fetchNewsRadarAiSummary(req: AiSummaryRequest): Promise<AiSummaryResponse> {
  const resp = await api.post<ApiEnvelope<AiSummaryResponse>>('/news-radar/ai-summary', req, { timeout: 45_000 })
  return unwrap(resp, '生成 AI 聚焦总结失败')
}

export async function fetchMacroCalendar(days = 7): Promise<MacroCalendarResponse> {
  const resp = await api.get<ApiEnvelope<MacroCalendarResponse>>(`/news-radar/calendar?days=${days}`)
  return unwrap(resp, '加载未来财经日历失败')
}

export async function fetchOccurredMacroCalendar(params?: {
  days?: number
  date?: string
  targets?: string[]
  polarity?: string
  onlyHoldings?: boolean
  keyword?: string
}): Promise<OccurredCalendarResponse> {
  const qs = new URLSearchParams()
  qs.set('days', String(params?.days ?? 14))
  if (params?.date) qs.set('date', params.date)
  if (params?.targets && params.targets.length > 0) qs.set('targets', params.targets.join(','))
  if (params?.polarity && params.polarity !== 'ALL') qs.set('polarity', params.polarity)
  if (params?.onlyHoldings) qs.set('onlyHoldings', 'true')
  if (params?.keyword && params.keyword.trim()) qs.set('keyword', params.keyword.trim())
  const resp = await api.get<ApiEnvelope<OccurredCalendarResponse>>(`/news-radar/calendar/occurred?${qs.toString()}`, {
    timeout: 45_000,
  })
  return unwrap(resp, '加载已发生重大事件失败')
}

export async function triggerMacroCalendarMonitor(
  days = 14,
  aiRefine = true,
): Promise<CalendarMonitorResultResponse> {
  const resp = await api.post<ApiEnvelope<CalendarMonitorResultResponse>>(
    `/news-radar/calendar/monitor?days=${days}&aiRefine=${aiRefine}`,
    {},
    { timeout: 60_000 },
  )
  return unwrap(resp, '触发重大事件监督核查失败')
}

export async function triggerNewsAiRefine(batch = 6): Promise<AiRefineResponse> {
  const resp = await api.post<ApiEnvelope<AiRefineResponse>>(`/news-radar/ai-refine?batch=${batch}`, {}, { timeout: 45_000 })
  return unwrap(resp, '触发 L1 新闻 AI 精标失败')
}

export async function searchNewsRadarStocks(q: string, limit = 12): Promise<TargetCatalogItem[]> {
  if (!q.trim()) return []
  const qs = new URLSearchParams({ q: q.trim(), limit: String(limit) })
  const resp = await api.get<ApiEnvelope<TargetCatalogItem[]>>(`/news-radar/search-stocks?${qs.toString()}`)
  return unwrap(resp, '搜索全市场个股失败')
}

export async function triggerNewsTrackBackfill(days = 14): Promise<TrackBackfillResponse> {
  const resp = await api.post<ApiEnvelope<TrackBackfillResponse>>(`/news-radar/backfill-tracks?days=${days}`, {}, { timeout: 30_000 })
  return unwrap(resp, '回填新闻事后涨跌幅失败')
}

export async function fetchNewsTrackStats(days = 30): Promise<TrackStatsResponse> {
  const resp = await api.get<ApiEnvelope<TrackStatsResponse>>(`/news-radar/track-stats?days=${days}`)
  return unwrap(resp, '加载新闻事后兑现统计失败')
}

export async function fetchNewsKeywordWatches(): Promise<KeywordWatchView[]> {
  const resp = await api.get<ApiEnvelope<KeywordWatchView[]>>('/news-radar/keywords')
  return unwrap(resp, '加载自定义关键词监控失败')
}

export async function addNewsKeywordWatch(keyword: string, label?: string): Promise<KeywordWatchView[]> {
  const resp = await api.post<ApiEnvelope<KeywordWatchView[]>>('/news-radar/keywords', { keyword, label })
  return unwrap(resp, '添加自定义关键词失败')
}

export async function deleteNewsKeywordWatch(id: number): Promise<KeywordWatchView[]> {
  const resp = await api.delete<ApiEnvelope<KeywordWatchView[]>>(`/news-radar/keywords/${id}`)
  return unwrap(resp, '删除自定义关键词失败')
}
