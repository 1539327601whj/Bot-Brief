import { useCallback, useEffect, useState } from 'react'
import { Link } from 'react-router-dom'
import {
  fetchOccurredMacroCalendar,
  triggerMacroCalendarMonitor,
  type ImpactTarget,
  type OccurredCalendarEvent,
  type OccurredCalendarResponse,
} from '../../api/newsRadar'
import { safeHttpUrl } from '../../utils/safeUrl'

interface OccurredCalendarModalProps {
  open: boolean
  onClose: () => void
  onFocusTarget: (code: string) => void
  onSupervisionUpdated?: () => void
}

const DAY_OPTIONS = [
  { days: 7, label: '近 7 天' },
  { days: 14, label: '近 14 天' },
  { days: 30, label: '近 30 天' },
]

function stockPolaritySymbol(ev: OccurredCalendarEvent): string {
  if (ev.monitorStatus !== 'SETTLED') return '⏳'
  if (ev.stockPolarity === 'BULLISH') return '▲'
  if (ev.stockPolarity === 'BEARISH') return '▼'
  if (ev.stockPolarity === 'MIXED') return '⇅'
  return '●'
}

function stockPolarityClass(ev: OccurredCalendarEvent): string {
  if (ev.monitorStatus !== 'SETTLED') return 'PENDING'
  return ev.stockPolarity
}

export default function OccurredCalendarModal({
  open,
  onClose,
  onFocusTarget,
  onSupervisionUpdated,
}: OccurredCalendarModalProps) {
  const [days, setDays] = useState<number>(14)
  const [polarity, setPolarity] = useState<string>('ALL')
  const [onlyHoldings, setOnlyHoldings] = useState<boolean>(false)
  const [data, setData] = useState<OccurredCalendarResponse | null>(null)
  const [loading, setLoading] = useState<boolean>(false)
  const [monitoring, setMonitoring] = useState<boolean>(false)
  const [notice, setNotice] = useState<string>('')
  const [errorMsg, setErrorMsg] = useState<string>('')
  const [expandedNewsKeys, setExpandedNewsKeys] = useState<Record<string, boolean>>({})

  const loadOccurred = useCallback(
    async (opts?: { silent?: boolean }) => {
      if (!opts?.silent) setLoading(true)
      setErrorMsg('')
      try {
        const res = await fetchOccurredMacroCalendar({ days, polarity, onlyHoldings })
        setData(res)
      } catch (err) {
        setErrorMsg(err instanceof Error ? err.message : '加载已发生重大事件失败')
      } finally {
        setLoading(false)
      }
    },
    [days, polarity, onlyHoldings],
  )

  useEffect(() => {
    if (!open) return
    loadOccurred()
  }, [open, loadOccurred])

  useEffect(() => {
    if (!open) return
    const onKey = (e: KeyboardEvent) => {
      if (e.key === 'Escape') onClose()
    }
    window.addEventListener('keydown', onKey)
    return () => window.removeEventListener('keydown', onKey)
  }, [open, onClose])

  async function handleManualMonitor() {
    setMonitoring(true)
    setErrorMsg('')
    setNotice('')
    try {
      const res = await triggerMacroCalendarMonitor(days, true)
      setNotice(res.message)
      await loadOccurred({ silent: true })
      onSupervisionUpdated?.()
    } catch (err) {
      setErrorMsg(err instanceof Error ? err.message : '执行重大事件监督核查失败')
    } finally {
      setMonitoring(false)
    }
  }

  function handleJumpTarget(code: string) {
    onFocusTarget(code)
    onClose()
  }

  function toggleRelatedNews(eventKey: string) {
    setExpandedNewsKeys((prev) => ({ ...prev, [eventKey]: !prev[eventKey] }))
  }

  if (!open) return null

  return (
    <div
      className="nr-modal-mask"
      role="dialog"
      aria-modal="true"
      aria-label="已发生重大事件事后监督与利好利空复盘"
      onClick={onClose}
    >
      <div className="nr-modal nr-occ-modal" onClick={(e) => e.stopPropagation()}>
        <div className="nr-modal-head nr-occ-modal-head">
          <div className="nr-occ-title-wrap">
            <h2 className="nr-modal-title nr-occ-modal-title">
              <span className="nr-zone-tag is-supervise">事后监督</span>
              <span>已发生重大事件 · 结果与利好/利空复盘</span>
            </h2>
            <p className="nr-occ-modal-sub">
              自动监督事前预警日程到期后的公布结果与权威落地报道，清晰标注对股市整体利好/利空及具体利好、利空 ETF。
            </p>
          </div>
          <div className="nr-occ-head-actions">
            <button
              type="button"
              className="nr-btn nr-btn-sm nr-btn-teal"
              onClick={handleManualMonitor}
              disabled={monitoring || loading || Boolean(data?.readOnlyDemo)}
              title={
                data?.readOnlyDemo
                  ? '公开 Demo 账户为只读演示，登录正式账户后可手动核查'
                  : '立即重新拉取公布值、核验关联快讯并触发 DeepSeek 利好/利空精标'
              }
            >
              {monitoring ? '监督核查中…' : '立即监督核查'}
            </button>
            <button type="button" className="nr-btn nr-btn-sm" onClick={onClose}>
              关闭
            </button>
          </div>
        </div>

        {/* 统计与多维筛选条 */}
        <div className="nr-occ-toolbar">
          <div className="nr-occ-toolbar-row">
            <div className="nr-seg-group">
              {DAY_OPTIONS.map((opt) => (
                <button
                  key={opt.days}
                  type="button"
                  className={`nr-chip ${days === opt.days ? 'active' : ''}`}
                  onClick={() => setDays(opt.days)}
                >
                  {opt.label}
                </button>
              ))}
            </div>

            <div className="nr-seg-group">
              <button
                type="button"
                className={`nr-chip ${polarity === 'ALL' ? 'active' : ''}`}
                onClick={() => setPolarity('ALL')}
              >
                全部 <em className="tabular-nums">{data?.totalCount ?? 0}</em>
              </button>
              <button
                type="button"
                className={`nr-chip nr-chip-pol-BULLISH ${polarity === 'BULLISH' ? 'active' : ''}`}
                onClick={() => setPolarity('BULLISH')}
              >
                ▲ 利好股市 <em className="tabular-nums">{data?.bullishCount ?? 0}</em>
              </button>
              <button
                type="button"
                className={`nr-chip nr-chip-pol-BEARISH ${polarity === 'BEARISH' ? 'active' : ''}`}
                onClick={() => setPolarity('BEARISH')}
              >
                ▼ 利空股市 <em className="tabular-nums">{data?.bearishCount ?? 0}</em>
              </button>
              <button
                type="button"
                className={`nr-chip nr-chip-pol-MIXED ${polarity === 'MIXED' ? 'active' : ''}`}
                onClick={() => setPolarity('MIXED')}
              >
                ⇅ 多空交织 <em className="tabular-nums">{data?.mixedCount ?? 0}</em>
              </button>
              <button
                type="button"
                className={`nr-chip ${polarity === 'NEUTRAL' ? 'active' : ''}`}
                onClick={() => setPolarity('NEUTRAL')}
              >
                ● 中性 <em className="tabular-nums">{data?.neutralCount ?? 0}</em>
              </button>
              {(data?.pendingCount ?? 0) > 0 && (
                <button
                  type="button"
                  className={`nr-chip ${polarity === 'PENDING' ? 'active' : ''}`}
                  onClick={() => setPolarity('PENDING')}
                >
                  ⏳ 追踪中 <em className="tabular-nums">{data?.pendingCount ?? 0}</em>
                </button>
              )}
            </div>
          </div>

          <div className="nr-occ-toolbar-meta">
            <button
              type="button"
              className={`nr-holding-toggle ${onlyHoldings ? 'active' : ''}`}
              onClick={() => setOnlyHoldings((v) => !v)}
            >
              仅看命中我持仓
              {data && data.holdingHitCount > 0 && (
                <span className="tabular-nums">（{data.holdingHitCount}）</span>
              )}
            </button>
            <div className="nr-occ-status-meta tabular-nums">
              {data && (
                <>
                  <span>已出结果 {data.settledCount} 项</span>
                  {data.pendingCount > 0 && <span>· 持续监督中 {data.pendingCount} 项</span>}
                  {data.lastMonitoredAt && <span>· 最近核查 {data.lastMonitoredAt}</span>}
                </>
              )}
            </div>
          </div>
        </div>

        {notice && (
          <div className="nr-banner nr-banner-ok" role="status">
            <span>{notice}</span>
            <button type="button" className="nr-banner-close" onClick={() => setNotice('')}>
              关闭
            </button>
          </div>
        )}
        {errorMsg && (
          <div className="nr-banner nr-banner-err" role="alert">
            <span>{errorMsg}</span>
            <button type="button" className="nr-banner-close" onClick={() => setErrorMsg('')}>
              关闭
            </button>
          </div>
        )}

        {/* 主列表 */}
        <div className="nr-occ-list">
          {loading && !data ? (
            <div className="nr-loading-box">正在监督核查近期已发生重大事件并整理利好/利空结果…</div>
          ) : data && data.events.length > 0 ? (
            data.events.map((ev) => {
              const polClass = stockPolarityClass(ev)
              const safeUrl = safeHttpUrl(ev.resultUrl)
              const newsOpen = Boolean(expandedNewsKeys[ev.eventKey])
              const hasDirectedEtfs = ev.bullishEtfs.length > 0 || ev.bearishEtfs.length > 0

              return (
                <article
                  key={ev.eventKey}
                  className={`nr-occ-card is-pol-${polClass} ${ev.hitsUserHolding ? 'is-holding-hit' : ''}`}
                >
                  {/* 顶部：股市利好/利空主标签 + 时间地区星级 + 状态 */}
                  <div className="nr-occ-card-top">
                    <span className={`nr-pol-badge nr-occ-stock-badge is-${polClass}`}>
                      {stockPolaritySymbol(ev)} {ev.stockPolarityLabel}
                    </span>
                    <span className="nr-occ-time tabular-nums">
                      {ev.eventTime.slice(5)} · {ev.elapsedLabel}
                    </span>
                    <span className="nr-cal-country">{ev.country}</span>
                    <span className="nr-cal-stars" title={`重要度 ${ev.importance} 星`}>
                      {'★'.repeat(Math.min(4, Math.max(1, ev.importance)))}
                    </span>
                    <span className={`nr-occ-type-pill is-${ev.calendarType}`}>
                      {ev.calendarTypeLabel}
                    </span>
                    <span className={`nr-occ-state-pill is-${ev.monitorStatus}`}>
                      {ev.monitorStatus === 'SETTLED' ? '✓ 已出结果' : '⟳ 持续监督中'}
                    </span>
                    {ev.aiAnalyzed && (
                      <span className="nr-ai-badge" title="已由 DeepSeek 结合多源事实完成精标">
                        ✦ AI 精标
                      </span>
                    )}
                    {ev.hitsUserHolding && (
                      <span className="nr-hold-badge">
                        命中持仓：{ev.matchedHoldingNames.slice(0, 3).join('、')}
                      </span>
                    )}
                  </div>

                  <h3 className="nr-occ-card-title">{ev.title}</h3>

                  {/* ① 事件结果区 */}
                  <div className="nr-occ-result-box">
                    <div className="nr-occ-result-head">
                      <span className="nr-occ-box-label">事件结果</span>
                      {(ev.actual || ev.forecast || ev.previous) && (
                        <div className="nr-occ-data-pills tabular-nums">
                          {ev.actual && (
                            <span className="nr-occ-actual-pill">
                              实际公布 {ev.actual}
                              {ev.unit}
                            </span>
                          )}
                          {ev.forecast && (
                            <span className="nr-occ-ref-pill">
                              预期 {ev.forecast}
                              {ev.unit}
                            </span>
                          )}
                          {ev.previous && (
                            <span className="nr-occ-ref-pill">
                              前值 {ev.previous}
                              {ev.unit}
                            </span>
                          )}
                          {ev.surpriseLabel && (
                            <span className="nr-occ-surprise-pill">{ev.surpriseLabel}</span>
                          )}
                        </div>
                      )}
                    </div>

                    <p className="nr-occ-result-text">{ev.resultSummary || '暂未捕获公开结果，持续监督中。'}</p>

                    {ev.stockImpactReason && (
                      <p className="nr-occ-reason-line">
                        <b>对股市影响：</b>
                        <span>{ev.stockImpactReason}</span>
                      </p>
                    )}

                    <div className="nr-occ-source-row">
                      {ev.resultSource && <span>核验来源：{ev.resultSource}</span>}
                      {safeUrl && (
                        <a
                          href={safeUrl}
                          target="_blank"
                          rel="noopener noreferrer"
                          className="nr-ext-link"
                        >
                          查看权威报道 ↗
                        </a>
                      )}
                      {ev.relatedNews.length > 0 && (
                        <button
                          type="button"
                          className="nr-link-btn"
                          onClick={() => toggleRelatedNews(ev.eventKey)}
                        >
                          {newsOpen ? '收起佐证快讯' : `查看关联佐证快讯（${ev.relatedNews.length}）`}
                        </button>
                      )}
                    </div>

                    {newsOpen && ev.relatedNews.length > 0 && (
                      <ul className="nr-occ-related-list">
                        {ev.relatedNews.map((rn, idx) => {
                          const rnUrl = safeHttpUrl(rn.url)
                          return (
                            <li key={`${ev.eventKey}-rn-${idx}`}>
                              <span className="nr-occ-rn-time tabular-nums">
                                {rn.publishedAt ? rn.publishedAt.slice(5) : ''}
                              </span>
                              <span className="nr-occ-rn-src">{rn.source}</span>
                              {rnUrl ? (
                                <a href={rnUrl} target="_blank" rel="noopener noreferrer" className="nr-occ-rn-link">
                                  {rn.title} ↗
                                </a>
                              ) : (
                                <span>{rn.title}</span>
                              )}
                            </li>
                          )
                        })}
                      </ul>
                    )}
                  </div>

                  {/* ② 具体对哪些 ETF 利好、对哪些 ETF 利空 */}
                  {hasDirectedEtfs ? (
                    <div
                      className={`nr-occ-etf-split ${
                        ev.bullishEtfs.length > 0 && ev.bearishEtfs.length > 0 ? 'is-dual' : 'is-single'
                      }`}
                    >
                      {ev.bullishEtfs.length > 0 && (
                        <EtfDirectionGroup
                          direction="BULLISH"
                          items={ev.bullishEtfs}
                          onJumpTarget={handleJumpTarget}
                          onCloseModal={onClose}
                        />
                      )}
                      {ev.bearishEtfs.length > 0 && (
                        <EtfDirectionGroup
                          direction="BEARISH"
                          items={ev.bearishEtfs}
                          onJumpTarget={handleJumpTarget}
                          onCloseModal={onClose}
                        />
                      )}
                    </div>
                  ) : ev.neutralEtfs.length > 0 ? (
                    <div className="nr-occ-neutral-etfs">
                      <span className="nr-occ-neutral-label">关联观察 ETF：</span>
                      {ev.neutralEtfs.map((imp) => (
                        <span key={imp.code} className="nr-impact-pill is-sm is-NEUTRAL" title={imp.reason}>
                          <button
                            type="button"
                            className="nr-impact-btn"
                            onClick={() => handleJumpTarget(imp.code)}
                          >
                            <span>{imp.name}</span>
                            <em className="tabular-nums">{imp.code}</em>
                          </button>
                          <Link
                            to={`/code-lookup?code=${imp.code}`}
                            className="nr-impact-jump"
                            onClick={onClose}
                            title={`查看 ${imp.name}（${imp.code}）估值与体检`}
                          >
                            ↗
                          </Link>
                        </span>
                      ))}
                    </div>
                  ) : null}
                </article>
              )
            })
          ) : (
            <div className="nr-empty-zone">
              <strong>当前筛选条件下暂无已发生重大事件</strong>
              <span>可以切换时间范围（如「近 30 天」）、放宽方向筛选，或点击右上角「立即监督核查」同步最新落地结果。</span>
            </div>
          )}
        </div>

        {data?.disclaimer && <div className="nr-occ-disclaimer">{data.disclaimer}</div>}
      </div>
    </div>
  )
}

function EtfDirectionGroup({
  direction,
  items,
  onJumpTarget,
  onCloseModal,
}: {
  direction: 'BULLISH' | 'BEARISH'
  items: ImpactTarget[]
  onJumpTarget: (code: string) => void
  onCloseModal: () => void
}) {
  const isBull = direction === 'BULLISH'
  return (
    <div className={`nr-occ-etf-col ${isBull ? 'is-bullish' : 'is-bearish'}`}>
      <div className="nr-occ-etf-col-head">
        <span>{isBull ? '▲ 利好 ETF' : '▼ 利空 ETF'}</span>
        <em className="tabular-nums">{items.length} 只</em>
      </div>
      <div className="nr-occ-etf-items">
        {items.map((imp) => (
          <div key={imp.code} className="nr-occ-etf-row">
            <div className="nr-occ-etf-row-head">
              <span className={`nr-impact-pill is-sm is-${direction}`}>
                <button
                  type="button"
                  className="nr-impact-btn"
                  onClick={() => onJumpTarget(imp.code)}
                  title={`点击在实时资讯中只看 ${imp.name}（${imp.code}）`}
                >
                  <b>{isBull ? '利好' : '利空'}</b>
                  <span>{imp.name}</span>
                </button>
                <Link
                  to={`/code-lookup?code=${imp.code}`}
                  className="nr-impact-jump"
                  onClick={onCloseModal}
                  title={`查看 ${imp.name}（${imp.code}）估值与体检`}
                >
                  ↗
                </Link>
              </span>
              <span className="nr-code-mono tabular-nums">{imp.code}</span>
              <span className="nr-sector-tag">{imp.sector}</span>
            </div>
            {imp.reason && <p className="nr-occ-etf-reason">{imp.reason}</p>}
          </div>
        ))}
      </div>
    </div>
  )
}
