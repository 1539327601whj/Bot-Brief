import { useCallback, useEffect, useMemo, useRef, useState } from 'react'
import { Link } from 'react-router-dom'
import MarketMarkdown from './MarketMarkdown'
import TaskStatusBanner from './TaskStatusBanner'
import HistoryDatePicker from './HistoryDatePicker'
import type { KlineSidebarItem } from './MarketKlineTerminal'
import {
  fetchIntradayBriefing,
  generateIntradayBriefing,
  pushIntradayBriefing,
  type IntradayBriefingView,
  type IntradayEtfItem,
  type IntradayStance,
} from '../api/intradayBriefing'
import { isSessionChangedError } from '../utils/api'
import {
  getPageStateCache,
  runBackgroundTask,
  setPageStateCache,
  useBackgroundTask,
} from '../utils/backgroundTasks'
import { safeHttpUrl } from '../utils/safeUrl'
import './IntradayBriefingPanel.css'

const INTRADAY_GEN_TASK = 'intraday-briefing:generate'
const INTRADAY_CACHE_KEY = 'intraday-briefing:latest'

type StanceFilter = 'FOCUS' | 'CATALYST_UP' | 'LOW_ABSORB' | 'OVERHEAT_WARN' | 'DEFENSIVE' | 'MINE' | 'ALL'
type NewsFilter = 'ALL' | 'L1' | 'BULLISH' | 'BEARISH'

interface Props {
  isAdmin: boolean
  isDemo: boolean
  onNotify?: (msg: string) => void
  onError?: (msg: string) => void
  onOpenKline?: (code: string, title: string, items: KlineSidebarItem[]) => void
}

function signedPct(v: number | null | undefined, digits = 2): string {
  if (v == null || Number.isNaN(v)) return '--'
  return `${v > 0 ? '+' : ''}${v.toFixed(digits)}%`
}

function trendCls(v: number | null | undefined): string {
  if (v == null || v === 0) return 'is-flat'
  return v > 0 ? 'is-up' : 'is-down'
}

function stanceTone(s: IntradayStance): string {
  switch (s) {
    case 'CATALYST_UP':
      return 'tone-up'
    case 'LOW_ABSORB':
      return 'tone-low'
    case 'OVERHEAT_WARN':
      return 'tone-warn'
    case 'DEFENSIVE':
      return 'tone-def'
    default:
      return 'tone-neutral'
  }
}

function verifyTone(status: string): string {
  switch (status) {
    case 'REALIZED':
    case 'AVOID_HIT':
      return 'ver-ok'
    case 'OVERHEATED':
      return 'ver-warn'
    case 'DIVERGED':
      return 'ver-bad'
    default:
      return 'ver-flat'
  }
}

function checkpointLabel(cp?: string | null): string {
  switch (cp) {
    case 'MIDDAY_1135':
      return '11:35 午间复盘'
    case 'LATE_1425':
      return '14:25 尾盘决断'
    case 'CLOSE_1505':
      return '15:05 收盘定稿'
    case 'MANUAL':
      return '实时手动 AI'
    default:
      return '实时规则滚动'
  }
}

function isIntradayNowBeijing(): boolean {
  const now = new Date()
  const bj = new Date(now.getTime() + (now.getTimezoneOffset() + 480) * 60_000)
  const dow = bj.getDay()
  if (dow === 0 || dow === 6) return false
  const mins = bj.getHours() * 60 + bj.getMinutes()
  // 剔除 11:35–12:55 午间休市，仅在早盘 09:00–11:35 与午盘 12:55–15:10 滚动刷新
  return (mins >= 9 * 60 && mins <= 11 * 60 + 35) || (mins >= 12 * 60 + 55 && mins <= 15 * 60 + 10)
}

function todayBeijingDate(): string {
  const now = new Date()
  const bj = new Date(now.getTime() + (now.getTimezoneOffset() + 480) * 60_000)
  const y = bj.getFullYear()
  const m = String(bj.getMonth() + 1).padStart(2, '0')
  const d = String(bj.getDate()).padStart(2, '0')
  return `${y}-${m}-${d}`
}

export default function IntradayBriefingPanel({
  isAdmin,
  isDemo,
  onNotify,
  onError,
  onOpenKline,
}: Props) {
  const genTask = useBackgroundTask<IntradayBriefingView>(INTRADAY_GEN_TASK)
  const [briefing, setBriefing] = useState<IntradayBriefingView | null>(
    () => getPageStateCache<IntradayBriefingView>(INTRADAY_CACHE_KEY) ?? null,
  )
  const [loading, setLoading] = useState(
    () => !getPageStateCache<IntradayBriefingView>(INTRADAY_CACHE_KEY),
  )
  const [selectedDate, setSelectedDate] = useState<string>('')
  const [stanceFilter, setStanceFilter] = useState<StanceFilter>('FOCUS')
  const [newsFilter, setNewsFilter] = useState<NewsFilter>('ALL')
  const [showAllNews, setShowAllNews] = useState(false)
  const [showAiMd, setShowAiMd] = useState(true)
  const [pushing, setPushing] = useState(false)
  const [autoRoll, setAutoRoll] = useState(true)

  const generating = genTask?.status === 'running'
  const lastAppliedRunId = useRef<number>(genTask?.status === 'success' ? genTask.runId : 0)

  const loadBriefing = useCallback(async (date?: string, silent = false) => {
    if (!silent) setLoading(true)
    try {
      const today = todayBeijingDate()
      const queryDate = date && date !== today ? date : undefined
      const res = await fetchIntradayBriefing(queryDate)
      if (res.code === 200 && res.data) {
        setBriefing(res.data)
        const isTodayOrLive = !queryDate && (res.data.liveComputed || res.data.tradeDate === today)
        setSelectedDate(isTodayOrLive ? '' : res.data.tradeDate)
        if (!queryDate) setPageStateCache(INTRADAY_CACHE_KEY, res.data)
      }
    } catch {
      // 不阻断主页面渲染
    } finally {
      if (!silent) setLoading(false)
    }
  }, [])

  useEffect(() => {
    void loadBriefing()
  }, [loadBriefing])

  // 交易时段每 5 分钟零费用静默滚动刷新今日盘中态势（正在回看历史日期或切后台时不打断用户）
  useEffect(() => {
    if (!autoRoll) return
    const timer = window.setInterval(() => {
      if (typeof document !== 'undefined' && document.visibilityState !== 'visible') return
      const today = todayBeijingDate()
      if (isIntradayNowBeijing() && (!selectedDate || selectedDate === today)) {
        void loadBriefing(undefined, true)
      }
    }, 5 * 60_000)
    return () => window.clearInterval(timer)
  }, [autoRoll, selectedDate, loadBriefing])

  useEffect(() => {
    if (genTask?.status === 'success' && genTask.data && genTask.runId !== lastAppliedRunId.current) {
      lastAppliedRunId.current = genTask.runId
      setBriefing(genTask.data)
      const isToday = genTask.data.liveComputed || genTask.data.tradeDate === todayBeijingDate()
      setSelectedDate(isToday ? '' : genTask.data.tradeDate)
      setPageStateCache(INTRADAY_CACHE_KEY, genTask.data)
    }
  }, [genTask?.status, genTask?.runId, genTask?.data])

  const handleGenerate = async () => {
    if (!isAdmin || generating) return
    try {
      const data = await runBackgroundTask<IntradayBriefingView>({
        key: INTRADAY_GEN_TASK,
        title: '盘中实时作战简报 · 五源抓取与 AI 总结',
        route: '/market-watch',
        detail: '正在拉取今日 09:00 至今最新五源快讯与实时量价，并生成 DeepSeek 盘中策略',
        executor: async () => {
          // 「刷新/生成今日盘中」始终不传历史 selectedDate，由后端按北京时间当天生成今日简报，避免误刷昨日归档
          const res = await generateIntradayBriefing(undefined)
          if (res.code === 200 && res.data) return res.data
          throw new Error(res.message || '生成盘中实时简报失败')
        },
        summarize: res =>
          `${res.tradeDate} 盘中更新完成：新讯 ${res.newNewsCount} 条 · 催化 ${res.catalystUpCount} / 预警 ${res.overheatWarnCount} / 防守 ${res.defensiveCount}`,
        onSuccess: res => setPageStateCache(INTRADAY_CACHE_KEY, res),
      })
      setBriefing(data)
      const isToday = data.liveComputed || data.tradeDate === todayBeijingDate()
      setSelectedDate(isToday ? '' : data.tradeDate)
      onNotify?.(`已刷新 ${data.tradeDate} 盘中实时作战简报（09:00 至今共 ${data.newNewsCount} 条高价值新讯）`)
    } catch (err) {
      if (isSessionChangedError(err)) return
      onError?.(err instanceof Error ? err.message : '生成盘中实时简报失败')
    }
  }

  const handlePush = async () => {
    if (!isAdmin || isDemo || pushing) return
    setPushing(true)
    try {
      const res = await pushIntradayBriefing(briefing?.tradeDate || undefined)
      if (res.code === 200 && res.data) {
        onNotify?.(`盘中实时作战简报已推送：成功 ${res.data.sentChannels} 个渠道`)
        await loadBriefing(briefing?.tradeDate || undefined, true)
      } else {
        onError?.(res.message || '推送盘中简报失败')
      }
    } catch (err) {
      onError?.(err instanceof Error ? err.message : '推送盘中简报失败')
    } finally {
      setPushing(false)
    }
  }

  const filteredNews = useMemo(() => {
    const list = briefing?.headlineEvents ?? []
    return list.filter(ev => {
      if (newsFilter === 'L1') return ev.tier === 'L1'
      if (newsFilter === 'BULLISH') return ev.polarity === 'BULLISH'
      if (newsFilter === 'BEARISH') return ev.polarity === 'BEARISH'
      return true
    })
  }, [briefing?.headlineEvents, newsFilter])

  const filteredEtfs = useMemo(() => {
    const list = briefing?.etfItems ?? []
    switch (stanceFilter) {
      case 'FOCUS':
        return list.filter(i => i.stance !== 'NEUTRAL')
      case 'MINE':
        return list.filter(i => i.heldByUser || i.watchedByUser)
      case 'ALL':
        return list
      default:
        return list.filter(i => i.stance === stanceFilter)
    }
  }, [briefing?.etfItems, stanceFilter])

  const mineCount = useMemo(
    () => (briefing?.etfItems ?? []).filter(i => i.heldByUser || i.watchedByUser).length,
    [briefing?.etfItems],
  )

  const handleClickEtfKline = (item: IntradayEtfItem) => {
    if (!onOpenKline) return
    const list = (filteredEtfs.length > 0 ? filteredEtfs : briefing?.etfItems ?? []).map<KlineSidebarItem>(e => ({
      code: e.code,
      name: e.name,
      subtitle: `${e.code} · ${e.stanceLabel}`,
      assetType: 'ETF',
      price: e.livePrice,
      pctChange: e.pctChange,
      priceScale: 3,
      badge: e.heldByUser ? '持' : undefined,
    }))
    onOpenKline(item.code, '盘中重点 ETF', list)
  }

  const win = briefing?.snapshot?.window
  const verifyList = briefing?.snapshot?.preMarketVerify ?? []
  const visibleNews = showAllNews ? filteredNews : filteredNews.slice(0, 8)
  const isViewingToday = Boolean(briefing?.available && briefing.tradeDate === todayBeijingDate())

  return (
    <section className="idb-card" aria-label="交易日盘中实时作战简报">
      <header className="idb-head">
        <div className="idb-head-left">
          <div className="idb-title-row">
            <span className="idb-kicker">INTRADAY LIVE BRIEFING</span>
            <h3>⚡ 交易日盘中实时 ETF 作战简报</h3>
            {briefing?.tradeDate && <span className="idb-date-pill">{briefing.tradeDate}</span>}
            {win && (
              <span className={`idb-phase-pill phase-${win.sessionPhase.toLowerCase()}`}>
                {(win.sessionPhase === 'MORNING' || win.sessionPhase === 'AFTERNOON') && (
                  <span className="idb-live-dot" aria-hidden="true" />
                )}
                {win.sessionPhaseLabel}
              </span>
            )}
            {briefing?.aiGenerated && (
              <span className="idb-ai-pill">✨ DeepSeek · {checkpointLabel(briefing.aiCheckpoint)}</span>
            )}
          </div>
          <p className="idb-window-line">
            盘中实时信息窗口：<strong>{win?.label || '今日 09:00 → 15:00'}</strong>
            <span className="idb-window-note">
              （后台五源每 3 分钟静默抓取入库 · 页面每 5 分钟零费用滚动 · 11:35 / 14:25 自动 AI 总结并推送）
            </span>
          </p>
        </div>

        <div className="idb-head-actions">
          <label className="idb-roll-toggle" title="盘中交易时段每 5 分钟自动静默刷新 09:00 至今最新消息与 ETF 态势（零 AI 费用）">
            <input type="checkbox" checked={autoRoll} onChange={e => setAutoRoll(e.target.checked)} />
            <span>5分钟滚动</span>
          </label>

          {briefing && briefing.recentHistory.length > 0 && (
            <HistoryDatePicker
              label="历史回看"
              value={selectedDate}
              onChange={next => {
                setSelectedDate(next)
                void loadBriefing(next || undefined)
              }}
              availableDates={briefing.recentHistory.map(slot => ({
                date: slot.tradeDate,
                summary: `新讯 ${slot.newsCount} / 催化 ${slot.catalystUpCount} / 预警 ${slot.overheatWarnCount}`,
              }))}
              emptyLabel="今日实时"
              selectedSuffix="盘中归档"
              liveOptionLabel="今日实时"
              liveToday={true}
              liveTodaySummary="今日盘中实时态势（09:00 → 15:00 动态滚动）"
              ariaLabel="切换历史盘中归档日期"
            />
          )}

          {isAdmin && (
            <button
              type="button"
              className="idb-btn idb-btn-primary"
              disabled={generating}
              onClick={handleGenerate}
              title="始终按北京时间今日补抓最新五源快讯并触发 DeepSeek 盘中总结，不会覆盖历史归档"
            >
              {generating ? '盘中抓取研判中...' : isViewingToday ? '🔄 刷新今日盘中' : '⚡ 生成今日盘中'}
            </button>
          )}

          {isAdmin && !isDemo && (
            <button
              type="button"
              className="idb-btn"
              disabled={pushing || !briefing?.available}
              onClick={handlePush}
              title="立即将紧凑版盘中实时作战简报推送到已启用渠道"
            >
              {pushing ? '推送中...' : briefing?.pushed ? '再次推送' : '推送盘中'}
            </button>
          )}
        </div>
      </header>

      <TaskStatusBanner tasks={[genTask]} showSuccess={true} showError={false} />

      {loading && !briefing ? (
        <div className="idb-empty">正在汇聚今日 09:00 至今的盘中实时资讯与 ETF 量价态势...</div>
      ) : !briefing || !briefing.available ? (
        <div className="idb-empty">
          <strong>当前尚未开盘或暂无今日盘中归档</strong>
          <span>交易日 09:00 开盘后将自动实时搜集并滚动呈现，管理员也可点击上方「刷新今日盘中」立即生成。</span>
        </div>
      ) : (
        <div className="idb-body">
          {/* 一句话盘中总览 */}
          {briefing.marketSummary && (
            <div className="idb-summary-bar">
              <span>{briefing.marketSummary}</span>
              {briefing.generatedAt && (
                <span className="idb-gen-clock">
                  更新于 {briefing.generatedAt.slice(11)}
                  {briefing.liveComputed ? '（实时滚动）' : '（已归档）'}
                </span>
              )}
            </div>
          )}

          {/* 1. 今日 09:00 至今新增高价值盘中快讯流 */}
          <div className="idb-section">
            <div className="idb-sec-head">
              <div className="idb-sec-title">
                <strong>📰 今日盘中新收集要闻（09:00 → {win?.windowEnd.slice(11) || '此刻'}）</strong>
                <span className="idb-sec-count">共 {briefing.newNewsCount} 条高价值消息（已严格剥离隔夜旧闻）</span>
              </div>
              <div className="idb-chip-group">
                {(
                  [
                    { key: 'ALL', label: `全部 (${briefing.headlineEvents.length})` },
                    { key: 'L1', label: 'L1 重磅' },
                    { key: 'BULLISH', label: '利好' },
                    { key: 'BEARISH', label: '利空' },
                  ] as const
                ).map(tab => (
                  <button
                    key={tab.key}
                    type="button"
                    className={`idb-chip ${newsFilter === tab.key ? 'is-active' : ''}`}
                    onClick={() => setNewsFilter(tab.key)}
                  >
                    {tab.label}
                  </button>
                ))}
              </div>
            </div>

            {visibleNews.length === 0 ? (
              <div className="idb-sub-empty">当前筛选条件下，今日 09:00 至今暂无新增高价值盘中快讯。</div>
            ) : (
              <>
                <div className="idb-news-list">
                  {visibleNews.map(ev => {
                    const url = safeHttpUrl(ev.url)
                    return (
                      <div key={ev.fingerprint} className="idb-news-row">
                        <span className="idb-news-time">
                          {ev.publishedAt.length >= 16 ? ev.publishedAt.slice(11, 16) : ev.publishedAt}
                        </span>
                        <span className={`idb-tier tier-${ev.tier.toLowerCase()}`}>{ev.tierLabel}</span>
                        <span className={`idb-pol pol-${ev.polarity.toLowerCase()}`}>{ev.polarityLabel}</span>
                        <div className="idb-news-main">
                          {url ? (
                            <a href={url} target="_blank" rel="noopener noreferrer" className="idb-news-link">
                              {ev.title}
                            </a>
                          ) : (
                            <span className="idb-news-text">{ev.title}</span>
                          )}
                          <div className="idb-news-meta">
                            <span>{ev.source}</span>
                            {ev.corroboratedSources.length > 1 && (
                              <span className="idb-corrob">{ev.corroboratedSources.length} 源印证</span>
                            )}
                            {ev.aiRefined && <span className="idb-ai-mini">AI精标</span>}
                            {ev.impacts.slice(0, 3).map(imp => (
                              <span key={`${ev.fingerprint}-${imp.code}`} className="idb-imp-tag">
                                {imp.name}({imp.code})
                              </span>
                            ))}
                          </div>
                        </div>
                      </div>
                    )
                  })}
                </div>
                {filteredNews.length > 8 && (
                  <button
                    type="button"
                    className="idb-expand-btn"
                    onClick={() => setShowAllNews(v => !v)}
                  >
                    {showAllNews ? '收起部分快讯' : `展开全部 ${filteredNews.length} 条盘中快讯`}
                  </button>
                )}
              </>
            )}
          </div>

          {/* 2. 盘中 ETF 四档实时态势 */}
          <div className="idb-section">
            <div className="idb-sec-head">
              <div className="idb-sec-title">
                <strong>🎯 盘中 ETF 实时态势分档</strong>
                <span className="idb-sec-count">结合 09:00 后新催化、实时量价与 IOPV 溢价动态分类</span>
              </div>
              <div className="idb-chip-group">
                {(
                  [
                    {
                      key: 'FOCUS',
                      label: `全部重点 (${briefing.catalystUpCount + briefing.lowAbsorbCount + briefing.overheatWarnCount + briefing.defensiveCount})`,
                    },
                    { key: 'CATALYST_UP', label: `🔥 催化走强 (${briefing.catalystUpCount})` },
                    { key: 'LOW_ABSORB', label: `👀 低位承接 (${briefing.lowAbsorbCount})` },
                    { key: 'OVERHEAT_WARN', label: `⚡ 冲高/溢价预警 (${briefing.overheatWarnCount})` },
                    { key: 'DEFENSIVE', label: `🛡️ 利空防守 (${briefing.defensiveCount})` },
                    ...(mineCount > 0 ? [{ key: 'MINE' as const, label: `我的持仓/自选 (${mineCount})` }] : []),
                    { key: 'ALL', label: `全部 (${briefing.etfItems.length})` },
                  ] as { key: StanceFilter; label: string }[]
                ).map(t => (
                  <button
                    key={t.key}
                    type="button"
                    className={`idb-chip ${stanceFilter === t.key ? 'is-active' : ''}`}
                    onClick={() => setStanceFilter(t.key)}
                  >
                    {t.label}
                  </button>
                ))}
              </div>
            </div>

            {filteredEtfs.length === 0 ? (
              <div className="idb-sub-empty">当前筛选档位暂无触发 ETF，可切至「全部」查看 30 只核心 ETF 盘中全貌。</div>
            ) : (
              <div className="idb-etf-grid">
                {filteredEtfs.map(item => (
                  <article key={item.code} className={`idb-etf-card ${stanceTone(item.stance)}`}>
                    <div className="idb-etf-top">
                      <div>
                        <div className="idb-etf-name-row">
                          <strong>{item.name}</strong>
                          <span className="idb-etf-code">{item.code}</span>
                          {item.heldByUser && <span className="idb-tag-held">持仓</span>}
                          {!item.heldByUser && item.watchedByUser && <span className="idb-tag-watch">自选</span>}
                        </div>
                        <div className="idb-etf-quote">
                          <span className={`idb-price ${trendCls(item.pctChange)}`}>
                            {item.livePrice != null ? item.livePrice.toFixed(3) : '--'}
                          </span>
                          <span className={`idb-pct ${trendCls(item.pctChange)}`}>
                            {signedPct(item.pctChange)}
                          </span>
                          {item.amountYi != null && <span className="idb-meta">成交 {item.amountYi.toFixed(1)}亿</span>}
                          {item.premiumRatePct != null && Math.abs(item.premiumRatePct) >= 0.5 && (
                            <span
                              className={`idb-prem ${
                                item.premiumLevel === 'DANGER'
                                  ? 'is-danger'
                                  : item.premiumLevel === 'WARN'
                                    ? 'is-warn'
                                    : ''
                              }`}
                            >
                              溢价 {signedPct(item.premiumRatePct)}
                            </span>
                          )}
                        </div>
                      </div>
                      <div className="idb-etf-right">
                        <span className={`idb-stance-badge ${stanceTone(item.stance)}`}>{item.stanceLabel}</span>
                        <div className="idb-etf-links">
                          {onOpenKline && (
                            <button
                              type="button"
                              className="idb-kline-mini"
                              onClick={() => handleClickEtfKline(item)}
                            >
                              看K线
                            </button>
                          )}
                          <Link to={`/code-lookup?code=${item.code}`} className="idb-detail-mini">
                            诊断 →
                          </Link>
                        </div>
                      </div>
                    </div>

                    {item.reasons.length > 0 && (
                      <div className="idb-reasons">
                        {item.reasons.map((r, i) => (
                          <span key={i} className="idb-reason-pill">
                            {r}
                          </span>
                        ))}
                      </div>
                    )}

                    <p className="idb-action-hint">{item.actionHint}</p>

                    {item.matchedEventTitles.length > 0 && (
                      <div className="idb-matched-news">
                        盘中线索：{item.matchedEventTitles[0]}
                      </div>
                    )}
                  </article>
                ))}
              </div>
            )}
          </div>

          {/* 3. 今早盘前预判 vs 盘中实时兑现对照 */}
          {verifyList.length > 0 && (
            <div className="idb-section">
              <div className="idb-sec-head">
                <div className="idb-sec-title">
                  <strong>⚖️ 今早盘前预判 vs 盘中实时兑现对照</strong>
                  <span className="idb-sec-count">自动核验早盘 08:40 重点名单的盘中真实表现</span>
                </div>
              </div>
              <div className="idb-verify-strip">
                {verifyList.map(v => (
                  <div key={v.code} className={`idb-verify-chip ${verifyTone(v.verifyStatus)}`}>
                    <strong>{v.name}</strong>
                    <span className="idb-verify-pre">盘前：{v.preMarketHorizonLabel}</span>
                    <span className={`idb-verify-pct ${trendCls(v.intradayPct)}`}>
                      {signedPct(v.intradayPct)}
                    </span>
                    <span className="idb-verify-tag">{v.verifyLabel}</span>
                  </div>
                ))}
              </div>
            </div>
          )}

          {/* 4. DeepSeek 盘中策略总结 */}
          {briefing.summaryMarkdown && (
            <div className="idb-section">
              <div className="idb-sec-head">
                <div className="idb-sec-title">
                  <strong>
                    {briefing.aiGenerated
                      ? `✨ DeepSeek 盘中总策略（${checkpointLabel(briefing.aiCheckpoint)}）`
                      : '📐 盘中实时态势规则摘要'}
                  </strong>
                </div>
                <button
                  type="button"
                  className="idb-chip"
                  onClick={() => setShowAiMd(v => !v)}
                >
                  {showAiMd ? '收起策略正文' : '展开策略正文'}
                </button>
              </div>
              {showAiMd && (
                <div className="idb-md-box">
                  <MarketMarkdown>{briefing.summaryMarkdown}</MarketMarkdown>
                </div>
              )}
            </div>
          )}

          <div className="idb-disclaimer">{briefing.disclaimer}</div>
        </div>
      )}
    </section>
  )
}
