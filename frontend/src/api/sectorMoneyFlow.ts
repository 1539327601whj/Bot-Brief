import api from '../utils/api'

export type SectorFlowMode = 'LIVE' | 'HISTORY' | 'FALLBACK_HISTORY'

export type SectorQuadrantCode =
  | 'RESONANCE_UP'
  | 'DIVERGE_DISTRIBUTE'
  | 'DIP_ACCUMULATE'
  | 'PANIC_OUTFLOW'
  | 'NEUTRAL'

export type SectorPersistenceCode =
  | 'STRONG_SUSTAINED'
  | 'SECTOR_ONLY_PULSE'
  | 'ETF_ACCUMULATING'
  | 'SUSTAINED_OUTFLOW'
  | 'NEUTRAL'

export interface RelatedFlagshipEtf {
  code: string
  name: string
  sector: string
  netFlow3dYi?: number | null
  netFlow5dYi?: number | null
  netFlow10dYi?: number | null
  flowStreakDays?: number | null
  flowAsOfDate?: string | null
}

export interface SectorFlowItem {
  sectorCode: string
  sectorName: string
  inflowYi: number | null
  outflowYi: number | null
  netYi: number | null
  netRatioPct: number | null
  pctChange: number | null
  leaderSymbol: string | null
  leaderName: string | null
  leaderPctChange: number | null
  quadrantCode: SectorQuadrantCode
  quadrantLabel: string
  net3dYi: number | null
  net5dYi: number | null
  net10dYi: number | null
  streakDays: number
  turnPositive: boolean
  relatedEtfs: RelatedFlagshipEtf[]
  etfNetFlow5dYi?: number | null
  etfFlowStreakDays?: number | null
  etfFlowAsOfDate?: string | null
  persistenceCode?: SectorPersistenceCode | null
  persistenceLabel?: string | null
}

export interface SectorFlowSnapshot {
  mode: SectorFlowMode
  tradeDate: string
  capturedAt: string
  sourceLabel: string
  archivedToday: boolean
  archivedDaysCount: number
  historyDates: string[]
  totalInflowCount: number
  totalOutflowCount: number
  totalNetYi: number | null
  topInflowSector: SectorFlowItem | null
  topOutflowSector: SectorFlowItem | null
  streakSectors: SectorFlowItem[]
  turnPositiveSectors: SectorFlowItem[]
  inflowTop: SectorFlowItem[]
  outflowTop: SectorFlowItem[]
  allSectors: SectorFlowItem[]
  degradationNote: string | null
  methodologyNote: string
}

export interface SectorHistoryPoint {
  tradeDate: string
  inflowYi: number | null
  outflowYi: number | null
  netYi: number | null
  netRatioPct: number | null
  pctChange: number | null
  leaderName: string | null
}

export interface SectorHistoryView {
  sectorCode: string
  sectorName: string
  relatedEtfs: RelatedFlagshipEtf[]
  sum5dYi: number | null
  sum10dYi: number | null
  sum20dYi: number | null
  streakDays: number
  points: SectorHistoryPoint[]
}

export interface SectorArchiveResult {
  tradeDate: string
  savedCount: number
  capturedAt: string
  message: string
}

export async function fetchSectorMoneyFlow(date?: string, refresh = false) {
  const params: Record<string, string | boolean> = {}
  if (date) params.date = date
  if (refresh) params.refresh = true
  const res = await api.get<{ code: number; message?: string; data?: SectorFlowSnapshot }>(
    '/market-pulse/sector-flow',
    { params, timeout: 15_000 },
  )
  return res.data
}

export async function fetchSectorMoneyFlowHistory(sectorCode: string, days = 30) {
  const res = await api.get<{ code: number; message?: string; data?: SectorHistoryView }>(
    '/market-pulse/sector-flow/history',
    { params: { sectorCode, days }, timeout: 15_000 },
  )
  return res.data
}

export async function archiveSectorMoneyFlow() {
  const res = await api.post<{ code: number; message?: string; data?: SectorArchiveResult }>(
    '/market-pulse/sector-flow/archive',
    null,
    { timeout: 20_000 },
  )
  return res.data
}
