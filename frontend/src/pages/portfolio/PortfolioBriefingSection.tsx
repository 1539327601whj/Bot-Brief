import { useCallback, useEffect, useRef, useState } from 'react'
import { Link } from 'react-router-dom'
import ReactMarkdown from 'react-markdown'
import {
  fetchPortfolioBriefing,
  generatePortfolioBriefing,
  pushPortfolioBriefing,
  type BriefingReportView,
  type BriefingSessionType,
} from '../../api/portfolio'
import { useAuth } from '../../context/AuthContext'
import { safeHttpUrl } from '../../utils/safeUrl'
import { instrumentDetailPath } from '../../utils/navigation'
import { runBackgroundTask, useBackgroundTask } from '../../utils/backgroundTasks'
import HistoryDatePicker from '../../components/HistoryDatePicker'

const PORTFOLIO_BRIEFING_TASK = 'portfolio:briefing'

interface Props {
  hasHoldings: boolean
  readOnly: boolean
  onNotify: (msg: string) => void
  onError: (msg: string) => void
}

const SESSIONS: { key: BriefingSessionType; label: string; window: string }[] = [
  { key: 'PRE_MARKET', label: '盘前策略', window: '08:40 · 9:00 前' },
  { key: 'MIDDAY', label: '午间盘中', window: '12:00 · 11:30–13:00' },
  { key: 'POST_MARKET', label: '盘后复盘', window: '15:20 · 15:00 后' },
]

function signedPct(v: number | null | undefined) {
  if (v == null || !Number.isFinite(v)) return '--'
  return `${v > 0 ? '+' : ''}${v.toFixed(2)}%`
}

function priceText(v: number | null | undefined) {
  if (v == null || !Number.isFinite(v)) return '--'
  return v >= 100 ? v.toFixed(2) : v.toFixed(3)
}

function todayBeijingDate(): string {
  const now = new Date()
  const bj = new Date(now.getTime() + (now.getTimezoneOffset() + 480) * 60_000)
  const y = bj.getFullYear()
  const m = String(bj.getMonth() + 1).padStart(2, '0')
  const d = String(bj.getDate()).padStart(2, '0')
  return `${y}-${m}-${d}`
}

function defaultClientSession(): BriefingSessionType {
  const now = new Date()
  const mins = now.getHours() * 60 + now.getMinutes()
  if (mins < 11 * 60 + 25) return 'PRE_MARKET'
  if (mins < 14 * 60 + 55) return 'MIDDAY'
  return 'POST_MARKET'
}

export default function PortfolioBriefingSection({ hasHoldings, readOnly, onNotify, onError }: Props) {
  const { user } = useAuth()
  const canSeeCodeLookup = user?.role === 'ADMIN' || user?.accountType === 'DEMO'
  const briefingTask = useBackgroundTask<BriefingReportView>(PORTFOLIO_BRIEFING_TASK)
  const [session, setSession] = useState<BriefingSessionType>(() => {
    if (briefingTask?.status === 'success' && briefingTask.data?.sessionType) {
      return briefingTask.data.sessionType
    }
    return defaultClientSession()
  })
  const [selectedDate, setSelectedDate] = useState<string>(() => {
    if (briefingTask?.status === 'success' && briefingTask.data?.tradeDate) {
      return briefingTask.data.tradeDate === todayBeijingDate() ? '' : briefingTask.data.tradeDate
    }
    return ''
  })
  const [report, setReport] = useState<BriefingReportView | null>(
    () => (briefingTask?.status === 'success' ? (briefingTask.data ?? null) : null),
  )
  const [loading, setLoading] = useState(false)
  const [pushing, setPushing] = useState(false)
  const [showAllEvents, setShowAllEvents] = useState(false)
  const generating = briefingTask?.status === 'running'
  const lastAppliedRunId = useRef<number>(briefingTask?.status === 'success' ? briefingTask.runId : 0)

  const loadSlot = useCallback(async (sess?: BriefingSessionType, date?: string) => {
    setLoading(true)
    try {
      const today = todayBeijingDate()
      const queryDate = date && date !== today ? date : undefined
      const data = await fetchPortfolioBriefing(sess, queryDate)
      setReport(data)
      if (data.sessionType) setSession(data.sessionType)
      if (data.tradeDate) {
        setSelectedDate(!queryDate && data.tradeDate === today ? '' : data.tradeDate)
      }
    } catch {
      // 首次无归档时不打断整页展示
    } finally {
      setLoading(false)
    }
  }, [])

  useEffect(() => {
    if (lastAppliedRunId.current > 0) return
    void loadSlot()
  }, [loadSlot])

  useEffect(() => {
    if (briefingTask?.status === 'success' && briefingTask.data && briefingTask.runId !== lastAppliedRunId.current) {
      lastAppliedRunId.current = briefingTask.runId
      setReport(briefingTask.data)
      if (briefingTask.data.sessionType) setSession(briefingTask.data.sessionType)
      if (briefingTask.data.tradeDate) {
        setSelectedDate(
          briefingTask.data.tradeDate === todayBeijingDate() ? '' : briefingTask.data.tradeDate,
        )
      }
    }
  }, [briefingTask?.status, briefingTask?.runId, briefingTask?.data])

  async function handleSwitchSession(next: BriefingSessionType) {
    setSession(next)
    await loadSlot(next, selectedDate || undefined)
  }

  async function handleSelectHistoryDate(d: string) {
    if (!d) {
      const nextSess = defaultClientSession()
      setSelectedDate('')
      setSession(nextSess)
      await loadSlot(nextSess, undefined)
      return
    }
    const daySlots = (report?.recentHistory ?? []).filter(h => h.tradeDate === d)
    const matchedCurrent = daySlots.find(h => h.sessionType === session)
    const nextSession = matchedCurrent?.sessionType ?? daySlots[0]?.sessionType ?? session
    setSelectedDate(d)
    setSession(nextSession)
    await loadSlot(nextSession, d)
  }

  async function handleGenerate() {
    if (!hasHoldings) {
      onError('请先导入或录入至少一只持仓，再生成三时段新闻政策研判')
      return
    }
    const targetSession = session
    const sessionName = SESSIONS.find(s => s.key === targetSession)?.label || targetSession
    onError('')
    try {
      const data = await runBackgroundTask<BriefingReportView>({
        key: PORTFOLIO_BRIEFING_TASK,
        title: `我的持仓 · ${sessionName}新闻政策研判`,
        route: '/portfolio',
        detail: '正在抓取多源 7×24 快讯与隔夜外盘，结合持仓逐只研判并筛选未持有观察 ETF',
        executor: () => generatePortfolioBriefing(targetSession),
        summarize: res =>
          `已完成「${res.sessionLabel}」：匹配 ${res.headlineEvents.length} 条要闻，筛选 ${res.etfPicks.length} 只未持有观察 ETF`,
      })
      setReport(data)
      setSelectedDate(data.tradeDate === todayBeijingDate() ? '' : data.tradeDate)
      onNotify(
        `已完成「${data.sessionLabel}」研判：匹配 ${data.headlineEvents.length} 条重磅事件，精选 ${data.etfPicks.length} 只未持有观察 ETF`,
      )
    } catch (err) {
      onError(err instanceof Error ? err.message : '生成持仓时段研判失败')
    }
  }

  async function handlePush() {
    setPushing(true)
    onError('')
    try {
      const res = await pushPortfolioBriefing(session, selectedDate || undefined)
      onNotify(
        `本时段研判已推送：成功 ${res.sentChannels} 个渠道${res.failedChannels > 0 ? `，失败 ${res.failedChannels} 个` : ''}`,
      )
      await loadSlot(session, selectedDate || undefined)
    } catch (err) {
      onError(err instanceof Error ? err.message : '推送时段研判失败')
    } finally {
      setPushing(false)
    }
  }

  const hasContent = Boolean(report && report.summaryMarkdown)
  const visibleEvents = report?.headlineEvents
    ? showAllEvents
      ? report.headlineEvents
      : report.headlineEvents.slice(0, 6)
    : []
  const longPicks = report?.etfPicks.filter(p => p.track === 'LONG_TERM') ?? []
  const shortPicks = report?.etfPicks.filter(p => p.track === 'SHORT_TERM') ?? []

  return (
    <section className="pf-card pf-briefing-card" aria-label="每日三时段新闻政策研判与 ETF 推荐">
      <div className="pf-card-head">
        <div>
          <h3 className="pf-card-title">每日三时段新闻政策研判 & 优质 ETF 精选</h3>
          <span className="pf-card-sub">
            自动汇总 7×24 政策/财经快讯 + 全球隔夜外盘，工作日 08:40 盘前 / 12:00 午间 / 15:20 盘后定时生成归档并支持自动推送
          </span>
        </div>

        <div style={{ display: 'flex', flexWrap: 'wrap', gap: 8, alignItems: 'center' }}>
          {report && report.recentHistory.length > 0 && (
            <HistoryDatePicker
              label="历史回看"
              size="sm"
              value={selectedDate}
              onChange={d => void handleSelectHistoryDate(d)}
              availableDates={report.recentHistory.map(h => ({
                date: h.tradeDate,
                summary: `${h.sessionLabel.replace(/（.*?）/, '')}${h.aiGenerated ? ' (AI)' : ''}`,
              }))}
              emptyLabel="今日实时"
              selectedSuffix="研判归档"
              liveOptionLabel="今日实时"
              liveToday={true}
              liveTodaySummary="返回今日最新时段研判"
              ariaLabel="切换历史研判归档"
            />
          )}
          <button
            type="button"
            className="pf-btn pf-btn-sm pf-btn-primary"
            disabled={generating || !hasHoldings}
            onClick={handleGenerate}
          >
            {generating ? '抓取新闻并研判中（约 15 秒）...' : hasContent ? '重新抓取并刷新本时段' : '立即生成本时段研判'}
          </button>
          {!readOnly && hasContent && (
            <button
              type="button"
              className="pf-btn pf-btn-sm pf-btn-accent"
              disabled={pushing}
              onClick={handlePush}
            >
              {pushing ? '推送中...' : report?.pushed ? '再次推送本报告' : '推送本报告到渠道'}
            </button>
          )}
        </div>
      </div>

      {/* 三时段切换 Tab */}
      <div className="pf-session-tabs" role="tablist">
        {SESSIONS.map(s => (
          <button
            key={s.key}
            type="button"
            role="tab"
            aria-selected={session === s.key}
            className={`pf-session-tab ${session === s.key ? 'active' : ''}`}
            onClick={() => handleSwitchSession(s.key)}
          >
            <strong>{s.label}</strong>
            <span>{s.window}</span>
          </button>
        ))}
      </div>

      {loading && !report ? (
        <div className="pf-empty">正在读取本时段归档研判...</div>
      ) : !hasContent ? (
        <div className="pf-empty">
          <strong>
            {selectedDate || '今日'}「{SESSIONS.find(s => s.key === session)?.label}」尚未生成研判
          </strong>
          <span>
            点击右上角「立即生成本时段研判」，系统将抓取最新 7×24 政策/行业快讯与隔夜外盘，逐只评估你持仓的利好/利空与短长线策略，并从 47 只主流 ETF 池里筛出未持有的高性价比 ETF。
          </span>
          {hasHoldings && (
            <button
              type="button"
              className="pf-btn pf-btn-primary"
              disabled={generating}
              onClick={handleGenerate}
            >
              {generating ? '正在生成...' : '立即生成本时段持仓研判'}
            </button>
          )}
        </div>
      ) : (
        <div style={{ display: 'flex', flexDirection: 'column', gap: 16 }}>
          {/* 盘面与情绪总览条 */}
          <div className="pf-briefing-strip">
            <div style={{ display: 'flex', flexWrap: 'wrap', gap: 8, alignItems: 'center' }}>
              <span className="pf-pill pf-pill-teal">{report!.tradeDate} · {report!.sessionLabel}</span>
              <span className="pf-tag pf-tag-high">偏利好 {report!.bullishCount} 只</span>
              <span className="pf-tag pf-tag-low">偏利空 {report!.bearishCount} 只</span>
              {report!.mixedCount > 0 && <span className="pf-tag pf-tag-warn">多空交织 {report!.mixedCount} 只</span>}
              <span className="pf-tag">中性 {report!.neutralCount} 只</span>
              <span className="pf-card-sub">
                {report!.aiGenerated ? 'DeepSeek 综合研判' : '本地量化规则版'} · 更新于 {report!.generatedAt}
              </span>
            </div>
            {report!.marketSummary && <div className="pf-briefing-summary-line">{report!.marketSummary}</div>}
          </div>

          {/* 1. 当日重磅新闻、政策与隔夜外盘 */}
          {visibleEvents.length > 0 && (
            <div style={{ display: 'flex', flexDirection: 'column', gap: 8 }}>
              <div style={{ display: 'flex', justifyContent: 'space-between', alignItems: 'center', gap: 8 }}>
                <strong style={{ fontSize: 14 }}>
                  一、当日影响持仓的重点新闻、政策与外盘（{report!.headlineEvents.length} 条）
                </strong>
                {report!.headlineEvents.length > 6 && (
                  <button
                    type="button"
                    className="pf-btn pf-btn-sm"
                    onClick={() => setShowAllEvents(v => !v)}
                  >
                    {showAllEvents ? '收起部分快讯' : `展开全部 ${report!.headlineEvents.length} 条`}
                  </button>
                )}
              </div>
              <div className="pf-event-list">
                {visibleEvents.map(ev => {
                  const href = safeHttpUrl(ev.url)
                  return (
                    <div key={ev.id} className="pf-event-item">
                      <div className="pf-event-meta">
                        <span
                          className={`pf-tag ${
                            ev.tier === 'L1' || ev.tier === 'TIER_L1'
                              ? 'pf-tag-high'
                              : ev.tier === 'GLOBAL' || ev.tier === 'L2' || ev.tier === 'TIER_L2'
                                ? 'pf-tag-warn'
                                : 'pf-tag-neutral'
                          }`}
                        >
                          {ev.tierLabel}
                        </span>
                        <span
                          className={`pf-tag ${
                            ev.polarity === 'POSITIVE'
                              ? 'pf-tag-high'
                              : ev.polarity === 'NEGATIVE'
                                ? 'pf-tag-low'
                                : ''
                          }`}
                        >
                          {ev.polarityLabel}
                        </span>
                        <span className="pf-card-sub">
                          {ev.source}
                          {ev.publishedAt ? ` · ${ev.publishedAt}` : ''}
                        </span>
                        {ev.affectedNames.length > 0 && (
                          <span className="pf-event-hits">
                            关联持仓：{ev.affectedNames.join('、')}
                          </span>
                        )}
                      </div>
                      <div className="pf-event-title">
                        {href ? (
                          <a href={href} target="_blank" rel="noreferrer" className="pf-stock-link">
                            {ev.title} ↗
                          </a>
                        ) : (
                          <span>{ev.title}</span>
                        )}
                      </div>
                    </div>
                  )
                })}
              </div>
            </div>
          )}

          {/* 2. DeepSeek 综合研判总结 */}
          <div style={{ display: 'flex', flexDirection: 'column', gap: 8 }}>
            <strong style={{ fontSize: 14 }}>二、本时段综合研判总结（消息面 × 基本面 × 短长线）</strong>
            <div className="pf-ai-markdown">
              <ReactMarkdown>{report!.summaryMarkdown || ''}</ReactMarkdown>
            </div>
          </div>

          {/* 3. 逐只持仓利好/利空与短长线建议表 */}
          {report!.holdingImpacts.length > 0 && (
            <div style={{ display: 'flex', flexDirection: 'column', gap: 8 }}>
              <strong style={{ fontSize: 14 }}>三、逐只持仓影响判定与短线 / 长线策略对照</strong>
              <div className="pf-table-wrap">
                <table className="pf-table">
                  <thead>
                    <tr>
                      <th>持仓标的</th>
                      <th>当日消息影响</th>
                      <th>基本面与位置</th>
                      <th>短线参考（1–2 周）</th>
                      <th>长线参考（6–24 个月）</th>
                    </tr>
                  </thead>
                  <tbody>
                    {report!.holdingImpacts.map(item => (
                      <tr key={item.rawCode}>
                        <td>
                          <div className="pf-stock-cell">
                            <Link to={instrumentDetailPath(item.rawCode, canSeeCodeLookup)} className="pf-stock-link">
                              {item.name}
                            </Link>
                            <div className="pf-stock-meta">
                              <span>{item.rawCode}</span>
                              <span className="pf-tag">{item.assetGroupLabel}</span>
                              {item.weightPct != null && <span>占比 {item.weightPct.toFixed(1)}%</span>}
                            </div>
                          </div>
                        </td>
                        <td style={{ minWidth: 190 }}>
                          <span
                            className={`pf-tag ${
                              item.impactKey === 'BULLISH'
                                ? 'pf-tag-high'
                                : item.impactKey === 'BEARISH'
                                  ? 'pf-tag-low'
                                  : item.impactKey === 'MIXED'
                                    ? 'pf-tag-warn'
                                    : ''
                            }`}
                          >
                            {item.impactLabel}
                          </span>
                          <div className="pf-diag-hint" style={{ marginTop: 4 }}>
                            {item.impactReason}
                          </div>
                          {item.matchedHeadlines.length > 0 && (
                            <div className="pf-diag-hint" style={{ marginTop: 3 }}>
                              {item.matchedHeadlines[0]}
                            </div>
                          )}
                        </td>
                        <td style={{ minWidth: 165 }}>
                          <div className="pf-diag-hint" style={{ color: 'var(--text)' }}>
                            {item.fundamentalBrief}
                          </div>
                          <div className="pf-diag-hint" style={{ marginTop: 3 }}>
                            当日 {signedPct(item.pctChange)} · 浮盈 {signedPct(item.pnlPct)}
                          </div>
                        </td>
                        <td style={{ minWidth: 190 }}>
                          <span className="pf-tag pf-tag-neutral">{item.shortTermStance}</span>
                          <div className="pf-diag-hint" style={{ marginTop: 4 }}>
                            {item.shortTermDetail}
                          </div>
                        </td>
                        <td style={{ minWidth: 190 }}>
                          <span className="pf-tag pf-tag-low">{item.longTermStance}</span>
                          <div className="pf-diag-hint" style={{ marginTop: 4 }}>
                            {item.longTermDetail}
                          </div>
                        </td>
                      </tr>
                    ))}
                  </tbody>
                </table>
              </div>
            </div>
          )}

          {/* 4. 未持有优质 ETF 推荐 */}
          {report!.etfPicks.length > 0 && (
            <div style={{ display: 'flex', flexDirection: 'column', gap: 10 }}>
              <strong style={{ fontSize: 14 }}>
                四、未持有优质 ETF 机会推荐（已排除您现有持仓与高溢价标的）
              </strong>
              <div className="pf-etf-pick-grid">
                {[...longPicks, ...shortPicks].map(p => (
                  <div key={p.code} className="pf-etf-pick-card">
                    <div className="pf-etf-pick-head">
                      <div>
                        <Link to={instrumentDetailPath(p.code, canSeeCodeLookup)} className="pf-stock-link" style={{ fontSize: 14 }}>
                          {p.name}
                        </Link>
                        <div className="pf-stock-meta" style={{ marginTop: 2 }}>
                          <span>{p.code}</span>
                          <span className="pf-tag">{p.categoryLabel}</span>
                          <span className={`pf-tag ${p.track === 'LONG_TERM' ? 'pf-tag-low' : 'pf-tag-warn'}`}>
                            {p.trackLabel}
                          </span>
                        </div>
                      </div>
                      <div className="pf-num">
                        <div style={{ fontWeight: 700 }}>{priceText(p.livePrice)}</div>
                        <div className={`pf-kpi-sub ${p.pctChange != null && p.pctChange > 0 ? 'pf-up' : p.pctChange != null && p.pctChange < 0 ? 'pf-down' : ''}`}>
                          {signedPct(p.pctChange)}
                        </div>
                      </div>
                    </div>

                    <div className="pf-diag-tags">
                      <span className="pf-tag pf-tag-neutral">{p.complementTag}</span>
                      {p.pePercentile != null && <span className="pf-tag">PE分位 {p.pePercentile.toFixed(0)}%</span>}
                      {p.pricePercentile != null && <span className="pf-tag">1年价位 {p.pricePercentile.toFixed(0)}%</span>}
                      {p.premiumRatePct != null && <span className="pf-tag">溢价 {signedPct(p.premiumRatePct)}</span>}
                    </div>

                    <div className="pf-diag-hint">
                      <strong>短线视角：</strong>
                      {p.shortTermView}
                    </div>
                    <div className="pf-diag-hint">
                      <strong>长线视角：</strong>
                      {p.longTermView}
                    </div>
                    <div className="pf-diag-hint">
                      <strong>入选理由：</strong>
                      {p.rationale}
                    </div>
                    <div style={{ marginTop: 4 }}>
                      <Link to={instrumentDetailPath(p.code, canSeeCodeLookup)} className="pf-btn pf-btn-sm">
                        去代码查询核验六维评分 →
                      </Link>
                    </div>
                  </div>
                ))}
              </div>
            </div>
          )}
        </div>
      )}
    </section>
  )
}
