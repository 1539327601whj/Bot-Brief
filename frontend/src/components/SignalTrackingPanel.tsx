import { useCallback, useEffect, useMemo, useState } from 'react'
import {
  fetchMarketPulseSignalTracking,
  type HorizonPerformanceCell,
  type SignalHorizonRow,
  type SignalJournalEntryView,
  type SignalTrackingDashboardView,
} from '../api/marketPulse'
import {
  SIGNAL_HORIZONS,
  entryExcessForHorizon,
  entryReturnForHorizon,
  filterHorizonsByViewMode,
  filterJournalEntries,
  findHorizonCell,
  formatRatePct,
  formatSignedPct,
  formatValuationBadge,
  pickDefaultFocusHorizon,
  signedTone,
  type HorizonDays,
  type HorizonViewMode,
} from '../utils/signalTrackingHelpers'
import type { KlineSidebarItem } from './MarketKlineTerminal'
import './SignalTrackingPanel.css'

interface Props {
  onOpenKline: (code: string, title: string, items: KlineSidebarItem[]) => void
  onError?: (msg: string) => void
}

function renderCellMetrics(cell: HorizonPerformanceCell | null, isBearish: boolean) {
  if (!cell || cell.settledCount === 0) {
    return <span className="stp-empty-cell">待结算</span>
  }
  const hitLabel = isBearish ? '跌势命中' : '收涨命中'
  const beatLabel = isBearish ? '跑输基准' : '跑赢300'
  return (
    <div className="stp-metric-stack">
      <div className="stp-metric-top">
        <strong className={`stp-ret-num ${signedTone(cell.medianReturnPct)}`}>
          {formatSignedPct(cell.medianReturnPct)}
        </strong>
        <span
          className={`stp-hit-pill ${cell.sampleReliable ? 'is-reliable' : 'is-small'}`}
          title={
            cell.sampleReliable
              ? `已结算 ${cell.settledCount} 期（已达统计门槛）；${hitLabel} ${formatRatePct(cell.directionHitRatePct)}`
              : `当前仅结算 ${cell.settledCount} 期（未满统计门槛，暂仅作过程观察）`
          }
        >
          {hitLabel} {formatRatePct(cell.directionHitRatePct)}
        </span>
      </div>
      <div className="stp-metric-sub">
        <span className={`stp-excess-num ${signedTone(cell.medianExcessPct)}`}>
          超额 {formatSignedPct(cell.medianExcessPct)}
        </span>
        {cell.excessSettledCount > 0 && cell.beatBenchmarkRatePct != null && (
          <span className="stp-beat-txt">
            {beatLabel} {formatRatePct(cell.beatBenchmarkRatePct, 0)}
          </span>
        )}
      </div>
      <div className="stp-metric-meta">
        <span>样本 {cell.settledCount} 期</span>
        {!cell.sampleReliable && <span className="stp-small-tag">小样本</span>}
      </div>
    </div>
  )
}

function renderCompactSummaryCell(cell: HorizonPerformanceCell | null, isBearish: boolean) {
  if (!cell || cell.settledCount === 0) {
    return <span className="stp-empty-cell">--</span>
  }
  return (
    <div className="stp-compact-cell">
      <div className="stp-compact-main">
        <strong className={signedTone(cell.medianReturnPct)}>
          {formatSignedPct(cell.medianReturnPct)}
        </strong>
        <span className={`stp-compact-exc ${signedTone(cell.medianExcessPct)}`}>
          超额 {formatSignedPct(cell.medianExcessPct)}
        </span>
      </div>
      <div className="stp-compact-sub">
        <span>
          {isBearish ? '命中' : '收涨'} {formatRatePct(cell.directionHitRatePct, 0)}
        </span>
        <span>· {cell.settledCount}期</span>
      </div>
    </div>
  )
}

export default function SignalTrackingPanel({ onOpenKline, onError }: Props) {
  const [includeLegacy, setIncludeLegacy] = useState(false)
  const [loading, setLoading] = useState(true)
  const [dashboard, setDashboard] = useState<SignalTrackingDashboardView | null>(null)
  const [horizonMode, setHorizonMode] = useState<HorizonViewMode>('ALL')
  const [focusHorizon, setFocusHorizon] = useState<HorizonDays>(20)
  const [focusTouched, setFocusTouched] = useState(false)
  const [breakdownTab, setBreakdownTab] = useState<'SECTOR' | 'ETF'>('SECTOR')

  const [signalFilter, setSignalFilter] = useState<'ALL' | 'BULLISH' | 'BEARISH' | 'WAIT'>('ALL')
  const [sectorFilter, setSectorFilter] = useState<string>('ALL')
  const [zoneFilter, setZoneFilter] = useState<'ALL' | 'LOW' | 'MID' | 'HIGH' | 'UNKNOWN'>('ALL')
  const [keyword, setKeyword] = useState('')

  const loadData = useCallback(
    async (withLegacy: boolean) => {
      setLoading(true)
      try {
        const res = await fetchMarketPulseSignalTracking(withLegacy)
        if (res.code === 200 && res.data) {
          setDashboard(res.data)
          if (!focusTouched) {
            setFocusHorizon(pickDefaultFocusHorizon(res.data))
          }
        } else {
          onError?.(res.message || '加载多周期信号验证复盘失败')
        }
      } catch {
        onError?.('加载多周期信号验证复盘失败，请稍后重试')
      } finally {
        setLoading(false)
      }
    },
    [focusTouched, onError],
  )

  useEffect(() => {
    void loadData(includeLegacy)
  }, [includeLegacy, loadData])

  const visibleHorizons = useMemo(
    () => filterHorizonsByViewMode(SIGNAL_HORIZONS, horizonMode),
    [horizonMode],
  )

  const availableSectors = useMemo(() => {
    if (!dashboard) return []
    const set = new Set<string>()
    for (const s of dashboard.sectorBreakdowns) set.add(s.sectorName)
    for (const e of dashboard.recentEntries) set.add(e.sectorName)
    return Array.from(set)
  }, [dashboard])

  const filteredEntries = useMemo(() => {
    if (!dashboard) return []
    return filterJournalEntries(dashboard.recentEntries, {
      signalType: signalFilter,
      sectorName: sectorFilter,
      valuationZone: zoneFilter,
      keyword,
    })
  }, [dashboard, signalFilter, sectorFilter, zoneFilter, keyword])

  const klineSidebarItems = useMemo<KlineSidebarItem[]>(() => {
    if (!dashboard) return []
    const seen = new Set<string>()
    const list: KlineSidebarItem[] = []
    for (const e of dashboard.etfBreakdowns) {
      if (seen.has(e.etfCode)) continue
      seen.add(e.etfCode)
      list.push({
        code: e.etfCode,
        name: e.etfName,
        subtitle: `${e.etfCode} · ${e.sectorName}`,
        assetType: 'ETF',
        priceScale: 3,
        badge: 'ETF',
      })
    }
    return list
  }, [dashboard])

  const openEtfKline = useCallback(
    (code: string, name: string, sectorName: string) => {
      const items = klineSidebarItems.some(i => i.code === code)
        ? klineSidebarItems
        : [
            {
              code,
              name,
              subtitle: `${code} · ${sectorName}`,
              assetType: 'ETF' as const,
              priceScale: 3,
              badge: 'ETF',
            },
            ...klineSidebarItems,
          ]
      onOpenKline(code, '信号跟踪复盘 ETF', items)
    },
    [klineSidebarItems, onOpenKline],
  )

  const renderOverallRow = (row: SignalHorizonRow) => {
    const isBear = row.signalType === 'BEARISH'
    const cells = filterHorizonsByViewMode(row.horizons, horizonMode)
    return (
      <tr key={row.signalType}>
        <td className="stp-sticky-col">
          <div className="stp-row-title">
            <span className={`stp-sig-pill ${isBear ? 'is-bear' : 'is-bull'}`}>
              {row.signalLabel}
            </span>
            <span className="stp-row-count">共触发 {row.triggerCount} 次</span>
          </div>
        </td>
        {cells.map(cell => (
          <td key={cell.tradingDays}>{renderCellMetrics(cell, isBear)}</td>
        ))}
      </tr>
    )
  }

  return (
    <section className="stp-root" aria-label="行业与ETF利好利空多周期验证复盘">
      {/* 顶部标题、口径与控制栏 */}
      <header className="stp-header">
        <div className="stp-header-left">
          <div className="stp-title-row">
            <h2>📊 行业 / ETF 利好利空多周期验证复盘</h2>
            {dashboard && (
              <span className="stp-bench-pill">
                超额基准：{dashboard.benchmarkName} ({dashboard.benchmarkCode})
              </span>
            )}
          </div>
          <p className="stp-subtitle">
            覆盖 <b>短线兑现（T+1 / T+3 / T+5）</b>、<b>中短波段（T+10 / T+20）</b> 与{' '}
            <b>中线趋势（T+60）</b>，同步核验绝对涨跌、相对沪深300超额收益（Alpha）与触发时估值区间差异。
          </p>
        </div>

        <div className="stp-controls">
          <div className="stp-seg" role="group" aria-label="样本口径切换">
            <button
              type="button"
              className={`stp-seg-btn ${!includeLegacy ? 'is-active' : ''}`}
              onClick={() => setIncludeLegacy(false)}
              title="仅统计 2026-12-29 收盘定稿门禁上线后的干净样本（推荐）"
            >
              仅干净定稿{dashboard ? ` (${dashboard.cleanRowsCount})` : ''}
            </button>
            <button
              type="button"
              className={`stp-seg-btn ${includeLegacy ? 'is-active' : ''}`}
              onClick={() => setIncludeLegacy(true)}
              title="包含门禁前的历史旧记录一起参考（注意：旧记录可能含盘中写入，仅供参考）"
            >
              含历史旧记录{dashboard ? ` (+${dashboard.legacyRowsCount})` : ''}
            </button>
          </div>

          <div className="stp-seg" role="group" aria-label="周期视角切换">
            <button
              type="button"
              className={`stp-seg-btn ${horizonMode === 'ALL' ? 'is-active' : ''}`}
              onClick={() => setHorizonMode('ALL')}
            >
              全部6周期
            </button>
            <button
              type="button"
              className={`stp-seg-btn ${horizonMode === 'SHORT' ? 'is-active' : ''}`}
              onClick={() => setHorizonMode('SHORT')}
            >
              短线 T+1/3/5
            </button>
            <button
              type="button"
              className={`stp-seg-btn ${horizonMode === 'SWING_MID' ? 'is-active' : ''}`}
              onClick={() => setHorizonMode('SWING_MID')}
            >
              波段与中线 T+10/20/60
            </button>
          </div>

          <button
            type="button"
            className="stp-refresh-btn"
            disabled={loading}
            onClick={() => void loadData(includeLegacy)}
          >
            {loading ? '结算刷新中…' : '↻ 刷新结算'}
          </button>
        </div>
      </header>

      {loading && !dashboard && (
        <div className="stp-loading-box">正在对齐同源前复权日线与沪深300基准，回填 T+1~T+60 多周期表现…</div>
      )}

      {dashboard && (
        <>
          {/* 干净样本进度与各周期结算状态条 */}
          <div className="stp-status-strip">
            <div className="stp-status-meta">
              <span>
                规则版本 <code>{dashboard.ruleVersion}</code> · 干净起点{' '}
                <b>{dashboard.cleanCutoffDate}</b>（已录 <b>{dashboard.cleanTradingDays}</b> 个交易日 /{' '}
                <b>{dashboard.cleanRowsCount}</b> 条收盘信号）
              </span>
              {dashboard.includeLegacy && dashboard.legacyRowsCount > 0 && (
                <span className="stp-legacy-warn">
                  当前已开启「含门禁前旧记录」（共 {dashboard.legacyRowsCount} 条旧记录，仅供趋势参考）
                </span>
              )}
            </div>
            <div className="stp-horizon-pills" aria-label="各周期已结算样本数">
              {SIGNAL_HORIZONS.map(h => {
                const cnt = dashboard.settledCountsByHorizon[h.label] ?? 0
                const ok = cnt >= dashboard.minRequiredSamples
                return (
                  <span
                    key={h.days}
                    className={`stp-h-chip ${ok ? 'is-ready' : ''}`}
                    title={`${h.label}（${h.groupLabel} · ${h.desc}）：已结算利好+利空共 ${cnt} 期，统计可靠门槛 ${dashboard.minRequiredSamples} 期`}
                  >
                    <b>{h.label}</b>
                    <span>
                      {cnt}/{dashboard.minRequiredSamples}
                    </span>
                  </span>
                )
              })}
            </div>
          </div>

          {/* 模块一：全市场利好 / 利空多周期表现总览 */}
          <div className="stp-card">
            <div className="stp-card-head">
              <div>
                <h3>一、全市场利好 vs 利空多周期兑现总览</h3>
                <p className="stp-card-desc">
                  每一格同时展示「中位绝对涨跌」「方向命中率」「相对沪深300中位超额收益」；未满{' '}
                  {dashboard.minRequiredSamples} 期的周期显式标注小样本，仅作过程观察。
                </p>
              </div>
            </div>
            <div className="stp-table-wrap">
              <table className="stp-table">
                <thead>
                  <tr>
                    <th className="stp-sticky-col">系统判定方向</th>
                    {visibleHorizons.map(h => (
                      <th key={h.days}>
                        <div className="stp-th-stack">
                          <span>{h.label}</span>
                          <small>{h.desc}</small>
                        </div>
                      </th>
                    ))}
                  </tr>
                </thead>
                <tbody>
                  {renderOverallRow(dashboard.overallBullish)}
                  {renderOverallRow(dashboard.overallBearish)}
                </tbody>
              </table>
            </div>
          </div>

          {/* 模块二：按信号触发时估值/位置区间拆解对照（低估利好 vs 高估利好） */}
          <div className="stp-card">
            <div className="stp-card-head">
              <div>
                <h3>二、按触发时估值/位置区间拆解（检验低估利好 vs 高估利好差异）</h3>
                <p className="stp-card-desc">
                  对比同一验证窗口下，处于「低估/低位」「估值适中」「高估/高位」发出利好或利空后的真实表现与跑赢沪深300超额。
                </p>
              </div>
              <div className="stp-focus-bar" role="group" aria-label="选择对照验证周期">
                <span className="stp-focus-lbl">对照周期：</span>
                {SIGNAL_HORIZONS.map(h => (
                  <button
                    key={h.days}
                    type="button"
                    className={`stp-focus-btn ${focusHorizon === h.days ? 'is-active' : ''}`}
                    onClick={() => {
                      setFocusTouched(true)
                      setFocusHorizon(h.days)
                    }}
                  >
                    {h.label}
                  </button>
                ))}
              </div>
            </div>

            <div className="stp-zone-grid">
              {dashboard.valuationBreakdowns.map(zb => {
                const bullCell = findHorizonCell(zb.bullish.horizons, focusHorizon)
                const bearCell = findHorizonCell(zb.bearish.horizons, focusHorizon)
                return (
                  <div key={zb.zoneKey} className={`stp-zone-card is-zone-${zb.zoneKey.toLowerCase()}`}>
                    <div className="stp-zone-head">
                      <strong>{zb.zoneLabel}</strong>
                      <span>共 {zb.totalCount} 条记录</span>
                    </div>
                    <div className="stp-zone-rows">
                      <div className="stp-zone-row">
                        <div className="stp-zone-row-lbl">
                          <span className="stp-sig-pill is-bull">判利好</span>
                          <small>{zb.bullish.triggerCount} 次</small>
                        </div>
                        <div className="stp-zone-row-val">
                          {renderCompactSummaryCell(bullCell, false)}
                        </div>
                      </div>
                      <div className="stp-zone-row">
                        <div className="stp-zone-row-lbl">
                          <span className="stp-sig-pill is-bear">判利空</span>
                          <small>{zb.bearish.triggerCount} 次</small>
                        </div>
                        <div className="stp-zone-row-val">
                          {renderCompactSummaryCell(bearCell, true)}
                        </div>
                      </div>
                    </div>
                  </div>
                )
              })}
            </div>
          </div>

          {/* 模块三：按行业/板块 与 单只 ETF 验证表现 */}
          <div className="stp-card">
            <div className="stp-card-head">
              <div>
                <h3>三、按行业板块 / 单只 ETF 验证排行（当前窗口：T+{focusHorizon}）</h3>
                <p className="stp-card-desc">
                  识别哪些行业的利好/利空传导最有效、哪些板块容易钝化；点击单只 ETF 可直达 K 线复盘。
                </p>
              </div>
              <div className="stp-seg" role="tablist" aria-label="板块或ETF视角切换">
                <button
                  type="button"
                  role="tab"
                  aria-selected={breakdownTab === 'SECTOR'}
                  className={`stp-seg-btn ${breakdownTab === 'SECTOR' ? 'is-active' : ''}`}
                  onClick={() => setBreakdownTab('SECTOR')}
                >
                  按行业板块 ({dashboard.sectorBreakdowns.length})
                </button>
                <button
                  type="button"
                  role="tab"
                  aria-selected={breakdownTab === 'ETF'}
                  className={`stp-seg-btn ${breakdownTab === 'ETF' ? 'is-active' : ''}`}
                  onClick={() => setBreakdownTab('ETF')}
                >
                  按单只 ETF ({dashboard.etfBreakdowns.length})
                </button>
              </div>
            </div>

            {breakdownTab === 'SECTOR' ? (
              dashboard.sectorBreakdowns.length === 0 ? (
                <div className="stp-empty-box">
                  当前口径下暂无已记录的收盘信号，待每日 15:00 收盘归档后自动累积各行业验证统计。
                </div>
              ) : (
                <div className="stp-table-wrap">
                  <table className="stp-table">
                    <thead>
                      <tr>
                        <th>行业 / 板块</th>
                        <th>覆盖 ETF</th>
                        <th>方向信号数</th>
                        <th>判【利好】T+{focusHorizon}（中位 / 超额 / 命中）</th>
                        <th>判【利空】T+{focusHorizon}（中位 / 超额 / 命中）</th>
                      </tr>
                    </thead>
                    <tbody>
                      {dashboard.sectorBreakdowns.map(sec => (
                        <tr key={sec.sectorName}>
                          <td>
                            <strong>{sec.sectorName}</strong>
                          </td>
                          <td>{sec.etfCount} 只</td>
                          <td>
                            {sec.totalSignals} 次
                            <small className="stp-muted-inline">
                              （利好 {sec.bullish.triggerCount} / 利空 {sec.bearish.triggerCount}）
                            </small>
                          </td>
                          <td>
                            {renderCompactSummaryCell(
                              findHorizonCell(sec.bullish.horizons, focusHorizon),
                              false,
                            )}
                          </td>
                          <td>
                            {renderCompactSummaryCell(
                              findHorizonCell(sec.bearish.horizons, focusHorizon),
                              true,
                            )}
                          </td>
                        </tr>
                      ))}
                    </tbody>
                  </table>
                </div>
              )
            ) : dashboard.etfBreakdowns.length === 0 ? (
              <div className="stp-empty-box">当前口径下暂无 ETF 信号记录。</div>
            ) : (
              <div className="stp-table-wrap">
                <table className="stp-table">
                  <thead>
                    <tr>
                      <th>ETF 标的</th>
                      <th>所属板块</th>
                      <th>方向信号数</th>
                      <th>判【利好】T+{focusHorizon}</th>
                      <th>判【利空】T+{focusHorizon}</th>
                      <th>K 线复盘</th>
                    </tr>
                  </thead>
                  <tbody>
                    {dashboard.etfBreakdowns.map(etf => (
                      <tr key={etf.etfCode}>
                        <td>
                          <div className="stp-etf-cell">
                            <strong>{etf.etfName}</strong>
                            <code>{etf.etfCode}</code>
                          </div>
                        </td>
                        <td>{etf.sectorName}</td>
                        <td>
                          {etf.totalSignals} 次
                          <small className="stp-muted-inline">
                            （{etf.bullish.triggerCount}好 / {etf.bearish.triggerCount}空）
                          </small>
                        </td>
                        <td>
                          {renderCompactSummaryCell(
                            findHorizonCell(etf.bullish.horizons, focusHorizon),
                            false,
                          )}
                        </td>
                        <td>
                          {renderCompactSummaryCell(
                            findHorizonCell(etf.bearish.horizons, focusHorizon),
                            true,
                          )}
                        </td>
                        <td>
                          <button
                            type="button"
                            className="stp-kline-btn"
                            onClick={() => openEtfKline(etf.etfCode, etf.etfName, etf.sectorName)}
                          >
                            📈 看K线
                          </button>
                        </td>
                      </tr>
                    ))}
                  </tbody>
                </table>
              </div>
            )}
          </div>

          {/* 模块四：逐笔信号事后跟踪台账 */}
          <div className="stp-card">
            <div className="stp-card-head">
              <div>
                <h3>四、逐笔信号事后走势台账（最近 {filteredEntries.length} 条）</h3>
                <p className="stp-card-desc">
                  每一笔均记录收盘基准日及后续 T+1~T+60 真实累计涨跌（上行）与相对沪深300超额（下行），未到期周期标「待结算」。
                </p>
              </div>
            </div>

            <div className="stp-filters">
              <div className="stp-seg" role="group" aria-label="按信号方向筛选">
                {(
                  [
                    ['ALL', '全部'],
                    ['BULLISH', '利好'],
                    ['BEARISH', '利空'],
                    ['WAIT', '震荡'],
                  ] as const
                ).map(([val, lbl]) => (
                  <button
                    key={val}
                    type="button"
                    className={`stp-seg-btn ${signalFilter === val ? 'is-active' : ''}`}
                    onClick={() => setSignalFilter(val)}
                  >
                    {lbl}
                  </button>
                ))}
              </div>

              <select
                className="stp-select"
                value={sectorFilter}
                onChange={e => setSectorFilter(e.target.value)}
                aria-label="按板块筛选"
              >
                <option value="ALL">全部行业/板块</option>
                {availableSectors.map(sec => (
                  <option key={sec} value={sec}>
                    {sec}
                  </option>
                ))}
              </select>

              <select
                className="stp-select"
                value={zoneFilter}
                onChange={e =>
                  setZoneFilter(e.target.value as 'ALL' | 'LOW' | 'MID' | 'HIGH' | 'UNKNOWN')
                }
                aria-label="按信号日估值区间筛选"
              >
                <option value="ALL">全部估值区间</option>
                <option value="LOW">低估 / 低位区</option>
                <option value="MID">估值适中区</option>
                <option value="HIGH">高估 / 高位区</option>
                <option value="UNKNOWN">未记录估值</option>
              </select>

              <input
                type="text"
                className="stp-search"
                value={keyword}
                onChange={e => setKeyword(e.target.value)}
                placeholder="搜 ETF 代码 / 名称 / 头号新闻…"
                aria-label="搜索信号记录"
              />
            </div>

            {filteredEntries.length === 0 ? (
              <div className="stp-empty-box">暂无符合筛选条件的历史信号记录。</div>
            ) : (
              <div className="stp-table-wrap">
                <table className="stp-table stp-ledger-table">
                  <thead>
                    <tr>
                      <th>信号日</th>
                      <th>ETF / 板块</th>
                      <th>判定</th>
                      <th>信号日估值</th>
                      <th>头号触发新闻</th>
                      {visibleHorizons.map(h => (
                        <th key={h.days}>{h.label}</th>
                      ))}
                    </tr>
                  </thead>
                  <tbody>
                    {filteredEntries.slice(0, 120).map((entry: SignalJournalEntryView) => {
                      const valBadge = formatValuationBadge(
                        entry.valuationZone,
                        entry.valuationBasis,
                        entry.valuationPercentile,
                      )
                      return (
                        <tr key={`${entry.signalDate}-${entry.etfCode}-${entry.id ?? ''}`}>
                          <td className="stp-date-col">
                            <span>{entry.signalDate}</span>
                            {entry.legacy && <span className="stp-legacy-tag">旧口径</span>}
                          </td>
                          <td>
                            <button
                              type="button"
                              className="stp-etf-link-btn"
                              onClick={() =>
                                openEtfKline(entry.etfCode, entry.etfName, entry.sectorName)
                              }
                              title="点击打开 K 线终端核对信号日后真实走势"
                            >
                              <strong>{entry.etfName}</strong>
                              <small>
                                {entry.etfCode} · {entry.sectorName}
                              </small>
                            </button>
                          </td>
                          <td>
                            <span
                              className={`stp-sig-pill ${
                                entry.signalType === 'BULLISH'
                                  ? 'is-bull'
                                  : entry.signalType === 'BEARISH'
                                    ? 'is-bear'
                                    : 'is-wait'
                              }`}
                            >
                              {entry.signalLabel}
                            </span>
                          </td>
                          <td>
                            <span className={`stp-val-pill ${valBadge.tone}`}>
                              {valBadge.label}
                            </span>
                          </td>
                          <td className="stp-news-col" title={entry.leadNewsTitle || undefined}>
                            {entry.leadNewsTier && (
                              <span className="stp-tier-tag">{entry.leadNewsTier}</span>
                            )}
                            <span>{entry.leadNewsTitle || '—'}</span>
                          </td>
                          {visibleHorizons.map(h => {
                            const ret = entryReturnForHorizon(entry, h.days)
                            const exc = entryExcessForHorizon(entry, h.days)
                            if (ret == null) {
                              return (
                                <td key={h.days} className="stp-num-col">
                                  <span className="stp-pending-txt">待结算</span>
                                </td>
                              )
                            }
                            return (
                              <td key={h.days} className="stp-num-col">
                                <div className="stp-dual-cell">
                                  <strong className={signedTone(ret)}>
                                    {formatSignedPct(ret)}
                                  </strong>
                                  <small className={signedTone(exc)}>
                                    {exc != null ? `超额 ${formatSignedPct(exc)}` : '超额 --'}
                                  </small>
                                </div>
                              </td>
                            )
                          })}
                        </tr>
                      )
                    })}
                  </tbody>
                </table>
              </div>
            )}
          </div>

          <p className="stp-disclaimer">{dashboard.disclaimer}</p>
        </>
      )}
    </section>
  )
}
