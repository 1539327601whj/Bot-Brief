import { useEffect, useMemo, useRef, useState } from 'react'
import { createPortal } from 'react-dom'
import { useNavigate } from 'react-router-dom'
import { searchNewsRadarStocks, type TargetCatalogItem } from '../api/newsRadar'
import { useAuth } from '../context/AuthContext'
import './CommandPalette.css'

interface PageCommand {
  path: string
  title: string
  keywords: string
  badge: string
  publicOnly?: boolean
}

const PAGE_COMMANDS: PageCommand[] = [
  { path: '/', title: '首页概览 · 今日投研驾驶舱', keywords: '首页 dashboard home 驾驶舱 总览', badge: '页面' },
  { path: '/portfolio', title: '我的持仓 · 同花顺同步 / 净值复盘 / 周报', keywords: '持仓 portfolio 同花顺 银河 净值 预警 沙盘 周报', badge: '投研' },
  { path: '/news-radar', title: '实时资讯 · 7×24 多源利好利空与财经日历', keywords: '实时资讯 news radar 新闻 快讯 利好 利空 日历', badge: '投研' },
  { path: '/market-watch', title: '市场观察 · 大盘指数与 ETF 消息面四象限', keywords: '市场观察 market watch 大盘 资金 溢价', badge: '投研', publicOnly: true },
  { path: '/market-flow', title: '成交与资金 · 成交量温度计 / ETF 净申赎 / 拥挤度 / 两融南向', keywords: '成交量 成交额 资金流 净申赎 份额 拥挤度 两融 南向 港股通 market flow', badge: '投研', publicOnly: true },
  { path: '/market-quotes', title: '市场行情 · 个股 / ETF / 核心指数 / 全球风向专业 K 线看盘', keywords: '市场行情 k线 个股 etf 指数 行情 看盘 market quotes', badge: '投研' },
  { path: '/stock-pick', title: '低估精选 · 防夕阳筛股与 DeepSeek 横向排雷', keywords: '低估精选 stock pick 选股 排雷 估值', badge: '投研', publicOnly: true },
  { path: '/code-lookup', title: '代码查询 · 六维体检与参考区间诊断', keywords: '代码查询 code lookup 体检 估值 分位', badge: '投研', publicOnly: true },
  { path: '/strategy-lab', title: '策略回测 · Python 沙箱与模拟盘自动信号', keywords: '策略回测 strategy lab 量化 模拟盘 回测', badge: '投研', publicOnly: true },
  { path: '/chat', title: 'AI 对话 · 结合数仓与近 7 日新闻问答', keywords: 'ai 对话 chat 问答 deepseek', badge: '助手' },
  { path: '/reports', title: '历史简报 · 早晚报与市场观察归档', keywords: '历史简报 reports 日报 归档', badge: '简报' },
  { path: '/channels', title: '推送渠道 · 企业微信 / 飞书 / 钉钉 / 邮箱', keywords: '推送渠道 channels 微信 飞书 钉钉 邮件', badge: '设置' },
  { path: '/notifications', title: '通知记录 · 投递日志审计', keywords: '通知记录 notifications 推送 日志', badge: '设置' },
]

const HOT_ETFS: { code: string; name: string; tag: string }[] = [
  { code: '510300', name: '沪深300ETF', tag: '核心宽基' },
  { code: '159915', name: '创业板ETF', tag: '科技成长' },
  { code: '518880', name: '黄金ETF', tag: '避险商品' },
  { code: '513180', name: '恒生科技ETF', tag: '港股科技' },
  { code: '513050', name: '中概互联ETF', tag: '海外中概' },
  { code: '512890', name: '红利低波ETF', tag: '高股息' },
  { code: '512480', name: '半导体ETF', tag: '芯片科技' },
  { code: '513100', name: '纳指ETF', tag: '美股科技' },
]

interface Props {
  open: boolean
  onClose: () => void
}

export default function CommandPalette({ open, onClose }: Props) {
  const { user } = useAuth()
  const navigate = useNavigate()
  const canSeePublicDigest = user?.accountType === 'DEMO' || user?.role === 'ADMIN'

  const [query, setQuery] = useState('')
  const [stockHits, setStockHits] = useState<TargetCatalogItem[]>([])
  const [searching, setSearching] = useState(false)
  const [activeIdx, setActiveIdx] = useState(0)
  const inputRef = useRef<HTMLInputElement | null>(null)

  useEffect(() => {
    if (open) {
      setQuery('')
      setStockHits([])
      setActiveIdx(0)
      requestAnimationFrame(() => inputRef.current?.focus())
    }
  }, [open])

  useEffect(() => {
    if (!open) return
    const q = query.trim()
    if (!q) {
      setStockHits([])
      setSearching(false)
      return
    }
    let cancelled = false
    const timer = window.setTimeout(async () => {
      setSearching(true)
      try {
        const list = await searchNewsRadarStocks(q, 8)
        if (!cancelled) setStockHits(list)
      } catch {
        if (!cancelled) setStockHits([])
      } finally {
        if (!cancelled) setSearching(false)
      }
    }, 200)
    return () => {
      cancelled = true
      window.clearTimeout(timer)
    }
  }, [open, query])

  const filteredPages = useMemo(() => {
    const q = query.trim().toLowerCase()
    const allowed = PAGE_COMMANDS.filter(p => !p.publicOnly || canSeePublicDigest)
    if (!q) return allowed.slice(0, 7)
    return allowed.filter(
      p => p.title.toLowerCase().includes(q) || p.keywords.toLowerCase().includes(q) || p.path.includes(q),
    )
  }, [query, canSeePublicDigest])

  const rawCodeFallback = useMemo(() => {
    const q = query.trim()
    if (!/^\d{6}$/.test(q)) return null
    if (stockHits.some(s => s.code === q)) return null
    return { code: q, name: `标的 ${q}`, groupLabel: '直达代码' }
  }, [query, stockHits])

  // 键盘回车直达列表
  const flatActions = useMemo(() => {
    const acts: (() => void)[] = []
    if (rawCodeFallback) {
      acts.push(() => {
        navigate(canSeePublicDigest ? `/code-lookup?code=${rawCodeFallback.code}` : `/news-radar?target=${rawCodeFallback.code}`)
        onClose()
      })
    }
    for (const s of stockHits) {
      acts.push(() => {
        navigate(canSeePublicDigest ? `/code-lookup?code=${s.code}` : `/news-radar?target=${s.code}`)
        onClose()
      })
    }
    if (!query.trim()) {
      for (const h of HOT_ETFS.slice(0, 4)) {
        acts.push(() => {
          navigate(canSeePublicDigest ? `/code-lookup?code=${h.code}` : `/news-radar?target=${h.code}`)
          onClose()
        })
      }
    }
    for (const p of filteredPages) {
      acts.push(() => {
        navigate(p.path)
        onClose()
      })
    }
    return acts
  }, [rawCodeFallback, stockHits, query, filteredPages, canSeePublicDigest, navigate, onClose])

  useEffect(() => {
    setActiveIdx(0)
  }, [query, stockHits.length])

  useEffect(() => {
    if (!open) return
    const onKey = (e: KeyboardEvent) => {
      if (e.key === 'Escape') {
        e.preventDefault()
        onClose()
      } else if (e.key === 'ArrowDown') {
        e.preventDefault()
        setActiveIdx(prev => (flatActions.length > 0 ? (prev + 1) % flatActions.length : 0))
      } else if (e.key === 'ArrowUp') {
        e.preventDefault()
        setActiveIdx(prev => (flatActions.length > 0 ? (prev - 1 + flatActions.length) % flatActions.length : 0))
      } else if (e.key === 'Enter' && flatActions[activeIdx]) {
        e.preventDefault()
        flatActions[activeIdx]()
      }
    }
    window.addEventListener('keydown', onKey)
    return () => window.removeEventListener('keydown', onKey)
  }, [open, onClose, flatActions, activeIdx])

  if (!open) return null

  const go = (path: string) => {
    navigate(path)
    onClose()
  }

  let cursor = 0

  return createPortal(
    <div className="cp-mask" onMouseDown={onClose} role="dialog" aria-modal="true" aria-label="快捷投研指令框">
      <div className="cp-dialog" onMouseDown={e => e.stopPropagation()}>
        <div className="cp-input-row">
          <span className="cp-search-icon" aria-hidden="true">⌘</span>
          <input
            ref={inputRef}
            type="text"
            className="cp-input"
            placeholder="输入 6 位代码、股票/ETF 名称（如 茅台 / 510300 / 黄金）或页面名…"
            value={query}
            onChange={e => setQuery(e.target.value)}
          />
          <button type="button" className="cp-esc-btn" onClick={onClose}>
            Esc
          </button>
        </div>

        <div className="cp-body">
          {searching && <div className="cp-hint">正在检索 5,000+ 本地 A 股与 ETF 标的库…</div>}

          {/* 6位数字直达或搜索到的股票/ETF */}
          {(rawCodeFallback || stockHits.length > 0) && (
            <div className="cp-group">
              <div className="cp-group-title">股票 / ETF 秒查直达</div>
              {rawCodeFallback && (() => {
                const idx = cursor++
                return (
                  <div className={`cp-item ${activeIdx === idx ? 'is-active' : ''}`} onMouseEnter={() => setActiveIdx(idx)}>
                    <div className="cp-item-main" onClick={() => go(canSeePublicDigest ? `/code-lookup?code=${rawCodeFallback.code}` : `/news-radar?target=${rawCodeFallback.code}`)}>
                      <strong>{rawCodeFallback.name}</strong>
                      <span className="cp-code tabular-nums">{rawCodeFallback.code}</span>
                    </div>
                    <div className="cp-item-btns">
                      {canSeePublicDigest && (
                        <button type="button" className="cp-act-btn is-teal" onClick={() => go(`/code-lookup?code=${rawCodeFallback.code}`)}>
                          六维体检
                        </button>
                      )}
                      <button type="button" className="cp-act-btn" onClick={() => go(`/news-radar?target=${rawCodeFallback.code}`)}>
                        实时资讯
                      </button>
                    </div>
                  </div>
                )
              })()}
              {stockHits.map(s => {
                const idx = cursor++
                return (
                  <div key={s.code} className={`cp-item ${activeIdx === idx ? 'is-active' : ''}`} onMouseEnter={() => setActiveIdx(idx)}>
                    <div className="cp-item-main" onClick={() => go(canSeePublicDigest ? `/code-lookup?code=${s.code}` : `/news-radar?target=${s.code}`)}>
                      <strong>{s.name}</strong>
                      <span className="cp-code tabular-nums">{s.code}</span>
                      <span className="cp-badge">{s.groupLabel}</span>
                      {s.inUserPortfolio && <span className="cp-badge is-hold">持仓</span>}
                    </div>
                    <div className="cp-item-btns">
                      {canSeePublicDigest && (
                        <button type="button" className="cp-act-btn is-teal" onClick={() => go(`/code-lookup?code=${s.code}`)}>
                          六维体检
                        </button>
                      )}
                      <button type="button" className="cp-act-btn" onClick={() => go(`/news-radar?target=${s.code}`)}>
                        实时资讯
                      </button>
                    </div>
                  </div>
                )
              })}
            </div>
          )}

          {/* 空输入时的常用核心 ETF */}
          {!query.trim() && (
            <div className="cp-group">
              <div className="cp-group-title">常用核心 ETF</div>
              {HOT_ETFS.slice(0, 4).map(h => {
                const idx = cursor++
                return (
                  <div key={h.code} className={`cp-item ${activeIdx === idx ? 'is-active' : ''}`} onMouseEnter={() => setActiveIdx(idx)}>
                    <div className="cp-item-main" onClick={() => go(canSeePublicDigest ? `/code-lookup?code=${h.code}` : `/news-radar?target=${h.code}`)}>
                      <strong>{h.name}</strong>
                      <span className="cp-code tabular-nums">{h.code}</span>
                      <span className="cp-badge">{h.tag}</span>
                    </div>
                    <div className="cp-item-btns">
                      {canSeePublicDigest && (
                        <button type="button" className="cp-act-btn is-teal" onClick={() => go(`/code-lookup?code=${h.code}`)}>
                          六维体检
                        </button>
                      )}
                      <button type="button" className="cp-act-btn" onClick={() => go(`/news-radar?target=${h.code}`)}>
                        实时资讯
                      </button>
                    </div>
                  </div>
                )
              })}
            </div>
          )}

          {/* 功能页面跳转 */}
          {filteredPages.length > 0 && (
            <div className="cp-group">
              <div className="cp-group-title">快捷前往工作台</div>
              {filteredPages.map(p => {
                const idx = cursor++
                return (
                  <button
                    key={p.path}
                    type="button"
                    className={`cp-item cp-item-btn ${activeIdx === idx ? 'is-active' : ''}`}
                    onMouseEnter={() => setActiveIdx(idx)}
                    onClick={() => go(p.path)}
                  >
                    <div className="cp-item-main">
                      <strong>{p.title}</strong>
                    </div>
                    <span className="cp-badge">{p.badge}</span>
                  </button>
                )
              })}
            </div>
          )}

          {!searching && filteredPages.length === 0 && stockHits.length === 0 && !rawCodeFallback && (
            <div className="cp-hint">未找到匹配项，试试输入 6 位代码（如 510300、600519）或页面名称。</div>
          )}
        </div>

        <div className="cp-foot">
          <span>↑↓ 选择</span>
          <span>Enter 直达</span>
          <span>Esc 关闭</span>
        </div>
      </div>
    </div>,
    document.body,
  )
}
