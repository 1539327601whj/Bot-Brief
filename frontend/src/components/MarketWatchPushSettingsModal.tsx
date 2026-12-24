import { useEffect, useState } from 'react'
import { Link } from 'react-router-dom'
import {
  updateMarketWatchPushSettings,
  type MarketWatchPushSettingKey,
  type MarketWatchPushSettings,
} from '../api/marketWatchPushSettings'
import './MarketWatchPushSettingsModal.css'

interface Props {
  open: boolean
  settings: MarketWatchPushSettings | null
  loading: boolean
  isAdmin: boolean
  onUpdated: (next: MarketWatchPushSettings) => void
  onClose: () => void
  onNotify?: (msg: string) => void
}

interface SwitchMeta {
  key: MarketWatchPushSettingKey
  icon: string
  title: string
  schedule: string
  desc: string
}

const SWITCH_ITEMS: SwitchMeta[] = [
  {
    key: 'preMarketPushEnabled',
    icon: '🌅',
    title: '盘前 ETF 作战简报自动推送',
    schedule: '交易日 08:40',
    desc: '汇总昨收至今隔夜外盘、五源重磅快讯与 30 只主流 ETF 长短线分级策略。',
  },
  {
    key: 'auctionAlertPushEnabled',
    icon: '⚠️',
    title: '集合竞价防追高预警推送',
    schedule: '交易日 09:26',
    desc: '核验今早盘前看好 ETF 的开盘竞价与实时溢价，仅在大幅高开或高溢价透支时预警。',
  },
  {
    key: 'intradayMiddayPushEnabled',
    icon: '☀️',
    title: '盘中午间复盘自动推送',
    schedule: '交易日 11:35',
    desc: '汇总早盘 09:00–11:30 新增五源要闻、ETF 量价态势与 DeepSeek 午间策略。',
  },
  {
    key: 'intradayLatePushEnabled',
    icon: '⚡',
    title: '盘中尾盘决断自动推送',
    schedule: '交易日 14:25',
    desc: '汇总 09:00–14:25 全日盘中催化、盘前预判兑现度与尾盘风控提示。',
  },
  {
    key: 'sentinelPushEnabled',
    icon: '🛡️',
    title: '盘中重磅突发哨兵推送',
    schedule: '交易日 09:25–15:05',
    desc: '遇 L1 级重磅宏观政策突发或核心 ETF ±2.5% 异动伴随焦点快讯时即时推送（每日上限 3 次，需订阅「ETF消息面」）。',
  },
]

export function countEnabledPushSwitches(settings: MarketWatchPushSettings | null): number {
  if (!settings) return 5
  return SWITCH_ITEMS.reduce((acc, item) => acc + (settings[item.key] ? 1 : 0), 0)
}

export default function MarketWatchPushSettingsModal({
  open,
  settings,
  loading,
  isAdmin,
  onUpdated,
  onClose,
  onNotify,
}: Props) {
  const [savingKey, setSavingKey] = useState<string | null>(null)
  const [errorMsg, setErrorMsg] = useState<string>('')

  useEffect(() => {
    if (!open) return
    setErrorMsg('')
    const prevOverflow = document.body.style.overflow
    document.body.style.overflow = 'hidden'
    const onKeyDown = (e: KeyboardEvent) => {
      if (e.key === 'Escape') onClose()
    }
    window.addEventListener('keydown', onKeyDown)
    return () => {
      document.body.style.overflow = prevOverflow
      window.removeEventListener('keydown', onKeyDown)
    }
  }, [open, onClose])

  if (!open) return null

  const readOnly = !isAdmin || Boolean(settings?.readOnly)
  const enabledCount = countEnabledPushSwitches(settings)

  const applyPatch = async (
    patch: Partial<Record<MarketWatchPushSettingKey, boolean>>,
    busyTag: string,
    successText: string,
  ) => {
    if (readOnly || savingKey) return
    setSavingKey(busyTag)
    setErrorMsg('')
    try {
      const res = await updateMarketWatchPushSettings(patch)
      if (res.code === 200 && res.data) {
        onUpdated(res.data)
        onNotify?.(successText)
      } else {
        setErrorMsg(res.message || '保存推送开关失败')
      }
    } catch (err: any) {
      setErrorMsg(err?.response?.data?.message || err?.message || '保存推送开关请求失败')
    } finally {
      setSavingKey(null)
    }
  }

  const handleToggle = (item: SwitchMeta) => {
    if (!settings) return
    const nextVal = !settings[item.key]
    void applyPatch(
      { [item.key]: nextVal },
      item.key,
      `已${nextVal ? '开启' : '关闭'}「${item.title}」`,
    )
  }

  const handleToggleAll = (enableAll: boolean) => {
    void applyPatch(
      {
        preMarketPushEnabled: enableAll,
        auctionAlertPushEnabled: enableAll,
        intradayMiddayPushEnabled: enableAll,
        intradayLatePushEnabled: enableAll,
        sentinelPushEnabled: enableAll,
      },
      enableAll ? 'ALL_ON' : 'ALL_OFF',
      enableAll ? '已全部开启盘前与盘中自动推送' : '已全部关闭盘前与盘中自动推送（页面仍照常生成与归档）',
    )
  }

  return (
    <div
      className="mwps-backdrop"
      role="dialog"
      aria-modal="true"
      aria-labelledby="mwps-modal-title"
      onClick={onClose}
    >
      <div className="mwps-modal" onClick={e => e.stopPropagation()}>
        <header className="mwps-head">
          <div>
            <h3 id="mwps-modal-title" className="mwps-title">
              🔔 盘前 / 盘中信息推送开关
            </h3>
            <p className="mwps-subtitle">
              当前开启 <strong>{enabledCount} / {SWITCH_ITEMS.length}</strong> 项
              {settings != null && (
                <> · 已启用推送渠道 <strong>{settings.enabledChannelCount}</strong> 个</>
              )}
            </p>
          </div>
          <button type="button" className="mwps-close" onClick={onClose} aria-label="关闭推送开关设置">
            ✕
          </button>
        </header>

        <div className="mwps-info-banner">
          ℹ️ <strong>生成与推送已解耦</strong>：关闭任意开关后，系统仍会在交易日按时自动生成简报并保留历史归档，只是不再向你的企微/飞书/钉钉/邮箱发打扰消息；手动点击「推送盘前 / 推送盘中」仍可随时单次发送。
        </div>

        {readOnly && (
          <div className="mwps-notice is-warn">
            公开演示账号仅支持查看开关状态，管理员登录后可实时修改。
          </div>
        )}

        {errorMsg && (
          <div className="mwps-notice is-error" role="alert">
            ⚠️ {errorMsg}
          </div>
        )}

        {loading && !settings ? (
          <div className="mwps-loading">正在读取当前推送开关配置…</div>
        ) : settings ? (
          <div className="mwps-list">
            {SWITCH_ITEMS.map(item => {
              const checked = settings[item.key]
              const busy = savingKey === item.key || savingKey === 'ALL_ON' || savingKey === 'ALL_OFF'
              return (
                <div key={item.key} className={`mwps-item ${checked ? 'is-on' : 'is-off'}`}>
                  <div className="mwps-item-body">
                    <div className="mwps-item-title-row">
                      <span className="mwps-item-icon" aria-hidden="true">{item.icon}</span>
                      <span className="mwps-item-title">{item.title}</span>
                      <span className="mwps-item-time">{item.schedule}</span>
                    </div>
                    <p className="mwps-item-desc">{item.desc}</p>
                  </div>
                  <button
                    type="button"
                    role="switch"
                    aria-checked={checked}
                    aria-label={item.title}
                    disabled={readOnly || Boolean(savingKey)}
                    className={`mwps-switch ${checked ? 'is-checked' : ''}`}
                    onClick={() => handleToggle(item)}
                  >
                    <span className="mwps-switch-thumb" />
                    <span className="mwps-switch-text">
                      {busy ? '…' : checked ? '已开' : '已关'}
                    </span>
                  </button>
                </div>
              )
            })}
          </div>
        ) : null}

        <div className="mwps-links">
          <span>其他关联推送入口：</span>
          <Link to="/channels" onClick={onClose}>管理推送渠道 →</Link>
          <Link to="/portfolio" onClick={onClose}>持仓三时段推送设置 →</Link>
          <Link to="/subscription" onClick={onClose}>订阅主题管理 →</Link>
        </div>

        <footer className="mwps-foot">
          <div className="mwps-foot-left">
            {!readOnly && settings && (
              <>
                <button
                  type="button"
                  className="mwps-btn mwps-btn-danger"
                  disabled={Boolean(savingKey) || enabledCount === 0}
                  onClick={() => handleToggleAll(false)}
                >
                  🔕 全部关闭
                </button>
                <button
                  type="button"
                  className="mwps-btn mwps-btn-secondary"
                  disabled={Boolean(savingKey) || enabledCount === SWITCH_ITEMS.length}
                  onClick={() => handleToggleAll(true)}
                >
                  🔔 全部开启
                </button>
              </>
            )}
          </div>
          <div className="mwps-foot-right">
            {settings?.updatedAt && (
              <span className="mwps-updated">最近保存：{settings.updatedAt}</span>
            )}
            <button type="button" className="mwps-btn mwps-btn-primary" onClick={onClose}>
              完成
            </button>
          </div>
        </footer>
      </div>
    </div>
  )
}
