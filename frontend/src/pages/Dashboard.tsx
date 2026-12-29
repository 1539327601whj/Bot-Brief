import type React from 'react'
import { useCallback, useEffect, useMemo, useRef, useState } from 'react'
import { createPortal } from 'react-dom'
import { Link } from 'react-router-dom'
import MarketMarkdown from '../components/MarketMarkdown'
import {
  EditionSvgIcon,
  IconAiChat,
  IconAlertTriangle,
  IconArrowRight,
  IconCalendar,
  IconChannels,
  IconCheckCircle,
  IconChevronDown,
  IconClock,
  IconClose,
  IconCodeLookup,
  IconContentGrowth,
  IconFlame,
  IconFocus,
  IconMarketPulse,
  IconNotifications,
  IconReports,
  IconShopAnalytics,
  IconSparkles,
  IconStockPick,
  IconSubscription,
} from '../components/Icons'
import dayjs, { parseBeijing } from '../utils/dayjs'
import api, { isSessionChangedError } from '../utils/api'
import { getReportEditionInfo, reportIsOnDate, reportSlotStamp } from '../utils/reportEdition'
import { coversWeekday, weekdayRangeLabel, weekdaysOf } from '../utils/weekdays'
import { useAuth } from '../context/AuthContext'
import DemoNotice from '../components/DemoNotice'
import InvestmentCockpitStrip from '../components/InvestmentCockpitStrip'
import { demoPushLogs, demoSubscription, demoTodayStatus } from '../demo/fixtures'
import GenerationMissList from '../components/GenerationMissList'
import {
  dispatchKeyOf,
  HOME_ALERT_PREVIEW,
  HOME_MISS_PREVIEW,
  progressTone,
  previewGenerationMisses,
  pushKindFromDispatchKey,
  slotEmptyHint,
  todayStatusNeedsLiveRefresh,
  visibleGenerationMisses,
  type TodayProgress,
  type TopicProgressItem,
} from '../utils/pushDisplay'
import { AI_TECH_DIGEST, ETF_DIGEST, MARKET_PULSE_DIGEST, isDigestTopic, topicSiteVisible } from '../utils/topicVisibility'
import { lockBodyScroll } from '../utils/viewScroll'
import './Dashboard.css'

interface Report {
  id: number
  edition: string
  title: string
  summary: string
  content?: string
  createdAt: string
  displayTime?: string
  reportDate?: string
}

interface DashboardStats {
  todayCount: number
  totalCount: number
  hotTags: string[]
  nextPushAt: string
}

interface TopicScheduleItem {
  topic: string
  enabled: boolean
  time?: string
  weekdayFrom?: number
  weekdayTo?: number
  channelIds?: number[]
  siteVisible?: boolean
}

interface Subscription {
  enabled: boolean
  receiveTime?: string
  preferenceFields?: string[]
  morningEnabled?: boolean
  morningTime?: string
  eveningEnabled?: boolean
  eveningTime?: string
  topicSchedules?: {
    items?: TopicScheduleItem[]
    morning?: TopicScheduleItem[]
    evening?: TopicScheduleItem[]
  }
}

interface PushLog {
  id: number
  reportId: number
  channelId: number
  channelType: string
  status: 'success' | 'failed'
  errorMessage: string | null
  dispatchKey?: string | null
  dispatch_key?: string | null
  pushedAt: string
}

type EditionKey = 'morning' | 'evening' | 'market_watch_pulse' | 'market_watch_evening' | 'personal'

function isToday(date?: string) {
  const parsed = parseBeijing(date)
  if (!parsed.isValid()) return false
  return parsed.tz('Asia/Shanghai').format('YYYY-MM-DD') === dayjs.tz().format('YYYY-MM-DD')
}

function isSystemBriefEdition(edition?: string) {
  return edition === 'morning' || edition === 'evening' || edition === 'personal'
}

function allScheduleItems(subscription?: Subscription | null): TopicScheduleItem[] {
  const schedules = subscription?.topicSchedules
  return schedules?.items?.length
    ? schedules.items
    : [...(schedules?.morning || []), ...(schedules?.evening || [])]
}

function subscriptionItems(subscription?: Subscription | null): TopicScheduleItem[] {
  return allScheduleItems(subscription).filter(item => item.enabled)
}

function uniqueTimes(items: TopicScheduleItem[]) {
  return [...new Set(items.map(item => toHHmm(item.time)).filter(time => time !== '--:--'))].sort()
}

function todayIsoWeekday() {
  const sundayBased = dayjs.tz().day()
  return sundayBased === 0 ? 7 : sundayBased
}

function itemsDueToday(items: TopicScheduleItem[]) {
  const today = todayIsoWeekday()
  return items.filter(item => {
    const range = weekdaysOf(item, 1, 7)
    return coversWeekday(range.weekdayFrom, range.weekdayTo, today)
  })
}

function toHHmm(value?: string) {
  if (!value) return '--:--'
  return value.length >= 5 ? value.slice(0, 5) : value
}

function greetingByHour() {
  const h = dayjs.tz().hour()
  if (h < 6) return '夜深了'
  if (h < 12) return '早安'
  if (h < 18) return '午安'
  return '晚上好'
}

interface FetchOutcome<T> {
  ok: boolean
  data: T | null
  sessionChanged?: boolean
  error?: string
}

async function fetchSection<T>(url: string, config?: Record<string, unknown>): Promise<FetchOutcome<T>> {
  try {
    const res = await api.get(url, config)
    if (res.data?.code === 200) return { ok: true, data: res.data.data as T }
    return { ok: false, data: null, error: res.data?.message || '服务返回异常' }
  } catch (err) {
    if (isSessionChangedError(err)) return { ok: false, data: null, sessionChanged: true }
    const candidate = err as { response?: { data?: { message?: string } }; message?: string }
    return { ok: false, data: null, error: candidate?.response?.data?.message || candidate?.message || '网络请求失败' }
  }
}

async function safeGet<T>(url: string, config?: Record<string, unknown>): Promise<T | null> {
  const res = await fetchSection<T>(url, config)
  return res.ok ? res.data : null
}

function firstByEdition(reports: Report[] | undefined, edition: string) {
  return reports?.find(report => report.edition === edition) || null
}

async function latestPublicReport(edition: string): Promise<FetchOutcome<Report>> {
  const latest = await fetchSection<Report>('/reports/latest', { params: { edition } })
  if (latest.sessionChanged) return latest
  if (latest.ok && latest.data) return latest
  const page = await fetchSection<{ records: Report[] }>('/reports', { params: { edition, page: 1, size: 1 } })
  if (page.sessionChanged) return { ok: false, data: null, sessionChanged: true }
  if (page.ok) return { ok: true, data: page.data?.records?.[0] || null }
  return { ok: false, data: null, error: page.error || latest.error }
}

function DashboardSkeleton() {
  return (
    <div className="dashboard-new" role="status" aria-label="正在加载首页概览">
      <div className="dash-skeleton-hero">
        <div className="dash-skeleton-col">
          <div className="ui-skeleton" style={{ width: 180, height: 14 }} />
          <div className="ui-skeleton" style={{ width: 290, height: 32 }} />
          <div className="ui-skeleton" style={{ width: 420, maxWidth: '100%', height: 16 }} />
        </div>
        <div className="dash-skeleton-stats">
          <div className="ui-skeleton" style={{ height: 84, borderRadius: 16 }} />
          <div className="ui-skeleton" style={{ height: 84, borderRadius: 16 }} />
          <div className="ui-skeleton" style={{ height: 84, borderRadius: 16 }} />
        </div>
      </div>
      <div className="dash-skeleton-quick">
        <div className="ui-skeleton" style={{ height: 78, borderRadius: 16 }} />
        <div className="ui-skeleton" style={{ height: 78, borderRadius: 16 }} />
        <div className="ui-skeleton" style={{ height: 78, borderRadius: 16 }} />
        <div className="ui-skeleton" style={{ height: 78, borderRadius: 16 }} />
      </div>
      <div className="overview-main-grid">
        <div className="ui-skeleton" style={{ height: 220, borderRadius: 20 }} />
        <div className="ui-skeleton" style={{ height: 220, borderRadius: 20 }} />
        <div className="ui-skeleton" style={{ height: 220, borderRadius: 20 }} />
      </div>
    </div>
  )
}

function QuickLaunchBar({ canSeePublicDigest }: { canSeePublicDigest: boolean }) {
  const entries: Array<{
    to: string
    title: string
    desc: string
    tone: 'indigo' | 'teal' | 'amber' | 'violet'
    icon: React.ReactNode
  }> = canSeePublicDigest
    ? [
        {
          to: '/market-watch',
          title: '市场观察',
          desc: '大盘实时脉搏与核心 ETF 消息面研判',
          tone: 'teal',
          icon: <IconMarketPulse size={19} />,
        },
        {
          to: '/stock-pick',
          title: '低估精选',
          desc: 'ETF 四维策略锚点与个股长期防夕阳核对',
          tone: 'indigo',
          icon: <IconStockPick size={19} />,
        },
        {
          to: '/code-lookup',
          title: '代码查询',
          desc: '个股 / ETF / 指数规则结论与六维诊断',
          tone: 'amber',
          icon: <IconCodeLookup size={19} />,
        },
        {
          to: '/chat',
          title: 'AI 简报问答',
          desc: '跨科技日报与行情归档检索并连续追问',
          tone: 'violet',
          icon: <IconAiChat size={19} />,
        },
      ]
    : [
        {
          to: '/reports',
          title: '历史简报',
          desc: '按日期与关键词检索你的定制化归档日报',
          tone: 'indigo',
          icon: <IconReports size={19} />,
        },
        {
          to: '/chat',
          title: 'AI 简报问答',
          desc: '基于已生成简报上下文的智能问答与追问',
          tone: 'violet',
          icon: <IconAiChat size={19} />,
        },
        {
          to: '/content-growth',
          title: '内容增长',
          desc: '短视频作品表现追踪、爆款拆解与选题建议',
          tone: 'teal',
          icon: <IconContentGrowth size={19} />,
        },
        {
          to: '/shop-analytics',
          title: '店铺分析',
          desc: '日常经营指标汇总、商品诊断与行动建议',
          tone: 'amber',
          icon: <IconShopAnalytics size={19} />,
        },
      ]

  return (
    <div className="quick-launch-grid" aria-label="核心工作区快捷入口">
      {entries.map(entry => (
        <Link key={entry.to} to={entry.to} className={`quick-launch-card tone-${entry.tone}`}>
          <div className="quick-launch-icon">{entry.icon}</div>
          <div className="quick-launch-body">
            <div className="quick-launch-head">
              <h3>{entry.title}</h3>
              <span className="quick-launch-arrow" aria-hidden="true"><IconArrowRight size={14} /></span>
            </div>
            <p>{entry.desc}</p>
          </div>
        </Link>
      ))}
    </div>
  )
}

function ReportMiniCard({ report, edition, emptyHint, displayTime, topics, actionTo, actionLabel }: {
  report: Report | null
  edition: EditionKey
  emptyHint?: string
  displayTime?: string
  topics?: string[]
  actionTo?: string
  actionLabel?: string
}) {
  const [expanded, setExpanded] = useState(false)
  const info = getReportEditionInfo(edition, report?.displayTime || displayTime, report?.title, topics)
  const fresh = reportIsOnDate(report)
  const reportDate = report?.reportDate || (report ? dayjs(report.createdAt).format('YYYY-MM-DD') : '')

  return (
    <div className={`overview-card report-mini-card ${fresh ? 'is-fresh' : ''}`}>
      <div className="overview-card-header">
        <div className="overview-card-title">
          <span className="card-icon-badge"><EditionSvgIcon edition={edition} size={16} /></span>
          <span>{info.label}</span>
          {report && fresh && <span className="fresh-pill">今日已更新</span>}
        </div>
        {report && (
          <Link to={`/report/${report.id}`} className="section-link">
            <span>详情</span>
            <IconArrowRight size={13} />
          </Link>
        )}
      </div>

      {!report ? (
        <div className="overview-empty-box">
          <span className="overview-empty-title">今日暂无内容</span>
          <small>{emptyHint || `预计 ${info.expectedLabel} 生成推送`}</small>
          {actionTo && actionLabel && (
            <Link to={actionTo} className="empty-inline-btn">
              <span>{actionLabel}</span>
              <IconArrowRight size={13} />
            </Link>
          )}
        </div>
      ) : (
        <>
          <div className="report-card-meta">
            <span className={info.className}>{info.shortLabel}</span>
            <span className="meta-clock"><IconClock size={12} /> {reportSlotStamp(report)}</span>
            {!fresh && <span className="stale-badge">最近一期</span>}
          </div>
          <h3 className="overview-report-title">
            <Link to={`/report/${report.id}`}>{report.title}</Link>
          </h3>
          {!fresh && (
            <div className="today-card-stale-hint">今日尚未生成，当前展示 {reportDate} 的最近一期</div>
          )}
          <div className={`today-card-body ${expanded ? 'expanded' : ''}`}>
            <MarketMarkdown>{expanded ? (report.content || report.summary) : report.summary}</MarketMarkdown>
          </div>
          <div className="report-mini-actions">
            <button
              type="button"
              className={`today-card-toggle ${expanded ? 'is-open' : ''}`}
              onClick={() => setExpanded(v => !v)}
            >
              <span>{expanded ? '收起预览' : '展开阅读'}</span>
              <IconChevronDown size={13} />
            </button>
          </div>
        </>
      )}
    </div>
  )
}

function FocusCard({ report }: { report: Report | null }) {
  if (!report) {
    return (
      <div className="overview-card focus-card">
        <div className="overview-card-header">
          <div className="overview-card-title">
            <span className="card-icon-badge teal"><IconFocus size={16} /></span>
            <span>今日重点</span>
          </div>
          <Link to="/subscription" className="section-link">
            <span>订阅设置</span>
            <IconArrowRight size={13} />
          </Link>
        </div>
        <div className="overview-empty-box">
          <span className="overview-empty-title">等待今日报告入库</span>
          <small>到订阅时刻后将自动提炼并展示今日重点摘要</small>
        </div>
      </div>
    )
  }

  const info = getReportEditionInfo(report.edition, report.displayTime, report.title)
  const fresh = reportIsOnDate(report)
  return (
    <div className="overview-card focus-card">
      <div className="overview-card-header">
        <div className="overview-card-title">
          <span className="card-icon-badge teal"><IconFocus size={16} /></span>
          <span>今日重点</span>
          {fresh && <span className="fresh-pill">最新</span>}
        </div>
        <Link to={`/report/${report.id}`} className="section-link">
          <span>全文详情</span>
          <IconArrowRight size={13} />
        </Link>
      </div>
      <div className="report-card-meta">
        <span className={info.className}>{info.label}</span>
        <span className="meta-clock"><IconClock size={12} /> {reportSlotStamp(report)}</span>
        {!fresh && <span className="stale-badge">最近一期</span>}
      </div>
      <h2 className="focus-title">
        <Link to={`/report/${report.id}`}>{report.title}</Link>
      </h2>
      <div className="focus-summary"><MarketMarkdown>{report.summary}</MarketMarkdown></div>
    </div>
  )
}

function SubscriptionCard({ subscription, progress }: { subscription: Subscription | null; progress: TopicProgressItem[] }) {
  if (!subscription) {
    return (
      <div className="overview-card">
        <div className="overview-card-header">
          <div className="overview-card-title">
            <span className="card-icon-badge"><IconSubscription size={16} /></span>
            <span>我的订阅</span>
          </div>
          <Link to="/subscription" className="section-link">
            <span>去设置</span>
            <IconArrowRight size={13} />
          </Link>
        </div>
        <div className="overview-empty-box">
          <span className="overview-empty-title">暂未读取到订阅配置</span>
          <small>登录后可查看和配置关注主题及推送时刻</small>
        </div>
      </div>
    )
  }

  const items = subscriptionItems(subscription)
  const configured = allScheduleItems(subscription)
  const fields = [...new Set(items.map(item => item.topic))]
  const times = uniqueTimes(items)
  const days = [...new Set(items.map(item => {
    const range = weekdaysOf(item, 1, 7)
    return weekdayRangeLabel(range.weekdayFrom, range.weekdayTo)
  }))]
  const pushing = items.length > 0
  return (
    <div className="overview-card">
      <div className="overview-card-header">
        <div className="overview-card-title">
          <span className="card-icon-badge"><IconSubscription size={16} /></span>
          <span>我的订阅</span>
        </div>
        <Link to="/subscription" className="section-link">
          <span>管理</span>
          <IconArrowRight size={13} />
        </Link>
      </div>
      <div className="status-list">
        <div className="status-row">
          <span className="status-key">运行状态</span>
          <span className={`sub-status ${pushing ? 'active' : 'inactive'}`}>
            {configured.length === 0 ? '未设置' : pushing ? `${fields.length} 个主题在推送` : '已全部暂停'}
          </span>
        </div>
        <div className="status-row">
          <span className="status-key">推送时刻</span>
          <span className="status-val tabular-nums">{times.length > 0 ? times.join(' / ') : '未设置'}</span>
        </div>
        <div className="status-row">
          <span className="status-key">投递周期</span>
          <span className="status-val">{days.length > 0 ? days.join(' / ') : '未设置'}</span>
        </div>
      </div>
      <div className="preference-tags">
        {fields.length > 0 ? (
          fields.map(field => <span key={field} className="preference-tag">{field}</span>)
        ) : (
          <Link to="/subscription" className="empty-inline-btn">
            <span>去勾选关注主题</span>
            <IconArrowRight size={13} />
          </Link>
        )}
      </div>
      {progress.length > 0 && (
        <div className="topic-progress-list">
          {progress.map(item => (
            <div key={`${item.topic}-${item.time}`} className={`topic-progress ${progressTone(item.status)}`}>
              <div className="topic-progress-head">
                <span className="tabular-nums">{item.time} · {item.topic}</span>
                <strong>{item.label}</strong>
              </div>
              <small>{item.message}</small>
            </div>
          ))}
        </div>
      )}
    </div>
  )
}

function PushStatusCard({ logs, todayReports, progress }: { logs: PushLog[]; todayReports: Report[]; progress: TodayProgress }) {
  const todayLogs = logs.filter(log => isToday(log.pushedAt))
  const failed = todayLogs.filter(log => log.status === 'failed')
  const latest = todayLogs[0]
  const readyBriefs = todayReports.filter(report => isSystemBriefEdition(report.edition))
  const success = todayLogs.filter(log => log.status === 'success').length
  const misses = visibleGenerationMisses(progress)
  const previewMisses = previewGenerationMisses(progress)
  const recordsTo = misses.length > 0 ? '/notifications?filter=unwritten' : '/notifications'

  const healthPercent = todayLogs.length > 0
    ? Math.round((success / todayLogs.length) * 100)
    : (misses.length === 0 ? 100 : 0)
  const hasIssue = failed.length > 0 || misses.length > 0

  return (
    <div className="overview-card">
      <div className="overview-card-header">
        <div className="overview-card-title">
          <span className={`card-icon-badge ${hasIssue ? 'amber' : 'teal'}`}>
            <IconNotifications size={16} />
          </span>
          <span>今日推送状态</span>
        </div>
        <Link to={recordsTo} className="section-link">
          <span>通知记录</span>
          <IconArrowRight size={13} />
        </Link>
      </div>

      <div className="push-health-bar-wrap">
        <div className="push-health-meta">
          <span>投递健康度</span>
          <strong className={`tabular-nums ${hasIssue ? 'is-warn' : 'is-ok'}`}>
            {todayLogs.length > 0 ? `${healthPercent}% 成功` : (hasIssue ? '存在待处理项' : '待投递 / 正常')}
          </strong>
        </div>
        <div className="push-health-track" aria-hidden="true">
          <div
            className={`push-health-fill ${hasIssue ? 'is-warn' : 'is-ok'}`}
            style={{ width: `${Math.max(todayLogs.length > 0 ? healthPercent : (hasIssue ? 35 : 100), 8)}%` }}
          />
        </div>
      </div>

      <div className="push-summary-grid push-summary-grid-4">
        <div><strong className="tabular-nums">{todayLogs.length}</strong><span>今日投递</span></div>
        <div><strong className="tabular-nums">{success}</strong><span>成功</span></div>
        <div className={failed.length > 0 ? 'danger-text' : ''}><strong className="tabular-nums">{failed.length}</strong><span>投递失败</span></div>
        <div className={misses.length > 0 ? 'danger-text' : ''}><strong className="tabular-nums">{misses.length}</strong><span>未生成</span></div>
      </div>

      {readyBriefs.length > 0 && (
        <div className="system-push-list">
          {readyBriefs.map(report => {
            const info = getReportEditionInfo(report.edition, report.displayTime, report.title)
            return (
              <div key={report.id} className="status-row">
                <span className="status-key">{info.shortLabel}</span>
                <span className="status-val tabular-nums">按 {reportSlotStamp(report, 'HH:mm')} 展示</span>
              </div>
            )
          })}
        </div>
      )}

      <GenerationMissList
        items={previewMisses}
        title={previewMisses.length > 0 ? '哪条没写成' : undefined}
        footer={misses.length > HOME_MISS_PREVIEW ? (
          <Link to="/notifications?filter=unwritten" className="generation-miss-more">
            还有 {misses.length - HOME_MISS_PREVIEW} 条，去通知记录看全部 →
          </Link>
        ) : misses.length > 0 ? (
          <Link to="/notifications?filter=unwritten" className="generation-miss-more">
            全部未生成记录 →
          </Link>
        ) : null}
      />

      {latest ? (
        <p className="overview-muted">
          最近一次{pushKindFromDispatchKey(dispatchKeyOf(latest)).label}：
          <span className="tabular-nums"> {parseBeijing(latest.pushedAt).tz('Asia/Shanghai').format('HH:mm')}</span> · {latest.channelType}
        </p>
      ) : readyBriefs.length > 0 ? (
        <p className="overview-muted">网页已按订阅时刻展示；测试推送和到点投递均会记录在通知日志中。</p>
      ) : (
        <p className="overview-muted">今日暂无推送记录。可前往「推送渠道」发送测试消息，或等待订阅时刻自动投递。</p>
      )}
      {failed[0]?.errorMessage && <div className="alert-line danger">{failed[0].errorMessage}</div>}
    </div>
  )
}

function SuggestionCard({ suggestions, hasFailed, hasNoSub }: { suggestions: string[]; hasFailed: boolean; hasNoSub: boolean }) {
  return (
    <div className="overview-card suggestion-card">
      <div className="overview-card-header">
        <div className="overview-card-title">
          <span className="card-icon-badge violet"><IconSparkles size={16} /></span>
          <span>智能行动建议</span>
        </div>
        {hasFailed ? (
          <Link to="/channels" className="section-link"><span>排查渠道</span><IconArrowRight size={13} /></Link>
        ) : hasNoSub ? (
          <Link to="/subscription" className="section-link"><span>配置订阅</span><IconArrowRight size={13} /></Link>
        ) : (
          <Link to="/chat" className="section-link"><span>AI 追问</span><IconArrowRight size={13} /></Link>
        )}
      </div>
      <ul className="suggestion-items">
        {suggestions.map(item => (
          <li key={item} className="suggestion-item">
            <span className="suggestion-dot" aria-hidden="true" />
            <span>{item}</span>
          </li>
        ))}
      </ul>
    </div>
  )
}

function HotTagsCard({ hotTags, totalCount }: { hotTags?: string[]; totalCount?: number }) {
  return (
    <div className="overview-card">
      <div className="overview-card-header">
        <div className="overview-card-title">
          <span className="card-icon-badge amber"><IconFlame size={16} /></span>
          <span>近期热点风向</span>
        </div>
        <Link to="/reports" className="section-link">
          <span>检索归档</span>
          <IconArrowRight size={13} />
        </Link>
      </div>
      <div className="preference-tags">
        {hotTags?.length ? (
          hotTags.slice(0, 8).map(tag => (
            <Link
              key={tag}
              to={`/reports?keyword=${encodeURIComponent(tag)}`}
              className="preference-tag hot clickable-tag"
              title={`在历史简报中搜索「${tag}」`}
            >
              <span className="tag-hash">#</span>{tag}
            </Link>
          ))
        ) : (
          <span className="overview-muted">暂无热点标签数据</span>
        )}
      </div>
      <div className="hot-tags-footer">
        <span>累计归档简报</span>
        <strong className="tabular-nums">{totalCount ?? '—'} 份</strong>
      </div>
    </div>
  )
}

function RecentReportList({ reports }: { reports: Report[] }) {
  if (reports.length === 0) {
    return (
      <div className="overview-empty-box">
        <span className="overview-empty-title">暂无近期报告</span>
        <small>生成后的科技日报、市场观察与个人简报将按时间倒序排列于此</small>
      </div>
    )
  }
  return (
    <div className="report-list">
      <div className="list">
        {reports.map(report => {
          const info = getReportEditionInfo(report.edition, report.displayTime, report.title)
          return (
            <Link key={report.id} to={`/report/${report.id}`} className="report-item">
              <div className="report-item-icon">
                <EditionSvgIcon edition={report.edition} size={18} />
              </div>
              <div className="item-left">
                <span className={info.className}>{info.shortLabel}</span>
                <span className="item-time tabular-nums">{reportSlotStamp(report)}</span>
              </div>
              <div className="item-right">
                <span className="item-title">{report.title}</span>
                <p className="item-summary">{report.summary}</p>
              </div>
              <span className="report-item-arrow" aria-hidden="true">
                <IconArrowRight size={16} />
              </span>
            </Link>
          )
        })}
      </div>
    </div>
  )
}

function AlertsCard({ alerts }: { alerts: string[] }) {
  const [historyOpen, setHistoryOpen] = useState(false)
  const preview = alerts.slice(0, HOME_ALERT_PREVIEW)
  const hidden = Math.max(0, alerts.length - preview.length)

  useEffect(() => {
    if (!historyOpen) return
    const onKey = (event: KeyboardEvent) => {
      if (event.key === 'Escape') setHistoryOpen(false)
    }
    const unlock = lockBodyScroll()
    document.addEventListener('keydown', onKey)
    return () => {
      unlock()
      document.removeEventListener('keydown', onKey)
    }
  }, [historyOpen])

  const hasAlerts = alerts.length > 0

  return (
    <div className={`overview-card ${hasAlerts ? 'alert-card' : 'ok-card'}`}>
      <div className="overview-card-header">
        <div className="overview-card-title">
          <span className={`card-icon-badge ${hasAlerts ? 'amber' : 'teal'}`}>
            {hasAlerts ? <IconAlertTriangle size={16} /> : <IconCheckCircle size={16} />}
          </span>
          <span>数据与链路监控</span>
        </div>
        {hasAlerts && (
          <button type="button" className="section-link alert-history-btn" onClick={() => setHistoryOpen(true)}>
            <span>全部 ({alerts.length})</span>
            <IconArrowRight size={13} />
          </button>
        )}
      </div>

      {hasAlerts ? (
        <>
          <ul className="suggestion-items warn">
            {preview.map(item => (
              <li key={item} className="suggestion-item">
                <span className="suggestion-dot" aria-hidden="true" />
                <span>{item}</span>
              </li>
            ))}
          </ul>
          {hidden > 0 && (
            <button type="button" className="generation-miss-more" onClick={() => setHistoryOpen(true)}>
              还有 {hidden} 条提醒，查看完整明细 →
            </button>
          )}
        </>
      ) : (
        <div className="health-ok-box">
          <div className="health-ok-indicator">
            <span className="health-pulse-dot" />
            <strong>关键数据与生成链路正常</strong>
          </div>
          <small>今日已订阅主题与公共行情任务暂未发现漏生成或投递异常</small>
        </div>
      )}

      {historyOpen && createPortal(
        <div className="alert-history-mask" onMouseDown={() => setHistoryOpen(false)}>
          <div
            className="alert-history-dialog"
            onMouseDown={event => event.stopPropagation()}
            role="dialog"
            aria-modal="true"
            aria-label="历史数据异常"
          >
            <div className="alert-history-head">
              <div>
                <h3>数据与生成异常明细</h3>
                <p>列出订阅生效后、到点未生成或投递异常的记录（共 {alerts.length} 条）。</p>
              </div>
              <button
                type="button"
                className="dialog-close-btn"
                onClick={() => setHistoryOpen(false)}
                aria-label="关闭弹窗"
              >
                <IconClose size={16} />
              </button>
            </div>
            <ul className="suggestion-items warn alert-history-list">
              {alerts.map(item => (
                <li key={item} className="suggestion-item">
                  <span className="suggestion-dot" aria-hidden="true" />
                  <span>{item}</span>
                </li>
              ))}
            </ul>
            <Link to="/notifications?filter=unwritten" className="generation-miss-more" onClick={() => setHistoryOpen(false)}>
              前往通知记录查看全部未生成项 →
            </Link>
          </div>
        </div>,
        document.body,
      )}
    </div>
  )
}

export default function Dashboard() {
  const { user } = useAuth()
  const isDemo = user?.accountType === 'DEMO'
  const isAdmin = user?.role === 'ADMIN'
  const canSeePublicDigest = isDemo || isAdmin
  const [morning, setMorning] = useState<Report | null>(null)
  const [evening, setEvening] = useState<Report | null>(null)
  const [marketPulse, setMarketPulse] = useState<Report | null>(null)
  const [marketWatch, setMarketWatch] = useState<Report | null>(null)
  const [personalReports, setPersonalReports] = useState<Report[]>([])
  const [recentReports, setRecentReports] = useState<Report[]>([])
  const [stats, setStats] = useState<DashboardStats | null>(null)
  const [subscription, setSubscription] = useState<Subscription | null>(null)
  const [pushLogs, setPushLogs] = useState<PushLog[]>([])
  const [todayProgress, setTodayProgress] = useState<TodayProgress>({ items: [] })

  // 各区块独立加载与失败恢复：不因慢接口或单模块异常阻塞整个首页
  const [reportsLoading, setReportsLoading] = useState(true)
  const [reportsError, setReportsError] = useState<string | null>(null)
  const [subLoading, setSubLoading] = useState(true)
  const [subError, setSubError] = useState<string | null>(null)
  const [logsLoading, setLogsLoading] = useState(true)
  const [logsError, setLogsError] = useState<string | null>(null)

  const mountedRef = useRef(true)
  useEffect(() => {
    mountedRef.current = true
    return () => { mountedRef.current = false }
  }, [])

  const loadReportsSection = useCallback(async () => {
    setReportsLoading(true)
    setReportsError(null)
    const today = dayjs.tz().format('YYYY-MM-DD')

    // 1. 统计摘要与最近列表先回流，优先点亮首屏 KPI 与列表
    const statsTask = fetchSection<DashboardStats>('/stats/dashboard').then(res => {
      if (!mountedRef.current || res.sessionChanged) return res
      if (res.ok) setStats(res.data)
      return res
    })
    const recentTask = fetchSection<{ records: Report[] }>('/reports', {
      params: { page: 1, size: canSeePublicDigest ? 12 : 6 },
    }).then(res => {
      if (!mountedRef.current || res.sessionChanged) return res
      if (res.ok) {
        const records = res.data?.records || []
        setRecentReports(records)
        setMorning(prev => prev || firstByEdition(records, 'morning'))
        setEvening(prev => prev || firstByEdition(records, 'evening'))
        setMarketPulse(prev => prev || firstByEdition(records, 'market_watch_pulse'))
        setMarketWatch(prev => prev || firstByEdition(records, 'market_watch_evening'))
      }
      return res
    })
    const personalTask = isDemo
      ? Promise.resolve<FetchOutcome<{ records: Report[] }>>({ ok: true, data: { records: [] } })
      : fetchSection<{ records: Report[] }>('/reports', {
          params: { edition: 'personal', startDate: today, endDate: today, page: 1, size: 20 },
        }).then(res => {
          if (!mountedRef.current || res.sessionChanged) return res
          if (res.ok) setPersonalReports(res.data?.records || [])
          return res
        })
    const morningTask = canSeePublicDigest
      ? latestPublicReport('morning').then(res => {
          if (!mountedRef.current || res.sessionChanged) return res
          if (res.ok && res.data) setMorning(res.data)
          return res
        })
      : Promise.resolve<FetchOutcome<Report>>({ ok: true, data: null })
    const eveningTask = canSeePublicDigest
      ? latestPublicReport('evening').then(res => {
          if (!mountedRef.current || res.sessionChanged) return res
          if (res.ok && res.data) setEvening(res.data)
          return res
        })
      : Promise.resolve<FetchOutcome<Report>>({ ok: true, data: null })
    const pulseTask = latestPublicReport('market_watch_pulse').then(res => {
      if (!mountedRef.current || res.sessionChanged) return res
      if (res.ok && res.data) setMarketPulse(res.data)
      return res
    })
    const watchTask = latestPublicReport('market_watch_evening').then(res => {
      if (!mountedRef.current || res.sessionChanged) return res
      if (res.ok && res.data) setMarketWatch(res.data)
      return res
    })

    const results = await Promise.all([
      statsTask, recentTask, personalTask, morningTask, eveningTask, pulseTask, watchTask,
    ])
    if (!mountedRef.current) return
    if (results.some(r => r.sessionChanged)) return
    const failed = results.filter(r => !r.ok)
    if (failed.length === results.length) {
      setReportsError(failed[0]?.error || '简报与统计数据加载失败')
    } else if (!results[1].ok && !results[2].ok) {
      setReportsError(results[1].error || results[2].error || '部分简报加载失败')
    }
    setReportsLoading(false)
  }, [isDemo, canSeePublicDigest])

  const loadSubscriptionSection = useCallback(async () => {
    setSubLoading(true)
    setSubError(null)
    if (isDemo) {
      setSubscription(demoSubscription)
      setTodayProgress(demoTodayStatus)
      setSubLoading(false)
      return
    }
    const [subRes, progressRes] = await Promise.all([
      fetchSection<Subscription>('/subscription'),
      fetchSection<TodayProgress>('/subscription/today-status'),
    ])
    if (!mountedRef.current || subRes.sessionChanged || progressRes.sessionChanged) return
    if (subRes.ok) setSubscription(subRes.data)
    if (progressRes.ok) setTodayProgress(progressRes.data || { items: [] })
    if (!subRes.ok || !progressRes.ok) {
      setSubError(subRes.error || progressRes.error || '订阅排期或今日进度加载失败')
    }
    setSubLoading(false)
  }, [isDemo])

  const loadLogsSection = useCallback(async () => {
    setLogsLoading(true)
    setLogsError(null)
    if (isDemo) {
      setPushLogs(demoPushLogs)
      setLogsLoading(false)
      return
    }
    const res = await fetchSection<PushLog[]>('/push-logs', { params: { limit: 20 } })
    if (!mountedRef.current || res.sessionChanged) return
    if (res.ok) {
      setPushLogs(res.data || [])
    } else {
      setLogsError(res.error || '推送日志加载失败')
    }
    setLogsLoading(false)
  }, [isDemo])

  useEffect(() => {
    void loadReportsSection()
    void loadSubscriptionSection()
    void loadLogsSection()
  }, [loadReportsSection, loadSubscriptionSection, loadLogsSection])

  const todayProgressRef = useRef(todayProgress)
  todayProgressRef.current = todayProgress

  useEffect(() => {
    if (isDemo) return
    const refreshLogs = () => {
      safeGet<PushLog[]>('/push-logs', { params: { limit: 20 } }).then(data => {
        if (data) setPushLogs(data)
      })
    }
    const refreshProgress = () => {
      if (!todayStatusNeedsLiveRefresh(todayProgressRef.current)) return
      safeGet<TodayProgress>('/subscription/today-status').then(data => {
        if (data) setTodayProgress(data)
      })
    }
    const onVisible = () => {
      if (document.visibilityState !== 'visible') return
      refreshLogs()
      refreshProgress()
    }
    const timer = window.setInterval(() => {
      if (document.visibilityState === 'visible') refreshProgress()
    }, 30_000)
    window.addEventListener('focus', onVisible)
    window.addEventListener('visibilitychange', onVisible)
    return () => {
      window.clearInterval(timer)
      window.removeEventListener('focus', onVisible)
      window.removeEventListener('visibilitychange', onVisible)
    }
  }, [isDemo])

  const scheduleItems = allScheduleItems(subscription)
  const enabledSubs = subscriptionItems(subscription)
  const showAiDigest = !isAdmin || topicSiteVisible(AI_TECH_DIGEST, scheduleItems)
  const showPulseDigest = !isAdmin || topicSiteVisible(MARKET_PULSE_DIGEST, scheduleItems)
  const showEtfDigest = !isAdmin || topicSiteVisible(ETF_DIGEST, scheduleItems)
  const dueItems = itemsDueToday(enabledSubs)
  const personalDueItems = isAdmin
    ? dueItems.filter(item => !isDigestTopic(item.topic) && !topicSiteVisible(item.topic, scheduleItems))
    : dueItems
  const siteCustomDue = isAdmin
    ? dueItems.filter(item => !isDigestTopic(item.topic) && topicSiteVisible(item.topic, scheduleItems))
    : []
  const slotTimes = uniqueTimes(personalDueItems)
  const siteCustomTimes = uniqueTimes(siteCustomDue)
  const siteOnlyTimes = new Set(siteCustomTimes.filter(time => !slotTimes.includes(time)))
  const personalPaneReports = personalReports.filter(report => !siteOnlyTimes.has(toHHmm(report.displayTime)))
  const personalByTime = useMemo(() => {
    const map = new Map<string, Report>()
    personalReports.forEach(report => {
      const time = toHHmm(report.displayTime)
      if (time !== '--:--' && !map.has(time)) map.set(time, report)
    })
    return map
  }, [personalReports])

  const todayReports = useMemo(() => {
    const candidates = canSeePublicDigest
      ? [morning, evening, ...personalReports, marketPulse, marketWatch]
      : [...personalReports, marketPulse, marketWatch]
    return candidates.filter((report): report is Report => !!report && reportIsOnDate(report))
  }, [canSeePublicDigest, morning, evening, marketPulse, marketWatch, personalReports])

  const focusReport = todayReports.find(report => report.edition === 'personal' || report.edition === 'evening' || report.edition === 'morning')
    || todayReports[0]
    || (canSeePublicDigest ? morning || evening : personalReports[0])
    || marketPulse
    || marketWatch

  const todayLogs = pushLogs.filter(log => isToday(log.pushedAt))
  const failedLogs = todayLogs.filter(log => log.status === 'failed')
  const nextPushLabel = stats?.nextPushAt ? dayjs(stats.nextPushAt).format('MM-DD HH:mm') : '--:--'

  const alerts = useMemo(() => {
    const now = dayjs.tz()
    const isWeekday = todayIsoWeekday() <= 5
    const recent: string[] = []
    const extras: string[] = []
    if (!reportsLoading && !reportsError && (stats?.todayCount ?? todayReports.length) === 0) {
      extras.push(isDemo ? '今日暂无任何报告入库' : canSeePublicDigest ? '今日暂无公共简报或你的简报' : '今日暂无属于你的简报')
    }
    if (!reportsLoading && !reportsError && canSeePublicDigest && showAiDigest) {
      if (now.hour() >= 9 && !reportIsOnDate(morning)) extras.push('今日早间简报尚未生成')
      if (now.hour() >= 21 && !reportIsOnDate(evening)) extras.push('今日晚间简报尚未生成')
    }
    if (!isDemo && !subLoading && !subError) {
      todayProgress.items.forEach(item => {
        if (item.status === 'failed') recent.push(`${item.time} 「${item.topic}」生成失败`)
        if (item.status === 'skipped') recent.push(`${item.time} 「${item.topic}」没有匹配资讯`)
        if (item.status === 'push_failed') recent.push(`${item.time} 「${item.topic}」网页已出，渠道推送失败`)
        if (item.status === 'web_ready') recent.push(`${item.time} 「${item.topic}」网页已出，渠道还没推到`)
      })
      visibleGenerationMisses(todayProgress).forEach(item => {
        if (item.date && item.date !== todayProgress.date) {
          recent.push(`${item.date} ${item.time} 「${item.topic}」未生成：${item.message}`)
        }
      })
      if (isAdmin && todayProgress.poller && !todayProgress.poller.healthy) {
        extras.push('订阅生成器心跳超时，个人简报可能不会自动生成')
      }
    }
    if (!reportsLoading && !reportsError && isWeekday && showPulseDigest && now.hour() >= 16 && !reportIsOnDate(marketPulse)) {
      extras.push('大盘与ETF消息面日报尚未生成')
    }
    if (!reportsLoading && !reportsError && isWeekday && showEtfDigest && now.hour() >= 18 && !reportIsOnDate(marketWatch)) {
      extras.push('ETF/A股日报尚未生成')
    }
    if (!logsLoading && !logsError) {
      if (failedLogs.length > 0) extras.push(`今日有 ${failedLogs.length} 条推送失败`)
      const hasSystemBrief = todayReports.some(report => isSystemBriefEdition(report.edition))
      if (!subLoading && !subError && enabledSubs.length > 0 && todayLogs.length === 0 && now.hour() >= 9) {
        extras.push(hasSystemBrief
          ? '你的简报已生成，但个人渠道今天还没有投递记录'
          : '订阅已开启，但今日暂无推送记录')
      }
    }
    return [...new Set([...recent, ...extras])]
  }, [stats, todayReports, morning, evening, marketPulse, marketWatch, failedLogs.length, enabledSubs.length, todayLogs.length, isDemo, canSeePublicDigest, todayProgress, isAdmin, showAiDigest, showPulseDigest, showEtfDigest, reportsLoading, reportsError, subLoading, subError, logsLoading, logsError])

  const suggestions = useMemo(() => {
    if (failedLogs.length > 0) return ['检查推送渠道配置与 Webhook 连通性，优先处理今日投递失败记录。']
    if (subLoading || reportsLoading) return ['正在同步今日简报与订阅排期状态，各模块就绪后将自动更新。']
    if (scheduleItems.length > 0 && enabledSubs.length === 0) {
      return ['当前全部订阅主题处于暂停状态，开启任意主题并保存后即可恢复自动生成与推送。']
    }
    if (enabledSubs.length === 0) return ['前往订阅管理勾选关注领域与接收时刻，让每日简报更贴合你的信息流偏好。']
    if (!isDemo && slotTimes.some(time => !reportIsOnDate(personalByTime.get(time)))) {
      return ['今日部分订阅主题尚未到达生成时刻或正在同步，可先浏览最新一期归档简报。']
    }
    if (reportIsOnDate(marketWatch)) return ['今日 ETF / A 股市场观察日报已就绪，建议结合大盘脉搏与今日重点交叉研读。']
    return ['今日生成与投递链路运行正常，建议先阅读今日重点摘要并关注热点标签动向。']
  }, [failedLogs.length, scheduleItems.length, enabledSubs.length, slotTimes, personalByTime, marketWatch, isDemo, subLoading, reportsLoading])

  const greeting = greetingByHour()
  const displayName = user?.displayName ? `，${user.displayName}` : ''
  const sectionErrors: Array<{ key: string; label: string; error: string; retry: () => void }> = []
  if (reportsError) sectionErrors.push({ key: 'reports', label: '简报汇总', error: reportsError, retry: () => void loadReportsSection() })
  if (subError) sectionErrors.push({ key: 'sub', label: '订阅与排期', error: subError, retry: () => void loadSubscriptionSection() })
  if (logsError) sectionErrors.push({ key: 'logs', label: '推送日志', error: logsError, retry: () => void loadLogsSection() })

  return (
    <div className="dashboard-new">
      {isDemo && <DemoNotice publicContent />}
      {sectionErrors.length > 0 && (
        <div className="dash-section-errors" role="alert">
          {sectionErrors.map(item => (
            <div key={item.key} className="dash-section-error-bar">
              <IconAlertTriangle size={15} />
              <span>{item.label}加载失败：{item.error}（其余区域不受影响）</span>
              <button type="button" className="dash-section-retry-btn" onClick={item.retry}>
                重新加载
              </button>
            </div>
          ))}
        </div>
      )}
      {isAdmin && todayProgress.poller && !todayProgress.poller.healthy && (
        <div className="poller-warning-banner" role="alert">
          <IconAlertTriangle size={17} />
          <span>订阅生成器超过 20 分钟没有心跳，个人简报可能已暂停。最近一次心跳：{todayProgress.poller.lastSeen || '从未上报'}</span>
        </div>
      )}

      <div className="overview-hero">
        <div className="overview-hero-main">
          <div className="overview-kicker-row">
            <span className="overview-date-badge">
              <IconCalendar size={13} />
              <span>{dayjs().format('YYYY年M月D日 dddd')}</span>
            </span>
            <span className="overview-role-pill">
              {isDemo ? '公开演示空间' : isAdmin ? '管理员总控视角' : '个人简报工作台'}
            </span>
          </div>
          <h1 className="welcome-title">{greeting}{displayName}</h1>
          <p className="welcome-subtitle">
            {isDemo
              ? '一屏总览 AI 科技简报、大盘与 ETF 观察、订阅排期及多渠道投递状态。'
              : isAdmin
              ? '全站日报展示你在订阅管理中设为「全站日报」的公共主题；其余定制主题独立归入个人订阅舱。'
              : 'AI 简报按你勾选的兴趣领域定制生成；ETF / A 股行情观察作为公共投研参考同步更新。'}
          </p>
          <div className="overview-hero-actions">
            <Link to="/subscription" className="hero-action-btn primary">
              <IconSubscription size={15} />
              <span>订阅管理</span>
            </Link>
            <Link to="/reports" className="hero-action-btn">
              <IconReports size={15} />
              <span>历史归档</span>
            </Link>
            <Link to="/channels" className="hero-action-btn">
              <IconChannels size={15} />
              <span>推送渠道</span>
            </Link>
          </div>
        </div>

        <div className="overview-hero-stats">
          <div className="hero-kpi-card">
            <div className="hero-kpi-top">
              <span className="hero-kpi-label">今日简报</span>
              <span className="hero-kpi-icon"><IconReports size={15} /></span>
            </div>
            <strong className="tabular-nums">
              {reportsLoading && !stats ? '…' : reportsError && !stats ? '--' : (stats?.todayCount ?? todayReports.length)}
            </strong>
            <small>{reportsError && !stats ? '统计加载失败' : `累计归档 ${stats?.totalCount ?? '—'} 份`}</small>
          </div>

          <div className={`hero-kpi-card ${failedLogs.length > 0 || logsError ? 'is-alert' : 'is-healthy'}`}>
            <div className="hero-kpi-top">
              <span className="hero-kpi-label">推送异常</span>
              <span className="hero-kpi-icon">
                {failedLogs.length > 0 || logsError ? <IconAlertTriangle size={15} /> : <IconCheckCircle size={15} />}
              </span>
            </div>
            <strong className="tabular-nums">{logsLoading ? '…' : logsError ? '--' : failedLogs.length}</strong>
            <small>{logsLoading ? '正在同步日志' : logsError ? '推送日志加载失败' : failedLogs.length > 0 ? '需排查渠道日志' : '今日投递无报错'}</small>
          </div>

          <div className="hero-kpi-card">
            <div className="hero-kpi-top">
              <span className="hero-kpi-label">下次推送</span>
              <span className="hero-kpi-icon"><IconClock size={15} /></span>
            </div>
            <strong className="tabular-nums hero-kpi-clock">{reportsLoading && !stats ? '…' : nextPushLabel}</strong>
            <small>{subLoading ? '同步排期中…' : subError ? '排期加载失败' : enabledSubs.length > 0 ? `${enabledSubs.length} 项排期生效中` : '暂未启用定时主题'}</small>
          </div>
        </div>
      </div>

      <InvestmentCockpitStrip isAdmin={isAdmin} isDemo={isDemo} />

      <QuickLaunchBar canSeePublicDigest={canSeePublicDigest} />

      {isAdmin ? (
        <>
          <section className="overview-pane">
            <div className="overview-section-header">
              <div>
                <p className="overview-pane-kicker">PUBLIC DIGEST · 公共内容</p>
                <h2>全站日报</h2>
                <p className="overview-pane-desc">仅展示在订阅管理中设为「全站日报」的主题；当日尚未生成时自动回退展示最近一期。</p>
              </div>
              <Link to="/reports" className="section-link">
                <span>历史日报</span>
                <IconArrowRight size={13} />
              </Link>
            </div>

            {showAiDigest || showPulseDigest || showEtfDigest || siteCustomTimes.length > 0 ? (
              <>
                {showAiDigest && (
                  <div className="overview-two-grid">
                    <ReportMiniCard report={morning} edition="morning" />
                    <ReportMiniCard report={evening} edition="evening" />
                  </div>
                )}
                {(showPulseDigest || showEtfDigest) && (
                  <div className={showPulseDigest && showEtfDigest ? 'overview-two-grid' : 'overview-single-grid'}>
                    {showPulseDigest && <ReportMiniCard report={marketPulse} edition="market_watch_pulse" />}
                    {showEtfDigest && <ReportMiniCard report={marketWatch} edition="market_watch_evening" />}
                  </div>
                )}
                {siteCustomTimes.length > 0 && (
                  <div className={siteCustomTimes.length > 1 ? 'overview-two-grid' : 'overview-single-grid'}>
                    {siteCustomTimes.map(time => (
                      <ReportMiniCard
                        key={`site-${time}`}
                        report={personalByTime.get(time) || null}
                        edition="personal"
                        displayTime={time}
                        emptyHint={`预计 ${time} 按全站主题生成`}
                        topics={siteCustomDue.filter(item => toHHmm(item.time) === time).map(item => item.topic)}
                      />
                    ))}
                  </div>
                )}
              </>
            ) : (
              <div className="overview-empty-box">
                <span className="overview-empty-title">暂未配置全站日报主题</span>
                <small>前往订阅管理将对应主题切换为「全站日报」即可在此展示</small>
                <Link to="/subscription" className="empty-inline-btn">
                  <span>去配置全站主题</span>
                  <IconArrowRight size={13} />
                </Link>
              </div>
            )}

            <div className="overview-section-header sub">
              <h2>最近公共日报</h2>
              <Link to="/reports" className="section-link">
                <span>查看全部</span>
                <IconArrowRight size={13} />
              </Link>
            </div>
            <RecentReportList reports={recentReports.filter(report => {
              if (report.edition === 'morning' || report.edition === 'evening') return showAiDigest
              if (report.edition === 'market_watch_pulse') return showPulseDigest
              if (String(report.edition).startsWith('market_watch')) return showEtfDigest
              return false
            })} />
          </section>

          <section className="overview-pane personal">
            <div className="overview-section-header">
              <div>
                <p className="overview-pane-kicker">PERSONAL BRIEF · 个人内容</p>
                <h2>我的订阅简报</h2>
                <p className="overview-pane-desc">仅展示设为「仅个人」的专属订阅主题，与全站公共日报清晰隔离。</p>
              </div>
              <Link to="/subscription" className="section-link">
                <span>设置个人订阅</span>
                <IconArrowRight size={13} />
              </Link>
            </div>

            {(!showAiDigest || !showPulseDigest || !showEtfDigest) && (
              <>
                {!showAiDigest && (
                  <div className="overview-two-grid">
                    <ReportMiniCard report={morning} edition="morning" />
                    <ReportMiniCard report={evening} edition="evening" />
                  </div>
                )}
                {(!showPulseDigest || !showEtfDigest) && (
                  <div className={!showPulseDigest && !showEtfDigest ? 'overview-two-grid' : 'overview-single-grid'}>
                    {!showPulseDigest && <ReportMiniCard report={marketPulse} edition="market_watch_pulse" />}
                    {!showEtfDigest && <ReportMiniCard report={marketWatch} edition="market_watch_evening" />}
                  </div>
                )}
              </>
            )}

            <div className="overview-main-grid">
              <FocusCard report={personalPaneReports[0] || null} />
              <SuggestionCard
                suggestions={suggestions}
                hasFailed={failedLogs.length > 0}
                hasNoSub={enabledSubs.length === 0}
              />
              <AlertsCard alerts={alerts} />
            </div>

            {(slotTimes.length > 0 || (showAiDigest && showEtfDigest)) && (
              <div className={slotTimes.length > 1 ? 'overview-two-grid' : 'overview-single-grid'}>
                {slotTimes.length === 0 ? (
                  <ReportMiniCard
                    report={null}
                    edition="personal"
                    emptyHint="还没有个人订阅主题。点击下方按钮去勾选兴趣并设定星期与时刻"
                    actionTo="/subscription"
                    actionLabel="去订阅管理设置"
                  />
                ) : (
                  slotTimes.map(time => (
                    <ReportMiniCard
                      key={time}
                      report={personalByTime.get(time) || null}
                      edition="personal"
                      displayTime={time}
                      emptyHint={slotEmptyHint(todayProgress.items, time, `预计 ${time} 按你勾选的主题生成`)}
                      topics={todayProgress.items
                        .filter(item => item.time === time && !topicSiteVisible(item.topic, scheduleItems))
                        .map(item => item.topic)}
                    />
                  ))
                )}
              </div>
            )}

            <div className="overview-main-grid">
              <SubscriptionCard subscription={subscription} progress={todayProgress.items} />
              <PushStatusCard logs={pushLogs} todayReports={todayReports} progress={todayProgress} />
              <HotTagsCard hotTags={stats?.hotTags} totalCount={stats?.totalCount} />
            </div>

            <div className="overview-section-header sub">
              <h2>最近个人简报</h2>
              <Link to="/reports" className="section-link">
                <span>查看全部</span>
                <IconArrowRight size={13} />
              </Link>
            </div>
            <RecentReportList reports={[
              ...(!showAiDigest ? recentReports.filter(report => report.edition === 'morning' || report.edition === 'evening') : []),
              ...(!showPulseDigest ? recentReports.filter(report => report.edition === 'market_watch_pulse') : []),
              ...(!showEtfDigest ? recentReports.filter(report => report.edition !== 'market_watch_pulse' && String(report.edition).startsWith('market_watch')) : []),
              ...recentReports.filter(report => report.edition === 'personal'),
            ]} />
          </section>
        </>
      ) : (
        <>
          <div className="overview-main-grid">
            <FocusCard report={focusReport} />
            <SuggestionCard
              suggestions={suggestions}
              hasFailed={failedLogs.length > 0}
              hasNoSub={enabledSubs.length === 0}
            />
            <AlertsCard alerts={alerts} />
          </div>

          <div className="overview-section-header">
            <h2>今日 AI 简报</h2>
            <Link to="/reports" className="section-link">
              <span>历史简报</span>
              <IconArrowRight size={13} />
            </Link>
          </div>
          <div className={isDemo || slotTimes.length > 1 ? 'overview-two-grid' : 'overview-single-grid'}>
            {isDemo ? (
              <>
                <ReportMiniCard report={morning} edition="morning" />
                <ReportMiniCard report={evening} edition="evening" />
              </>
            ) : slotTimes.length === 0 ? (
              <ReportMiniCard
                report={null}
                edition="personal"
                emptyHint="请先在订阅管理中勾选关注主题并设定生成时间"
                actionTo="/subscription"
                actionLabel="去订阅管理配置"
              />
            ) : (
              slotTimes.map(time => (
                <ReportMiniCard
                  key={time}
                  report={personalByTime.get(time) || null}
                  edition="personal"
                  displayTime={time}
                  emptyHint={slotEmptyHint(todayProgress.items, time, `预计 ${time} 按你勾选的主题生成`)}
                  topics={todayProgress.items.filter(item => item.time === time).map(item => item.topic)}
                />
              ))
            )}
          </div>

          <div className="overview-section-header">
            <h2>ETF / A 股观察</h2>
            {canSeePublicDigest && (
              <Link to="/market-watch" className="section-link">
                <span>实时看板</span>
                <IconArrowRight size={13} />
              </Link>
            )}
          </div>
          <div className="overview-two-grid">
            <ReportMiniCard report={marketPulse} edition="market_watch_pulse" />
            <ReportMiniCard report={marketWatch} edition="market_watch_evening" />
          </div>

          <div className="overview-main-grid">
            <SubscriptionCard subscription={subscription} progress={todayProgress.items} />
            <PushStatusCard logs={pushLogs} todayReports={todayReports} progress={todayProgress} />
            <HotTagsCard hotTags={stats?.hotTags} totalCount={stats?.totalCount} />
          </div>

          <div className="section">
            <div className="section-header">
              <div className="overview-card-title">
                <span className="card-icon-badge"><IconReports size={16} /></span>
                <h2 className="section-title">最近归档报告</h2>
              </div>
              <Link to="/reports" className="section-link">
                <span>查看全部</span>
                <IconArrowRight size={13} />
              </Link>
            </div>
            <RecentReportList reports={recentReports} />
          </div>
        </>
      )}
    </div>
  )
}
