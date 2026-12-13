import { useCallback, useEffect, useMemo, useRef, useState } from 'react'
import { Link } from 'react-router-dom'
import {
  fetchOccurredMacroCalendar,
  triggerMacroCalendarMonitor,
  type CatalogResponse,
  type ImpactTarget,
  type OccurredCalendarEvent,
  type OccurredCalendarResponse,
} from '../../api/newsRadar'
import { safeHttpUrl } from '../../utils/safeUrl'

interface OccurredCalendarModalProps {
  open: boolean
  catalog: CatalogResponse | null
  onClose: () => void
  onFocusTarget: (code: string) => void
  onSupervisionUpdated?: () => void
}

interface EtfChipOption {
  code: string
  name: string
  totalCount: number
  bullishCount: number
  bearishCount: number
  inUserPortfolio: boolean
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

function sortSelectedFirst(items: ImpactTarget[], selectedCodes: string[]): ImpactTarget[] {
  if (selectedCodes.length === 0 || items.length <= 1) return items
  const set = new Set(selectedCodes)
  return [...items].sort((a, b) => {
    const ah = set.has(a.code) ? 0 : 1
    const bh = set.has(b.code) ? 0 : 1
    return ah - bh
  })
}

export default function OccurredCalendarModal({
  open,
  catalog,
  onClose,
  onFocusTarget,
  onSupervisionUpdated,
}: OccurredCalendarModalProps) {
  const [days, setDays] = useState<number>(14)
  const [exactDate, setExactDate] = useState<string>('')
  const [selectedTargets, setSelectedTargets] = useState<string[]>([])
  const [polarity, setPolarity] = useState<string>('ALL')
  const [onlyHoldings, setOnlyHoldings] = useState<boolean>(false)
  const [keywordInput, setKeywordInput] = useState<string>('')
  const [appliedKeyword, setAppliedKeyword] = useState<string>('')
  const [etfSearch, setEtfSearch] = useState<string>('')
  const [showAllEtfs, setShowAllEtfs] = useState<boolean>(false)

  const [data, setData] = useState<OccurredCalendarResponse | null>(null)
  const [loading, setLoading] = useState<boolean>(false)
  const [monitoring, setMonitoring] = useState<boolean>(false)
  const [notice, setNotice] = useState<string>('')
  const [errorMsg, setErrorMsg] = useState<string>('')
  const [expandedNewsKeys, setExpandedNewsKeys] = useState<Record<string, boolean>>({})

  const reqIdRef = useRef(0)

  const loadOccurred = useCallback(
    async (opts?: { silent?: boolean }) => {
      const reqId = ++reqIdRef.current
      if (!opts?.silent) setLoading(true)
      setErrorMsg('')
      try {
        const res = await fetchOccurredMacroCalendar({
          days,
          date: exactDate || undefined,
          targets: selectedTargets,
          polarity,
          onlyHoldings,
          keyword: appliedKeyword || undefined,
        })
        if (reqId !== reqIdRef.current) return
        setData(res)
      } catch (err) {
        if (reqId !== reqIdRef.current) return
        setErrorMsg(err instanceof Error ? err.message : '加载已发生重大事件失败')
      } finally {
        if (reqId === reqIdRef.current) {
          setLoading(false)
        }
      }
    },
    [days, exactDate, selectedTargets, polarity, onlyHoldings, appliedKeyword],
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

  // 合并后端命中的 ETF 统计 + 标准 ETF 目录（便于通过名称/代码检索任意 ETF）
  const etfNameByCode = useMemo(() => {
    const map = new Map<string, string>()
    for (const t of catalog?.targets ?? []) map.set(t.code, t.name)
    for (const h of catalog?.userHoldings ?? []) {
      map.set(h.code, h.name)
      if (h.canonicalCode && !map.has(h.canonicalCode)) map.set(h.canonicalCode, h.name)
    }
    for (const opt of data?.etfOptions ?? []) map.set(opt.code, opt.name)
    return map
  }, [catalog, data])

  const allEtfOptions = useMemo<EtfChipOption[]>(() => {
    const byCode = new Map<string, EtfChipOption>()
    for (const opt of data?.etfOptions ?? []) {
      byCode.set(opt.code, {
        code: opt.code,
        name: opt.name,
        totalCount: opt.totalCount,
        bullishCount: opt.bullishCount,
        bearishCount: opt.bearishCount,
        inUserPortfolio: opt.inUserPortfolio,
      })
    }
    // 补全已选中但当前筛选条件下命中数为 0 的 ETF，防止胶囊消失无法取消
    for (const code of selectedTargets) {
      if (!byCode.has(code)) {
        byCode.set(code, {
          code,
          name: etfNameByCode.get(code) || code,
          totalCount: 0,
          bullishCount: 0,
          bearishCount: 0,
          inUserPortfolio: false,
        })
      }
    }
    // 搜索 ETF 或展开全部时补全标准 ETF 字典
    const q = etfSearch.trim().toLowerCase()
    if (q || showAllEtfs) {
      for (const t of catalog?.targets ?? []) {
        if (!byCode.has(t.code)) {
          byCode.set(t.code, {
            code: t.code,
            name: t.name,
            totalCount: 0,
            bullishCount: 0,
            bearishCount: 0,
            inUserPortfolio: t.inUserPortfolio,
          })
        }
      }
    }
    let list = Array.from(byCode.values())
    if (q) {
      list = list.filter(
        (item) => item.code.includes(q) || item.name.toLowerCase().includes(q),
      )
    }
    const selSet = new Set(selectedTargets)
    list.sort((a, b) => {
      const aSel = selSet.has(a.code) ? 0 : 1
      const bSel = selSet.has(b.code) ? 0 : 1
      if (aSel !== bSel) return aSel - bSel
      if (a.inUserPortfolio !== b.inUserPortfolio) return a.inUserPortfolio ? -1 : 1
      if (a.totalCount !== b.totalCount) return b.totalCount - a.totalCount
      return a.code.localeCompare(b.code)
    })
    return list
  }, [data, catalog, selectedTargets, etfSearch, showAllEtfs, etfNameByCode])

  const visibleEtfOptions = useMemo(() => {
    if (etfSearch.trim() || showAllEtfs) return allEtfOptions
    return allEtfOptions.slice(0, 10)
  }, [allEtfOptions, etfSearch, showAllEtfs])

  const hasActiveFilters =
    Boolean(exactDate) ||
    selectedTargets.length > 0 ||
    polarity !== 'ALL' ||
    onlyHoldings ||
    Boolean(appliedKeyword)

  function toggleTarget(code: string) {
    setSelectedTargets((prev) =>
      prev.includes(code) ? prev.filter((c) => c !== code) : [...prev, code],
    )
  }

  function clearAllFilters() {
    setExactDate('')
    setDays(14)
    setSelectedTargets([])
    setPolarity('ALL')
    setOnlyHoldings(false)
    setKeywordInput('')
    setAppliedKeyword('')
    setEtfSearch('')
  }

  function handleKeywordSubmit(e: React.FormEvent) {
    e.preventDefault()
    setAppliedKeyword(keywordInput.trim())
  }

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

  const etfSelectedMode = selectedTargets.length > 0
  const bullTabLabel = etfSelectedMode ? '▲ 利好该ETF' : '▲ 利好股市'
  const bearTabLabel = etfSelectedMode ? '▼ 利空该ETF' : '▼ 利空股市'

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
              自动监督事前预警日程到期后的公布结果与权威落地报道，支持按某一天、具体 ETF、多空方向与关键词精准回查。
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

        {/* 多维精准筛选条：指定某天 + 快捷日期 + 多空方向 + 关键词 + ETF 精准筛选 */}
        <div className="nr-occ-toolbar">
          {/* 第 1 行：时间范围 / 指定某天 / 快捷日期 */}
          <div className="nr-occ-filter-line">
            <span className="nr-filter-label">时间筛选</span>
            <div className="nr-seg-group">
              {DAY_OPTIONS.map((opt) => (
                <button
                  key={opt.days}
                  type="button"
                  className={`nr-chip ${!exactDate && days === opt.days ? 'active' : ''}`}
                  onClick={() => {
                    setExactDate('')
                    setDays(opt.days)
                  }}
                >
                  {opt.label}
                </button>
              ))}
            </div>
            <div className="nr-date-picker-wrap">
              <span className="nr-sub-label">或指定某天：</span>
              <input
                type="date"
                className="nr-date-input"
                value={exactDate}
                onChange={(e) => setExactDate(e.target.value)}
                aria-label="指定某一天已发生事件"
              />
              {exactDate && (
                <button
                  type="button"
                  className="nr-chip-clear"
                  onClick={() => setExactDate('')}
                  title="清除指定日期"
                >
                  ×
                </button>
              )}
            </div>
            {data && data.availableDates && data.availableDates.length > 0 && (
              <div className="nr-quick-dates">
                {data.availableDates.slice(0, 7).map((d) => (
                  <button
                    key={d}
                    type="button"
                    className={`nr-mini-date tabular-nums ${exactDate === d ? 'active' : ''}`}
                    onClick={() => setExactDate(exactDate === d ? '' : d)}
                    title={`点击只看 ${d} 发生的重大事件`}
                  >
                    {d.slice(5)}
                  </button>
                ))}
              </div>
            )}
          </div>

          {/* 第 2 行：方向筛选 + 事件关键词搜索 */}
          <div className="nr-occ-filter-line nr-occ-filter-split">
            <div className="nr-occ-inline-group">
              <span className="nr-filter-label">多空方向</span>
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
                  title={etfSelectedMode ? '筛选对当前所选 ETF 构成利好的事件' : '筛选对股市整体构成利好的事件'}
                >
                  {bullTabLabel} <em className="tabular-nums">{data?.bullishCount ?? 0}</em>
                </button>
                <button
                  type="button"
                  className={`nr-chip nr-chip-pol-BEARISH ${polarity === 'BEARISH' ? 'active' : ''}`}
                  onClick={() => setPolarity('BEARISH')}
                  title={etfSelectedMode ? '筛选对当前所选 ETF 构成利空的事件' : '筛选对股市整体构成利空的事件'}
                >
                  {bearTabLabel} <em className="tabular-nums">{data?.bearishCount ?? 0}</em>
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

            <form className="nr-occ-kw-form" onSubmit={handleKeywordSubmit}>
              <input
                type="text"
                className="nr-search-input"
                placeholder="搜事件关键词（如 美联储 / CPI / 博通）…"
                value={keywordInput}
                onChange={(e) => {
                  setKeywordInput(e.target.value)
                  if (!e.target.value.trim()) setAppliedKeyword('')
                }}
              />
              <button type="submit" className="nr-btn nr-btn-xs">
                搜索
              </button>
            </form>
          </div>

          {/* 第 3 行：按 ETF 精准筛选（支持多选、名称/代码检索、仅看持仓） */}
          <div className="nr-occ-etf-filter-box">
            <div className="nr-occ-etf-filter-head">
              <div className="nr-occ-inline-group">
                <span className="nr-filter-label">按 ETF 筛选</span>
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
                      {data.pendingCount > 0 && <span>· 追踪中 {data.pendingCount} 项</span>}
                      {data.lastMonitoredAt && <span>· 最近核查 {data.lastMonitoredAt}</span>}
                    </>
                  )}
                </div>
              </div>
              <input
                type="text"
                className="nr-occ-etf-search"
                placeholder="搜 ETF 名称或代码（如 黄金 / 518880）"
                value={etfSearch}
                onChange={(e) => setEtfSearch(e.target.value)}
              />
            </div>

            <div className="nr-occ-etf-chips">
              {visibleEtfOptions.map((opt) => {
                const active = selectedTargets.includes(opt.code)
                return (
                  <button
                    key={opt.code}
                    type="button"
                    className={`nr-etf-chip ${opt.inUserPortfolio ? 'is-holding' : ''} ${active ? 'active' : ''}`}
                    onClick={() => toggleTarget(opt.code)}
                    title={`点击切换筛选：只看与「${opt.name}（${opt.code}）」相关的已发生重大事件`}
                  >
                    <span>{opt.name}</span>
                    <em className="tabular-nums">{opt.code}</em>
                    {opt.totalCount > 0 && (
                      <b className="nr-occ-etf-cnt tabular-nums">{opt.totalCount}</b>
                    )}
                    {opt.inUserPortfolio && <b className="nr-etf-hold-dot" title="已持有" />}
                  </button>
                )
              })}
              {!etfSearch.trim() && (allEtfOptions.length > 10 || (catalog?.targets.length ?? 0) > allEtfOptions.length) && (
                <button
                  type="button"
                  className="nr-link-btn nr-occ-etf-more"
                  onClick={() => setShowAllEtfs((v) => !v)}
                >
                  {showAllEtfs ? '收起 ETF 列表' : '展开全部 ETF'}
                </button>
              )}
              {visibleEtfOptions.length === 0 && (
                <span className="nr-empty-inline">未匹配到对应 ETF，可清空 ETF 搜索框重新选择。</span>
              )}
            </div>
          </div>

          {/* 已激活筛选状态条 */}
          {hasActiveFilters && (
            <div className="nr-active-bar nr-occ-active-bar">
              <div className="nr-active-tags">
                <span className="nr-active-title">当前筛选：</span>
                {exactDate && (
                  <button
                    type="button"
                    className="nr-active-pill is-removable"
                    onClick={() => setExactDate('')}
                    title="点击取消日期筛选"
                  >
                    <span>日期 {exactDate}</span>
                    <span>×</span>
                  </button>
                )}
                {onlyHoldings && (
                  <button
                    type="button"
                    className="nr-active-pill is-removable"
                    onClick={() => setOnlyHoldings(false)}
                  >
                    <span>仅看命中我持仓</span>
                    <span>×</span>
                  </button>
                )}
                {selectedTargets.map((code) => (
                  <button
                    key={code}
                    type="button"
                    className="nr-active-pill is-removable"
                    onClick={() => toggleTarget(code)}
                    title="点击取消该 ETF 筛选"
                  >
                    <span>{etfNameByCode.get(code) || code}</span>
                    <em className="tabular-nums">{code}</em>
                    <span>×</span>
                  </button>
                ))}
                {polarity !== 'ALL' && (
                  <button
                    type="button"
                    className="nr-active-pill is-removable"
                    onClick={() => setPolarity('ALL')}
                  >
                    <span>
                      方向：
                      {polarity === 'BULLISH'
                        ? bullTabLabel
                        : polarity === 'BEARISH'
                          ? bearTabLabel
                          : polarity === 'MIXED'
                            ? '多空交织'
                            : polarity === 'PENDING'
                              ? '追踪中'
                              : '中性'}
                    </span>
                    <span>×</span>
                  </button>
                )}
                {appliedKeyword && (
                  <button
                    type="button"
                    className="nr-active-pill is-removable"
                    onClick={() => {
                      setKeywordInput('')
                      setAppliedKeyword('')
                    }}
                  >
                    <span>关键词「{appliedKeyword}」</span>
                    <span>×</span>
                  </button>
                )}
                {data && (
                  <span className="nr-active-hint tabular-nums">
                    命中 {data.events.length} 项重大事件
                  </span>
                )}
              </div>
              <button type="button" className="nr-clear-all-btn" onClick={clearAllFilters}>
                清空筛选
              </button>
            </div>
          )}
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
              const orderedBull = sortSelectedFirst(ev.bullishEtfs, selectedTargets)
              const orderedBear = sortSelectedFirst(ev.bearishEtfs, selectedTargets)
              const orderedNeu = sortSelectedFirst(ev.neutralEtfs, selectedTargets)
              const hasDirectedEtfs = orderedBull.length > 0 || orderedBear.length > 0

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
                    <button
                      type="button"
                      className="nr-occ-time-btn tabular-nums"
                      onClick={() => setExactDate(exactDate === ev.eventDate ? '' : ev.eventDate)}
                      title={`点击筛选 ${ev.eventDate} 当天的全部已发生重大事件`}
                    >
                      {ev.eventTime.slice(5)} · {ev.elapsedLabel}
                    </button>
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
                        orderedBull.length > 0 && orderedBear.length > 0 ? 'is-dual' : 'is-single'
                      }`}
                    >
                      {orderedBull.length > 0 && (
                        <EtfDirectionGroup
                          direction="BULLISH"
                          items={orderedBull}
                          selectedTargets={selectedTargets}
                          onFilterTarget={toggleTarget}
                          onJumpTarget={handleJumpTarget}
                          onCloseModal={onClose}
                        />
                      )}
                      {orderedBear.length > 0 && (
                        <EtfDirectionGroup
                          direction="BEARISH"
                          items={orderedBear}
                          selectedTargets={selectedTargets}
                          onFilterTarget={toggleTarget}
                          onJumpTarget={handleJumpTarget}
                          onCloseModal={onClose}
                        />
                      )}
                    </div>
                  ) : orderedNeu.length > 0 ? (
                    <div className="nr-occ-neutral-etfs">
                      <span className="nr-occ-neutral-label">关联观察 ETF：</span>
                      {orderedNeu.map((imp) => {
                        const isPinned = selectedTargets.includes(imp.code)
                        return (
                          <span
                            key={imp.code}
                            className={`nr-impact-pill is-sm is-NEUTRAL ${isPinned ? 'is-pinned' : ''}`}
                            title={imp.reason}
                          >
                            <button
                              type="button"
                              className="nr-impact-btn"
                              onClick={() => toggleTarget(imp.code)}
                              title={`点击筛选与 ${imp.name}（${imp.code}）相关的已发生事件`}
                            >
                              <span>{imp.name}</span>
                              <em className="tabular-nums">{imp.code}</em>
                            </button>
                            <button
                              type="button"
                              className="nr-impact-jump nr-impact-jump-btn"
                              onClick={() => handleJumpTarget(imp.code)}
                              title={`在实时资讯页聚焦 ${imp.name} 相关新闻`}
                            >
                              资讯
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
                        )
                      })}
                    </div>
                  ) : null}
                </article>
              )
            })
          ) : (
            <div className="nr-empty-zone">
              <strong>当前筛选条件下暂无已发生重大事件</strong>
              <span>
                {hasActiveFilters
                  ? '可点击上方「清空筛选」、切换其他日期或放宽 ETF/方向条件查看。'
                  : '可以切换时间范围（如「近 30 天」）或点击右上角「立即监督核查」同步最新落地结果。'}
              </span>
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
  selectedTargets,
  onFilterTarget,
  onJumpTarget,
  onCloseModal,
}: {
  direction: 'BULLISH' | 'BEARISH'
  items: ImpactTarget[]
  selectedTargets: string[]
  onFilterTarget: (code: string) => void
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
        {items.map((imp) => {
          const isPinned = selectedTargets.includes(imp.code)
          return (
            <div key={imp.code} className={`nr-occ-etf-row ${isPinned ? 'is-pinned' : ''}`}>
              <div className="nr-occ-etf-row-head">
                <span className={`nr-impact-pill is-sm is-${direction} ${isPinned ? 'is-pinned' : ''}`}>
                  <button
                    type="button"
                    className="nr-impact-btn"
                    onClick={() => onFilterTarget(imp.code)}
                    title={`点击在本弹窗中筛选与 ${imp.name}（${imp.code}）相关的已发生重大事件`}
                  >
                    <b>{isBull ? '利好' : '利空'}</b>
                    <span>{imp.name}</span>
                  </button>
                  <button
                    type="button"
                    className="nr-impact-jump nr-impact-jump-btn"
                    onClick={() => onJumpTarget(imp.code)}
                    title={`在主页面聚焦 ${imp.name}（${imp.code}）相关实时资讯`}
                  >
                    资讯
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
          )
        })}
      </div>
    </div>
  )
}
