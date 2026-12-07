import { useEffect, useState } from 'react'
import { Link } from 'react-router-dom'
import { useAuth } from '../../context/AuthContext'
import { IconChevronDown } from '../../components/Icons'
import api from '../../utils/api'
import {
  INVESTMENT_SYNC_EVENT,
  isInCompareBasket,
  isInWatchlistEtf,
  isValidEtfCode,
  readCompareBasket,
  toggleCompareEntry,
  toggleWatchlistEtf,
  type CompareEntry,
} from '../../utils/investmentStore'

// =====================================================================
// 类型契约
// =====================================================================

interface IndustryRow {
  industry: string
  stockCount: number
  totalMarketCapYi: number | null
  marketCapSharePct: number | null
  marketCapShareDeltaPct: number | null
  medianRoe: number | null
  medianRevenueGrowth: number | null
  medianProfitGrowth: number | null
  dualExpandingRatioPct: number | null
  medianPeTtm: number | null
  medianChange60d: number | null
  medianYtdChange: number | null
  stage: 'EXPANDING' | 'DIVERGENT_RECOVERING' | 'STEADY' | 'CONTRACTION_RISK' | string
  stageLabel: string
  factNote: string
}

interface IndustryRadarView {
  snapshotTradeDate: string | null
  baselineTradeDate: string | null
  totalScannedStocks: number
  industryCount: number
  expandingCount: number
  contractionCount: number
  industries: IndustryRow[]
  contractionIndustries: string[]
  disclaimer: string
}

interface ThresholdAlertItem {
  indexCode: string
  indexName: string
  etfCode: string | null
  etfName: string | null
  kind: 'LOW_STABILIZING' | 'LOW_VALUATION' | 'HIGH_VALUATION' | 'CONTRACTION_WARN' | string
  kindLabel: string
  peTtm: number | null
  pePercentile: number | null
  valuationSource: string | null
  pricePercentile1Y: number | null
  vsMa20Pct: number | null
  threeYearCagr: number | null
  asOf: string | null
  detailNote: string
}

interface ThresholdRadarView {
  evaluatedDate: string
  checkedFunds: number
  items: ThresholdAlertItem[]
  disclaimer: string
}

interface ReviewBucketSummary {
  group: string
  groupLabel: string
  totalCount: number
  pricedCount: number
  avgReturnPct: number | null
  medianReturnPct: number | null
  positiveRatioPct: number | null
  beatBenchmarkRatioPct: number | null
}

interface ReviewCandidateOutcome {
  code: string
  name: string
  group: string
  groupLabel: string
  snapshotPrice: number | null
  latestPrice: number | null
  latestAsOf: string | null
  returnPct: number | null
  excessVsBenchmarkPct: number | null
  statusNote: string | null
}

interface HistoryReviewView {
  historyId: number
  scannedAt: string
  scanDate: string | null
  benchmarkLabel: string
  benchmarkSnapshotPrice: number | null
  benchmarkLatestPrice: number | null
  benchmarkLatestAsOf: string | null
  benchmarkReturnPct: number | null
  buckets: ReviewBucketSummary[]
  items: ReviewCandidateOutcome[]
  disclaimer: string
}

function fmtNum(v: number | null | undefined, digits = 1): string {
  if (v === null || v === undefined || Number.isNaN(v)) return '—'
  return v.toFixed(digits)
}

function fmtSignedPct(v: number | null | undefined, digits = 1): string {
  if (v === null || v === undefined || Number.isNaN(v)) return '—'
  return `${v > 0 ? '+' : ''}${v.toFixed(digits)}%`
}

function industryBadgeCls(stage: string) {
  switch (stage) {
    case 'EXPANDING':
      return 'stage-low'
    case 'DIVERGENT_RECOVERING':
      return 'stage-mid'
    case 'CONTRACTION_RISK':
      return 'stage-caution'
    default:
      return 'stage-muted'
  }
}

function alertBadgeCls(kind: string) {
  switch (kind) {
    case 'LOW_STABILIZING':
    case 'LOW_VALUATION':
      return 'stage-low'
    case 'HIGH_VALUATION':
      return 'stage-high'
    case 'CONTRACTION_WARN':
      return 'stage-caution'
    default:
      return 'stage-muted'
  }
}

// =====================================================================
// 1. 顶部对比篮子悬浮快捷条
// =====================================================================

export function CompareDockStrip() {
  const { user } = useAuth()
  const [basket, setBasket] = useState<CompareEntry[]>(() => readCompareBasket(user?.id))

  useEffect(() => {
    const sync = () => setBasket(readCompareBasket(user?.id))
    sync()
    window.addEventListener('storage', sync)
    window.addEventListener(INVESTMENT_SYNC_EVENT, sync)
    return () => {
      window.removeEventListener('storage', sync)
      window.removeEventListener(INVESTMENT_SYNC_EVENT, sync)
    }
  }, [user?.id])

  if (basket.length === 0) return null

  return (
    <div className="stockpick-compare-dock" role="region" aria-label="已选 PK 对比篮子">
      <div className="stockpick-compare-dock-left">
        <strong>并排 PK 对比篮（{basket.length}/4）：</strong>
        {basket.map(item => (
          <span key={item.code} className="stockpick-badge stage-mid">
            {item.name ? `${item.name} (${item.code})` : item.code}
          </span>
        ))}
      </div>
      <Link to="/code-lookup?compare=1" className="stockpick-detail-link">
        前往代码查询横向并排 PK →
      </Link>
    </div>
  )
}

// =====================================================================
// 2. 卡片底部跨模块快捷动作（加观察自选 + 加 PK 对比）
// =====================================================================

export function CardQuickActions({
  code,
  name,
  assetType,
}: {
  code: string
  name?: string | null
  assetType: 'STOCK' | 'ETF'
}) {
  const { user } = useAuth()
  const [, setTick] = useState(0)

  useEffect(() => {
    const sync = () => setTick(v => v + 1)
    window.addEventListener('storage', sync)
    window.addEventListener(INVESTMENT_SYNC_EVENT, sync)
    return () => {
      window.removeEventListener('storage', sync)
      window.removeEventListener(INVESTMENT_SYNC_EVENT, sync)
    }
  }, [])

  const isEtf = assetType === 'ETF' && isValidEtfCode(code)
  const inWatch = isEtf ? isInWatchlistEtf(user?.id, code) : false
  const inCompare = isInCompareBasket(user?.id, code)

  return (
    <div className="stockpick-quick-actions">
      {isEtf && (
        <button
          type="button"
          className={`stockpick-filter-chip ${inWatch ? 'on' : ''}`}
          onClick={() => toggleWatchlistEtf(user?.id, code)}
        >
          {inWatch ? '★ 已在市场观察' : '☆ 加市场观察'}
        </button>
      )}
      <button
        type="button"
        className={`stockpick-filter-chip ${inCompare ? 'on' : ''}`}
        onClick={() => toggleCompareEntry(user?.id, { code, name: name ?? null, assetType })}
      >
        {inCompare ? '✓ 已在 PK 对比' : '+ 加入 PK 对比'}
      </button>
    </div>
  )
}

// =====================================================================
// 3. 本地零外呼「核心指数池阈值观察 + 行业经营截面汇总」双模面板
// =====================================================================

export function ScreenerRadarPanel({
  excludedIndustries,
  onExcludeIndustries,
}: {
  excludedIndustries: string[]
  onExcludeIndustries: (industries: string[]) => void
}) {
  const [open, setOpen] = useState(false)
  const [tab, setTab] = useState<'THRESHOLD' | 'INDUSTRY'>('THRESHOLD')
  const [thresholdData, setThresholdData] = useState<ThresholdRadarView | null>(null)
  const [industryData, setIndustryData] = useState<IndustryRadarView | null>(null)
  const [loading, setLoading] = useState(false)

  useEffect(() => {
    if (!open || (thresholdData && industryData)) return
    let active = true
    setLoading(true)
    Promise.allSettled([
      api.get('/stock-screener/threshold-radar'),
      api.get('/stock-screener/industry-momentum'),
    ])
      .then(([thRes, indRes]) => {
        if (!active) return
        if (thRes.status === 'fulfilled' && thRes.value.data?.code === 200) {
          setThresholdData(thRes.value.data.data as ThresholdRadarView)
        }
        if (indRes.status === 'fulfilled' && indRes.value.data?.code === 200) {
          setIndustryData(indRes.value.data.data as IndustryRadarView)
        }
      })
      .finally(() => {
        if (active) setLoading(false)
      })
    return () => {
      active = false
    }
  }, [open, thresholdData, industryData])

  const contractionList = industryData?.contractionIndustries ?? []
  const allContractionExcluded =
    contractionList.length > 0 && contractionList.every(ind => excludedIndustries.includes(ind))

  return (
    <section className={`market-watch-section stockpick-radar-panel ${open ? '' : 'is-collapsed'}`}>
      <div className="market-watch-section-header">
        <div>
          <div className="stockpick-radar-head-title">
            <h3>本地阈值观察与行业经营截面</h3>
            <span className="stockpick-radar-pill">零外呼读本地库</span>
          </div>
          <span>无需触发实时扫描即可查看池内 ETF 客观阈值跨线状态与全市场行业当期扩张 / 收缩截面</span>
        </div>
        <button
          type="button"
          className={`stockpick-radar-toggle-btn ${open ? 'is-open' : ''}`}
          onClick={() => setOpen(v => !v)}
        >
          <span>{open ? '收起观察面板' : '展开本地雷达'}</span>
          <IconChevronDown size={14} />
        </button>
      </div>

      {open && (
        <>
          <div className="stockpick-radar-tabs" role="tablist">
            <button
              type="button"
              role="tab"
              aria-selected={tab === 'THRESHOLD'}
              className={`stockpick-filter-chip ${tab === 'THRESHOLD' ? 'on' : ''}`}
              onClick={() => setTab('THRESHOLD')}
            >
              核心指数池阈值观察{thresholdData ? ` (${thresholdData.items.length})` : ''}
            </button>
            <button
              type="button"
              role="tab"
              aria-selected={tab === 'INDUSTRY'}
              className={`stockpick-filter-chip ${tab === 'INDUSTRY' ? 'on' : ''}`}
              onClick={() => setTab('INDUSTRY')}
            >
              全市场行业经营截面{industryData ? ` (${industryData.industryCount})` : ''}
            </button>
          </div>

          {loading ? (
            <p className="stockpick-note">正在读取本地预取库与估值历史…</p>
          ) : tab === 'THRESHOLD' ? (
            !thresholdData || thresholdData.items.length === 0 ? (
              <p className="stockpick-note">
                当前本地库已检查 {thresholdData?.checkedFunds ?? 0} 个指数，暂无触发极值分位或低位企稳边界的条目（待估值与日线同步后自动更新）。
              </p>
            ) : (
              <>
                <div className="stockpick-radar-grid">
                  {thresholdData.items.map(item => (
                    <div key={`${item.indexCode}-${item.kind}`} className="stockpick-radar-item">
                      <div className="stockpick-radar-item-head">
                        <strong>
                          {item.etfName || item.indexName}
                          {item.etfCode && <span className="stockpick-code">{item.etfCode}</span>}
                        </strong>
                        <span className={`stockpick-badge ${alertBadgeCls(item.kind)}`}>{item.kindLabel}</span>
                      </div>
                      <p className="stockpick-note">{item.detailNote}</p>
                      <div className="stockpick-radar-item-foot">
                        <span>截止 {item.asOf || thresholdData.evaluatedDate}</span>
                        {item.etfCode && (
                          <Link to={`/code-lookup?code=${item.etfCode}`} className="stockpick-detail-link">
                            深度核对 →
                          </Link>
                        )}
                      </div>
                    </div>
                  ))}
                </div>
                <p className="stockpick-note">{thresholdData.disclaimer}</p>
              </>
            )
          ) : !industryData || industryData.industries.length === 0 ? (
            <p className="stockpick-note">
              本地预取快照尚未写入（盘后预取任务或管理员首次运行一次筛选后即可生成全行业截面）。
            </p>
          ) : (
            <>
              <div className="stockpick-radar-summary-bar">
                <span>
                  快照日 <b>{industryData.snapshotTradeDate || '—'}</b>
                  {industryData.baselineTradeDate ? `（对比基期 ${industryData.baselineTradeDate}）` : ''} · 覆盖{' '}
                  <b>{industryData.totalScannedStocks}</b> 只非 ST 个股 · 共 <b>{industryData.industryCount}</b> 个行业（当期扩张{' '}
                  <b>{industryData.expandingCount}</b> 个 / 当期收缩风险 <b>{industryData.contractionCount}</b> 个）
                </span>
                {contractionList.length > 0 && (
                  <button
                    type="button"
                    className={`stockpick-filter-chip ${allContractionExcluded ? 'on' : ''}`}
                    onClick={() => {
                      if (allContractionExcluded) {
                        onExcludeIndustries(excludedIndustries.filter(x => !contractionList.includes(x)))
                      } else {
                        onExcludeIndustries(Array.from(new Set([...excludedIndustries, ...contractionList])))
                      }
                    }}
                  >
                    {allContractionExcluded
                      ? `✓ 已将 ${contractionList.length} 个收缩风险行业列入排除`
                      : `一键将 ${contractionList.length} 个当期收缩风险行业列入排除条件`}
                  </button>
                )}
              </div>

              <div className="stockpick-table-scroll">
                <table className="stockpick-radar-table">
                  <thead>
                    <tr>
                      <th>行业</th>
                      <th>当期截面状态</th>
                      <th>样本数</th>
                      <th>市值权重(较基期)</th>
                      <th>中位ROE</th>
                      <th>中位营收同比</th>
                      <th>中位净利同比</th>
                      <th>盈利双正占比</th>
                      <th>中位60日涨跌</th>
                      <th>筛选排除</th>
                    </tr>
                  </thead>
                  <tbody>
                    {industryData.industries.map(row => {
                      const excluded = excludedIndustries.includes(row.industry)
                      return (
                        <tr key={row.industry}>
                          <td>
                            <b>{row.industry}</b>
                          </td>
                          <td>
                            <span className={`stockpick-badge ${industryBadgeCls(row.stage)}`} title={row.factNote}>
                              {row.stageLabel}
                            </span>
                          </td>
                          <td>{row.stockCount}</td>
                          <td>
                            {row.marketCapSharePct != null ? `${fmtNum(row.marketCapSharePct, 2)}%` : '—'}
                            {row.marketCapShareDeltaPct != null
                              ? ` (${fmtSignedPct(row.marketCapShareDeltaPct, 2)})`
                              : ''}
                          </td>
                          <td>{row.medianRoe != null ? `${fmtNum(row.medianRoe, 1)}%` : '—'}</td>
                          <td>{fmtSignedPct(row.medianRevenueGrowth, 1)}</td>
                          <td>{fmtSignedPct(row.medianProfitGrowth, 1)}</td>
                          <td>{row.dualExpandingRatioPct != null ? `${fmtNum(row.dualExpandingRatioPct, 1)}%` : '—'}</td>
                          <td>{fmtSignedPct(row.medianChange60d, 1)}</td>
                          <td>
                            <button
                              type="button"
                              className={`stockpick-filter-chip ${excluded ? 'on' : ''}`}
                              onClick={() =>
                                onExcludeIndustries(
                                  excluded
                                    ? excludedIndustries.filter(x => x !== row.industry)
                                    : [...excludedIndustries, row.industry],
                                )
                              }
                            >
                              {excluded ? '已排除' : '排除'}
                            </button>
                          </td>
                        </tr>
                      )
                    })}
                  </tbody>
                </table>
              </div>
              <p className="stockpick-note">{industryData.disclaimer}</p>
            </>
          )}
        </>
      )}
    </section>
  )
}

// =====================================================================
// 4. 筛选历史单条记录的「事后复盘回看（至今表现 vs 沪深300）」内联组件
// =====================================================================

export function HistoryReviewTrigger({ historyId }: { historyId: number }) {
  const [open, setOpen] = useState(false)
  const [loading, setLoading] = useState(false)
  const [review, setReview] = useState<HistoryReviewView | null>(null)
  const [err, setErr] = useState('')

  const toggle = async () => {
    if (open) {
      setOpen(false)
      return
    }
    setOpen(true)
    if (review) return
    setLoading(true)
    setErr('')
    try {
      const res = await api.get(`/stock-screener/history/${historyId}/review`)
      if (res.data?.code === 200 && res.data.data) {
        setReview(res.data.data as HistoryReviewView)
      } else {
        setErr(res.data?.message || '未能读取该次历史回看数据')
      }
    } catch (e: unknown) {
      const msg = (e as { response?: { data?: { message?: string } } })?.response?.data?.message || '读取复盘数据异常'
      setErr(msg)
    } finally {
      setLoading(false)
    }
  }

  return (
    <div className="stockpick-review-wrap">
      <button type="button" className="stockpick-history-replay" onClick={toggle}>
        {open ? '收起至今表现回看' : '回看至今表现'}
      </button>

      {open && (
        <div className="stockpick-review-box">
          {loading ? (
            <p className="stockpick-note">正在用本地最新价格核对当时入选候选至今涨跌幅…</p>
          ) : err ? (
            <p className="stockpick-history-error">{err}</p>
          ) : review ? (
            <>
              <div className="stockpick-review-bench">
                <span>
                  快照记录日 <b>{review.scanDate || review.scannedAt}</b> · 对照基准 <b>{review.benchmarkLabel}</b> 同期表现：
                  <b>{fmtSignedPct(review.benchmarkReturnPct, 2)}</b>
                  {review.benchmarkLatestAsOf ? `（最新价截止 ${review.benchmarkLatestAsOf}）` : ''}
                </span>
              </div>

              {review.buckets.length > 0 && (
                <div className="stockpick-numbers" style={{ marginTop: 8 }}>
                  {review.buckets.map(b => (
                    <div key={b.group}>
                      <label>
                        {b.groupLabel}（已计价 {b.pricedCount}/{b.totalCount}）
                      </label>
                      <span>
                        均值 {fmtSignedPct(b.avgReturnPct, 2)} · 中位 {fmtSignedPct(b.medianReturnPct, 2)}
                        {b.beatBenchmarkRatioPct != null ? ` · 跑赢基准 ${fmtNum(b.beatBenchmarkRatioPct, 0)}%` : ''}
                      </span>
                    </div>
                  ))}
                </div>
              )}

              {review.items.length > 0 && (
                <div className="stockpick-table-scroll" style={{ marginTop: 8 }}>
                  <table className="stockpick-radar-table">
                    <thead>
                      <tr>
                        <th>分组</th>
                        <th>入选标的</th>
                        <th>快照当时价</th>
                        <th>本地最新价</th>
                        <th>至今变化</th>
                        <th>相对基准差</th>
                      </tr>
                    </thead>
                    <tbody>
                      {review.items.map(item => (
                        <tr key={`${item.group}-${item.code}`}>
                          <td>{item.groupLabel}</td>
                          <td>
                            <Link to={`/code-lookup?code=${item.code}`} className="stockpick-detail-link">
                              {item.name} ({item.code})
                            </Link>
                          </td>
                          <td>{item.snapshotPrice != null ? fmtNum(item.snapshotPrice, item.group === 'ETF' ? 3 : 2) : '—'}</td>
                          <td>
                            {item.latestPrice != null
                              ? fmtNum(item.latestPrice, item.group === 'ETF' ? 3 : 2)
                              : item.statusNote || '待同步'}
                          </td>
                          <td className={item.returnPct != null ? (item.returnPct > 0 ? 'sp-up' : item.returnPct < 0 ? 'sp-down' : '') : ''}>
                            {fmtSignedPct(item.returnPct, 2)}
                          </td>
                          <td>{fmtSignedPct(item.excessVsBenchmarkPct, 2)}</td>
                        </tr>
                      ))}
                    </tbody>
                  </table>
                </div>
              )}

              <p className="stockpick-note" style={{ marginTop: 8 }}>{review.disclaimer}</p>
            </>
          ) : null}
        </div>
      )}
    </div>
  )
}
