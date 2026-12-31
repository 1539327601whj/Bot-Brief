import { useCallback, useEffect, useMemo, useRef, useState } from 'react'
import { Link } from 'react-router-dom'
import MarketMarkdown from './MarketMarkdown'
import TaskStatusBanner from './TaskStatusBanner'
import HistoryDatePicker from './HistoryDatePicker'
import {
  fetchPreMarketBriefing,
  generatePreMarketBriefing,
  pushPreMarketBriefing,
  runPreMarketAuctionCheck,
  type PreMarketBriefingView,
  type PreMarketEtfDecision,
  type PreMarketHorizon,
} from '../api/preMarket'
import { isSessionChangedError } from '../utils/api'
import {
  getPageStateCache,
  runBackgroundTask,
  setPageStateCache,
  useBackgroundTask,
} from '../utils/backgroundTasks'
import { safeHttpUrl } from '../utils/safeUrl'
import './PreMarketBriefingPanel.css'

const PRE_MARKET_GEN_TASK = 'pre-market:generate'
const PRE_MARKET_CACHE_KEY = 'pre-market:latest'

type HorizonTab = 'ACTIONABLE' | 'RESONANCE' | 'SHORT_TERM' | 'LONG_TERM' | 'AVOID' | 'MINE'

interface Props {
  isAdmin: boolean
  isDemo: boolean
  standalone?: boolean
  onNotify?: (msg: string) => void
  onError?: (msg: string) => void
  onOpenUsOvernight?: () => void
}

function isPreOpenHoursNow(): boolean {
  const now = new Date()
  const bjMs = now.getTime() + (now.getTimezoneOffset() + 480) * 60_000
  const bj = new Date(bjMs)
  const mins = bj.getHours() * 60 + bj.getMinutes()
  return mins >= 6 * 60 + 30 && mins <= 9 * 60 + 45
}

function todayBeijingDate(): string {
  const now = new Date()
  const bj = new Date(now.getTime() + (now.getTimezoneOffset() + 480) * 60_000)
  const y = bj.getFullYear()
  const m = String(bj.getMonth() + 1).padStart(2, '0')
  const d = String(bj.getDate()).padStart(2, '0')
  return `${y}-${m}-${d}`
}

function signedPct(v: number | null | undefined, digits = 2) {
  if (v == null || Number.isNaN(v)) return '--'
  return `${v > 0 ? '+' : ''}${v.toFixed(digits)}%`
}

function signedYi(v: number | null | undefined) {
  if (v == null || Number.isNaN(v)) return '--'
  return `${v > 0 ? '+' : ''}${v.toFixed(1)}亿`
}

function trendCls(v: number | null | undefined) {
  if (v == null || v === 0) return 'is-flat'
  return v > 0 ? 'is-up' : 'is-down'
}

function horizonTone(h: PreMarketHorizon) {
  switch (h) {
    case 'RESONANCE':
      return 'tone-resonance'
    case 'SHORT_TERM':
      return 'tone-short'
    case 'LONG_TERM':
      return 'tone-long'
    case 'AVOID':
      return 'tone-avoid'
    default:
      return 'tone-watch'
  }
}

function auctionTone(code?: string) {
  switch (code) {
    case 'OVERHEATED':
      return 'auc-danger'
    case 'GAP_WARN':
    case 'GAP_DOWN':
      return 'auc-warn'
    default:
      return 'auc-ok'
  }
}

export default function PreMarketBriefingPanel({
  isAdmin,
  isDemo,
  standalone = false,
  onNotify,
  onError,
  onOpenUsOvernight,
}: Props) {
  const genTask = useBackgroundTask<PreMarketBriefingView>(PRE_MARKET_GEN_TASK)
  const [briefing, setBriefing] = useState<PreMarketBriefingView | null>(
    () => getPageStateCache<PreMarketBriefingView>(PRE_MARKET_CACHE_KEY) ?? null,
  )
  const [loading, setLoading] = useState(() => !getPageStateCache<PreMarketBriefingView>(PRE_MARKET_CACHE_KEY))
  const [selectedDate, setSelectedDate] = useState<string>('')
  const [expanded, setExpanded] = useState<boolean>(() => isPreOpenHoursNow() || true)
  const [horizonTab, setHorizonTab] = useState<HorizonTab>('ACTIONABLE')
  const [showAllEvents, setShowAllEvents] = useState(false)
  const [showStrategyMd, setShowStrategyMd] = useState(false)
  const [showTrackLedger, setShowTrackLedger] = useState(false)
  const [checkingAuction, setCheckingAuction] = useState(false)
  const [pushing, setPushing] = useState(false)
  const [localHint, setLocalHint] = useState('')

  const generating = genTask?.status === 'running'
  const lastAppliedRunId = useRef<number>(genTask?.status === 'success' ? genTask.runId : 0)

  const loadBriefing = useCallback(async (date?: string) => {
    setLoading(true)
    try {
      const today = todayBeijingDate()
      const queryDate = date && date !== today ? date : undefined
      const res = await fetchPreMarketBriefing(queryDate)
      if (res.code === 200 && res.data) {
        setBriefing(res.data)
        const isToday = !queryDate && res.data.tradeDate === today
        setSelectedDate(isToday ? '' : res.data.tradeDate)
        if (!queryDate) setPageStateCache(PRE_MARKET_CACHE_KEY, res.data)
      }
    } catch {
      // 首次无归档不阻断市场观察主看板
    } finally {
      setLoading(false)
    }
  }, [])

  useEffect(() => {
    void loadBriefing()
  }, [loadBriefing])

  useEffect(() => {
    if (genTask?.status === 'success' && genTask.data && genTask.runId !== lastAppliedRunId.current) {
      lastAppliedRunId.current = genTask.runId
      setBriefing(genTask.data)
      setSelectedDate(genTask.data.tradeDate === todayBeijingDate() ? '' : genTask.data.tradeDate)
      setPageStateCache(PRE_MARKET_CACHE_KEY, genTask.data)
      setExpanded(true)
    }
  }, [genTask?.status, genTask?.runId, genTask?.data])

  const handleGenerate = async () => {
    if (!isAdmin || generating) return
    setLocalHint('')
    try {
      const data = await runBackgroundTask<PreMarketBriefingView>({
        key: PRE_MARKET_GEN_TASK,
        title: '盘前 ETF 作战简报 · 隔夜消息与策略生成',
        route: '/market-watch',
        detail: '正在拉取上一交易日收盘至今的五源要闻、隔夜外盘、昨日资金流并生成短/长线 ETF 决策',
        executor: async () => {
          // 「刷新/生成今日盘前」始终不传历史 selectedDate，由后端按北京时间当天生成今日简报，绝不误覆盖历史归档
          const res = await generatePreMarketBriefing(undefined)
          if (res.code === 200 && res.data) return res.data
          throw new Error(res.message || '生成盘前 ETF 简报失败')
        },
        summarize: res =>
          `${res.tradeDate} 盘前简报完成：共振 ${res.resonanceCount} / 短线 ${res.shortTermCount} / 长线 ${res.longTermCount} / 避坑 ${res.avoidCount}`,
        onSuccess: res => setPageStateCache(PRE_MARKET_CACHE_KEY, res),
      })
      setBriefing(data)
      setSelectedDate(data.tradeDate === todayBeijingDate() ? '' : data.tradeDate)
      setExpanded(true)
      onNotify?.(`已生成 ${data.tradeDate} 盘前 ETF 作战简报（隔夜 ${data.headlineEvents.length} 条要闻）`)
    } catch (err) {
      if (isSessionChangedError(err)) return
      onError?.(err instanceof Error ? err.message : '生成盘前 ETF 简报失败')
    }
  }

  const handleAuctionCheck = async () => {
    if (!isAdmin || checkingAuction) return
    setCheckingAuction(true)
    setLocalHint('')
    try {
      // 集合竞价核验始终只针对今日盘前归档执行，绝不传历史日期覆写历史归档
      const res = await runPreMarketAuctionCheck(undefined)
      if (res.code === 200 && res.data) {
        setLocalHint(res.data.summary)
        onNotify?.(res.data.summary)
        await loadBriefing(undefined)
      } else {
        onError?.(res.message || '集合竞价核验失败')
      }
    } catch (err) {
      onError?.(err instanceof Error ? err.message : '集合竞价核验请求失败')
    } finally {
      setCheckingAuction(false)
    }
  }

  const handlePush = async () => {
    if (!isAdmin || isDemo || pushing) return
    setPushing(true)
    try {
      const res = await pushPreMarketBriefing(briefing?.tradeDate || undefined)
      if (res.code === 200 && res.data) {
        onNotify?.(
          `盘前 ETF 简报已推送：成功 ${res.data.sentChannels} 个渠道${res.data.failedChannels > 0 ? `，失败 ${res.data.failedChannels} 个` : ''}`,
        )
        await loadBriefing(briefing?.tradeDate || undefined)
      } else {
        onError?.(res.message || '推送盘前简报失败')
      }
    } catch (err) {
      onError?.(err instanceof Error ? err.message : '推送盘前简报失败')
    } finally {
      setPushing(false)
    }
  }

  const mineCount = useMemo(
    () => (briefing?.etfDecisions ?? []).filter(d => d.heldByUser || d.watchedByUser).length,
    [briefing],
  )

  const filteredDecisions = useMemo<PreMarketEtfDecision[]>(() => {
    const all = briefing?.etfDecisions ?? []
    switch (horizonTab) {
      case 'ACTIONABLE':
        return all.filter(d => d.horizon !== 'WATCH')
      case 'RESONANCE':
        return all.filter(d => d.horizon === 'RESONANCE')
      case 'SHORT_TERM':
        return all.filter(d => d.horizon === 'SHORT_TERM' || d.horizon === 'RESONANCE')
      case 'LONG_TERM':
        return all.filter(d => d.horizon === 'LONG_TERM' || d.horizon === 'RESONANCE')
      case 'AVOID':
        return all.filter(d => d.horizon === 'AVOID')
      case 'MINE':
        return all.filter(d => d.heldByUser || d.watchedByUser)
      default:
        return all
    }
  }, [briefing, horizonTab])

  const visibleEvents = useMemo(() => {
    const list = briefing?.headlineEvents ?? []
    return showAllEvents ? list : list.slice(0, 6)
  }, [briefing, showAllEvents])

  const isViewingToday = Boolean(briefing?.available && briefing.tradeDate === todayBeijingDate())

  return (
    <section className="pm-panel" aria-label="交易日盘前 ETF 作战简报">
      <header className="pm-header">
        <div className="pm-head-left">
          <div className="pm-title-row">
            <span className="pm-kicker">PRE-MARKET ETF BRIEFING</span>
            <h3>🌅 交易日盘前 ETF 作战简报</h3>
            {briefing?.available && (
              <>
                <span className="pm-date-pill">{briefing.tradeDate}</span>
                <span className={`pm-badge ${briefing.aiGenerated ? 'is-ai' : 'is-rule'}`}>
                  {briefing.aiGenerated ? '✨ DeepSeek 盘前总策略' : '📐 量化规则研判'}
                </span>
                {briefing.auctionChecked && (
                  <span className="pm-badge is-auction" title={`核验时间：${briefing.auctionCheckedAt || ''}`}>
                    ⚡ 09:26 竞价已核验
                  </span>
                )}
              </>
            )}
          </div>
          <p className="pm-sub">
            {briefing?.overnight?.window?.label
              ? `隔夜资讯窗口：${briefing.overnight.window.label}（自动跨周末/节假日回溯至上一交易日 15:00）`
              : '每个交易日 08:40 自动汇聚上一交易日收盘至今的重要消息面、隔夜外盘与昨日真实资金流，给出今日 ETF 短线/长线进场建议。'}
          </p>
        </div>

        <div className="pm-actions">
          {briefing && briefing.recentHistory.length > 0 && (
            <HistoryDatePicker
              label="历史回看"
              value={selectedDate}
              onChange={d => {
                setSelectedDate(d)
                void loadBriefing(d || undefined)
              }}
              availableDates={briefing.recentHistory.map(h => ({
                date: h.tradeDate,
                summary: `共振 ${h.resonanceCount} / 短 ${h.shortCount} / 长 ${h.longCount}${h.auctionChecked ? ' · 已竞价' : ''}`,
              }))}
              emptyLabel="今日实时"
              selectedSuffix="盘前归档"
              liveOptionLabel="今日实时"
              liveToday={true}
              liveTodaySummary="返回今日最新盘前作战简报"
              ariaLabel="切换历史盘前简报日期"
            />
          )}

          {isAdmin && (
            <>
              <button
                type="button"
                className="pm-btn pm-btn-primary"
                disabled={generating}
                onClick={handleGenerate}
                title="始终按北京时间今日生成或刷新盘前简报，不会覆盖历史归档"
              >
                {generating ? '生成盘前简报中…' : isViewingToday ? '🔄 刷新今日盘前' : '🌅 生成今日盘前'}
              </button>
              {briefing?.available && (
                <>
                  <button
                    type="button"
                    className="pm-btn pm-btn-secondary"
                    disabled={checkingAuction}
                    onClick={handleAuctionCheck}
                    title="拉取当前/09:26 集合竞价开盘价与 IOPV 溢价，防大幅高开追高"
                  >
                    {checkingAuction ? '竞价核验中…' : '⚡ 竞价防追高校验'}
                  </button>
                  {!isDemo && (
                    <button
                      type="button"
                      className="pm-btn pm-btn-secondary"
                      disabled={pushing}
                      onClick={handlePush}
                      title="推送企微 4096 字节防截断紧凑版至已启用渠道"
                    >
                      {pushing ? '推送中…' : briefing.pushed ? '📤 再次推送' : '📤 推送简报'}
                    </button>
                  )}
                </>
              )}
            </>
          )}

          {!standalone && (
            <button
              type="button"
              className="pm-btn pm-btn-ghost"
              onClick={() => setExpanded(v => !v)}
            >
              {expanded ? '收起盘前 ▴' : '展开盘前 ▾'}
            </button>
          )}
        </div>
      </header>

      <TaskStatusBanner tasks={[genTask]} showSuccess={false} showError={true} />

      {localHint && <div className="pm-inline-hint">⚡ {localHint}</div>}

      {/* 折叠态摘要栏 */}
      {!standalone && !expanded && briefing?.available && (
        <div className="pm-collapsed-bar" onClick={() => setExpanded(true)} role="button" tabIndex={0}>
          <span className="pm-collapsed-summary">{briefing.marketSummary}</span>
          <span className="pm-collapsed-cue">展开查看今日 ETF 短/长线进场清单 →</span>
        </div>
      )}

      {(standalone || expanded) && (
        loading && !briefing ? (
          <div className="pm-empty">正在读取交易日盘前 ETF 作战简报…</div>
        ) : !briefing?.available ? (
          <div className="pm-empty">
            <strong>{briefing?.tradeDate || '今日'} 盘前 ETF 作战简报尚未生成</strong>
            <span>
              工作日 08:40 系统将自动生成并推送；现在也可由管理员点击右上角「🌅 立即生成盘前简报」立即生成（空仓也能用）。
            </span>
          </div>
        ) : (
          <div className="pm-body">
            {/* 1. 一句话总览 + 昨日真实资金流 + 今日高星日程提醒 */}
            <div className="pm-summary-strip">
              <div className="pm-summary-main">{briefing.marketSummary}</div>
              <div className="pm-summary-meta">
                {briefing.overnight?.yesterdayFlow?.summaryNote && (
                  <span className="pm-meta-chip">
                    💰 昨日资金流：{briefing.overnight.yesterdayFlow.summaryNote}
                  </span>
                )}
                {briefing.overnight?.todayCalendars?.slice(0, 2).map(cal => (
                  <span key={cal.id} className="pm-meta-chip is-cal">
                    📅 今日重磅 {cal.eventTime.slice(11, 16)} · {cal.country} {cal.title}
                  </span>
                ))}
                {briefing.generatedAt && (
                  <span className="pm-meta-time">更新于 {briefing.generatedAt}</span>
                )}
              </div>
            </div>

            {/* 1.2 美股隔夜 3–5 行紧凑摘要（只读合流，不改变现有盘前评分与仓位规则） */}
            {briefing.overnight?.usOvernight && briefing.overnight.usOvernight.summaryLines?.length > 0 && (
              <div className="pm-us-excerpt">
                <div className="pm-us-excerpt-head">
                  <div className="pm-us-excerpt-title">
                    <strong>🌙 美股隔夜摘要</strong>
                    <span>
                      {briefing.overnight.usOvernight.usMarketClosed
                        ? '美股昨夜休市'
                        : `美东 ${briefing.overnight.usOvernight.latestUsTradeDate || '--'} · 机会 ${briefing.overnight.usOvernight.opportunityCount} / 暂避 ${briefing.overnight.usOvernight.avoidCount}`}
                    </span>
                  </div>
                  {onOpenUsOvernight ? (
                    <button type="button" className="pm-link-btn" onClick={onOpenUsOvernight}>
                      查看完整美股隔夜与四栏核验 →
                    </button>
                  ) : (
                    <Link to="/market-watch?view=us-overnight" className="pm-link-btn">
                      查看完整美股隔夜与四栏核验 →
                    </Link>
                  )}
                </div>
                <ul className="pm-us-excerpt-list">
                  {briefing.overnight.usOvernight.summaryLines.slice(0, 5).map((line, i) => (
                    <li key={i}>{line}</li>
                  ))}
                </ul>
              </div>
            )}

            {/* 1.5 近 7 日赛道多日催化共振 & 昨日 ETF 逆势资金吸筹（ADR-042） */}
            {((briefing.overnight?.sectorResonances?.length ?? 0) > 0
              || (briefing.overnight?.contrarianFlows?.length ?? 0) > 0) && (
              <div className="pm-radar-grid">
                {(briefing.overnight?.sectorResonances?.length ?? 0) > 0 && (
                  <div className="pm-radar-box is-resonance">
                    <div className="pm-radar-head">
                      <strong>🔥 近 7 日赛道多日催化共振</strong>
                      <span>跨日政策 / 海外龙头 / 产业落地连续升温</span>
                    </div>
                    <div className="pm-radar-list">
                      {briefing.overnight!.sectorResonances!.slice(0, 4).map(r => (
                        <div key={r.code} className="pm-radar-item">
                          <div className="pm-radar-item-top">
                            <Link to={`/code-lookup?code=${r.code}`} className="pm-radar-name">
                              {r.name}
                            </Link>
                            <span className="pm-radar-code">{r.code}</span>
                            <span className="pm-radar-tag is-hot">
                              跨{r.distinctDays}天 · {r.eventCount}条催化
                            </span>
                            {r.netFlow1dYi != null && r.netFlow1dYi >= 0.8 && (
                              <span className="pm-radar-tag is-flow">
                                昨净申购 {signedYi(r.netFlow1dYi)}
                              </span>
                            )}
                          </div>
                          <div className="pm-radar-desc">{r.summary}</div>
                          {r.recentTitles?.length > 0 && (
                            <div className="pm-radar-titles">
                              {r.recentTitles.slice(0, 3).map((t, i) => (
                                <span key={i} className="pm-radar-title-line">• {t}</span>
                              ))}
                            </div>
                          )}
                        </div>
                      ))}
                    </div>
                  </div>
                )}

                {(briefing.overnight?.contrarianFlows?.length ?? 0) > 0 && (
                  <div className="pm-radar-box is-flow">
                    <div className="pm-radar-head">
                      <strong>💰 昨日 ETF 逆势吸筹 / 持续净申购</strong>
                      <span>官方份额变动 × 涨跌背离（资金左侧抢跑线索）</span>
                    </div>
                    <div className="pm-radar-list">
                      {briefing.overnight!.contrarianFlows!.slice(0, 4).map(cf => (
                        <div key={cf.code} className="pm-radar-item">
                          <div className="pm-radar-item-top">
                            <Link to={`/code-lookup?code=${cf.code}`} className="pm-radar-name">
                              {cf.name}
                            </Link>
                            <span className="pm-radar-code">{cf.code}</span>
                            <span className={`pm-radar-tag ${cf.flowTag === '逆势吸筹' ? 'is-contrarian' : 'is-flow'}`}>
                              {cf.flowTag}
                            </span>
                            {cf.prevPctChange != null && (
                              <span className={`pm-radar-pct ${trendCls(cf.prevPctChange)}`}>
                                昨 {signedPct(cf.prevPctChange)}
                              </span>
                            )}
                          </div>
                          <div className="pm-radar-desc">{cf.note}</div>
                        </div>
                      ))}
                    </div>
                  </div>
                )}
              </div>
            )}

            {/* 2. 昨日收盘至今 Top 重要消息面 */}
            <div className="pm-section">
              <div className="pm-section-head">
                <h4>一、上个交易日收盘至今最重要消息面（{briefing.headlineEvents.length} 条）</h4>
                <div className="pm-section-tools">
                  {briefing.headlineEvents.length > 6 && (
                    <button
                      type="button"
                      className="pm-link-btn"
                      onClick={() => setShowAllEvents(v => !v)}
                    >
                      {showAllEvents ? '收起部分' : `展开全部 ${briefing.headlineEvents.length} 条`}
                    </button>
                  )}
                  <Link to="/news-radar" className="pm-link-btn">
                    进入实时资讯雷达 →
                  </Link>
                </div>
              </div>

              {visibleEvents.length === 0 ? (
                <div className="pm-soft-empty">当前隔夜窗口暂无 L1/L2 重大突发消息，盘面预计以存量轮动为主。</div>
              ) : (
                <div className="pm-event-grid">
                  {visibleEvents.map(ev => {
                    const href = safeHttpUrl(ev.url)
                    return (
                      <div key={ev.fingerprint} className="pm-event-card">
                        <div className="pm-event-top">
                          <span className={`pm-tier tier-${ev.tier.toLowerCase()}`}>{ev.tier}</span>
                          <span className={`pm-pol pol-${ev.polarity.toLowerCase()}`}>{ev.polarityLabel}</span>
                          {ev.aiRefined && <span className="pm-ai-chip">AI精标</span>}
                          <span className="pm-event-src">
                            {ev.corroboratedSources?.length >= 2
                              ? `${ev.corroboratedSources.slice(0, 2).join('/')}·多源`
                              : ev.source}{' '}
                            · {ev.publishedAt.slice(5)}
                          </span>
                        </div>
                        <div className="pm-event-title">
                          {href ? (
                            <a href={href} target="_blank" rel="noreferrer">
                              {ev.title} ↗
                            </a>
                          ) : (
                            ev.title
                          )}
                        </div>
                        {ev.aiRefined && ev.aiNote && (
                          <div className="pm-event-ainote">💡 {ev.aiNote}</div>
                        )}
                        {ev.impacts && ev.impacts.length > 0 && (
                          <div className="pm-event-impacts">
                            {ev.impacts.slice(0, 4).map(imp => (
                              <Link
                                key={`${ev.fingerprint}-${imp.code}`}
                                to={`/code-lookup?code=${imp.code}`}
                                className={`pm-imp-pill dir-${imp.direction.toLowerCase()}`}
                                title={imp.reason}
                              >
                                {imp.name}·{imp.directionLabel}
                              </Link>
                            ))}
                          </div>
                        )}
                      </div>
                    )
                  })}
                </div>
              )}
            </div>

            {/* 3. 今日 ETF 机会与进场建议（短线 vs 长线清晰分档） */}
            <div className="pm-section">
              <div className="pm-section-head">
                <h4>二、今日 ETF 作战分级（能否进场 · 短线还是长线）</h4>
                <div className="pm-tabs" role="tablist">
                  <button
                    type="button"
                    role="tab"
                    aria-selected={horizonTab === 'ACTIONABLE'}
                    className={`pm-tab ${horizonTab === 'ACTIONABLE' ? 'active' : ''}`}
                    onClick={() => setHorizonTab('ACTIONABLE')}
                  >
                    全部核心 ({briefing.resonanceCount + briefing.shortTermCount + briefing.longTermCount + briefing.avoidCount})
                  </button>
                  <button
                    type="button"
                    role="tab"
                    aria-selected={horizonTab === 'RESONANCE'}
                    className={`pm-tab tab-res ${horizonTab === 'RESONANCE' ? 'active' : ''}`}
                    onClick={() => setHorizonTab('RESONANCE')}
                  >
                    🔥 长短共振 ({briefing.resonanceCount})
                  </button>
                  <button
                    type="button"
                    role="tab"
                    aria-selected={horizonTab === 'SHORT_TERM'}
                    className={`pm-tab tab-short ${horizonTab === 'SHORT_TERM' ? 'active' : ''}`}
                    onClick={() => setHorizonTab('SHORT_TERM')}
                  >
                    ⚡ 适合短线 ({briefing.shortTermCount + briefing.resonanceCount})
                  </button>
                  <button
                    type="button"
                    role="tab"
                    aria-selected={horizonTab === 'LONG_TERM'}
                    className={`pm-tab tab-long ${horizonTab === 'LONG_TERM' ? 'active' : ''}`}
                    onClick={() => setHorizonTab('LONG_TERM')}
                  >
                    🛡️ 适合长线 ({briefing.longTermCount + briefing.resonanceCount})
                  </button>
                  <button
                    type="button"
                    role="tab"
                    aria-selected={horizonTab === 'AVOID'}
                    className={`pm-tab tab-avoid ${horizonTab === 'AVOID' ? 'active' : ''}`}
                    onClick={() => setHorizonTab('AVOID')}
                  >
                    ⚠️ 避坑防守 ({briefing.avoidCount})
                  </button>
                  {mineCount > 0 && (
                    <button
                      type="button"
                      role="tab"
                      aria-selected={horizonTab === 'MINE'}
                      className={`pm-tab ${horizonTab === 'MINE' ? 'active' : ''}`}
                      onClick={() => setHorizonTab('MINE')}
                    >
                      🎯 我的持仓/自选 ({mineCount})
                    </button>
                  )}
                </div>
              </div>

              {filteredDecisions.length === 0 ? (
                <div className="pm-soft-empty">当前分档下今日暂无符合条件的 ETF，可切换其他分档查看。</div>
              ) : (
                <div className="pm-etf-grid">
                  {filteredDecisions.map(d => (
                    <article key={d.code} className={`pm-etf-card ${horizonTone(d.horizon)}`}>
                      <div className="pm-etf-head">
                        <div className="pm-etf-id">
                          <Link to={`/code-lookup?code=${d.code}`} className="pm-etf-name">
                            {d.name}
                          </Link>
                          <span className="pm-etf-code">{d.code}</span>
                          <span className="pm-etf-grp">{d.groupLabel}</span>
                          {d.heldByUser && <span className="pm-user-tag is-held">已持仓</span>}
                          {!d.heldByUser && d.watchedByUser && <span className="pm-user-tag is-watch">自选</span>}
                          {!d.longTermEligible && (
                            <span className="pm-cycle-tag" title="高波动/周期赛道，按反夕阳纪律仅做波段不做长线躺平底仓">
                              仅限波段
                            </span>
                          )}
                        </div>
                        <span className={`pm-horizon-badge ${horizonTone(d.horizon)}`}>
                          {d.horizonLabel}
                        </span>
                      </div>

                      <div className="pm-action-box">
                        <div className="pm-action-title">🎯 {d.entryAction}</div>
                        <p className="pm-action-detail">{d.entryDetail}</p>
                      </div>

                      {/* 09:26 集合竞价防追高校验结果条 */}
                      {d.auctionCheck && (
                        <div className={`pm-auction-strip ${auctionTone(d.auctionCheck.verdictCode)}`}>
                          <strong>⚡ {d.auctionCheck.verdictLabel}</strong>
                          <span>{d.auctionCheck.advice}</span>
                        </div>
                      )}

                      {/* 核心量化指标带 */}
                      <div className="pm-metrics-row">
                        {d.pePercentile != null && (
                          <span className="pm-metric-pill">PE分位 {d.pePercentile.toFixed(0)}%</span>
                        )}
                        {d.pricePercentile1Y != null && (
                          <span className="pm-metric-pill">1年价位 {d.pricePercentile1Y.toFixed(0)}%</span>
                        )}
                        {d.prevPctChange != null && (
                          <span className={`pm-metric-pill ${trendCls(d.prevPctChange)}`}>
                            昨收 {signedPct(d.prevPctChange)}
                          </span>
                        )}
                        {d.premiumRatePct != null && (
                          <span
                            className={`pm-metric-pill ${
                              d.premiumLevel === 'DANGER'
                                ? 'is-danger'
                                : d.premiumLevel === 'WARN'
                                  ? 'is-warn'
                                  : ''
                            }`}
                          >
                            溢价 {signedPct(d.premiumRatePct)}
                          </span>
                        )}
                        {d.netFlow1dYi != null && (
                          <span className={`pm-metric-pill ${trendCls(d.netFlow1dYi)}`}>
                            昨净申赎 {signedYi(d.netFlow1dYi)}
                          </span>
                        )}
                      </div>

                      {/* 短线 vs 长线双视角对照 */}
                      <div className="pm-dual-horizon">
                        <div className="pm-dual-item">
                          <span className="pm-dual-label is-short">短线 1–2周</span>
                          <span>{d.shortTermNote}</span>
                        </div>
                        <div className="pm-dual-item">
                          <span className="pm-dual-label is-long">长线 6–24月</span>
                          <span>{d.longTermNote}</span>
                        </div>
                      </div>

                      {d.matchedEventTitles.length > 0 && (
                        <div className="pm-etf-news-cue">
                          {d.matchedEventTitles.slice(0, 2).map((t, idx) => (
                            <div key={idx} className="pm-etf-news-line">
                              • {t}
                            </div>
                          ))}
                        </div>
                      )}
                    </article>
                  ))}
                </div>
              )}
            </div>

            {/* 4. 底部工具条：DeepSeek 盘前总策略 + 近 30 天 T+0/T+3/T+5 事后验证胜率账本 */}
            <div className="pm-footer-drawers">
              <div className="pm-drawer-bar">
                <button
                  type="button"
                  className={`pm-btn pm-btn-secondary ${showStrategyMd ? 'is-open' : ''}`}
                  onClick={() => setShowStrategyMd(v => !v)}
                >
                  📝 {briefing.aiGenerated ? 'DeepSeek 盘前总参谋策略' : '盘前规则总策略'} {showStrategyMd ? '▴' : '▾'}
                </button>
                <button
                  type="button"
                  className={`pm-btn pm-btn-secondary ${showTrackLedger ? 'is-open' : ''}`}
                  onClick={() => setShowTrackLedger(v => !v)}
                >
                  📊 近30天盘前建议 T+0/T+3/T+5 胜率复盘账本
                  {briefing.trackStats && briefing.trackStats.totalTracked > 0
                    ? ` (${briefing.trackStats.totalTracked}笔)`
                    : ''}{' '}
                  {showTrackLedger ? '▴' : '▾'}
                </button>
                <span className="pm-disclaimer-inline">{briefing.disclaimer}</span>
              </div>

              {showStrategyMd && briefing.summaryMarkdown && (
                <div className="pm-md-box">
                  <MarketMarkdown>{briefing.summaryMarkdown}</MarketMarkdown>
                </div>
              )}

              {showTrackLedger && briefing.trackStats && (
                <div className="pm-track-box">
                  <p className="pm-track-summary">{briefing.trackStats.summaryNote}</p>
                  {briefing.trackStats.buckets.length > 0 && (
                    <div className="pm-track-buckets">
                      {briefing.trackStats.buckets.map(b => (
                        <div key={b.horizon} className="pm-track-bucket-card">
                          <div className="pm-tb-title">
                            <strong>{b.label}</strong>
                            <span>样本 {b.sampleCount} 笔</span>
                          </div>
                          <div className="pm-tb-stats">
                            <span>
                              T+0 胜率 {b.t0WinRatePct != null ? `${b.t0WinRatePct}%` : '待结算'}
                            </span>
                            <span className={trendCls(b.t0MedianPct)}>
                              T+0 中位 {signedPct(b.t0MedianPct)}
                            </span>
                            <span className={trendCls(b.t3MedianPct)}>
                              T+3 中位 {signedPct(b.t3MedianPct)}
                            </span>
                            <span className={trendCls(b.t5MedianPct)}>
                              T+5 中位 {signedPct(b.t5MedianPct)}
                            </span>
                          </div>
                        </div>
                      ))}
                    </div>
                  )}
                </div>
              )}
            </div>
          </div>
        )
      )}
    </section>
  )
}
