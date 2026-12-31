import api from '../utils/api'

export type UsSignalTag = 'STRONG_UP' | 'STRONG_DOWN' | 'RELATIVE_STRONG' | 'NORMAL'
export type UsObservationTier = 'OPPORTUNITY' | 'AVOID' | 'WAIT_CONFIRM'
export type UsValidationStatus =
  | 'PRE_OPEN'
  | 'CONTINUING'
  | 'STILL_WEAK'
  | 'REVERSED_UP'
  | 'INVALIDATED'
  | 'PENDING'

export interface UsQuoteItem {
  symbol: string | null
  ticker: string
  name: string
  bucket: 'INDEX' | 'SECTOR_SPDR' | 'THEMATIC' | 'CONTROL'
  marketExposure: string
  closePrice: number | null
  prevClose: number | null
  pctChange: number | null
  excessVsSpxPp: number | null
  excessVsIxicPp: number | null
  quoteSource: string | null
  regularSessionDate: string | null
  regularSessionTimeEt: string | null
  afterHoursPrice: number | null
  afterHoursPct: number | null
  afterHoursTimeEt: string | null
  afterHoursPhase: string | null
  afterHoursCapturedAt: string | null
  volatilityStatus: 'OK' | 'SUSPENDED' | 'INSUFFICIENT' | null
  sampleStd60dPp: number | null
  zScore60d: number | null
  volatilityNote: string | null
  missingReason: string | null
}

export interface RankedMoverItem {
  quote: UsQuoteItem
  signalTag: UsSignalTag
  signalLabel: string
  peerConsensus: string
  peerSummary: string
  reasonTier: 'REPORTED_CAUSE' | 'CONCURRENT_RELATED' | 'PENDING_VERIFY'
  reasonTierLabel: string
  reasonSummary: string
  evidenceIds: string[]
}

export interface AfterHoursAlertItem {
  ticker: string
  name: string
  regularClose: number | null
  afterHoursPrice: number | null
  afterHoursPct: number | null
  afterHoursTimeEt: string | null
  afterHoursPhase: string | null
  capturedAt: string | null
  triggerReason: string
  affectedThemes: string[]
  affectedEtfs: string[]
  evidenceIds: string[]
}

export interface NewsEvidenceItem {
  evidenceId: string
  title: string
  summary: string
  source: string
  evidenceClass: 'OFFICIAL' | 'MEDIA' | 'AGGREGATOR'
  evidenceClassLabel: string
  url: string | null
  eventTime: string | null
  disclosedAt: string | null
  publishedAt: string | null
  ingestedAt: string | null
  matchedTickers: string[]
  matchedThemes: string[]
}

export interface EtfTimelineCheck {
  etfCode: string
  etfName: string
  prevClose: number | null
  openPrice: number | null
  openSource: string | null
  openCapturedAt: string | null
  openGapPct: number | null
  openPremiumPct: number | null
  price1000: number | null
  price1000Time: string | null
  price1000Source: string | null
  ret1000VsOpenPct: number | null
  turnover1000Yuan: number | null
  latestPrice: number | null
  latestTime: string | null
  latestIsIntraday: boolean
  closePrice: number | null
  closeStatus: 'PENDING' | 'SETTLED'
  intradayRetPct: number | null
  fullDayRetPct: number | null
  benchmarkFullDayPct: number | null
  validationStatus: UsValidationStatus
  validationLabel: string
  validationNote: string
}

export interface ThemeObservationCard {
  themeKey: string
  themeName: string
  tier: UsObservationTier
  tierLabel: string
  direction: 'BULLISH' | 'BEARISH' | 'NEUTRAL'
  activeWindowLabel: string
  couplingStrength: 'STRONG' | 'MEDIUM' | 'WEAK'
  couplingLabel: string
  transmissionMechanism: string
  overseasSummary: string
  purityNote: string
  reverseScenario: string
  confirmCondition: string
  invalidateCondition: string
  domesticNote: string
  reasonTier: 'REPORTED_CAUSE' | 'CONCURRENT_RELATED' | 'PENDING_VERIFY'
  reasonTierLabel: string
  evidenceIds: string[]
  etfChecks: EtfTimelineCheck[]
  cardValidationStatus: UsValidationStatus
  cardValidationLabel: string
  cardValidationNote: string
}

export interface HolidayThemeMove {
  ticker: string
  name: string
  cumulativePct: number | null
  lastNightPct: number | null
  reversed: boolean
  note: string
}

export interface HolidayWindowSummary {
  multiNight: boolean
  usTradeDates: string[]
  missingUsDates: string[]
  hasReversal: boolean
  summaryNote: string | null
  keyMoves: HolidayThemeMove[]
}

export interface UsHistorySlot {
  targetATradeDate: string
  latestUsTradeDate: string | null
  versionNo: number
  usMarketClosed: boolean
  aiGenerated: boolean
  opportunityCount: number
  avoidCount: number
  waitCount: number
  generatedAt: string | null
}

export interface VerificationBucketStat {
  bucket: string
  label: string
  distinctDays: number
  sampleCount: number
  sufficientSample: boolean
  openGapWinRatePct: number | null
  openGapMedianPct: number | null
  settled1000Count: number
  ret1000MedianPct: number | null
  settledCloseCount: number
  intradayMedianPct: number | null
  fullDayMedianPct: number | null
  excessVsCsi300MedianPct: number | null
}

export interface VerificationOutcomeRow {
  targetATradeDate: string
  etfCode: string
  etfName: string
  dedupBucket: string
  dedupBucketLabel: string
  themeCount: number
  openGapPct: number | null
  ret1000VsOpenPct: number | null
  intradayRetPct: number | null
  fullDayRetPct: number | null
  csi300FullDayPct: number | null
  closeStatus: string
  validationLabel: string | null
}

export interface VerificationLedgerView {
  lookbackDays: number
  totalDistinctSamples: number
  buckets: VerificationBucketStat[]
  recentOutcomes: VerificationOutcomeRow[]
  summaryNote: string
}

export interface PreMarketUsOvernightExcerpt {
  briefingId: number | null
  targetATradeDate: string
  latestUsTradeDate: string | null
  usMarketClosed: boolean
  infoCutoffAt: string | null
  headline: string | null
  summaryLines: string[]
  opportunityCount: number
  avoidCount: number
  afterHoursAlertCount: number
}

export interface UsOvernightBriefingView {
  available: boolean
  briefingId: number | null
  versionNo: number
  stage: string | null
  targetATradeDate: string
  latestUsTradeDate: string | null
  sourceUsDates: string[]
  usMarketClosed: boolean
  usClosedReason: string | null
  infoCutoffAt: string | null
  latestVerifyAt: string | null
  latestVerifyIsIntraday: boolean
  ruleVersion: string
  headlineSummary: string | null
  holidayWindow: HolidayWindowSummary | null
  benchmarks: UsQuoteItem[]
  sectorTopUp: RankedMoverItem[]
  sectorTopDown: RankedMoverItem[]
  allSectors: RankedMoverItem[]
  thematicTopUp: RankedMoverItem[]
  thematicTopDown: RankedMoverItem[]
  allThematics: RankedMoverItem[]
  controls: UsQuoteItem[]
  afterHoursAlerts: AfterHoursAlertItem[]
  evidences: NewsEvidenceItem[]
  opportunityCards: ThemeObservationCard[]
  avoidCards: ThemeObservationCard[]
  waitCards: ThemeObservationCard[]
  summaryMarkdown: string | null
  aiGenerated: boolean
  pushedAt: string | null
  pushedExcerptText: string | null
  generatedAt: string | null
  recentHistory: UsHistorySlot[]
  verificationLedger: VerificationLedgerView | null
  disclaimer: string
}

export interface OutcomeRefreshResponse {
  targetATradeDate: string
  phase: string
  capturedAt: string
  updatedCount: number
  pendingCloseCount: number
  summary: string
}

export interface UsOvernightPushResponse {
  sentChannels: number
  failedChannels: number
  title: string
  summary: string
  markdown: string
}

export async function fetchUsOvernightBriefing(params?: { date?: string; usDate?: string }) {
  const res = await api.get<{ code: number; message?: string; data?: UsOvernightBriefingView }>(
    '/us-overnight/latest',
    { params },
  )
  return res.data
}

export async function generateUsOvernightBriefing(date?: string) {
  const params = date ? { date } : undefined
  const res = await api.post<{ code: number; message?: string; data?: UsOvernightBriefingView }>(
    '/us-overnight/generate',
    null,
    { params, timeout: 65_000 },
  )
  return res.data
}

export async function refreshUsOvernightOutcomes(date?: string) {
  const params = date ? { date } : undefined
  const res = await api.post<{ code: number; message?: string; data?: OutcomeRefreshResponse }>(
    '/us-overnight/refresh-outcomes',
    null,
    { params },
  )
  return res.data
}

export async function pushUsOvernightBriefing(date?: string) {
  const params = date ? { date } : undefined
  const res = await api.post<{ code: number; message?: string; data?: UsOvernightPushResponse }>(
    '/us-overnight/push',
    null,
    { params },
  )
  return res.data
}
