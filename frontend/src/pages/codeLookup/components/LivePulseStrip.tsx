import { useEffect, useState } from 'react'
import { Link } from 'react-router-dom'
import { fetchMarketPulse, type EtfPulseCard } from '../../../api/marketPulse'
import type { CoreView } from '../types'

function signalBadgeInfo(signal: string) {
  if (signal === 'BULLISH') return { tone: 'cl-tone-good', label: '▲ 消息面利好' }
  if (signal === 'BEARISH') return { tone: 'cl-tone-bad', label: '▼ 消息面利空' }
  return { tone: 'cl-tone-warn', label: '◆ 消息面震荡等待' }
}

/**
 * 代码查询 ↔ 市场观察 实时消息面与估值四象限联动条。
 *
 * 只在当前查询标的为 6 位沪深 ETF 时触发，命中后端 `/api/market-pulse` 短时缓存，
 * 不传 forceRefresh、不额外消耗 DeepSeek 配额，失败时静默隐藏不阻塞代码查询主视图。
 */
export default function LivePulseStrip({ core }: { core: CoreView }) {
  const code = core.assetType === 'ETF' ? core.code.match(/^(5|1)\d{5}$/)?.[0] ?? null : null
  const [card, setCard] = useState<EtfPulseCard | null>(null)

  useEffect(() => {
    if (!code) {
      setCard(null)
      return
    }
    let active = true
    fetchMarketPulse([code])
      .then(res => {
        if (!active || res.code !== 200 || !res.data) return
        const matched = res.data.etfs.find(item => item.code === code) ?? null
        setCard(matched)
      })
      .catch(() => {
        if (active) setCard(null)
      })
    return () => {
      active = false
    }
  }, [code])

  if (!code || !card) return null

  const sig = signalBadgeInfo(card.signal)
  const quad = card.quadrant

  return (
    <section className="cl-subcard cl-pulse-strip" aria-label="实时消息面与估值四象限联动">
      <div className="cl-pulse-strip-head">
        <div className="cl-pulse-strip-badges">
          <span className={`cl-pill ${sig.tone}`}>{sig.label}</span>
          {quad && quad.quadrantCode !== 'UNAVAILABLE' && (
            <span className="cl-pill cl-tone-info">四象限：{quad.quadrantLabel}</span>
          )}
          {card.tapeVerify && card.tapeVerify.verifyCode !== 'UNAVAILABLE' && (
            <span className="cl-pill cl-tone-muted">盘面验证：{card.tapeVerify.verifyLabel}</span>
          )}
          {card.catalysts.slice(0, 3).map(cat => (
            <span key={cat} className="cl-chip">#{cat}</span>
          ))}
        </div>
        <Link to="/market-watch" className="cl-inline-link">
          打开市场观察实时看板 →
        </Link>
      </div>

      <p className="cl-pulse-strip-headline">
        <b>{card.headline}</b> —— {card.rationale}
      </p>

      {quad?.actionHint && (
        <p className="cl-note">
          <b>短长周期共振提示：</b>{quad.actionHint}
        </p>
      )}

      {card.news.length > 0 && (
        <ul className="cl-pulse-news-mini">
          {card.news.slice(0, 2).map(item => (
            <li key={item.id}>
              <span className="cl-pulse-news-tier">{item.tierLabel || item.polarityLabel}</span>
              <span>{item.title}</span>
              <em className="cl-note">{item.source} · {item.publishedAt?.slice(5) || ''}</em>
            </li>
          ))}
        </ul>
      )}
    </section>
  )
}
