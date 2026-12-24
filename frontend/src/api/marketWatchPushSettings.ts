import api from '../utils/api'

export interface MarketWatchPushSettings {
  preMarketPushEnabled: boolean
  auctionAlertPushEnabled: boolean
  intradayMiddayPushEnabled: boolean
  intradayLatePushEnabled: boolean
  sentinelPushEnabled: boolean
  readOnly: boolean
  enabledChannelCount: number
  updatedAt: string | null
}

export type MarketWatchPushSettingKey =
  | 'preMarketPushEnabled'
  | 'auctionAlertPushEnabled'
  | 'intradayMiddayPushEnabled'
  | 'intradayLatePushEnabled'
  | 'sentinelPushEnabled'

export type UpdateMarketWatchPushSettingsPayload = Partial<
  Record<MarketWatchPushSettingKey, boolean>
>

export async function fetchMarketWatchPushSettings() {
  const res = await api.get<{ code: number; message?: string; data?: MarketWatchPushSettings }>(
    '/market-pulse/push-settings',
  )
  return res.data
}

export async function updateMarketWatchPushSettings(payload: UpdateMarketWatchPushSettingsPayload) {
  const res = await api.put<{ code: number; message?: string; data?: MarketWatchPushSettings }>(
    '/market-pulse/push-settings',
    payload,
  )
  return res.data
}
