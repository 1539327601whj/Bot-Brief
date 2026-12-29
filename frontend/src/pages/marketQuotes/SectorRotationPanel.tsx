import { useCallback, useEffect, useMemo, useRef, useState } from 'react'
import HistoryDatePicker from '../../components/HistoryDatePicker'
import type { FocusTogglePayload } from '../../components/MarketKlineTerminal'
import {
  fetchMarketQuotesSectorRotation,
  fetchMarketQuotesSectorSnapshot,
  type SectorRotationRow,
  type SectorRotationView,
  type SectorSnapshotView,
} from '../../api/marketQuotes'
import {
  compareNullableNumber,
  formatSectorPct,
  formatShortDateLabel,
  heatCellTier,
  type RotationSortKey,
} from '../../utils/sectorRotationHelpers'
import SectorBreakdownTable from './SectorBreakdownTable'
import './MarketQuotesSector.css'

const WINDOW_OPTIONS = [5, 10, 20, 60] as const

interface Props {
  holdingCodes: Set<string>
  focusedCodes: Set<string>
  focusPendingCode: string | null
  refreshSignal: number
  autoPollSignal?: number
  onToggleFocus?: (payload: FocusTogglePayload) => void
  onOpenKline: (code: string, name: string, sectorName: string) => void
}

function pctSignClass(v: number | null | undefined): string {
  if (v === null || v === undefined || !Number.isFinite(v)) return ''
  const r = Math.round(v * 100) / 100
  if (r === 0) return 'is-flat'
  return r > 0 ? 'is-up' : 'is-down'
}

export default function SectorRotationPanel({
  holdingCodes,
  focusedCodes,
  focusPendingCode,
  refreshSignal,
  autoPollSignal = 0,
  onToggleFocus,
  onOpenKline,
}: Props) {
  const [windowDays, setWindowDays] = useState<number>(20)
  const [endDate, setEndDate] = useState<string>('') // '' 表示最新/今日
  const [rotation, setRotation] = useState<SectorRotationView | null>(null)
  const [rotLoading, setRotLoading] = useState<boolean>(true)
  const [rotError, setRotError] = useState<string>('')

  const [replayDate, setReplayDate] = useState<string>('')
  const [replaySnapshot, setReplaySnapshot] = useState<SectorSnapshotView | null>(null)
  const [replayLoading, setReplayLoading] = useState<boolean>(false)
  const [replayError, setReplayError] = useState<string>('')
  const [clickedSectorKey, setClickedSectorKey] = useState<string | null>(null)

  const [growthOnly, setGrowthOnly] = useState<boolean>(false)
  const [holdingsOnly, setHoldingsOnly] = useState<boolean>(false)
  const [sortKey, setSortKey] = useState<RotationSortKey>('cumulative')
  const [sortDir, setSortDir] = useState<'asc' | 'desc'>('desc')

  const rotSeqRef = useRef(0)
  const replaySeqRef = useRef(0)
  const replayCardRef = useRef<HTMLDivElement | null>(null)

  const loadRotation = useCallback(async (days: number, end: string) => {
    const seq = ++rotSeqRef.current
    setRotLoading(true)
    setRotError('')
    try {
      const data = await fetchMarketQuotesSectorRotation(days, end || undefined)
      if (seq !== rotSeqRef.current) return
      setRotation(data)
      // 同步联动下方复盘表为窗口截至日，零额外请求
      if (data.selectedDaySnapshot) {
        replaySeqRef.current += 1
        setReplaySnapshot(data.selectedDaySnapshot)
        setReplayDate(data.selectedDaySnapshot.tradeDate)
        setReplayError('')
        setReplayLoading(false)
      }
    } catch (err) {
      if (seq !== rotSeqRef.current) return
      setRotError(err instanceof Error ? err.message : '加载板块轮动矩阵失败')
    } finally {
      if (seq === rotSeqRef.current) {
        setRotLoading(false)
      }
    }
  }, [])

  useEffect(() => {
    void loadRotation(windowDays, endDate)
  }, [windowDays, endDate, refreshSignal, loadRotation])

  // 盘中自动静默刷新仅在窗口停在最新日且未选中旧复盘日时触发，避免打断历史复盘
  useEffect(() => {
    if (autoPollSignal === 0) return
    if (!endDate && (!replayDate || replayDate === rotation?.endDate)) {
      void loadRotation(windowDays, '')
    }
    // eslint-disable-next-line react-hooks/exhaustive-deps
  }, [autoPollSignal])

  const loadReplayDate = useCallback(
    async (iso: string) => {
      const seq = ++replaySeqRef.current
      const normalized = iso.trim()
      // 若点击的正是当前轮动响应已内置的末日快照，直接秒切
      if (
        (!normalized || normalized === rotation?.selectedDaySnapshot?.tradeDate) &&
        rotation?.selectedDaySnapshot
      ) {
        setReplayDate(rotation.selectedDaySnapshot.tradeDate)
        setReplaySnapshot(rotation.selectedDaySnapshot)
        setReplayError('')
        setReplayLoading(false)
        return
      }
      setReplayDate(normalized)
      setReplayLoading(true)
      setReplayError('')
      try {
        const snap = await fetchMarketQuotesSectorSnapshot(normalized || undefined)
        if (seq !== replaySeqRef.current) return
        setReplaySnapshot(snap)
        setReplayDate(snap.tradeDate)
      } catch (err) {
        if (seq !== replaySeqRef.current) return
        setReplayError(err instanceof Error ? err.message : '加载指定日期盘面复盘失败')
      } finally {
        if (seq === replaySeqRef.current) {
          setReplayLoading(false)
        }
      }
    },
    [rotation?.selectedDaySnapshot],
  )

  const handleSelectCell = (dateIso: string, sectorKey?: string) => {
    if (sectorKey) {
      setClickedSectorKey(sectorKey)
    }
    void loadReplayDate(dateIso)
  }

  const holdingCountBySector = useMemo(() => {
    const map = new Map<string, number>()
    const sourceSnap = replaySnapshot ?? rotation?.selectedDaySnapshot
    for (const sec of sourceSnap?.sectors ?? []) {
      let cnt = 0
      for (const item of sec.items) {
        if (holdingCodes.has(item.code.toUpperCase())) cnt++
      }
      if (cnt > 0) map.set(sec.sectorKey, cnt)
    }
    return map
  }, [replaySnapshot, rotation?.selectedDaySnapshot, holdingCodes])

  const visibleRows = useMemo<SectorRotationRow[]>(() => {
    const raw = rotation?.rows ?? []
    const filtered = raw.filter(r => {
      if (growthOnly && !r.growthMainline) return false
      if (holdingsOnly && (holdingCountBySector.get(r.sectorKey) ?? 0) === 0) return false
      return true
    })
    const copy = [...filtered]
    copy.sort((a, b) => {
      if (sortKey === 'latest') {
        const cmp = compareNullableNumber(a.latestPct, b.latestPct, sortDir)
        if (cmp !== 0) return cmp
      } else if (sortKey === 'winDays') {
        const cmp = compareNullableNumber(a.winDays, b.winDays, sortDir)
        if (cmp !== 0) return cmp
      } else {
        const cmp = compareNullableNumber(a.cumulativePct, b.cumulativePct, sortDir)
        if (cmp !== 0) return cmp
      }
      return compareNullableNumber(a.cumulativePct, b.cumulativePct, 'desc')
    })
    return copy
  }, [rotation?.rows, growthOnly, holdingsOnly, holdingCountBySector, sortKey, sortDir])

  const handleSortCol = (key: RotationSortKey) => {
    if (sortKey === key) {
      setSortDir(d => (d === 'desc' ? 'asc' : 'desc'))
    } else {
      setSortKey(key)
      setSortDir('desc')
    }
  }

  const sortArrow = (key: RotationSortKey) => {
    if (sortKey !== key) return '↕'
    return sortDir === 'desc' ? '↓' : '↑'
  }

  const activeDate = replayDate || rotation?.endDate || ''
  const dateColumns = rotation?.dates ?? []

  return (
    <div className="mqr-stack">
      {/* 上半区：板块 × 交易日轮动热力矩阵 */}
      <section className="mqs-card" aria-label="ETF 板块轮动热力图">
        <div className="mqs-toolbar">
          <div className="mqs-toolbar-left">
            <h3 className="mqs-title">
              近 {rotation?.actualDays ?? windowDays} 交易日板块轮动
            </h3>
            {rotation?.earliestDate && rotation?.latestDate && (
              <span className="mqs-meta-text tabular-nums">
                库范围 {rotation.earliestDate} ~ {rotation.latestDate}
              </span>
            )}
            {rotation?.intradayIncluded && (
              <span className="mqs-status-pill is-live">末列含盘中临时</span>
            )}
          </div>

          <div className="mqs-toolbar-right">
            <div className="mqr-legend" aria-hidden="true">
              <span>跌</span>
              <i className="mqr-leg-dot is-down-4" />
              <i className="mqr-leg-dot is-down-2" />
              <i className="mqr-leg-dot is-flat" />
              <i className="mqr-leg-dot is-up-2" />
              <i className="mqr-leg-dot is-up-4" />
              <span>涨 · 点击任一单元格复盘当日明细</span>
            </div>
          </div>
        </div>

        <div className="mqs-subbar">
          <div className="mqr-window-bar">
            <div className="mqs-seg" role="group" aria-label="轮动窗口天数">
              {WINDOW_OPTIONS.map(d => (
                <button
                  key={d}
                  type="button"
                  className={`mqs-seg-btn ${windowDays === d ? 'is-active' : ''}`}
                  onClick={() => setWindowDays(d)}
                >
                  近{d}日
                </button>
              ))}
            </div>

            <HistoryDatePicker
              value={endDate}
              onChange={iso => setEndDate(iso)}
              availableDates={rotation?.availableDates ?? []}
              label="截至日期"
              emptyLabel={rotation?.endDate ? `${rotation.endDate}（最新）` : '最新交易日'}
              liveOptionLabel="回到最新"
              liveToday={true}
              liveTodaySummary="将轮动窗口重置到最新交易日"
              showStepButtons={true}
              size="sm"
              align="left"
              ariaLabel="板块轮动截至日期选择器"
            />
          </div>

          <div className="mqs-subbar-controls">
            <button
              type="button"
              className={`mqs-chip-btn ${growthOnly ? 'is-active' : ''}`}
              onClick={() => setGrowthOnly(v => !v)}
            >
              仅成长主线
            </button>
            {holdingCodes.size > 0 && (
              <button
                type="button"
                className={`mqs-chip-btn ${holdingsOnly ? 'is-active' : ''}`}
                onClick={() => setHoldingsOnly(v => !v)}
              >
                仅持仓板块
              </button>
            )}
          </div>
        </div>

        {rotError && <div className="mqs-error">{rotError}</div>}

        {rotLoading && !rotation ? (
          <div className="mqs-loading">正在计算 11 个同质板块的多日轮动矩阵...</div>
        ) : visibleRows.length === 0 ? (
          <div className="mqs-empty">当前筛选条件下暂无板块轮动数据</div>
        ) : (
          <div className={`mqr-matrix-wrap ${rotLoading ? 'is-refreshing' : ''}`}>
            <table className={`mqr-matrix ${dateColumns.length > 25 ? 'is-dense' : ''}`}>
              <thead>
                <tr>
                  <th className="mqr-col-sector">板块（赛道）</th>
                  {dateColumns.map((d, idx) => {
                    const isSelectedCol = d === activeDate
                    const isLiveCol = Boolean(rotation?.intradayIncluded && idx === dateColumns.length - 1)
                    return (
                      <th
                        key={d}
                        className={`mqr-col-date ${isSelectedCol ? 'is-selected-col' : ''}`}
                      >
                        <button
                          type="button"
                          className="mqr-date-btn tabular-nums"
                          title={`点击查看 ${d} 当日全板块盘面复盘${isLiveCol ? '（盘中临时）' : ''}`}
                          onClick={() => handleSelectCell(d)}
                        >
                          <span>{formatShortDateLabel(d)}</span>
                          {isLiveCol && <i className="mqr-live-dot" title="盘中实时" />}
                        </button>
                      </th>
                    )
                  })}
                  <th className="mqr-col-summary">
                    <button
                      type="button"
                      className="mqs-th-btn is-right"
                      onClick={() => handleSortCol('cumulative')}
                    >
                      <span>区间累计</span>
                      <span className="mqs-sort-arrow">{sortArrow('cumulative')}</span>
                    </button>
                  </th>
                  <th className="mqr-col-summary">
                    <button
                      type="button"
                      className="mqs-th-btn is-right"
                      onClick={() => handleSortCol('winDays')}
                    >
                      <span>胜/负日</span>
                      <span className="mqs-sort-arrow">{sortArrow('winDays')}</span>
                    </button>
                  </th>
                  <th className="mqr-col-summary">
                    <button
                      type="button"
                      className="mqs-th-btn is-right"
                      onClick={() => handleSortCol('latest')}
                    >
                      <span>末日涨跌</span>
                      <span className="mqs-sort-arrow">{sortArrow('latest')}</span>
                    </button>
                  </th>
                </tr>
              </thead>
              <tbody>
                {visibleRows.map(row => {
                  const holdCnt = holdingCountBySector.get(row.sectorKey) ?? 0
                  return (
                    <tr key={row.sectorKey}>
                      <td className="mqr-col-sector">
                        <div className="mqr-sector-label">
                          <strong>{row.sectorName}</strong>
                          <span className="mqr-sector-cnt tabular-nums">({row.catalogTrackCount})</span>
                          {holdCnt > 0 && (
                            <span className="mqs-hold-badge is-tiny tabular-nums">持{holdCnt}</span>
                          )}
                        </div>
                      </td>

                      {row.cells.map(cell => {
                        const tier = heatCellTier(cell.avgPctChange)
                        const isSelectedCol = cell.tradeDate === activeDate
                        const isClickedExact =
                          isSelectedCol && clickedSectorKey === row.sectorKey
                        return (
                          <td
                            key={cell.tradeDate}
                            className={`mqr-cell-td ${isSelectedCol ? 'is-selected-col' : ''}`}
                          >
                            <button
                              type="button"
                              className={`mqr-heat-cell ${tier} ${isClickedExact ? 'is-focused-cell' : ''}`}
                              title={`${row.sectorName} · ${cell.tradeDate}${cell.intradayLive ? '（盘中临时）' : ''} · 均涨跌 ${formatSectorPct(cell.avgPctChange)} · ${cell.upCount}涨/${cell.flatCount}平/${cell.downCount}跌`}
                              onClick={() => handleSelectCell(cell.tradeDate, row.sectorKey)}
                            >
                              <span className="tabular-nums">
                                {cell.avgPctChange === null ? '—' : formatSectorPct(cell.avgPctChange)}
                              </span>
                            </button>
                          </td>
                        )
                      })}

                      <td
                        className={`mqr-col-summary mqs-bold tabular-nums ${pctSignClass(row.cumulativePct)}`}
                      >
                        {formatSectorPct(row.cumulativePct)}
                      </td>

                      <td className="mqr-col-summary mqr-winloss tabular-nums">
                        <span className="is-up">{row.winDays}胜</span>
                        <span className="mqs-breadth-sep">/</span>
                        <span className="is-down">{row.lossDays}负</span>
                      </td>

                      <td
                        className={`mqr-col-summary mqs-bold tabular-nums ${pctSignClass(row.latestPct)}`}
                      >
                        {formatSectorPct(row.latestPct)}
                      </td>
                    </tr>
                  )
                })}
              </tbody>
            </table>
          </div>
        )}
      </section>

      {/* 下半区：点击热力图任意日期联动的「当日盘面复盘」可展开板块表 */}
      <div ref={replayCardRef}>
        <SectorBreakdownTable
          snapshot={replaySnapshot}
          loading={replayLoading || (rotLoading && !replaySnapshot)}
          error={replayError}
          mode="embedded"
          selectedDate={activeDate === rotation?.latestDate && !endDate ? '' : activeDate}
          onChangeDate={iso => {
            if (!iso) {
              if (endDate) {
                setEndDate('')
              } else {
                void loadReplayDate('')
              }
            } else {
              void loadReplayDate(iso)
            }
          }}
          holdingCodes={holdingCodes}
          focusedCodes={focusedCodes}
          focusPendingCode={focusPendingCode}
          onToggleFocus={onToggleFocus}
          onOpenKline={onOpenKline}
          externalExpandedSector={clickedSectorKey}
          growthOnly={growthOnly}
          onToggleGrowthOnly={() => setGrowthOnly(v => !v)}
          holdingsOnly={holdingsOnly}
          onToggleHoldingsOnly={() => setHoldingsOnly(v => !v)}
        />
      </div>
    </div>
  )
}
