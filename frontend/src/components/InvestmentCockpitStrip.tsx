import { useCallback, useEffect, useRef, useState } from 'react'
import { Link } from 'react-router-dom'
import { fetchPortfolioOverview, type PortfolioOverviewView } from '../api/portfolio'
import { fetchMacroCalendar, fetchNewsRadarFeed, type MacroCalendarEvent, type NewsItemView } from '../api/newsRadar'
import { fetchPreMarketBriefing, type PreMarketBriefingView } from '../api/preMarket'
import { listSavedStrategies, type SavedStrategySummary } from '../api/strategyBacktest'
import { useAuth } from '../context/AuthContext'
import { isSessionChangedError } from '../utils/api'
import {
  cockpitCacheKey,
  createLoadingSlice,
  formatCachedTimeLabel,
  resolveCockpitFailure,
  resolveCockpitSuccess,
  type CachedCockpitPayload,
  type CockpitSlice,
} from '../utils/dashboardShopHelpers'
import { safeGetJson, safeSetItem } from '../utils/safeStorage'
import { IconArrowRight } from './Icons'

interface Props {
  isAdmin: boolean
  isDemo: boolean
}

interface CalendarSlotData {
  events: MacroCalendarEvent[]
  holdingHits: number
}

function fmtSignedMoney(v: number | null | undefined): string {
  if (v == null || !Number.isFinite(v)) return '--'
  const sign = v > 0 ? '+' : ''
  return `${sign}${v.toLocaleString('zh-CN', { minimumFractionDigits: 2, maximumFractionDigits: 2 })} 元`
}

function fmtSignedPct(v: number | null | undefined): string {
  if (v == null || !Number.isFinite(v)) return '--'
  const sign = v > 0 ? '+' : ''
  return `${sign}${v.toFixed(2)}%`
}

function fmtMoney(v: number | null | undefined): string {
  if (v == null || !Number.isFinite(v)) return '--'
  return `${v.toLocaleString('zh-CN', { minimumFractionDigits: 0, maximumFractionDigits: 0 })} 元`
}

function readCached<T>(key: string): CachedCockpitPayload<T> | null {
  const raw = safeGetJson<CachedCockpitPayload<T>>(key)
  if (!raw || typeof raw !== 'object' || !raw.savedAt || raw.data == null) return null
  return raw
}

function writeCached<T>(key: string, data: T): void {
  safeSetItem(key, JSON.stringify({ savedAt: new Date().toISOString(), data }))
}

function errMsg(err: unknown, fallback: string): string {
  const candidate = err as { response?: { data?: { message?: string } }; message?: string }
  return candidate?.response?.data?.message || candidate?.message || fallback
}

function CardLoadingSkeleton() {
  return (
    <div className="cockpit-skeleton" aria-busy="true">
      <div className="ui-skeleton" style={{ width: '58%', height: 18 }} />
      <div className="ui-skeleton" style={{ width: '88%', height: 13 }} />
      <div className="ui-skeleton" style={{ width: '72%', height: 12 }} />
    </div>
  )
}

function CardErrorBody({
  title,
  message,
  onRetry,
}: {
  title: string
  message?: string | null
  onRetry: () => void
}) {
  return (
    <div className="cockpit-state-error" role="alert">
      <strong>{title}</strong>
      <span>{message || '接口请求超时或服务暂不可用'}</span>
      <button
        type="button"
        className="cockpit-retry-btn"
        onClick={e => {
          e.preventDefault()
          e.stopPropagation()
          onRetry()
        }}
      >
        点击重试
      </button>
    </div>
  )
}

function StaleBanner({
  cachedAt,
  onRetry,
}: {
  cachedAt?: string | null
  onRetry: () => void
}) {
  const hhmm = formatCachedTimeLabel(cachedAt)
  return (
    <div className="cockpit-stale-banner">
      <span>刷新失败，暂展历史缓存{hhmm ? `（${hhmm}）` : ''}</span>
      <button
        type="button"
        className="cockpit-retry-link"
        onClick={e => {
          e.preventDefault()
          e.stopPropagation()
          onRetry()
        }}
      >
        重试
      </button>
    </div>
  )
}

export default function InvestmentCockpitStrip({ isAdmin, isDemo }: Props) {
  const { user } = useAuth()
  const userId = user?.id ?? null
  const canSeePublicDigest = isAdmin || isDemo

  const [portfolioSlice, setPortfolioSlice] = useState<CockpitSlice<PortfolioOverviewView>>(() => createLoadingSlice())
  const [preMarketSlice, setPreMarketSlice] = useState<CockpitSlice<PreMarketBriefingView>>(() => createLoadingSlice())
  const [newsSlice, setNewsSlice] = useState<CockpitSlice<NewsItemView[]>>(() => createLoadingSlice())
  const [calSlice, setCalSlice] = useState<CockpitSlice<CalendarSlotData>>(() => createLoadingSlice())
  const [paperSlice, setPaperSlice] = useState<CockpitSlice<SavedStrategySummary[]>>(() => createLoadingSlice())

  const mountedRef = useRef(true)
  useEffect(() => {
    mountedRef.current = true
    return () => {
      mountedRef.current = false
    }
  }, [])

  const loadPortfolio = useCallback(async () => {
    const cacheKey = cockpitCacheKey(userId, isDemo, 'portfolio')
    setPortfolioSlice(prev => (prev.data ? prev : createLoadingSlice()))
    try {
      const data = await fetchPortfolioOverview()
      if (!mountedRef.current) return
      const next = resolveCockpitSuccess(data, v => (v.totalCount ?? 0) > 0)
      setPortfolioSlice(next)
      if ((data.totalCount ?? 0) > 0) writeCached(cacheKey, data)
    } catch (err) {
      if (!mountedRef.current || isSessionChangedError(err)) return
      setPortfolioSlice(
        resolveCockpitFailure(
          readCached<PortfolioOverviewView>(cacheKey),
          v => (v.totalCount ?? 0) > 0,
          errMsg(err, '持仓总览加载失败'),
        ),
      )
    }
  }, [userId, isDemo])

  const loadNews = useCallback(async () => {
    const cacheKey = cockpitCacheKey(userId, isDemo, 'news')
    setNewsSlice(prev => (prev.data ? prev : createLoadingSlice()))
    try {
      const feed = await fetchNewsRadarFeed({ range: '3d', limit: 10 })
      if (!mountedRef.current) return
      const pool = feed.importantEffective.length > 0 ? feed.importantEffective : feed.timeline
      const sorted = [...pool]
        .sort((a, b) => {
          const ah = a.hitsUserHolding ? 0 : 1
          const bh = b.hitsUserHolding ? 0 : 1
          if (ah !== bh) return ah - bh
          return b.importanceScore - a.importanceScore
        })
        .slice(0, 3)
      setNewsSlice(resolveCockpitSuccess(sorted, list => list.length > 0))
      if (sorted.length > 0) writeCached(cacheKey, sorted)
    } catch (err) {
      if (!mountedRef.current || isSessionChangedError(err)) return
      setNewsSlice(
        resolveCockpitFailure(
          readCached<NewsItemView[]>(cacheKey),
          list => list.length > 0,
          errMsg(err, '实时资讯加载失败'),
        ),
      )
    }
  }, [userId, isDemo])

  const loadCalendar = useCallback(async () => {
    const cacheKey = cockpitCacheKey(userId, isDemo, 'calendar')
    setCalSlice(prev => (prev.data ? prev : createLoadingSlice()))
    try {
      const res = await fetchMacroCalendar(7)
      if (!mountedRef.current) return
      const data: CalendarSlotData = {
        events: res.events.slice(0, 3),
        holdingHits: res.holdingHitCount || 0,
      }
      setCalSlice(resolveCockpitSuccess(data, d => d.events.length > 0))
      if (data.events.length > 0) writeCached(cacheKey, data)
    } catch (err) {
      if (!mountedRef.current || isSessionChangedError(err)) return
      setCalSlice(
        resolveCockpitFailure(
          readCached<CalendarSlotData>(cacheKey),
          d => d.events.length > 0,
          errMsg(err, '财经日历加载失败'),
        ),
      )
    }
  }, [userId, isDemo])

  const loadPreMarket = useCallback(async () => {
    if (!isAdmin && !isDemo) {
      setPreMarketSlice({ status: 'empty', data: null })
      return
    }
    const cacheKey = cockpitCacheKey(userId, isDemo, 'premarket')
    setPreMarketSlice(prev => (prev.data ? prev : createLoadingSlice()))
    try {
      const res = await fetchPreMarketBriefing()
      if (!mountedRef.current) return
      if (res?.code !== 200) throw new Error(res?.message || '盘前简报加载失败')
      const data = res.data ?? null
      setPreMarketSlice(resolveCockpitSuccess(data, v => Boolean(v.available)))
      if (data?.available) writeCached(cacheKey, data)
    } catch (err) {
      if (!mountedRef.current || isSessionChangedError(err)) return
      setPreMarketSlice(
        resolveCockpitFailure(
          readCached<PreMarketBriefingView>(cacheKey),
          v => Boolean(v.available),
          errMsg(err, '盘前简报加载失败'),
        ),
      )
    }
  }, [isAdmin, isDemo, userId])

  const loadPaper = useCallback(async () => {
    if (!isAdmin || isDemo) {
      setPaperSlice({ status: 'empty', data: [] })
      return
    }
    const cacheKey = cockpitCacheKey(userId, isDemo, 'paper')
    setPaperSlice(prev => (prev.data ? prev : createLoadingSlice()))
    try {
      const res = await listSavedStrategies()
      if (!mountedRef.current) return
      if (res?.code !== 200 || !Array.isArray(res.data)) {
        throw new Error(res?.message || '策略模拟盘状态加载失败')
      }
      const enabled = res.data.filter(s => s.paperTradingEnabled)
      setPaperSlice(resolveCockpitSuccess(enabled, list => list.length > 0))
      if (enabled.length > 0) writeCached(cacheKey, enabled)
    } catch (err) {
      if (!mountedRef.current || isSessionChangedError(err)) return
      setPaperSlice(
        resolveCockpitFailure(
          readCached<SavedStrategySummary[]>(cacheKey),
          list => list.length > 0,
          errMsg(err, '模拟盘状态加载失败'),
        ),
      )
    }
  }, [isAdmin, isDemo, userId])

  // 五个子模块各自独立发起，慢接口或失败绝不互相拖累
  useEffect(() => {
    void loadPortfolio()
    void loadNews()
    void loadCalendar()
    void loadPreMarket()
    void loadPaper()
  }, [loadPortfolio, loadNews, loadCalendar, loadPreMarket, loadPaper])

  const portfolio = portfolioSlice.data
  const todayPnl = portfolio?.todayPnl ?? null
  const todayPnlPct = portfolio?.todayPnlPct ?? null
  const totalPnl = portfolio?.totalPnl ?? null
  const totalPnlPct = portfolio?.totalPnlPct ?? null
  const highAlerts = portfolio?.alerts?.filter(a => a.severity === 'HIGH').length ?? 0

  const topNews = newsSlice.data ?? []
  const calEvents = calSlice.data?.events ?? []
  const calHoldingHits = calSlice.data?.holdingHits ?? 0
  const paperList = paperSlice.data ?? []
  const paperAlertStrat = paperList.find(s => s.paperState?.hasActionSignal) || paperList[0] || null
  const preMarket = preMarketSlice.data

  return (
    <section className="cockpit-strip" aria-label="今日投研总控驾驶舱">
      <div className="cockpit-strip-head">
        <div className="cockpit-strip-title">
          <span className="cockpit-kicker">INVESTMENT COCKPIT · 今日投研驾驶舱</span>
          <h3>一屏速览实盘盈亏、持仓重磅资讯、宏观日程与模拟盘信号</h3>
        </div>
        <span className="cockpit-shortcut-hint" title="在任意页面按 Ctrl+K 快速检索股票/ETF/页面">
          按 <kbd>Ctrl</kbd> + <kbd>K</kbd> 全局秒查标的
        </span>
      </div>

      {(isAdmin || isDemo) && (
        <Link to="/market-watch?view=premarket" className="cockpit-premarket-bar">
          <div className="cockpit-pm-left">
            <span className="cockpit-tag is-teal">🌅 盘前 ETF 作战简报</span>
            {preMarketSlice.status === 'loading' ? (
              <span className="cockpit-pm-summary">正在加载今日盘前简报…</span>
            ) : preMarketSlice.status === 'error' ? (
              <span className="cockpit-pm-summary cockpit-pm-error">
                盘前简报拉取失败（{preMarketSlice.error || '网络异常'}）
                <button
                  type="button"
                  className="cockpit-retry-link"
                  onClick={e => {
                    e.preventDefault()
                    e.stopPropagation()
                    void loadPreMarket()
                  }}
                >
                  重试
                </button>
              </span>
            ) : preMarket?.available ? (
              <>
                <strong className="cockpit-pm-date">
                  {preMarket.tradeDate}
                  {preMarketSlice.status === 'stale' ? '（缓存）' : ''}
                </strong>
                <span className="cockpit-pm-summary">{preMarket.marketSummary}</span>
              </>
            ) : (
              <span className="cockpit-pm-summary">
                交易日 08:40 自动汇聚昨收至今重磅消息与隔夜外盘，区分短线催化与长线低估 ETF 进场节奏
              </span>
            )}
          </div>
          <span className="cockpit-go">
            {preMarket?.available ? '查看短/长线清单' : '前往盘前作战台'} <IconArrowRight size={12} />
          </span>
        </Link>
      )}

      <div className="cockpit-grid">
        {/* 1. 实盘持仓概览：严格区分加载中 / 失败 / 过期缓存 / 真实空持仓 / 正常 */}
        <Link to="/portfolio" className="cockpit-card">
          <div className="cockpit-card-head">
            <span className="cockpit-tag is-teal">实盘持仓</span>
            <span className="cockpit-go">
              进入复盘 <IconArrowRight size={12} />
            </span>
          </div>
          {portfolioSlice.status === 'loading' ? (
            <CardLoadingSkeleton />
          ) : portfolioSlice.status === 'error' ? (
            <CardErrorBody
              title="持仓数据加载失败"
              message={portfolioSlice.error}
              onRetry={() => void loadPortfolio()}
            />
          ) : (portfolioSlice.status === 'ready' || portfolioSlice.status === 'stale') && portfolio ? (
            <>
              {portfolioSlice.status === 'stale' && (
                <StaleBanner cachedAt={portfolioSlice.cachedAt} onRetry={() => void loadPortfolio()} />
              )}
              <div className="cockpit-main-row tabular-nums">
                <strong className={todayPnl != null && todayPnl > 0 ? 'is-up' : todayPnl != null && todayPnl < 0 ? 'is-down' : ''}>
                  {fmtSignedMoney(todayPnl)}
                </strong>
                <span className={`cockpit-pct ${todayPnlPct != null && todayPnlPct > 0 ? 'is-up' : todayPnlPct != null && todayPnlPct < 0 ? 'is-down' : ''}`}>
                  今日 {fmtSignedPct(todayPnlPct)}
                </span>
              </div>
              <div className="cockpit-sub-row tabular-nums">
                <span>总资产 {fmtMoney(portfolio.totalAssets)}</span>
                <span>累计 {fmtSignedPct(totalPnlPct)} ({fmtSignedMoney(totalPnl)})</span>
              </div>
              <div className="cockpit-foot-row">
                <span>健康分 <b>{portfolio.health?.score ?? '--'}</b>/100</span>
                <span>持仓 {portfolio.totalCount} 只{highAlerts > 0 ? ` · 高优提醒 ${highAlerts}` : ''}</span>
              </div>
            </>
          ) : (
            <div className="cockpit-empty">
              <strong>尚未导入个人实盘持仓</strong>
              <span>支持同花顺 CSV/Excel/文本 0 元导入，立即开启三时段研判与 TWR 净值复盘</span>
            </div>
          )}
        </Link>

        {/* 2. 命中持仓 / 近期最重磅实时资讯 */}
        <Link to="/news-radar" className="cockpit-card">
          <div className="cockpit-card-head">
            <span className="cockpit-tag is-hot">实时资讯雷达</span>
            <span className="cockpit-go">
              查看双区 <IconArrowRight size={12} />
            </span>
          </div>
          {newsSlice.status === 'loading' ? (
            <CardLoadingSkeleton />
          ) : newsSlice.status === 'error' ? (
            <CardErrorBody
              title="实时资讯加载失败"
              message={newsSlice.error}
              onRetry={() => void loadNews()}
            />
          ) : topNews.length > 0 ? (
            <>
              {newsSlice.status === 'stale' && (
                <StaleBanner cachedAt={newsSlice.cachedAt} onRetry={() => void loadNews()} />
              )}
              <ul className="cockpit-list">
                {topNews.map(n => (
                  <li key={n.fingerprint} className="cockpit-list-item">
                    <span className={`cockpit-pol is-${n.polarity}`}>{n.polarityLabel}</span>
                    <span className="cockpit-list-text">
                      {n.hitsUserHolding ? '【持仓】' : ''}
                      {n.title}
                    </span>
                  </li>
                ))}
              </ul>
            </>
          ) : (
            <div className="cockpit-empty">
              <strong>近 3 日暂无高优先实时快讯</strong>
              <span>点击进入实时资讯，按标的与利好/利空一眼筛选有效要闻</span>
            </div>
          )}
        </Link>

        {/* 3. 未来 7 天重磅财经日历 */}
        <Link to="/news-radar" className="cockpit-card">
          <div className="cockpit-card-head">
            <span className="cockpit-tag is-warn">未来 7 天财经日历</span>
            <span className="cockpit-go">
              {calHoldingHits > 0 ? `命中持仓 ${calHoldingHits} 项` : '事前预警'} <IconArrowRight size={12} />
            </span>
          </div>
          {calSlice.status === 'loading' ? (
            <CardLoadingSkeleton />
          ) : calSlice.status === 'error' ? (
            <CardErrorBody
              title="财经日历加载失败"
              message={calSlice.error}
              onRetry={() => void loadCalendar()}
            />
          ) : calEvents.length > 0 ? (
            <>
              {calSlice.status === 'stale' && (
                <StaleBanner cachedAt={calSlice.cachedAt} onRetry={() => void loadCalendar()} />
              )}
              <ul className="cockpit-list">
                {calEvents.map(ev => (
                  <li key={ev.id} className="cockpit-list-item">
                    <span className="cockpit-cal-time">{ev.countdownLabel}</span>
                    <span className="cockpit-list-text">
                      {ev.hitsUserHolding ? '★ ' : ''}
                      {ev.title}
                    </span>
                  </li>
                ))}
              </ul>
            </>
          ) : (
            <div className="cockpit-empty">
              <strong>未来 7 天暂无高星宏观日程</strong>
              <span>系统自动跟踪中美 CPI、非农、议息与社融等高波动日程</span>
            </div>
          )}
        </Link>

        {/* 4. 策略模拟盘信号 / 投研快捷卡（普通用户直达有权限的 /market-quotes，不撞 /stock-pick 403 墙） */}
        <Link to={isAdmin ? '/strategy-lab' : canSeePublicDigest ? '/stock-pick' : '/market-quotes'} className="cockpit-card">
          <div className="cockpit-card-head">
            <span className="cockpit-tag is-purple">
              {isAdmin ? '策略模拟盘信号' : canSeePublicDigest ? 'ETF 精选与排雷' : '市场行情看盘'}
            </span>
            <span className="cockpit-go">
              {isAdmin ? '策略实验室' : canSeePublicDigest ? '前往精选' : '打开行情'} <IconArrowRight size={12} />
            </span>
          </div>
          {isAdmin && !isDemo && paperSlice.status === 'loading' ? (
            <CardLoadingSkeleton />
          ) : isAdmin && !isDemo && paperSlice.status === 'error' ? (
            <CardErrorBody
              title="模拟盘状态加载失败"
              message={paperSlice.error}
              onRetry={() => void loadPaper()}
            />
          ) : isAdmin && paperAlertStrat ? (
            <>
              {paperSlice.status === 'stale' && (
                <StaleBanner cachedAt={paperSlice.cachedAt} onRetry={() => void loadPaper()} />
              )}
              <div className="cockpit-paper-title">
                <strong>{paperAlertStrat.name}</strong>
                <span className="cockpit-paper-badge">已开启 {paperList.length} 套</span>
              </div>
              <p className="cockpit-paper-headline">
                {paperAlertStrat.paperState?.signalHeadline || '交易日 15:25 自动按最新收盘价核算调仓信号'}
              </p>
              <div className="cockpit-foot-row">
                <span>最近核算 {paperAlertStrat.lastSignalDate || '待运行'}</span>
                <span>{paperAlertStrat.paperState?.hasActionSignal ? '⚡ 触发调仓信号' : '仓位平稳跟踪中'}</span>
              </div>
            </>
          ) : (
            <div className="cockpit-empty">
              <strong>{isAdmin ? '尚未开启每日收盘模拟盘' : '低估精选 + DeepSeek 横向排雷'}</strong>
              <span>
                {isAdmin
                  ? '在策略回测中保存策略并开启模拟盘，交易日 15:25 自动算信号并推送提醒'
                  : '一键结合多期财报质量与近 7 日多源新闻做前 8 只候选横向对比'}
              </span>
            </div>
          )}
        </Link>
      </div>
    </section>
  )
}
