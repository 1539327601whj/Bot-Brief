import api from '../utils/api'
import { searchEtfCandidates, type EtfSearchCandidate } from './marketPulse'

export { searchEtfCandidates, type EtfSearchCandidate }

export interface ApiEnvelope<T> {
  code: number
  message?: string
  data?: T
}

export interface FeeConfig {
  commissionRate: number
  slippageRate: number
  minCommission: number
  tPlusOne: boolean
  lotSize: number
}

export interface StrategyTemplateItem {
  key: string
  name: string
  category: string
  description: string
  symbols: string[]
  benchmark: string
  params: Record<string, unknown>
  code: string
}

export interface RecommendedEtfOption {
  code: string
  name: string
  category: string
  indexCode: string
  indexName: string
  hasValuation: boolean
}

export interface BacktestMetrics {
  initialCapital: number
  finalValue: number
  totalReturnPct: number
  cagrPct: number | null
  benchmarkReturnPct: number
  benchmarkCagrPct: number | null
  excessReturnPct: number
  equalWeightReturnPct: number
  equalWeightCagrPct: number | null
  maxDrawdownPct: number
  maxDrawdownPeakDate: string | null
  maxDrawdownTroughDate: string | null
  maxDrawdownRecoveryDate: string | null
  maxDrawdownDurationDays: number
  volatilityPct: number | null
  sharpeRatio: number | null
  sortinoRatio: number | null
  calmarRatio: number | null
  tradeCount: number
  buyCount: number
  sellCount: number
  closedRoundCount: number
  winRatePct: number | null
  profitLossRatio: number | null
  totalFee: number
  turnoverPct: number
  avgPositionPct: number
  tradingDays: number
}

export interface EquityPoint {
  date: string
  strategyNav: number
  totalValue: number
  cash: number
  positionPct: number
  drawdownPct: number
  benchmarkNav: number
  equalWeightNav: number
}

export interface SymbolPricePoint {
  date: string
  open?: number
  high?: number
  low?: number
  close: number
}

export interface SymbolPriceSeries {
  code: string
  name: string
  points: SymbolPricePoint[]
}

export interface BacktestTradeItem {
  id: number
  date: string
  signalDate: string
  code: string
  name: string
  side: 'BUY' | 'SELL'
  price: number
  shares: number
  amount: number
  fee: number
  realizedPnl: number | null
  realizedPnlPct: number | null
  positionWeightAfterPct: number
  cashAfter: number
  reason: string
}

export interface YearlyReturnItem {
  year: number
  strategyReturnPct: number
  benchmarkReturnPct: number
  equalWeightReturnPct: number
  excessReturnPct: number
  maxDrawdownPct: number
  tradeCount: number
}

export interface MonthlyReturnItem {
  year: number
  month: number
  returnPct: number
}

export interface FinalPositionItem {
  code: string
  name: string
  shares: number
  sellable_shares: number
  avg_cost: number
  market_value: number
  weight: number
  unrealized_pnl: number
  unrealized_pnl_pct: number
}

export interface PendingSignalItem {
  kind: string
  code: string
  name: string
  value: number
  signalDate: string
  reason: string
}

export interface BacktestReportPayload {
  strategyName: string
  symbols: string[]
  benchmark: string
  benchmarkName: string
  startDate: string
  endDate: string
  executionMode: 'NEXT_OPEN' | 'SAME_CLOSE'
  params: Record<string, unknown>
  metrics: BacktestMetrics
  equityCurve: EquityPoint[]
  symbolSeries: Record<string, SymbolPriceSeries>
  trades: BacktestTradeItem[]
  yearlyReturns: YearlyReturnItem[]
  monthlyReturns: MonthlyReturnItem[]
  finalPositions: FinalPositionItem[]
  pendingSignals: PendingSignalItem[]
  logs: string[]
  warnings: string[]
  dataNotes?: string[]
}

export interface BacktestRunDetail {
  id: number
  strategyId: number | null
  strategyName: string
  codeSnapshot: string
  codeSha256: string
  symbols: string[]
  benchmark: string
  paramsSnapshot: Record<string, unknown> | null
  feeConfig: FeeConfig
  startDate: string
  endDate: string
  initialCapital: number
  executionMode: 'NEXT_OPEN' | 'SAME_CLOSE'
  status: 'SUCCESS' | 'FAILED'
  metrics: BacktestMetrics | null
  report: BacktestReportPayload | null
  dataNotes: string[]
  errorMessage: string | null
  durationMs: number
  createdAt: string
}

export interface BacktestRunSummary {
  id: number
  strategyId: number | null
  strategyName: string
  codeSha256: string
  symbols: string[]
  benchmark: string
  startDate: string
  endDate: string
  initialCapital: number
  executionMode: 'NEXT_OPEN' | 'SAME_CLOSE'
  status: 'SUCCESS' | 'FAILED'
  metrics: BacktestMetrics | null
  errorMessage: string | null
  durationMs: number
  createdAt: string
}

export interface BacktestBootstrapView {
  templates: StrategyTemplateItem[]
  aiPromptSpec: string
  recommendedEtfs: RecommendedEtfOption[]
  canExecute: boolean
  demoReadOnly: boolean
  aiAvailable: boolean
  defaultFeeConfig: FeeConfig
  demoSampleRun: BacktestRunDetail | null
}

export interface ValidateStrategyResult {
  valid: boolean
  meta: {
    name?: string
    description?: string
    symbols?: string[]
    benchmark?: string
    params?: Record<string, unknown>
  }
  hasInit: boolean
  onBarArity: number
  warnings: string[]
  error: string | null
  line: number | null
}

export interface PortfolioEtfItem {
  code: string
  name: string
  assetGroup: string
  shares: number
  weightPct: number
}

export interface PaperPositionItem {
  code: string
  name: string
  weightPct: number
  shares: number
  marketValue: number
  unrealizedPnlPct: number
}

export interface PaperSignalAction {
  code: string
  name: string
  action: string
  targetInfo: string
  reason: string
  signalDate: string
}

export interface PaperTradingStateView {
  strategyId: number
  strategyName: string
  enabled: boolean
  lastSignalDate: string | null
  runAt: string | null
  nav: number
  periodReturnPct: number
  maxDrawdownPct: number
  hasActionSignal: boolean
  signalHeadline: string
  targetPositions: PaperPositionItem[]
  recentSignals: PaperSignalAction[]
  pushed: boolean
  pushedChannels: number
  errorMessage: string | null
}

export interface SavedStrategySummary {
  id: number
  name: string
  description: string | null
  symbols: string[]
  benchmark: string
  params: Record<string, unknown> | null
  feeConfig: FeeConfig
  status: string
  paperTradingEnabled: boolean
  latestRunId: number | null
  latestMetrics: BacktestMetrics | null
  lastSignalDate?: string | null
  paperState?: PaperTradingStateView | null
  updatedAt: string | null
}

export interface SavedStrategyDetail extends SavedStrategySummary {
  code: string
  codeSha256: string
  createdAt: string | null
}

export interface SaveStrategyPayload {
  id?: number | null
  name: string
  description?: string
  code: string
  symbols: string[]
  benchmark: string
  params: Record<string, unknown>
  feeConfig: FeeConfig
  paperTradingEnabled?: boolean
}

export interface RunBacktestPayload {
  strategyId?: number | null
  strategyName: string
  code: string
  symbols: string[]
  benchmark: string
  startDate: string
  endDate: string
  initialCapital: number
  executionMode: 'NEXT_OPEN' | 'SAME_CLOSE'
  params: Record<string, unknown>
  feeConfig: FeeConfig
}

export interface AiGenerateResponse {
  code: string
  explanation: string
  meta: ValidateStrategyResult['meta']
  valid: boolean
  validationWarning: string | null
}

export async function fetchBacktestBootstrap() {
  const res = await api.get<ApiEnvelope<BacktestBootstrapView>>('/strategy-backtest/bootstrap')
  return res.data
}

export async function validateStrategyCode(code: string) {
  const res = await api.post<ApiEnvelope<ValidateStrategyResult>>('/strategy-backtest/validate', { code })
  return res.data
}

export async function runStrategyBacktest(payload: RunBacktestPayload) {
  const res = await api.post<ApiEnvelope<BacktestRunDetail>>('/strategy-backtest/run', payload, {
    timeout: 90000,
  })
  return res.data
}

export async function listSavedStrategies() {
  const res = await api.get<ApiEnvelope<SavedStrategySummary[]>>('/strategy-backtest/strategies')
  return res.data
}

export async function getSavedStrategy(id: number) {
  const res = await api.get<ApiEnvelope<SavedStrategyDetail>>(`/strategy-backtest/strategies/${id}`)
  return res.data
}

export async function saveStrategyApi(payload: SaveStrategyPayload) {
  const res = await api.post<ApiEnvelope<SavedStrategyDetail>>('/strategy-backtest/strategies', payload)
  return res.data
}

export async function deleteSavedStrategyApi(id: number) {
  const res = await api.delete<ApiEnvelope<{ deleted: boolean; id: number }>>(`/strategy-backtest/strategies/${id}`)
  return res.data
}

export async function listBacktestRuns(strategyId?: number | null, limit = 20) {
  const params: Record<string, unknown> = { limit }
  if (strategyId != null) params.strategyId = strategyId
  const res = await api.get<ApiEnvelope<BacktestRunSummary[]>>('/strategy-backtest/runs', { params })
  return res.data
}

export async function getBacktestRun(id: number) {
  const res = await api.get<ApiEnvelope<BacktestRunDetail>>(`/strategy-backtest/runs/${id}`)
  return res.data
}

export async function generateStrategyWithAi(prompt: string, currentCode?: string, symbols?: string[]) {
  const res = await api.post<ApiEnvelope<AiGenerateResponse>>(
    '/strategy-backtest/ai-generate',
    { prompt, currentCode, symbols },
    { timeout: 90000 },
  )
  return res.data
}

export async function fetchPortfolioEtfs() {
  const res = await api.get<ApiEnvelope<PortfolioEtfItem[]>>('/strategy-backtest/portfolio-etfs')
  return res.data
}

export async function togglePaperTradingApi(id: number, enabled: boolean) {
  const res = await api.put<ApiEnvelope<SavedStrategyDetail>>(
    `/strategy-backtest/strategies/${id}/paper-toggle`,
    null,
    { params: { enabled } },
  )
  return res.data
}

export async function runPaperTradingNowApi(id: number, push = false) {
  const res = await api.post<ApiEnvelope<PaperTradingStateView>>(
    `/strategy-backtest/strategies/${id}/paper-run`,
    null,
    { params: { push }, timeout: 90000 },
  )
  return res.data
}

export interface PaperNavPoint {
  tradeDate: string
  nav: number
  benchmarkNav: number | null
  cumReturnPct: number
  benchmarkReturnPct: number
  excessReturnPct: number
  dailyReturnPct: number
  positionSummary: string | null
}

export interface PaperNavCurveView {
  strategyId: number
  strategyName: string
  benchmarkCode: string
  trackedDays: number
  latestReturnPct: number
  latestBenchmarkReturnPct: number
  latestExcessReturnPct: number
  points: PaperNavPoint[]
}

export async function fetchPaperNavCurveApi(id: number, days = 120) {
  const res = await api.get<ApiEnvelope<PaperNavCurveView>>(
    `/strategy-backtest/strategies/${id}/paper-nav`,
    { params: { days } },
  )
  return res.data
}
