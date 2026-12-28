import { useEffect, useState } from 'react'
import { Link } from 'react-router-dom'
import { fetchPortfolioOverview, type PortfolioOverviewView } from '../api/portfolio'
import { fetchMacroCalendar, fetchNewsRadarFeed, type MacroCalendarEvent, type NewsItemView } from '../api/newsRadar'
import { fetchPreMarketBriefing, type PreMarketBriefingView } from '../api/preMarket'
import { listSavedStrategies, type SavedStrategySummary } from '../api/strategyBacktest'
import { IconArrowRight } from './Icons'

interface Props {
  isAdmin: boolean
  isDemo: boolean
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

export default function InvestmentCockpitStrip({ isAdmin, isDemo }: Props) {
  const canSeePublicDigest = isAdmin || isDemo
  const [portfolio, setPortfolio] = useState<PortfolioOverviewView | null>(null)
  const [preMarket, setPreMarket] = useState<PreMarketBriefingView | null>(null)
  const [topNews, setTopNews] = useState<NewsItemView[]>([])
  const [calEvents, setCalEvents] = useState<MacroCalendarEvent[]>([])
  const [calHoldingHits, setCalHoldingHits] = useState(0)
  const [paperList, setPaperList] = useState<SavedStrategySummary[]>([])
  const [loaded, setLoaded] = useState(false)

  useEffect(() => {
    let cancelled = false
    async function load() {
      const [pfRes, newsRes, calRes, stratRes, pmRes] = await Promise.allSettled([
        fetchPortfolioOverview(),
        fetchNewsRadarFeed({ range: '3d', limit: 10 }),
        fetchMacroCalendar(7),
        isAdmin && !isDemo ? listSavedStrategies() : Promise.resolve(null),
        isAdmin || isDemo ? fetchPreMarketBriefing() : Promise.resolve(null),
      ])
      if (cancelled) return

      if (pfRes.status === 'fulfilled' && pfRes.value) {
        setPortfolio(pfRes.value)
      }
      if (pmRes.status === 'fulfilled' && pmRes.value?.code === 200 && pmRes.value.data) {
        setPreMarket(pmRes.value.data)
      }
      if (newsRes.status === 'fulfilled' && newsRes.value) {
        const pool = newsRes.value.importantEffective.length > 0
          ? newsRes.value.importantEffective
          : newsRes.value.timeline
        // 优先排命中用户持仓的高权重资讯
        const sorted = [...pool].sort((a, b) => {
          const ah = a.hitsUserHolding ? 0 : 1
          const bh = b.hitsUserHolding ? 0 : 1
          if (ah !== bh) return ah - bh
          return b.importanceScore - a.importanceScore
        })
        setTopNews(sorted.slice(0, 3))
      }
      if (calRes.status === 'fulfilled' && calRes.value) {
        setCalEvents(calRes.value.events.slice(0, 3))
        setCalHoldingHits(calRes.value.holdingHitCount || 0)
      }
      if (stratRes.status === 'fulfilled' && stratRes.value?.code === 200 && Array.isArray(stratRes.value.data)) {
        setPaperList(stratRes.value.data.filter(s => s.paperTradingEnabled))
      }
      setLoaded(true)
    }
    void load()
    return () => {
      cancelled = true
    }
  }, [isAdmin, isDemo])

  if (!loaded && !portfolio && topNews.length === 0 && calEvents.length === 0) {
    return null
  }

  const todayPnl = portfolio?.todayPnl ?? null
  const todayPnlPct = portfolio?.todayPnlPct ?? null
  const totalPnl = portfolio?.totalPnl ?? null
  const totalPnlPct = portfolio?.totalPnlPct ?? null
  const hasHoldings = (portfolio?.totalCount ?? 0) > 0
  const highAlerts = portfolio?.alerts?.filter(a => a.severity === 'HIGH').length ?? 0

  const paperAlertStrat = paperList.find(s => s.paperState?.hasActionSignal) || paperList[0] || null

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
            {preMarket?.available ? (
              <>
                <strong className="cockpit-pm-date">{preMarket.tradeDate}</strong>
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
        {/* 1. 实盘持仓概览 */}
        <Link to="/portfolio" className="cockpit-card">
          <div className="cockpit-card-head">
            <span className="cockpit-tag is-teal">实盘持仓</span>
            <span className="cockpit-go">
              进入复盘 <IconArrowRight size={12} />
            </span>
          </div>
          {hasHoldings && portfolio ? (
            <>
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
          {topNews.length > 0 ? (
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
          ) : (
            <div className="cockpit-empty">
              <strong>7×24 三源实时快讯待拉取</strong>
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
          {calEvents.length > 0 ? (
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
          {isAdmin && paperAlertStrat ? (
            <>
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
