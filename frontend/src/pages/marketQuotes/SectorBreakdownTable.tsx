import { Fragment, useEffect, useMemo, useState } from 'react'
import HistoryDatePicker from '../../components/HistoryDatePicker'
import type { FocusTogglePayload } from '../../components/MarketKlineTerminal'
import type { SectorEtfItem, SectorRow, SectorSnapshotView } from '../../api/marketQuotes'
import { formatPrice } from '../../utils/globalKlineTransform'
import {
  breadthUpRatio,
  compareNullableNumber,
  computeBreadthWidths,
  formatSectorPct,
  formatYiMetric,
  type SectorChildSortKey,
  type SectorTableSortKey,
} from '../../utils/sectorRotationHelpers'
import './MarketQuotesSector.css'

interface Props {
  snapshot: SectorSnapshotView | null
  loading: boolean
  error: string
  mode: 'standalone' | 'embedded'
  /** '' 表示今日/最新默认态，'YYYY-MM-DD' 表示指定历史复盘日 */
  selectedDate: string
  onChangeDate: (date: string) => void
  holdingCodes: Set<string>
  focusedCodes: Set<string>
  focusPendingCode: string | null
  onToggleFocus?: (payload: FocusTogglePayload) => void
  onOpenKline: (code: string, name: string, sectorName: string) => void
  /** 外部联动自动展开指定板块（例如从轮动热力图点击某个板块单元格） */
  externalExpandedSector?: string | null
  /** 可选外部受控的过滤条件（轮动模式让热力图与下方复盘表保持一致） */
  growthOnly?: boolean
  onToggleGrowthOnly?: () => void
  holdingsOnly?: boolean
  onToggleHoldingsOnly?: () => void
}

function pctClass(v: number | null | undefined): string {
  if (v === null || v === undefined || !Number.isFinite(v)) return ''
  const r = Math.round(v * 100) / 100
  if (r === 0) return 'is-flat'
  return r > 0 ? 'is-up' : 'is-down'
}

export default function SectorBreakdownTable({
  snapshot,
  loading,
  error,
  mode,
  selectedDate,
  onChangeDate,
  holdingCodes,
  focusedCodes,
  focusPendingCode,
  onToggleFocus,
  onOpenKline,
  externalExpandedSector,
  growthOnly: controlledGrowthOnly,
  onToggleGrowthOnly,
  holdingsOnly: controlledHoldingsOnly,
  onToggleHoldingsOnly,
}: Props) {
  const [sortKey, setSortKey] = useState<SectorTableSortKey>('avgPct')
  const [sortDir, setSortDir] = useState<'asc' | 'desc'>('desc')
  const [childSort, setChildSort] = useState<SectorChildSortKey>('pct')
  const [repsOnly, setRepsOnly] = useState<boolean>(false)
  const [localGrowthOnly, setLocalGrowthOnly] = useState<boolean>(false)
  const [localHoldingsOnly, setLocalHoldingsOnly] = useState<boolean>(false)
  const [expandedKeys, setExpandedKeys] = useState<Set<string>>(() => new Set())

  const growthOnly = controlledGrowthOnly ?? localGrowthOnly
  const holdingsOnly = controlledHoldingsOnly ?? localHoldingsOnly

  const handleToggleGrowth = () => {
    if (onToggleGrowthOnly) onToggleGrowthOnly()
    else setLocalGrowthOnly(v => !v)
  }

  const handleToggleHoldings = () => {
    if (onToggleHoldingsOnly) onToggleHoldingsOnly()
    else setLocalHoldingsOnly(v => !v)
  }

  useEffect(() => {
    if (!externalExpandedSector) return
    setExpandedKeys(prev => {
      if (prev.has(externalExpandedSector)) return prev
      const next = new Set(prev)
      next.add(externalExpandedSector)
      return next
    })
  }, [externalExpandedSector])

  const holdingCountBySector = useMemo(() => {
    const map = new Map<string, number>()
    for (const sec of snapshot?.sectors ?? []) {
      let cnt = 0
      for (const item of sec.items) {
        if (holdingCodes.has(item.code.toUpperCase())) cnt++
      }
      if (cnt > 0) map.set(sec.sectorKey, cnt)
    }
    return map
  }, [snapshot?.sectors, holdingCodes])

  const visibleSectors = useMemo<SectorRow[]>(() => {
    const raw = snapshot?.sectors ?? []
    const filtered = raw.filter(sec => {
      if (growthOnly && !sec.growthMainline) return false
      if (holdingsOnly && (holdingCountBySector.get(sec.sectorKey) ?? 0) === 0) return false
      return true
    })
    const copy = [...filtered]
    copy.sort((a, b) => {
      if (sortKey === 'name') {
        const cmp = a.sectorName.localeCompare(b.sectorName, 'zh-CN')
        return sortDir === 'asc' ? cmp : -cmp
      }
      if (sortKey === 'breadth') {
        const cmp = compareNullableNumber(
          breadthUpRatio(a.upCount, a.flatCount, a.downCount),
          breadthUpRatio(b.upCount, b.flatCount, b.downCount),
          sortDir,
        )
        if (cmp !== 0) return cmp
      } else if (sortKey === 'amount') {
        const cmp = compareNullableNumber(a.totalAmountYi, b.totalAmountYi, sortDir)
        if (cmp !== 0) return cmp
      } else if (sortKey === 'netFlow') {
        const cmp = compareNullableNumber(a.totalNetFlowYi, b.totalNetFlowYi, sortDir)
        if (cmp !== 0) return cmp
      } else {
        const cmp = compareNullableNumber(a.avgPctChange, b.avgPctChange, sortDir)
        if (cmp !== 0) return cmp
      }
      return compareNullableNumber(a.avgPctChange, b.avgPctChange, 'desc')
    })
    return copy
  }, [snapshot?.sectors, growthOnly, holdingsOnly, holdingCountBySector, sortKey, sortDir])

  const handleHeaderSort = (key: SectorTableSortKey) => {
    if (sortKey === key) {
      setSortDir(d => (d === 'desc' ? 'asc' : 'desc'))
    } else {
      setSortKey(key)
      setSortDir(key === 'name' ? 'asc' : 'desc')
    }
  }

  const toggleExpand = (sectorKey: string) => {
    setExpandedKeys(prev => {
      const next = new Set(prev)
      if (next.has(sectorKey)) next.delete(sectorKey)
      else next.add(sectorKey)
      return next
    })
  }

  const expandAll = () => {
    setExpandedKeys(new Set(visibleSectors.map(s => s.sectorKey)))
  }

  const collapseAll = () => {
    setExpandedKeys(new Set())
  }

  const sortArrow = (key: SectorTableSortKey) => {
    if (sortKey !== key) return '↕'
    return sortDir === 'desc' ? '↓' : '↑'
  }

  const sortChildren = (items: SectorEtfItem[]): SectorEtfItem[] => {
    const base = repsOnly ? items.filter(i => i.representative) : items
    const copy = [...base]
    copy.sort((a, b) => {
      if (childSort === 'amount') {
        const cmp = compareNullableNumber(a.amountYi, b.amountYi, 'desc')
        if (cmp !== 0) return cmp
      } else if (childSort === 'netFlow') {
        const cmp = compareNullableNumber(a.netFlowYi, b.netFlowYi, 'desc')
        if (cmp !== 0) return cmp
      } else {
        const cmp = compareNullableNumber(a.pctChange, b.pctChange, 'desc')
        if (cmp !== 0) return cmp
      }
      return compareNullableNumber(a.amountYi, b.amountYi, 'desc')
    })
    return copy
  }

  const expandedCount = visibleSectors.filter(s => expandedKeys.has(s.sectorKey)).length

  return (
    <section
      className={`mqs-card ${mode === 'embedded' ? 'is-embedded' : ''}`}
      aria-label={mode === 'embedded' ? '当日盘面复盘' : '按板块分类行情'}
    >
      {/* 顶部标题与复盘日期栏 */}
      <div className="mqs-toolbar">
        <div className="mqs-toolbar-left">
          {mode === 'embedded' ? (
            <>
              <h3 className="mqs-title">
                当日盘面复盘：
                <span className="tabular-nums">{snapshot?.tradeDate || selectedDate || '—'}</span>
              </h3>
              {snapshot && (
                <span className={`mqs-status-pill ${snapshot.intradayLive ? 'is-live' : 'is-closed'}`}>
                  {snapshot.intradayLive ? '盘中临时' : '收盘终值'}
                </span>
              )}
              {snapshot && (
                <span className="mqs-meta-text tabular-nums">
                  {snapshot.sectorCount} 板块 · {snapshot.trackCount}/{snapshot.totalTrackCount} 赛道 ·{' '}
                  {snapshot.etfCount}/{snapshot.totalEtfCount} 旗舰 ETF
                </span>
              )}
            </>
          ) : (
            <>
              <h3 className="mqs-title">按板块分类行情</h3>
              {snapshot && (
                <span className={`mqs-status-pill ${snapshot.intradayLive ? 'is-live' : 'is-closed'}`}>
                  {snapshot.intradayLive ? '盘中实时' : `${snapshot.tradeDate} 收盘`}
                </span>
              )}
              {snapshot && (
                <span className="mqs-meta-text tabular-nums">
                  {snapshot.sectorCount} 个同质板块 · {snapshot.trackCount}/{snapshot.totalTrackCount} 独立赛道 ·{' '}
                  {snapshot.etfCount}/{snapshot.totalEtfCount} ETF
                </span>
              )}
            </>
          )}
        </div>

        <div className="mqs-toolbar-right">
          {mode === 'embedded' && (
            <button
              type="button"
              className="mqs-step-btn"
              disabled={loading || !snapshot?.prevTradeDate}
              onClick={() => snapshot?.prevTradeDate && onChangeDate(snapshot.prevTradeDate)}
            >
              ← 前一交易日
            </button>
          )}

          <HistoryDatePicker
            value={selectedDate}
            onChange={onChangeDate}
            availableDates={snapshot?.availableDates ?? []}
            label={mode === 'standalone' ? '历史复盘' : undefined}
            emptyLabel={snapshot?.tradeDate ? `${snapshot.tradeDate}（最新）` : '选择复盘日'}
            liveOptionLabel="回到最新"
            liveToday={true}
            liveTodaySummary="最新交易日行情（盘中自动叠合实时报价）"
            showStepButtons={mode === 'standalone'}
            size="sm"
            align="right"
            ariaLabel="板块历史复盘日历"
          />

          {mode === 'embedded' && (
            <button
              type="button"
              className="mqs-step-btn"
              disabled={loading || !snapshot?.nextTradeDate}
              onClick={() => snapshot?.nextTradeDate && onChangeDate(snapshot.nextTradeDate)}
            >
              后一交易日 →
            </button>
          )}
        </div>
      </div>

      {/* 次级说明与筛选/排序/展开控制条 */}
      <div className="mqs-subbar">
        <div className="mqs-subbar-hint">
          <span>
            点击任一板块行展开查看具体 ETF 明细 · 板块均涨跌与涨跌分布按<strong>同指数赛道去重等权</strong>计算
            {expandedCount === 0
              ? '（当前全部折叠）'
              : `（已展开 ${expandedCount}/${visibleSectors.length} 个板块）`}
          </span>
          {snapshot?.netFlowNote && <span className="mqs-subbar-note">{snapshot.netFlowNote}</span>}
        </div>

        <div className="mqs-subbar-controls">
          {mode === 'standalone' && (
            <>
              <button
                type="button"
                className={`mqs-chip-btn ${growthOnly ? 'is-active' : ''}`}
                onClick={handleToggleGrowth}
                title="聚焦科技与AI、新能源与制造、医药医疗、港股与中概、美日欧海外等成长主线板块"
              >
                仅成长主线
              </button>
              {holdingCodes.size > 0 && (
                <button
                  type="button"
                  className={`mqs-chip-btn ${holdingsOnly ? 'is-active' : ''}`}
                  onClick={handleToggleHoldings}
                >
                  仅持仓板块
                </button>
              )}
            </>
          )}

          <div className="mqs-seg" role="group" aria-label="展开明细排序">
            <span className="mqs-seg-label">展开排序</span>
            {(
              [
                { key: 'pct', label: '按涨幅' },
                { key: 'amount', label: '按成交额' },
                { key: 'netFlow', label: '按净申赎' },
              ] as const
            ).map(opt => (
              <button
                key={opt.key}
                type="button"
                className={`mqs-seg-btn ${childSort === opt.key ? 'is-active' : ''}`}
                onClick={() => setChildSort(opt.key)}
              >
                {opt.label}
              </button>
            ))}
          </div>

          <label className="mqs-check-label" title="勾选后展开明细仅显示每条独立赛道的主代表 ETF，取消勾选显示全部 138 只">
            <input
              type="checkbox"
              checked={repsOnly}
              onChange={e => setRepsOnly(e.target.checked)}
            />
            <span>仅赛道代表</span>
          </label>

          <button type="button" className="mqs-mini-btn" onClick={expandAll}>
            全部展开
          </button>
          <button type="button" className="mqs-mini-btn" onClick={collapseAll}>
            全部收起
          </button>
        </div>
      </div>

      {error && <div className="mqs-error">{error}</div>}

      {loading && !snapshot ? (
        <div className="mqs-loading">正在汇总板块行情与官方净申赎数据...</div>
      ) : visibleSectors.length === 0 ? (
        <div className="mqs-empty">当前筛选条件下暂无匹配板块</div>
      ) : (
        <div className={`mqs-table-wrap ${loading ? 'is-refreshing' : ''}`}>
          <table className="mqs-table">
            <thead>
              <tr>
                <th>
                  <button type="button" className="mqs-th-btn" onClick={() => handleHeaderSort('name')}>
                    <span>板块</span>
                    <span className="mqs-sort-arrow">{sortArrow('name')}</span>
                  </button>
                </th>
                <th className="mqs-num">
                  <button
                    type="button"
                    className="mqs-th-btn is-right"
                    onClick={() => handleHeaderSort('avgPct')}
                  >
                    <span>板块均涨跌</span>
                    <span className="mqs-sort-arrow">{sortArrow('avgPct')}</span>
                  </button>
                </th>
                <th>
                  <button
                    type="button"
                    className="mqs-th-btn"
                    onClick={() => handleHeaderSort('breadth')}
                  >
                    <span>涨跌分布（去重赛道）</span>
                    <span className="mqs-sort-arrow">{sortArrow('breadth')}</span>
                  </button>
                </th>
                <th>领涨 ETF</th>
                <th>领跌 ETF</th>
                <th className="mqs-num">
                  <button
                    type="button"
                    className="mqs-th-btn is-right"
                    onClick={() => handleHeaderSort('amount')}
                    title={
                      snapshot?.amountEstimated
                        ? '历史交易日按收盘价 × 成交量(手) × 100 估算'
                        : '今日取腾讯实时成交额合计'
                    }
                  >
                    <span>成交额合计{snapshot?.amountEstimated ? '（估）' : ''}</span>
                    <span className="mqs-sort-arrow">{sortArrow('amount')}</span>
                  </button>
                </th>
                <th className="mqs-num">
                  <button
                    type="button"
                    className="mqs-th-btn is-right"
                    onClick={() => handleHeaderSort('netFlow')}
                    title="沪深交易所官方份额变动 × 参考价估算的 T+1 净申赎合计（缺失不补 0）"
                  >
                    <span>官方净申赎 (T+1)</span>
                    <span className="mqs-sort-arrow">{sortArrow('netFlow')}</span>
                  </button>
                </th>
              </tr>
            </thead>
            <tbody>
              {visibleSectors.map(sec => {
                const isExpanded = expandedKeys.has(sec.sectorKey)
                const holdCnt = holdingCountBySector.get(sec.sectorKey) ?? 0
                const { upPct, flatPct, downPct } = computeBreadthWidths(
                  sec.upCount,
                  sec.flatCount,
                  sec.downCount,
                )
                const childItems = isExpanded ? sortChildren(sec.items) : []
                const partialSample = sec.trackCount < sec.catalogTrackCount

                return (
                  <Fragment key={sec.sectorKey}>
                    <tr
                      className={`mqs-sector-row ${isExpanded ? 'is-expanded' : ''}`}
                      onClick={() => toggleExpand(sec.sectorKey)}
                    >
                      <td>
                        <div className="mqs-sector-name-cell">
                          <span className="mqs-chevron" aria-hidden="true">
                            {isExpanded ? '▾' : '▸'}
                          </span>
                          <strong className="mqs-sector-name">{sec.sectorName}</strong>
                          <span
                            className="mqs-sector-meta tabular-nums"
                            title={
                              partialSample
                                ? `该历史日期仅 ${sec.trackCount}/${sec.catalogTrackCount} 条赛道已上市并有交易（${sec.etfCount}/${sec.catalogEtfCount} 只 ETF）`
                                : `${sec.trackCount} 条独立赛道 · 共 ${sec.etfCount} 只旗舰 ETF`
                            }
                          >
                            {partialSample
                              ? `有效 ${sec.trackCount}/${sec.catalogTrackCount} 赛道 · ${sec.etfCount} 只`
                              : `${sec.trackCount} 赛道 · ${sec.etfCount} ETF`}
                          </span>
                          {holdCnt > 0 && <span className="mqs-hold-badge tabular-nums">持仓 {holdCnt}</span>}
                        </div>
                      </td>

                      <td className={`mqs-num mqs-bold tabular-nums ${pctClass(sec.avgPctChange)}`}>
                        {formatSectorPct(sec.avgPctChange)}
                      </td>

                      <td>
                        <div className="mqs-breadth-cell">
                          <div className="mqs-breadth-bar" aria-hidden="true">
                            {upPct > 0 && (
                              <span className="mqs-breadth-seg is-up" style={{ width: `${upPct}%` }} />
                            )}
                            {flatPct > 0 && (
                              <span className="mqs-breadth-seg is-flat" style={{ width: `${flatPct}%` }} />
                            )}
                            {downPct > 0 && (
                              <span className="mqs-breadth-seg is-down" style={{ width: `${downPct}%` }} />
                            )}
                          </div>
                          <span className="mqs-breadth-text tabular-nums">
                            <em className="is-up">{sec.upCount}涨</em>
                            <span className="mqs-breadth-sep">/</span>
                            <em className="is-flat">{sec.flatCount}平</em>
                            <span className="mqs-breadth-sep">/</span>
                            <em className="is-down">{sec.downCount}跌</em>
                          </span>
                        </div>
                      </td>

                      <td>
                        {sec.leaderEtf ? (
                          <button
                            type="button"
                            className="mqs-highlight-btn"
                            title={`点击查看 ${sec.leaderEtf.name}（${sec.leaderEtf.code}）K 线`}
                            onClick={e => {
                              e.stopPropagation()
                              onOpenKline(sec.leaderEtf!.code, sec.leaderEtf!.name, sec.sectorName)
                            }}
                          >
                            <span className="mqs-hl-name">{sec.leaderEtf.name}</span>
                            <span className="mqs-hl-pct is-up tabular-nums">
                              {formatSectorPct(sec.leaderEtf.pctChange)}
                            </span>
                          </button>
                        ) : (
                          <span className="mqs-muted">—</span>
                        )}
                      </td>

                      <td>
                        {sec.laggardEtf ? (
                          <button
                            type="button"
                            className="mqs-highlight-btn"
                            title={`点击查看 ${sec.laggardEtf.name}（${sec.laggardEtf.code}）K 线`}
                            onClick={e => {
                              e.stopPropagation()
                              onOpenKline(sec.laggardEtf!.code, sec.laggardEtf!.name, sec.sectorName)
                            }}
                          >
                            <span className="mqs-hl-name">{sec.laggardEtf.name}</span>
                            <span className="mqs-hl-pct is-down tabular-nums">
                              {formatSectorPct(sec.laggardEtf.pctChange)}
                            </span>
                          </button>
                        ) : (
                          <span className="mqs-muted">—</span>
                        )}
                      </td>

                      <td className="mqs-num tabular-nums">{formatYiMetric(sec.totalAmountYi)}</td>

                      <td
                        className={`mqs-num mqs-bold tabular-nums ${pctClass(sec.totalNetFlowYi)}`}
                        title={
                          sec.netFlowCoveredCount > 0
                            ? `已覆盖该板块 ${sec.netFlowCoveredCount}/${sec.catalogEtfCount} 只 ETF 的交易所官方份额净申赎`
                            : '该日期暂无此板块官方份额净申赎记录'
                        }
                      >
                        {formatYiMetric(sec.totalNetFlowYi, { signed: true })}
                      </td>
                    </tr>

                    {isExpanded && (
                      <tr className="mqs-detail-row">
                        <td colSpan={7}>
                          <div className="mqs-detail-box">
                            <table className="mqs-child-table">
                              <thead>
                                <tr>
                                  <th>代码</th>
                                  <th>ETF 名称</th>
                                  <th>细分赛道</th>
                                  <th className="mqs-num">{snapshot?.intradayLive ? '最新价' : '收盘价'}</th>
                                  <th className="mqs-num">当日涨跌</th>
                                  <th className="mqs-num">
                                    成交额{snapshot?.amountEstimated ? '（估）' : ''}
                                  </th>
                                  <th className="mqs-num">官方净申赎</th>
                                  <th className="mqs-num">操作</th>
                                </tr>
                              </thead>
                              <tbody>
                                {childItems.map(item => {
                                  const upper = item.code.toUpperCase()
                                  const isHeld = holdingCodes.has(upper)
                                  const isFocused = focusedCodes.has(upper)
                                  return (
                                    <tr
                                      key={item.code}
                                      onClick={() => onOpenKline(item.code, item.name, sec.sectorName)}
                                    >
                                      <td className="mqs-code tabular-nums">{item.code}</td>
                                      <td>
                                        <div className="mqs-etf-name-cell">
                                          <span className="mqs-etf-name">{item.name}</span>
                                          {item.representative && (
                                            <span
                                              className="mqs-pill-rep"
                                              title="该独立赛道的主代表 ETF，参与板块均涨跌与涨跌分布计算"
                                            >
                                              主
                                            </span>
                                          )}
                                          {isHeld && <span className="mqs-pill-hold">持</span>}
                                        </div>
                                      </td>
                                      <td className="mqs-track-cell">{item.trackName}</td>
                                      <td className={`mqs-num tabular-nums ${pctClass(item.pctChange)}`}>
                                        {formatPrice(item.price, item.priceScale)}
                                      </td>
                                      <td
                                        className={`mqs-num mqs-bold tabular-nums ${pctClass(item.pctChange)}`}
                                      >
                                        {formatSectorPct(item.pctChange)}
                                      </td>
                                      <td className="mqs-num tabular-nums">
                                        {formatYiMetric(item.amountYi)}
                                      </td>
                                      <td
                                        className={`mqs-num tabular-nums ${pctClass(item.netFlowYi)}`}
                                      >
                                        {formatYiMetric(item.netFlowYi, { signed: true })}
                                      </td>
                                      <td className="mqs-num">
                                        <div className="mqs-child-actions">
                                          {onToggleFocus && (
                                            <button
                                              type="button"
                                              className={`mqs-focus-btn ${isFocused ? 'is-focused' : ''}`}
                                              disabled={focusPendingCode === upper}
                                              onClick={e => {
                                                e.stopPropagation()
                                                onToggleFocus({
                                                  code: item.code,
                                                  name: item.name,
                                                  assetType: 'ETF',
                                                })
                                              }}
                                              title={isFocused ? '取消重点关注' : '加入重点关注'}
                                            >
                                              {isFocused ? '★' : '☆'}
                                            </button>
                                          )}
                                          <button
                                            type="button"
                                            className="mqs-kline-btn"
                                            onClick={e => {
                                              e.stopPropagation()
                                              onOpenKline(item.code, item.name, sec.sectorName)
                                            }}
                                          >
                                            看K线
                                          </button>
                                        </div>
                                      </td>
                                    </tr>
                                  )
                                })}
                              </tbody>
                            </table>
                          </div>
                        </td>
                      </tr>
                    )}
                  </Fragment>
                )
              })}
            </tbody>
          </table>
        </div>
      )}
    </section>
  )
}
