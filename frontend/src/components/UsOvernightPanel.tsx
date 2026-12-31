import { useCallback, useEffect, useMemo, useRef, useState } from 'react'
import { Link } from 'react-router-dom'
import MarketMarkdown from './MarketMarkdown'
import TaskStatusBanner from './TaskStatusBanner'
import HistoryDatePicker from './HistoryDatePicker'
import {
  fetchUsOvernightBriefing,
  generateUsOvernightBriefing,
  pushUsOvernightBriefing,
  refreshUsOvernightOutcomes,
  type NewsEvidenceItem,
  type RankedMoverItem,
  type ThemeObservationCard,
  type UsOvernightBriefingView,
  type UsValidationStatus,
} from '../api/usOvernight'
import type { KlineSidebarItem } from './MarketKlineTerminal'
import { isSessionChangedError } from '../utils/api'
import {
  getPageStateCache,
  runBackgroundTask,
  setPageStateCache,
  useBackgroundTask,
} from '../utils/backgroundTasks'
import { safeHttpUrl } from '../utils/safeUrl'
import './UsOvernightPanel.css'

const US_GEN_TASK = 'us-overnight:generate'
const US_CACHE_KEY = 'us-overnight:latest'

type ObsFilter = 'ALL' | 'OPPORTUNITY' | 'AVOID' | 'WAIT_CONFIRM'
type RankBoardTab = 'THEMATIC' | 'SECTOR' | 'CONTROL'

interface Props {
  isAdmin: boolean
  isDemo: boolean
  onNotify?: (msg: string) => void
  onError?: (msg: string) => void
  onOpenKline?: (code: string, title: string, items: KlineSidebarItem[]) => void
}

function signedPct(v: number | null | undefined, digits = 2) {
  if (v == null || Number.isNaN(v)) return '--'
  return `${v > 0 ? '+' : ''}${v.toFixed(digits)}%`
}

function signedPp(v: number | null | undefined, digits = 2) {
  if (v == null || Number.isNaN(v)) return '--'
  return `${v > 0 ? '+' : ''}${v.toFixed(digits)}pp`
}

function plainPrice(v: number | null | undefined, digits = 3) {
  if (v == null || Number.isNaN(v)) return '--'
  return v.toFixed(digits)
}

function trendCls(v: number | null | undefined) {
  if (v == null || v === 0) return 'is-flat'
  return v > 0 ? 'is-up' : 'is-down'
}

function validationTone(status?: UsValidationStatus) {
  switch (status) {
    case 'CONTINUING':
      return 'is-ok'
    case 'STILL_WEAK':
      return 'is-warn'
    case 'REVERSED_UP':
      return 'is-reversed'
    case 'INVALIDATED':
      return 'is-invalidated'
    default:
      return 'is-neutral'
  }
}

function tierTone(tier: ThemeObservationCard['tier']) {
  if (tier === 'OPPORTUNITY') return 'tier-opp'
  if (tier === 'AVOID') return 'tier-avoid'
  return 'tier-wait'
}

export default function UsOvernightPanel({
  isAdmin,
  isDemo,
  onNotify,
  onError,
  onOpenKline,
}: Props) {
  const genTask = useBackgroundTask<UsOvernightBriefingView>(US_GEN_TASK)
  const [data, setData] = useState<UsOvernightBriefingView | null>(
    () => getPageStateCache<UsOvernightBriefingView>(US_CACHE_KEY) ?? null,
  )
  const [loading, setLoading] = useState(() => !getPageStateCache<UsOvernightBriefingView>(US_CACHE_KEY))
  const [selectedDate, setSelectedDate] = useState<string>('')
  const [obsFilter, setObsFilter] = useState<ObsFilter>('ALL')
  const [rankTab, setRankTab] = useState<RankBoardTab>('THEMATIC')
  const [showFullRank, setShowFullRank] = useState(false)
  const [showMarkdown, setShowMarkdown] = useState(false)
  const [showEvidences, setShowEvidences] = useState(false)
  const [showLedger, setShowLedger] = useState(false)
  const [refreshingOutcomes, setRefreshingOutcomes] = useState(false)
  const [pushing, setPushing] = useState(false)
  const [localHint, setLocalHint] = useState('')

  const generating = genTask?.status === 'running'
  const lastAppliedRunId = useRef<number>(genTask?.status === 'success' ? genTask.runId : 0)

  const loadData = useCallback(async (targetDate?: string) => {
    setLoading(true)
    try {
      const res = await fetchUsOvernightBriefing(targetDate ? { date: targetDate } : undefined)
      if (res.code === 200 && res.data) {
        setData(res.data)
        if (!targetDate) setPageStateCache(US_CACHE_KEY, res.data)
      }
    } catch {
      // keep silent when archive not yet initialized
    } finally {
      setLoading(false)
    }
  }, [])

  useEffect(() => {
    void loadData()
  }, [loadData])

  useEffect(() => {
    if (genTask?.status === 'success' && genTask.data && genTask.runId !== lastAppliedRunId.current) {
      lastAppliedRunId.current = genTask.runId
      setData(genTask.data)
      setSelectedDate('')
      setPageStateCache(US_CACHE_KEY, genTask.data)
    }
  }, [genTask?.status, genTask?.runId, genTask?.data])

  const handleGenerate = async () => {
    if (!isAdmin || generating) return
    setLocalHint('')
    try {
      const fresh = await runBackgroundTask<UsOvernightBriefingView>({
        key: US_GEN_TASK,
        title: '美股隔夜复盘与 A 股开盘观察生成',
        route: '/market-watch?view=us-overnight',
        detail: '正在拉取美股常规盘 45 标的、盘后延展价、隔夜美股新闻并冻结新版本判断',
        executor: async () => {
          const res = await generateUsOvernightBriefing(undefined)
          if (res.code === 200 && res.data) return res.data
          throw new Error(res.message || '生成美股隔夜复盘失败')
        },
        summarize: r =>
          `${r.targetATradeDate}（美东 ${r.latestUsTradeDate || '休市'}）v${r.versionNo}：机会 ${r.opportunityCards.length} / 暂避 ${r.avoidCards.length}`,
        onSuccess: r => setPageStateCache(US_CACHE_KEY, r),
      })
      setData(fresh)
      setSelectedDate('')
      onNotify?.(`已冻结 ${fresh.targetATradeDate} 美股隔夜复盘（v${fresh.versionNo}）`)
    } catch (err) {
      if (isSessionChangedError(err)) return
      onError?.(err instanceof Error ? err.message : '生成美股隔夜复盘失败')
    }
  }

  const handleRefreshOutcomes = async () => {
    if (!isAdmin || refreshingOutcomes) return
    setRefreshingOutcomes(true)
    setLocalHint('')
    try {
      const res = await refreshUsOvernightOutcomes(selectedDate || undefined)
      if (res.code === 200 && res.data) {
        setLocalHint(res.data.summary)
        onNotify?.(res.data.summary)
        await loadData(selectedDate || undefined)
      } else {
        onError?.(res.message || '核验刷新失败')
      }
    } catch (err) {
      onError?.(err instanceof Error ? err.message : '核验刷新失败')
    } finally {
      setRefreshingOutcomes(false)
    }
  }

  const handlePush = async () => {
    if (!isAdmin || isDemo || pushing) return
    setPushing(true)
    try {
      const res = await pushUsOvernightBriefing(selectedDate || data?.targetATradeDate || undefined)
      if (res.code === 200 && res.data) {
        onNotify?.(
          `美股隔夜复盘已推送：成功 ${res.data.sentChannels} 个渠道${res.data.failedChannels > 0 ? `，失败 ${res.data.failedChannels} 个` : ''}`,
        )
        await loadData(selectedDate || undefined)
      } else {
        onError?.(res.message || '推送失败')
      }
    } catch (err) {
      onError?.(err instanceof Error ? err.message : '推送失败')
    } finally {
      setPushing(false)
    }
  }

  const evidenceMap = useMemo(() => {
    const m = new Map<string, NewsEvidenceItem>()
    for (const e of data?.evidences ?? []) m.set(e.evidenceId, e)
    return m
  }, [data?.evidences])

  const allCards = useMemo(() => {
    if (!data) return []
    return [...data.opportunityCards, ...data.avoidCards, ...data.waitCards]
  }, [data])

  const filteredCards = useMemo(() => {
    if (!data) return []
    if (obsFilter === 'OPPORTUNITY') return data.opportunityCards
    if (obsFilter === 'AVOID') return data.avoidCards
    if (obsFilter === 'WAIT_CONFIRM') return data.waitCards
    return allCards
  }, [data, obsFilter, allCards])

  const activeRankLists = useMemo(() => {
    if (!data) return { topUp: [] as RankedMoverItem[], topDown: [] as RankedMoverItem[], all: [] as RankedMoverItem[] }
    if (rankTab === 'SECTOR') {
      return { topUp: data.sectorTopUp, topDown: data.sectorTopDown, all: data.allSectors }
    }
    return { topUp: data.thematicTopUp, topDown: data.thematicTopDown, all: data.allThematics }
  }, [data, rankTab])

  const openEtfKline = (code: string, card: ThemeObservationCard) => {
    if (!onOpenKline) return
    const items: KlineSidebarItem[] = card.etfChecks.map(e => ({
      code: e.etfCode,
      name: e.etfName,
      subtitle: `${card.themeName} · ${e.etfCode}`,
      assetType: 'ETF',
      price: e.latestPrice ?? e.closePrice ?? e.openPrice ?? null,
      pctChange: e.fullDayRetPct ?? e.openGapPct ?? null,
      priceScale: 3,
    }))
    onOpenKline(code, card.themeName, items)
  }

  return (
    <section className="usn-panel" aria-label="美股隔夜复盘与 A 股开盘观察">
      <header className="usn-header">
        <div className="usn-head-left">
          <div className="usn-title-row">
            <span className="usn-kicker">US OVERNIGHT · A-SHARE OPENING</span>
            <h3>🌙 美股隔夜复盘与 A 股开盘观察</h3>
            {data?.available && (
              <>
                <span className="usn-pill">A股 {data.targetATradeDate}</span>
                <span className="usn-pill is-us">
                  美东常规盘 {data.usMarketClosed ? '休市' : (data.latestUsTradeDate || '--')}
                </span>
                <span className="usn-pill is-ver">v{data.versionNo} · {data.ruleVersion}</span>
                <span className={`usn-pill ${data.aiGenerated ? 'is-ai' : 'is-rule'}`}>
                  {data.aiGenerated ? '✨ DeepSeek 证据归纳' : '📐 确定性规则版'}
                </span>
              </>
            )}
          </div>
          <p className="usn-sub">
            {data?.available ? (
              <>
                <span>盘前冻结截止：{data.infoCutoffAt || '--'}</span>
                <span className="usn-dot">·</span>
                <span>
                  A 股核验进度：
                  {data.latestVerifyAt
                    ? `${data.latestVerifyAt}${data.latestVerifyIsIntraday ? '（盘中快照，非收盘）' : '（已收盘结算）'}`
                    : '待 09:26 开盘核验'}
                </span>
                {data.pushedAt && (
                  <>
                    <span className="usn-dot">·</span>
                    <span>已留痕外发：{data.pushedAt}</span>
                  </>
                )}
              </>
            ) : (
              '美东交易日 06:15 独立归档常规盘（含假期），A 股交易日 08:15 冻结判断并合流 08:40 盘前摘要，09:26 / 10:00 / 收盘四栏追踪不覆盖原判。'
            )}
          </p>
        </div>

        <div className="usn-actions">
          {data && data.recentHistory.length > 0 && (
            <HistoryDatePicker
              label="历史回看"
              value={selectedDate}
              onChange={d => {
                setSelectedDate(d)
                void loadData(d || undefined)
              }}
              availableDates={data.recentHistory.map(h => ({
                date: h.targetATradeDate,
                summary: h.usMarketClosed
                  ? '美股休市'
                  : `美东${h.latestUsTradeDate?.slice(5) || '--'} · 机会${h.opportunityCount}/暂避${h.avoidCount} (v${h.versionNo})`,
              }))}
              emptyLabel="最新开盘日"
              selectedSuffix="历史冻结版"
              liveOptionLabel="最新开盘日"
              liveToday={true}
              liveTodaySummary="返回最新一次 A 股开盘观察"
              ariaLabel="按目标开盘日/美东日期回看历史美股隔夜归档"
            />
          )}

          {isAdmin && (
            <>
              <button
                type="button"
                className="usn-btn usn-btn-primary"
                disabled={generating}
                onClick={handleGenerate}
                title="拉取最新美股常规盘、盘后延展与隔夜快讯，追加新冻结版本（不覆写旧版）"
              >
                {generating ? '生成复盘中…' : '🌙 生成今日美股复盘'}
              </button>
              {data?.available && (
                <>
                  <button
                    type="button"
                    className="usn-btn usn-btn-secondary"
                    disabled={refreshingOutcomes}
                    onClick={handleRefreshOutcomes}
                    title="仅更新右侧开盘 / 约10:00 / 最新收盘核验列，绝不改写左侧 08:15 冻结判断"
                  >
                    {refreshingOutcomes ? '核验中…' : '⚡ 刷新盘中/收盘核验'}
                  </button>
                  {!isDemo && (
                    <button
                      type="button"
                      className="usn-btn usn-btn-secondary"
                      disabled={pushing}
                      onClick={handlePush}
                      title="手动推送紧凑版至已启用渠道（不改变日常 08:40 自动推送节奏）"
                    >
                      {pushing ? '推送中…' : '📤 手动推送'}
                    </button>
                  )}
                </>
              )}
            </>
          )}
        </div>
      </header>

      <TaskStatusBanner tasks={[genTask]} showSuccess={false} showError={true} />
      {localHint && <div className="usn-hint-bar">⚡ {localHint}</div>}

      {loading && !data ? (
        <div className="usn-empty">正在读取美股隔夜复盘归档…</div>
      ) : !data?.available ? (
        <div className="usn-empty">
          <strong>{data?.targetATradeDate || '当前交易日'} 尚无美股隔夜复盘归档</strong>
          <span>
            系统会在每个美股交易日 06:15 归档纯量化快照、A 股交易日 08:15 冻结盘前判断；管理员也可点击右上角「🌙 生成今日美股复盘」立即生成。
          </span>
        </div>
      ) : (
        <div className="usn-body">
          {/* 1. 总览条 + 四大基准指数 + 长假多晚/休市提示 */}
          <div className="usn-summary-card">
            <div className="usn-headline">{data.headlineSummary}</div>
            {data.benchmarks.length > 0 && (
              <div className="usn-bench-strip">
                {data.benchmarks.map(b => (
                  <div key={b.ticker} className="usn-bench-chip">
                    <span className="usn-bench-name">{b.name}</span>
                    <strong>{plainPrice(b.closePrice, 2)}</strong>
                    <span className={`usn-bench-pct ${trendCls(b.pctChange)}`}>
                      {signedPct(b.pctChange)}
                    </span>
                    {b.ticker !== 'SPX' && b.excessVsSpxPp != null && (
                      <span className="usn-bench-pp">对标普 {signedPp(b.excessVsSpxPp)}</span>
                    )}
                  </div>
                ))}
              </div>
            )}

            {data.usMarketClosed && (
              <div className="usn-notice is-closed">
                🛑 <strong>美国市场单边休市：</strong>
                {data.usClosedReason || '本次开盘前无新增美股常规盘，不复用旧行情重复出信号。'}
              </div>
            )}

            {data.holidayWindow?.multiNight && (
              <div className={`usn-notice ${data.holidayWindow.hasReversal ? 'is-warn' : 'is-info'}`}>
                <strong>📅 国内长假多晚汇总：</strong>
                <span>{data.holidayWindow.summaryNote}</span>
                {data.holidayWindow.keyMoves.length > 0 && (
                  <div className="usn-holiday-chips">
                    {data.holidayWindow.keyMoves.slice(0, 6).map(m => (
                      <span key={m.ticker} className={`usn-hol-chip ${m.reversed ? 'is-rev' : ''}`} title={m.note}>
                        {m.ticker} 累计 {signedPct(m.cumulativePct)} / 末晚 {signedPct(m.lastNightPct)}
                        {m.reversed ? ' ↺反转' : ''}
                      </span>
                    ))}
                  </div>
                )}
              </div>
            )}
          </div>

          {/* 2. 盘后延展独立警示条（严格与常规盘隔离） */}
          {data.afterHoursAlerts.length > 0 && (
            <div className="usn-ah-box">
              <div className="usn-ah-head">
                <strong>⏱ 盘后延展独立警示（非正式收盘价，独立提示次日开盘冲击）</strong>
                <span>常规盘榜单不受盘后价混算</span>
              </div>
              <div className="usn-ah-list">
                {data.afterHoursAlerts.map(ah => (
                  <div key={ah.ticker} className="usn-ah-item">
                    <div className="usn-ah-top">
                      <strong>{ah.name}（{ah.ticker}）</strong>
                      <span className={`usn-ah-pct ${trendCls(ah.afterHoursPct)}`}>
                        {ah.afterHoursPct != null ? `盘后 ${signedPct(ah.afterHoursPct)}` : '盘后财报/事件'}
                      </span>
                      <span className="usn-ah-phase">{ah.afterHoursPhase || '盘后延展'}</span>
                      {ah.afterHoursTimeEt && <span className="usn-ah-time">美东 {ah.afterHoursTimeEt}</span>}
                    </div>
                    <div className="usn-ah-desc">
                      {ah.triggerReason}
                      {ah.affectedEtfs.length > 0 ? ` ｜ 关注映射：${ah.affectedEtfs.slice(0, 3).join('、')}` : ''}
                    </div>
                  </div>
                ))}
              </div>
            </div>
          )}

          {/* 3. 核心区：A 股开盘三档观察与四栏不可变追踪卡（30 秒直答次日机会/避开与盘中反转/失效） */}
          <div className="usn-section">
            <div className="usn-sec-head">
              <div>
                <h4>一、A 股开盘观察与四栏追踪（盘前冻结 → 开盘 → 约 10:00 → 最新/收盘）</h4>
                <p className="usn-sec-hint">
                  左侧盘前结论冻结保留，右侧实时记录开盘缺口、10:00 延续或低开反转/机会失效，绝不做马后炮改写。
                </p>
              </div>
              <div className="usn-tabs" role="tablist">
                <button
                  type="button"
                  role="tab"
                  aria-selected={obsFilter === 'ALL'}
                  className={`usn-tab ${obsFilter === 'ALL' ? 'active' : ''}`}
                  onClick={() => setObsFilter('ALL')}
                >
                  全部 ({allCards.length})
                </button>
                <button
                  type="button"
                  role="tab"
                  aria-selected={obsFilter === 'OPPORTUNITY'}
                  className={`usn-tab tab-opp ${obsFilter === 'OPPORTUNITY' ? 'active' : ''}`}
                  onClick={() => setObsFilter('OPPORTUNITY')}
                >
                  📈 机会观察 ({data.opportunityCards.length})
                </button>
                <button
                  type="button"
                  role="tab"
                  aria-selected={obsFilter === 'AVOID'}
                  className={`usn-tab tab-avoid ${obsFilter === 'AVOID' ? 'active' : ''}`}
                  onClick={() => setObsFilter('AVOID')}
                >
                  🛡️ 暂避风险 ({data.avoidCards.length})
                </button>
                <button
                  type="button"
                  role="tab"
                  aria-selected={obsFilter === 'WAIT_CONFIRM'}
                  className={`usn-tab tab-wait ${obsFilter === 'WAIT_CONFIRM' ? 'active' : ''}`}
                  onClick={() => setObsFilter('WAIT_CONFIRM')}
                >
                  ⏳ 等待确认 ({data.waitCards.length})
                </button>
              </div>
            </div>

            {filteredCards.length === 0 ? (
              <div className="usn-soft-empty">
                当前分档为空榜（未触发强传导异动阈值或美股休市），今日开盘以国内消息面与自身量价为主。
              </div>
            ) : (
              <div className="usn-obs-list">
                {filteredCards.map(card => (
                  <article key={card.themeKey} className={`usn-obs-card ${tierTone(card.tier)}`}>
                    <div className="usn-obs-top">
                      <div className="usn-obs-id">
                        <span className={`usn-tier-badge ${tierTone(card.tier)}`}>{card.tierLabel}</span>
                        <strong>{card.themeName}</strong>
                        <span className="usn-window-pill">{card.activeWindowLabel}</span>
                        <span className={`usn-coupling-pill c-${card.couplingStrength.toLowerCase()}`}>
                          {card.couplingLabel}
                        </span>
                        <span className="usn-reason-pill">{card.reasonTierLabel}</span>
                      </div>
                      <span className={`usn-val-badge ${validationTone(card.cardValidationStatus)}`}>
                        {card.cardValidationLabel}
                      </span>
                    </div>

                    <div className="usn-obs-overseas">
                      <strong>海外线索（{data.infoCutoffAt || '08:15'} 冻结）：</strong>
                      <span>{card.overseasSummary}</span>
                    </div>

                    {/* 证据角标（点击外链直达原始报道，绝不隐藏来源与时间） */}
                    {card.evidenceIds.length > 0 && (
                      <div className="usn-ev-strip">
                        {card.evidenceIds.map(id => {
                          const ev = evidenceMap.get(id)
                          if (!ev) return null
                          const href = safeHttpUrl(ev.url)
                          return (
                            <span key={id} className="usn-ev-chip" title={`${ev.source} · ${ev.publishedAt || ''}`}>
                              <span className={`usn-ev-cls cls-${ev.evidenceClass.toLowerCase()}`}>
                                {ev.evidenceId}·{ev.evidenceClassLabel}
                              </span>
                              {href ? (
                                <a href={href} target="_blank" rel="noreferrer">
                                  {ev.title} ↗
                                </a>
                              ) : (
                                <span>{ev.title}</span>
                              )}
                            </span>
                          )
                        })}
                      </div>
                    )}

                    {/* 四栏追踪表：盘前映射 ETF → 实际开盘(09:26) → 约10:00延续 → 最新/收盘状态 */}
                    <div className="usn-timeline-wrap">
                      <table className="usn-timeline-table">
                        <thead>
                          <tr>
                            <th>① 映射 ETF（盘前冻结）</th>
                            <th>② 实际开盘（09:26）</th>
                            <th>③ 约 10:00 延续（相对开盘）</th>
                            <th>④ 最新 / 收盘结果</th>
                            <th>核验结论</th>
                          </tr>
                        </thead>
                        <tbody>
                          {card.etfChecks.map(e => {
                            const refPx = e.closeStatus === 'SETTLED' ? e.closePrice : (e.latestPrice ?? e.price1000)
                            const refPct =
                              e.closeStatus === 'SETTLED'
                                ? e.fullDayRetPct
                                : e.prevClose && refPx
                                  ? ((refPx - e.prevClose) / e.prevClose) * 100
                                  : null
                            return (
                              <tr key={e.etfCode}>
                                <td>
                                  <div className="usn-etf-cell">
                                    {onOpenKline ? (
                                      <button
                                        type="button"
                                        className="usn-etf-btn"
                                        onClick={() => openEtfKline(e.etfCode, card)}
                                      >
                                        {e.etfName}
                                      </button>
                                    ) : (
                                      <Link to={`/code-lookup?code=${e.etfCode}`} className="usn-etf-btn">
                                        {e.etfName}
                                      </Link>
                                    )}
                                    <span className="usn-code">{e.etfCode}</span>
                                    {e.prevClose != null && (
                                      <span className="usn-muted">昨收 {plainPrice(e.prevClose, 3)}</span>
                                    )}
                                  </div>
                                </td>
                                <td>
                                  {e.openPrice != null ? (
                                    <div className="usn-num-cell">
                                      <span>{plainPrice(e.openPrice, 3)}</span>
                                      <strong className={trendCls(e.openGapPct)}>{signedPct(e.openGapPct)}</strong>
                                    </div>
                                  ) : (
                                    <span className="usn-muted">待采集</span>
                                  )}
                                </td>
                                <td>
                                  {e.price1000 != null ? (
                                    <div className="usn-num-cell">
                                      <span>{plainPrice(e.price1000, 3)}</span>
                                      <strong className={trendCls(e.ret1000VsOpenPct)}>
                                        {signedPct(e.ret1000VsOpenPct)}
                                      </strong>
                                      {e.price1000Time && <span className="usn-muted">{e.price1000Time}</span>}
                                    </div>
                                  ) : (
                                    <span className="usn-muted">待 10:00</span>
                                  )}
                                </td>
                                <td>
                                  {refPx != null ? (
                                    <div className="usn-num-cell">
                                      <span>{plainPrice(refPx, 3)}</span>
                                      <strong className={trendCls(refPct)}>{signedPct(refPct)}</strong>
                                      <span className="usn-muted">
                                        {e.closeStatus === 'SETTLED'
                                          ? '收盘已结算'
                                          : e.latestTime
                                            ? `${e.latestTime} 快照`
                                            : '盘中'}
                                      </span>
                                    </div>
                                  ) : (
                                    <span className="usn-muted">待开盘</span>
                                  )}
                                </td>
                                <td>
                                  <span
                                    className={`usn-val-pill ${validationTone(e.validationStatus)}`}
                                    title={e.validationNote}
                                  >
                                    {e.validationLabel}
                                  </span>
                                </td>
                              </tr>
                            )
                          })}
                        </tbody>
                      </table>
                    </div>

                    {/* 机制、纯度、确认/失效条件 */}
                    <div className="usn-rules-grid">
                      <div className="usn-rule-item">
                        <span className="usn-rule-k">传导与纯度</span>
                        <span>{card.transmissionMechanism} {card.purityNote}</span>
                      </div>
                      <div className="usn-rule-item">
                        <span className="usn-rule-k is-confirm">开盘确认</span>
                        <span>{card.confirmCondition}</span>
                      </div>
                      <div className="usn-rule-item">
                        <span className="usn-rule-k is-invalid">失效/反转条件</span>
                        <span>{card.invalidateCondition}</span>
                      </div>
                    </div>
                  </article>
                ))}
              </div>
            )}
          </div>

          {/* 4. 美股常规盘行业与细分主题正负榜（含相对标普超额与 60 日波动率影子状态） */}
          {!data.usMarketClosed && (
            <div className="usn-section">
              <div className="usn-sec-head">
                <div>
                  <h4>二、美股昨晚板块涨跌榜与原因归因（美东常规盘 {data.latestUsTradeDate}）</h4>
                  <p className="usn-sec-hint">
                    11 个标普一级行业与 10 个细分主题分列排名，个股和同类对照不挤占榜单；全跌时上涨榜如实为空。
                  </p>
                </div>
                <div className="usn-tabs" role="tablist">
                  <button
                    type="button"
                    role="tab"
                    aria-selected={rankTab === 'THEMATIC'}
                    className={`usn-tab ${rankTab === 'THEMATIC' ? 'active' : ''}`}
                    onClick={() => setRankTab('THEMATIC')}
                  >
                    细分主题 ETF ({data.allThematics.length})
                  </button>
                  <button
                    type="button"
                    role="tab"
                    aria-selected={rankTab === 'SECTOR'}
                    className={`usn-tab ${rankTab === 'SECTOR' ? 'active' : ''}`}
                    onClick={() => setRankTab('SECTOR')}
                  >
                    标普 11 一级行业 ({data.allSectors.length})
                  </button>
                  <button
                    type="button"
                    role="tab"
                    aria-selected={rankTab === 'CONTROL'}
                    className={`usn-tab ${rankTab === 'CONTROL' ? 'active' : ''}`}
                    onClick={() => setRankTab('CONTROL')}
                  >
                    龙头与同类对照 ({data.controls.length})
                  </button>
                </div>
              </div>

              {rankTab === 'CONTROL' ? (
                <div className="usn-control-grid">
                  {data.controls.map(c => (
                    <div key={c.ticker} className="usn-control-card">
                      <div className="usn-control-top">
                        <strong>{c.name}</strong>
                        <span className={`usn-control-pct ${trendCls(c.pctChange)}`}>{signedPct(c.pctChange)}</span>
                      </div>
                      <div className="usn-control-meta">
                        <span>收 {plainPrice(c.closePrice, 2)}</span>
                        <span>对标普 {signedPp(c.excessVsSpxPp)}</span>
                        {c.afterHoursPct != null && (
                          <span className={trendCls(c.afterHoursPct)}>盘后 {signedPct(c.afterHoursPct)}</span>
                        )}
                      </div>
                      <div className="usn-control-exp">{c.marketExposure}</div>
                    </div>
                  ))}
                </div>
              ) : (
                <>
                  <div className="usn-top3-grid">
                    <div className="usn-top3-col is-up-col">
                      <div className="usn-top3-title">🔥 领涨前 3（常规盘 &gt; 0）</div>
                      {activeRankLists.topUp.length === 0 ? (
                        <div className="usn-soft-empty">当晚该组全线收跌或平盘，上涨榜为空。</div>
                      ) : (
                        activeRankLists.topUp.map(m => <MoverCard key={m.quote.ticker} item={m} />)
                      )}
                    </div>
                    <div className="usn-top3-col is-down-col">
                      <div className="usn-top3-title">❄️ 领跌前 3（常规盘 &lt; 0）</div>
                      {activeRankLists.topDown.length === 0 ? (
                        <div className="usn-soft-empty">当晚该组全线收涨或平盘，下跌榜为空。</div>
                      ) : (
                        activeRankLists.topDown.map(m => <MoverCard key={m.quote.ticker} item={m} />)
                      )}
                    </div>
                  </div>

                  <div className="usn-full-toggle">
                    <button
                      type="button"
                      className="usn-link-btn"
                      onClick={() => setShowFullRank(v => !v)}
                    >
                      {showFullRank
                        ? '收起完整列表 ▴'
                        : `展开全部 ${activeRankLists.all.length} 项完整数据与 60 日波动率影子试算 ▾`}
                    </button>
                  </div>

                  {showFullRank && (
                    <div className="usn-table-wrap">
                      <table className="usn-rank-table">
                        <thead>
                          <tr>
                            <th>标的 / 实际敞口</th>
                            <th>收盘价</th>
                            <th>日涨跌</th>
                            <th>相对标普</th>
                            <th>相对纳指</th>
                            <th>60日波动率影子</th>
                            <th>原因归因</th>
                          </tr>
                        </thead>
                        <tbody>
                          {activeRankLists.all.map(m => (
                            <tr key={m.quote.ticker}>
                              <td>
                                <div className="usn-t-name">
                                  <strong>{m.quote.name}</strong>
                                  <span className="usn-t-exp">{m.quote.marketExposure}</span>
                                </div>
                              </td>
                              <td>{plainPrice(m.quote.closePrice, 2)}</td>
                              <td className={trendCls(m.quote.pctChange)}>
                                <strong>{signedPct(m.quote.pctChange)}</strong>
                              </td>
                              <td className={trendCls(m.quote.excessVsSpxPp)}>
                                {signedPp(m.quote.excessVsSpxPp)}
                              </td>
                              <td className={trendCls(m.quote.excessVsIxicPp)}>
                                {signedPp(m.quote.excessVsIxicPp)}
                              </td>
                              <td>
                                {m.quote.volatilityStatus === 'SUSPENDED' ? (
                                  <span className="usn-vol-warn" title={m.quote.volatilityNote || ''}>
                                    ⚠️ 已停用（疑似拆股）
                                  </span>
                                ) : m.quote.zScore60d != null ? (
                                  <span className="usn-muted" title={m.quote.volatilityNote || ''}>
                                    Z={m.quote.zScore60d.toFixed(2)} (σ={m.quote.sampleStd60dPp?.toFixed(2)}pp)
                                  </span>
                                ) : (
                                  <span className="usn-muted">--</span>
                                )}
                              </td>
                              <td className="usn-reason-cell">
                                <span className="usn-reason-mini">{m.reasonTierLabel}</span> {m.reasonSummary}
                              </td>
                            </tr>
                          ))}
                        </tbody>
                      </table>
                    </div>
                  )}
                </>
              )}
            </div>
          )}

          {/* 5. 底部可折叠工具区：DeepSeek 完整复盘 / 冻结新闻证据库 / 跨市场传导去重验证账本 */}
          <div className="usn-drawers">
            <div className="usn-drawer-bar">
              <button
                type="button"
                className={`usn-btn usn-btn-secondary ${showMarkdown ? 'is-open' : ''}`}
                onClick={() => setShowMarkdown(v => !v)}
              >
                📝 {data.aiGenerated ? 'DeepSeek 隔夜复盘全文' : '规则版复盘全文'} {showMarkdown ? '▴' : '▾'}
              </button>
              <button
                type="button"
                className={`usn-btn usn-btn-secondary ${showEvidences ? 'is-open' : ''}`}
                onClick={() => setShowEvidences(v => !v)}
              >
                🗞️ 冻结新闻证据库 ({data.evidences.length}) {showEvidences ? '▴' : '▾'}
              </button>
              <button
                type="button"
                className={`usn-btn usn-btn-secondary ${showLedger ? 'is-open' : ''}`}
                onClick={() => setShowLedger(v => !v)}
              >
                📊 跨市场传导验证账本（去重{' '}
                {data.verificationLedger ? `${data.verificationLedger.totalDistinctSamples}笔` : '0笔'}）{' '}
                {showLedger ? '▴' : '▾'}
              </button>
            </div>

            {showMarkdown && data.summaryMarkdown && (
              <div className="usn-drawer-box">
                <MarketMarkdown>{data.summaryMarkdown}</MarketMarkdown>
              </div>
            )}

            {showEvidences && (
              <div className="usn-drawer-box">
                {data.evidences.length === 0 ? (
                  <div className="usn-soft-empty">本版信息截止前未抓到匹配的美股隔夜快讯，均按「直接原因待核实」处理。</div>
                ) : (
                  <div className="usn-ev-list">
                    {data.evidences.map(ev => {
                      const href = safeHttpUrl(ev.url)
                      return (
                        <div key={ev.evidenceId} className="usn-ev-row">
                          <span className={`usn-ev-cls cls-${ev.evidenceClass.toLowerCase()}`}>
                            {ev.evidenceId} · {ev.evidenceClassLabel}
                          </span>
                          <div className="usn-ev-main">
                            <div className="usn-ev-title">
                              {href ? (
                                <a href={href} target="_blank" rel="noreferrer">
                                  {ev.title} ↗
                                </a>
                              ) : (
                                ev.title
                              )}
                            </div>
                            <div className="usn-ev-meta">
                              <span>{ev.source}</span>
                              {ev.publishedAt && <span>发布：{ev.publishedAt}</span>}
                              {ev.disclosedAt && <span>首次披露：{ev.disclosedAt}</span>}
                              {ev.ingestedAt && <span>采集：{ev.ingestedAt}</span>}
                              {ev.matchedTickers.length > 0 && (
                                <span>关联：{ev.matchedTickers.slice(0, 5).join(', ')}</span>
                              )}
                            </div>
                          </div>
                        </div>
                      )
                    })}
                  </div>
                )}
              </div>
            )}

            {showLedger && data.verificationLedger && (
              <div className="usn-drawer-box">
                <p className="usn-ledger-note">{data.verificationLedger.summaryNote}</p>
                {data.verificationLedger.buckets.length > 0 && (
                  <div className="usn-bucket-grid">
                    {data.verificationLedger.buckets.map(b => (
                      <div key={b.bucket} className="usn-bucket-card">
                        <div className="usn-bucket-top">
                          <strong>{b.label}</strong>
                          <span>
                            {b.distinctDays} 交易日 / {b.sampleCount} 笔去重
                            {!b.sufficientSample ? '（样本<20）' : ''}
                          </span>
                        </div>
                        <div className="usn-bucket-metrics">
                          <span>开盘缺口中位 {signedPct(b.openGapMedianPct)}</span>
                          <span>10:00 相对开盘 {signedPct(b.ret1000MedianPct)}</span>
                          <span>日内收/开 {signedPct(b.intradayMedianPct)}</span>
                          <span>全天超沪深300 {signedPp(b.excessVsCsi300MedianPct)}</span>
                        </div>
                      </div>
                    ))}
                  </div>
                )}
              </div>
            )}

            <p className="usn-disclaimer">{data.disclaimer}</p>
          </div>
        </div>
      )}
    </section>
  )
}

function MoverCard({ item }: { item: RankedMoverItem }) {
  const q = item.quote
  return (
    <div className="usn-mover-card">
      <div className="usn-mover-top">
        <div className="usn-mover-id">
          <strong>{q.name}</strong>
          <span className="usn-mover-tag">{item.signalLabel}</span>
          {q.volatilityStatus === 'SUSPENDED' && (
            <span className="usn-vol-warn" title={q.volatilityNote || ''}>
              拆股隔离
            </span>
          )}
        </div>
        <div className="usn-mover-nums">
          <strong className={trendCls(q.pctChange)}>{signedPct(q.pctChange)}</strong>
          <span className={`usn-mover-pp ${trendCls(q.excessVsSpxPp)}`}>
            对标普 {signedPp(q.excessVsSpxPp)}
          </span>
        </div>
      </div>
      <div className="usn-mover-sub">
        <span>收 {plainPrice(q.closePrice, 2)}</span>
        <span>·</span>
        <span>{item.peerSummary}</span>
        {q.afterHoursPct != null && (
          <>
            <span>·</span>
            <span className={trendCls(q.afterHoursPct)}>盘后 {signedPct(q.afterHoursPct)}</span>
          </>
        )}
      </div>
      <div className="usn-mover-reason">
        <span className="usn-reason-mini">{item.reasonTierLabel}</span>
        <span>{item.reasonSummary}</span>
      </div>
    </div>
  )
}
