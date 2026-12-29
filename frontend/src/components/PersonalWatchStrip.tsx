import { useMemo, useState } from 'react'
import { Link } from 'react-router-dom'
import type { CloudHoldingsLoadState, PersonalWatchRow } from '../utils/marketWatchHelpers'

type AssetFilter = 'ALL' | 'STOCK' | 'ETF' | 'STRIKE'
type SortKey = 'ANOMALY' | 'PCT' | 'PNL' | 'STRIKE'

interface Props {
  rows: PersonalWatchRow[]
  cloudState: CloudHoldingsLoadState
  isDemo: boolean
  portfolioMatchedCount: number
  legacyPortfolioSummary?: string | null
  onlyPortfolioEtfFilter: boolean
  onTogglePortfolioEtfFilter: () => void
  onOpenKline: (row: PersonalWatchRow, orderedRows: PersonalWatchRow[]) => void
}

function fmtSigned(v: number | null | undefined, digits = 2, suffix = ''): string {
  if (v == null || Number.isNaN(v)) return '--'
  return `${v > 0 ? '+' : ''}${v.toFixed(digits)}${suffix}`
}

function fmtPrice(v: number | null | undefined, assetType: 'STOCK' | 'ETF'): string {
  if (v == null || Number.isNaN(v)) return '--'
  return v.toFixed(assetType === 'ETF' ? 3 : 2)
}

function toneClass(v: number | null | undefined): string {
  if (v == null || v === 0 || Number.isNaN(v)) return 'is-flat'
  return v > 0 ? 'is-up' : 'is-down'
}

export default function PersonalWatchStrip({
  rows,
  cloudState,
  isDemo,
  portfolioMatchedCount,
  legacyPortfolioSummary,
  onlyPortfolioEtfFilter,
  onTogglePortfolioEtfFilter,
  onOpenKline,
}: Props) {
  const [collapsed, setCollapsed] = useState(false)
  const [showAll, setShowAll] = useState(false)
  const [assetFilter, setAssetFilter] = useState<AssetFilter>('ALL')
  const [sortKey, setSortKey] = useState<SortKey>('ANOMALY')

  const counts = useMemo(() => {
    let stock = 0
    let etf = 0
    let held = 0
    let watched = 0
    let strikeNear = 0
    for (const r of rows) {
      if (r.assetType === 'STOCK') stock++
      else etf++
      if (r.isHeld) held++
      if (r.isWatched) watched++
      if (
        r.reachedTarget ||
        (r.distanceToTargetPct != null && r.distanceToTargetPct >= 0 && r.distanceToTargetPct <= 5)
      ) {
        strikeNear++
      }
    }
    return { total: rows.length, stock, etf, held, watched, strikeNear }
  }, [rows])

  const filteredSorted = useMemo(() => {
    const filtered = rows.filter(r => {
      if (assetFilter === 'STOCK') return r.assetType === 'STOCK'
      if (assetFilter === 'ETF') return r.assetType === 'ETF'
      if (assetFilter === 'STRIKE') {
        return r.targetBuyPrice != null || r.reachedTarget
      }
      return true
    })
    const copy = [...filtered]
    copy.sort((a, b) => {
      if (sortKey === 'PCT') {
        const av = a.pctChange == null ? -1 : Math.abs(a.pctChange)
        const bv = b.pctChange == null ? -1 : Math.abs(b.pctChange)
        return bv - av
      }
      if (sortKey === 'PNL') {
        const av = a.pnlPct == null ? -9999 : a.pnlPct
        const bv = b.pnlPct == null ? -9999 : b.pnlPct
        return bv - av
      }
      if (sortKey === 'STRIKE') {
        const ad = a.reachedTarget ? -1000 : (a.distanceToTargetPct ?? 9999)
        const bd = b.reachedTarget ? -1000 : (b.distanceToTargetPct ?? 9999)
        return ad - bd
      }
      return b.anomalyScore - a.anomalyScore
    })
    return copy
  }, [rows, assetFilter, sortKey])

  const visibleRows = showAll ? filteredSorted : filteredSorted.slice(0, 6)

  return (
    <section className="mp-mywatch-card" aria-label="我的股票与 ETF 实时观察区">
      <div className="mp-mywatch-head">
        <div className="mp-mywatch-head-left">
          <span className="mp-portfolio-badge">🎯 我的股票与 ETF</span>
          {isDemo ? (
            <span className="mp-portfolio-desc">
              公开演示账号为只读模式；正式账号登录后此处将联动展示云端实盘个股与 ETF 持仓、自选与击球价距离。
            </span>
          ) : cloudState === 'loading' && rows.length === 0 ? (
            <span className="mp-portfolio-desc">正在同步云端实盘持仓与自选观察池…</span>
          ) : cloudState === 'error' && rows.length === 0 ? (
            <span className="mp-portfolio-desc is-warn">
              云端持仓与自选请求异常，暂无法确认最新持仓状态
              {legacyPortfolioSummary ? `（${legacyPortfolioSummary}）` : ''}
            </span>
          ) : rows.length > 0 ? (
            <span className="mp-portfolio-desc">
              共 <strong>{counts.total} 只</strong>（个股 {counts.stock} / ETF {counts.etf} · 持仓{' '}
              {counts.held} · 自选 {counts.watched}
              {counts.strikeNear > 0 ? (
                <>
                  {' · '}
                  <strong className="is-up">{counts.strikeNear} 只接近/已达击球价</strong>
                </>
              ) : null}
              ）
            </span>
          ) : (
            <span className="mp-portfolio-desc">
              云端实盘持仓与云端自选当前为空；前往「我的持仓」导入股票或 ETF 后，将在此实时联动盯盘。
            </span>
          )}
        </div>

        <div className="mp-mywatch-head-right">
          {!isDemo && portfolioMatchedCount > 0 && (
            <button
              type="button"
              className={`mp-sig-chip ${onlyPortfolioEtfFilter ? 'active' : ''}`}
              onClick={onTogglePortfolioEtfFilter}
            >
              {onlyPortfolioEtfFilter ? '显示全部 ETF' : `下方只看持仓 ETF (${portfolioMatchedCount})`}
            </button>
          )}
          {!isDemo && rows.length > 0 && (
            <button
              type="button"
              className="mp-mywatch-toggle"
              onClick={() => setCollapsed(v => !v)}
            >
              {collapsed ? '展开观察区 ▾' : '收起 ▴'}
            </button>
          )}
          <Link to="/portfolio" className="mp-deep-link">
            管理持仓与提醒 →
          </Link>
        </div>
      </div>

      {!isDemo && !collapsed && rows.length > 0 && (
        <div className="mp-mywatch-body">
          <div className="mp-mywatch-toolbar">
            <div className="mp-mywatch-filters" role="tablist" aria-label="按资产类型筛选个人观察标的">
              {(
                [
                  { key: 'ALL', label: `全部 (${counts.total})` },
                  { key: 'STOCK', label: `个股 (${counts.stock})` },
                  { key: 'ETF', label: `ETF (${counts.etf})` },
                  { key: 'STRIKE', label: '设击球价' },
                ] as const
              ).map(tab => (
                <button
                  key={tab.key}
                  type="button"
                  role="tab"
                  aria-selected={assetFilter === tab.key}
                  className={`mp-mywatch-chip ${assetFilter === tab.key ? 'is-active' : ''}`}
                  onClick={() => setAssetFilter(tab.key)}
                >
                  {tab.label}
                </button>
              ))}
            </div>

            <div className="mp-mywatch-sorts" role="group" aria-label="排序方式">
              <span className="mp-mywatch-sort-lbl">排序：</span>
              {(
                [
                  { key: 'ANOMALY', label: '异动优先' },
                  { key: 'PCT', label: '今日涨跌' },
                  { key: 'PNL', label: '浮盈亏' },
                  { key: 'STRIKE', label: '距击球价' },
                ] as const
              ).map(opt => (
                <button
                  key={opt.key}
                  type="button"
                  className={`mp-mywatch-sort-btn ${sortKey === opt.key ? 'is-active' : ''}`}
                  onClick={() => setSortKey(opt.key)}
                >
                  {opt.label}
                </button>
              ))}
            </div>
          </div>

          {filteredSorted.length === 0 ? (
            <div className="mp-mywatch-empty">当前筛选条件下暂无匹配的股票或 ETF。</div>
          ) : (
            <>
              <div className="mp-mywatch-grid">
                {visibleRows.map(row => (
                  <div
                    key={row.rawCode}
                    className={`mp-mywatch-item ${row.reachedTarget ? 'is-reached' : ''}`}
                  >
                    <div className="mp-mywatch-item-top">
                      <div className="mp-mywatch-id">
                        <span className={`mp-mywatch-asset is-${row.assetType.toLowerCase()}`}>
                          {row.assetType === 'ETF' ? 'ETF' : '个股'}
                        </span>
                        <strong className="mp-mywatch-name">{row.name}</strong>
                        <span className="mp-mywatch-code">{row.rawCode}</span>
                        {row.isHeld && row.isWatched ? (
                          <span className="mp-mywatch-role is-both">持+选</span>
                        ) : row.isHeld ? (
                          <span className="mp-mywatch-role is-held">持仓</span>
                        ) : (
                          <span className="mp-mywatch-role is-watch">自选</span>
                        )}
                        {row.reachedTarget && (
                          <span className="mp-mywatch-alert-tag is-hit">🎯 已达击球价</span>
                        )}
                        {row.assetType === 'ETF' &&
                          row.premiumRatePct != null &&
                          row.premiumRatePct >= 2.5 && (
                            <span
                              className="mp-mywatch-alert-tag is-prem"
                              title="场内溢价偏高，注意折溢价风险"
                            >
                              溢价 +{row.premiumRatePct.toFixed(2)}%
                            </span>
                          )}
                      </div>

                      <div className="mp-mywatch-quote">
                        <strong className={toneClass(row.pctChange)}>
                          {fmtPrice(row.livePrice, row.assetType)}
                        </strong>
                        <span className={toneClass(row.pctChange)}>
                          {fmtSigned(row.pctChange, 2, '%')}
                        </span>
                      </div>
                    </div>

                    <div className="mp-mywatch-metrics">
                      {row.isHeld && (
                        <span>
                          浮盈亏{' '}
                          <strong className={toneClass(row.pnlPct)}>
                            {fmtSigned(row.pnlPct, 2, '%')}
                          </strong>
                          {row.weightPct != null ? ` · 占比 ${row.weightPct.toFixed(1)}%` : ''}
                        </span>
                      )}
                      {row.targetBuyPrice != null && (
                        <span>
                          击球价 <strong>{fmtPrice(row.targetBuyPrice, row.assetType)}</strong>
                          {row.distanceToTargetPct != null && (
                            <em
                              className={
                                row.reachedTarget || row.distanceToTargetPct <= 3 ? 'is-up' : ''
                              }
                            >
                              {' '}
                              ({row.reachedTarget ? '已到价' : `距 ${fmtSigned(row.distanceToTargetPct, 1, '%')}`})
                            </em>
                          )}
                        </span>
                      )}
                      {row.positionLabel && row.positionKey !== 'UNKNOWN' && (
                        <span className="mp-mywatch-diag">{row.positionLabel}</span>
                      )}
                      {row.trendLabel && row.trendKey !== 'UNKNOWN' && (
                        <span className="mp-mywatch-diag">{row.trendLabel}</span>
                      )}
                      {row.livePrice == null && (
                        <span className="mp-mywatch-diag is-warn">行情待更新</span>
                      )}
                    </div>

                    <div className="mp-mywatch-actions">
                      <button
                        type="button"
                        className="mp-mywatch-act-btn is-primary"
                        onClick={() => onOpenKline(row, filteredSorted)}
                        title={`打开 ${row.name}（${row.rawCode}）专业 K 线终端，支持画布锚定设击球价与到价提醒`}
                      >
                        看K线 / 设提醒
                      </button>
                      <Link
                        to={`/code-lookup?code=${encodeURIComponent(row.rawCode)}`}
                        className="mp-mywatch-act-btn"
                      >
                        代码查询 →
                      </Link>
                    </div>
                  </div>
                ))}
              </div>

              {filteredSorted.length > 6 && (
                <div className="mp-mywatch-more-row">
                  <button
                    type="button"
                    className="mp-mywatch-toggle"
                    onClick={() => setShowAll(v => !v)}
                  >
                    {showAll
                      ? '收起至前 6 只 ▴'
                      : `展开全部 ${filteredSorted.length} 只个人股票与 ETF ▾`}
                  </button>
                </div>
              )}
            </>
          )}
        </div>
      )}
    </section>
  )
}
