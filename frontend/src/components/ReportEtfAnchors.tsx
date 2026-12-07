import { useEffect, useMemo, useState } from 'react'
import { Link } from 'react-router-dom'
import { fetchMarketPulse, type EtfPulseCard } from '../api/marketPulse'
import { useAuth } from '../context/AuthContext'
import {
  INVESTMENT_SYNC_EVENT,
  isInWatchlistEtf,
  toggleWatchlistEtf,
} from '../utils/investmentStore'

interface ChainSpec {
  code: string
  name: string
  chainLabel: string
  keywords: string[]
}

const CHAIN_SPECS: ChainSpec[] = [
  {
    code: '515070',
    name: '人工智能ETF',
    chainLabel: 'AI 大模型与算力',
    keywords: ['大模型', '算力', '人工智能', '智能体', 'agent', 'llm', '光模块', '智算', '数据中心', 'deepseek', 'openai', 'claude', 'gemini'],
  },
  {
    code: '512480',
    name: '半导体ETF',
    chainLabel: '半导体与芯片设备',
    keywords: ['半导体', '芯片', '光刻机', '晶圆', 'gpu', 'hbm', '先进封装', '国产替代', '存储芯片', '英伟达', '台积电', '中芯国际'],
  },
  {
    code: '588000',
    name: '科创50ETF',
    chainLabel: '硬科技自主可控',
    keywords: ['科创板', '硬科技', '自主可控', '信创', '操作系统', '国产软件', '鸿蒙'],
  },
  {
    code: '513180',
    name: '恒生科技ETF',
    chainLabel: '港股科技与互联网',
    keywords: ['恒生科技', '港股', '腾讯', '阿里', '阿里巴巴', '美团', '小米', '快手', '平台经济', '中概'],
  },
  {
    code: '515030',
    name: '新能源车ETF',
    chainLabel: '智能驾驶与新能源车',
    keywords: ['智能驾驶', '自动驾驶', '新能源车', '固态电池', '锂电', '比亚迪', '端到端智驾', '车企', 'robotaxi'],
  },
  {
    code: '159781',
    name: '科创创业ETF',
    chainLabel: '人形机器人与新兴制造',
    keywords: ['人形机器人', '具身智能', '机器人', '低空经济', '商业航天', '光伏', '储能'],
  },
  {
    code: '159847',
    name: '医疗ETF',
    chainLabel: 'AI 医疗与生物医药',
    keywords: ['创新药', '生物医药', '医疗器械', '新药研发', '临床试验', '基因', '蛋白质'],
  },
  {
    code: '513100',
    name: '纳指ETF',
    chainLabel: '海外科技巨头（QDII）',
    keywords: ['英伟达', '微软', '苹果', '谷歌', '亚马逊', '特斯拉', 'meta', '纳斯达克', '硅谷', '美联储'],
  },
]

interface MatchedChain extends ChainSpec {
  matchedWords: string[]
  score: number
}

function detectChains(title: string, content: string): MatchedChain[] {
  const haystack = `${title}\n${content}`.toLowerCase()
  const titleLower = title.toLowerCase()
  const hits: MatchedChain[] = []

  for (const spec of CHAIN_SPECS) {
    const matchedWords: string[] = []
    let score = 0
    for (const kw of spec.keywords) {
      const k = kw.toLowerCase()
      if (haystack.includes(k)) {
        matchedWords.push(kw)
        score += titleLower.includes(k) ? 3 : 1
      }
    }
    // 至少命中 2 个专属特征词（或标题直接命中 + 正文命中）才触发，避免泛化误关联
    if (matchedWords.length >= 2) {
      hits.push({ ...spec, matchedWords: matchedWords.slice(0, 4), score })
    }
  }

  return hits.sort((a, b) => b.score - a.score).slice(0, 4)
}

function fmtSigned(v: number | null | undefined, suffix = '') {
  if (v === null || v === undefined || Number.isNaN(v)) return '--'
  return `${v > 0 ? '+' : ''}${v.toFixed(2)}${suffix}`
}

/**
 * 科技早晚报 / 主题简报详情页底部的「产业链 ETF 观察锚点」。
 *
 * 将 BriefMind 的「高频科技简报资讯流」与「ETF 估值/消息面投研」打通：
 * 读到 AI 算力、芯片、智驾、机器人等产业新闻时，一眼核对关联 ETF 的估值四象限与实时折溢价。
 */
export default function ReportEtfAnchors({
  edition,
  title,
  content,
}: {
  edition: string
  title: string
  content: string
}) {
  const { user } = useAuth()
  const canSee = user?.accountType === 'DEMO' || user?.role === 'ADMIN'
  const isMarketReport = String(edition || '').startsWith('market_watch')

  const matched = useMemo(() => {
    if (!canSee || isMarketReport) return []
    return detectChains(title || '', content || '')
  }, [canSee, isMarketReport, title, content])

  const [pulseMap, setPulseMap] = useState<Record<string, EtfPulseCard>>({})
  const [syncTick, setSyncTick] = useState(0)

  useEffect(() => {
    const onSync = () => setSyncTick(v => v + 1)
    window.addEventListener('storage', onSync)
    window.addEventListener(INVESTMENT_SYNC_EVENT, onSync)
    return () => {
      window.removeEventListener('storage', onSync)
      window.removeEventListener(INVESTMENT_SYNC_EVENT, onSync)
    }
  }, [])

  const codesKey = matched.map(m => m.code).join(',')
  useEffect(() => {
    if (!codesKey) return
    let active = true
    fetchMarketPulse(matched.map(m => m.code))
      .then(res => {
        if (!active || res.code !== 200 || !res.data) return
        const next: Record<string, EtfPulseCard> = {}
        for (const card of res.data.etfs) {
          next[card.code] = card
        }
        setPulseMap(next)
      })
      .catch(() => {
        /* 缓存不可达时仍展示基础产业链跳转卡 */
      })
    return () => {
      active = false
    }
    // eslint-disable-next-line react-hooks/exhaustive-deps
  }, [codesKey])

  if (!canSee || isMarketReport || matched.length === 0) {
    return null
  }

  return (
    <section className="report-etf-anchors" aria-label="本文关联产业链 ETF 观察锚点" data-sync={syncTick}>
      <div className="report-etf-anchors-head">
        <div>
          <span className="report-etf-kicker">产业资讯 × 投研联动</span>
          <h3>本文关联产业链 ETF 估值与消息面核对</h3>
          <p>读完产业动态顺手核验当前估值位置与折溢价，避免在估值过热或场内高溢价时盲目追高（仅供观察，不构成投资建议）。</p>
        </div>
        <Link to="/market-watch" className="report-etf-board-link">
          打开大盘与 ETF 看板 →
        </Link>
      </div>

      <div className="report-etf-grid">
        {matched.map(item => {
          const pulse = pulseMap[item.code]
          const inWatch = isInWatchlistEtf(user?.id, item.code)
          const pct = pulse?.pctChange ?? null
          const pctCls = pct == null || pct === 0 ? '' : pct > 0 ? 'is-up' : 'is-down'
          return (
            <div key={item.code} className="report-etf-card">
              <div className="report-etf-card-top">
                <div>
                  <span className="report-etf-chain">{item.chainLabel}</span>
                  <h4>
                    {pulse?.name || item.name}
                    <code>{item.code}</code>
                  </h4>
                </div>
                {pulse && (
                  <div className="report-etf-quote">
                    <strong className={pctCls}>{pulse.price != null ? pulse.price.toFixed(3) : '--'}</strong>
                    <span className={pctCls}>{fmtSigned(pct, '%')}</span>
                  </div>
                )}
              </div>

              <div className="report-etf-badges">
                {pulse && <span className="report-etf-pill">消息面：{pulse.signalLabel}</span>}
                {pulse?.quadrant && pulse.quadrant.quadrantCode !== 'UNAVAILABLE' && (
                  <span className="report-etf-pill">{pulse.quadrant.quadrantLabel}</span>
                )}
                {pulse?.quadrant?.pePercentile != null && (
                  <span className="report-etf-pill">PE分位 {pulse.quadrant.pePercentile.toFixed(1)}%</span>
                )}
                {pulse?.premiumRisk?.premiumRatePct != null && pulse.qdii && (
                  <span className="report-etf-pill">溢价 {fmtSigned(pulse.premiumRisk.premiumRatePct, '%')}</span>
                )}
              </div>

              <p className="report-etf-hits">
                本文命中线索：{item.matchedWords.map(w => `#${w}`).join(' · ')}
              </p>

              <div className="report-etf-actions">
                <Link to={`/code-lookup?code=${item.code}`} className="report-etf-link">
                  六维估值与区间诊断 →
                </Link>
                <button
                  type="button"
                  className={`report-etf-watch-btn ${inWatch ? 'is-active' : ''}`}
                  onClick={() => toggleWatchlistEtf(user?.id, item.code)}
                >
                  {inWatch ? '★ 已在自选' : '☆ 加观察自选'}
                </button>
              </div>
            </div>
          )
        })}
      </div>
    </section>
  )
}
