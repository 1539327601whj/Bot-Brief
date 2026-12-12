import { useEffect, useState } from 'react'
import { Link } from 'react-router-dom'
import { fetchMarketPulse, type EtfPulseCard } from '../../../api/marketPulse'
import { fetchNewsRadarFeed, type NewsItemView } from '../../../api/newsRadar'
import type { CoreView } from '../types'

function signalBadgeInfo(signal: string) {
  if (signal === 'BULLISH') return { tone: 'cl-tone-good', label: '▲ 消息面利好' }
  if (signal === 'BEARISH') return { tone: 'cl-tone-bad', label: '▼ 消息面利空' }
  return { tone: 'cl-tone-warn', label: '◆ 消息面震荡等待' }
}

/**
 * 代码查询 ↔ 市场观察 & 多源实时资讯雷达 联动条（ADR-021 / ADR-027）。
 *
 * - 对 6 位沪深 ETF 联动 `/api/market-pulse` 短时缓存（四象限与盘面量价校验）；
 * - 对全部 ETF 与 A 股个股统一联动 `/api/news-radar/feed` 近 7 天多源入库快讯（新浪+同花顺+华尔街见闻），
 *   失败时静默降级不阻塞代码查询主视图。
 */
export default function LivePulseStrip({ core }: { core: CoreView }) {
  const raw6 = core.code.match(/\d{6}/)?.[0] ?? null
  const etfCode = core.assetType === 'ETF' ? core.code.match(/^(5|1)\d{5}$/)?.[0] ?? null : null
  const [card, setCard] = useState<EtfPulseCard | null>(null)
  const [radarNews, setRadarNews] = useState<NewsItemView[]>([])

  useEffect(() => {
    if (!etfCode) {
      setCard(null)
    } else {
      let active = true
      fetchMarketPulse([etfCode])
        .then(res => {
          if (!active || res.code !== 200 || !res.data) return
          const matched = res.data.etfs.find(item => item.code === etfCode) ?? null
          setCard(matched)
        })
        .catch(() => {
          if (active) setCard(null)
        })
      return () => {
        active = false
      }
    }
  }, [etfCode])

  useEffect(() => {
    if (!raw6) {
      setRadarNews([])
      return
    }
    let active = true
    fetchNewsRadarFeed({ targets: [raw6], range: '7d', limit: 4 })
      .then(res => {
        if (!active) return
        const top = res.importantEffective.length > 0 ? res.importantEffective.slice(0, 3) : res.timeline.slice(0, 3)
        setRadarNews(top)
      })
      .catch(() => {
        if (active) setRadarNews([])
      })
    return () => {
      active = false
    }
  }, [raw6])

  if (!card && radarNews.length === 0) return null

  const sig = card ? signalBadgeInfo(card.signal) : null
  const quad = card?.quadrant

  return (
    <section className="cl-subcard cl-pulse-strip" aria-label="实时消息面与多源资讯联动">
      <div className="cl-pulse-strip-head">
        <div className="cl-pulse-strip-badges">
          {sig && <span className={`cl-pill ${sig.tone}`}>{sig.label}</span>}
          {!sig && radarNews.length > 0 && (
            <span className="cl-pill cl-tone-info">近 7 天多源实时资讯（{radarNews.length} 条）</span>
          )}
          {quad && quad.quadrantCode !== 'UNAVAILABLE' && (
            <span className="cl-pill cl-tone-info">四象限：{quad.quadrantLabel}</span>
          )}
          {card?.tapeVerify && card.tapeVerify.verifyCode !== 'UNAVAILABLE' && (
            <span className="cl-pill cl-tone-muted">盘面验证：{card.tapeVerify.verifyLabel}</span>
          )}
          {card?.catalysts.slice(0, 3).map(cat => (
            <span key={cat} className="cl-chip">#{cat}</span>
          ))}
        </div>
        <div style={{ display: 'flex', gap: 12, flexWrap: 'wrap' }}>
          {raw6 && (
            <Link to={`/news-radar?target=${raw6}`} className="cl-inline-link">
              查看全部实时资讯 →
            </Link>
          )}
          {card && (
            <Link to="/market-watch" className="cl-inline-link">
              市场观察看板 →
            </Link>
          )}
        </div>
      </div>

      {card && (
        <p className="cl-pulse-strip-headline">
          <b>{card.headline}</b> —— {card.rationale}
        </p>
      )}

      {quad?.actionHint && (
        <p className="cl-note">
          <b>短长周期共振提示：</b>{quad.actionHint}
        </p>
      )}

      {radarNews.length > 0 ? (
        <ul className="cl-pulse-news-mini">
          {radarNews.map(item => (
            <li key={item.fingerprint}>
              <span className="cl-pulse-news-tier">
                {item.polarityLabel} · {item.aiRefined ? 'AI精标' : item.tier}
              </span>
              <span>
                {item.title}
                {item.aiNote ? `（${item.aiNote}）` : ''}
              </span>
              <em className="cl-note">
                {item.validityBadge} · {item.source} · {item.publishedAt?.slice(5) || ''}
              </em>
            </li>
          ))}
        </ul>
      ) : (
        card && card.news.length > 0 && (
          <ul className="cl-pulse-news-mini">
            {card.news.slice(0, 2).map(item => (
              <li key={item.id}>
                <span className="cl-pulse-news-tier">{item.tierLabel || item.polarityLabel}</span>
                <span>{item.title}</span>
                <em className="cl-note">{item.source} · {item.publishedAt?.slice(5) || ''}</em>
              </li>
            ))}
          </ul>
        )
      )}
    </section>
  )
}
