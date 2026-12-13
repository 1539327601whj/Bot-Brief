import { useCallback, useEffect, useState } from 'react'
import { Link } from 'react-router-dom'
import ReactMarkdown from 'react-markdown'
import EChart, { type ChartColors } from '../../components/EChart'
import { useTheme } from '../../context/ThemeContext'
import {
  createPortfolioAlert,
  deletePortfolioAlert,
  fetchPortfolioAnalytics,
  fetchPortfolioWeeklyReview,
  pushPortfolioWeeklyReview,
  simulatePortfolioWhatIf,
  togglePortfolioAlert,
  type HoldingView,
  type PortfolioAnalyticsView,
  type WeeklyReviewView,
  type WhatIfAdjustment,
  type WhatIfComparisonView,
} from '../../api/portfolio'

interface Props {
  holdings: HoldingView[]
  readOnly: boolean
  refreshTick: number
  onNotify: (msg: string) => void
  onError: (msg: string) => void
}

type TabKey = 'nav' | 'trades' | 'alerts' | 'whatif' | 'weekly'

const CONDITION_OPTIONS = [
  { key: 'PRICE_BELOW', label: '现价跌破（元）' },
  { key: 'PRICE_ABOVE', label: '现价涨破（元）' },
  { key: 'PE_PCT_BELOW', label: 'PE 分位低于（%）' },
  { key: 'PREMIUM_BELOW', label: 'IOPV 溢价回落至（%）' },
  { key: 'PREMIUM_ABOVE', label: 'IOPV 溢价高于（%）' },
  { key: 'PNL_PCT_BELOW', label: '累计浮亏触及（%）' },
  { key: 'PNL_PCT_ABOVE', label: '累计浮盈达到（%）' },
]

const QUICK_ADD_ETFS = [
  { code: '512890', name: '红利低波ETF', group: 'dividend' },
  { code: '510300', name: '沪深300ETF', group: 'csi300' },
  { code: '518880', name: '黄金ETF', group: 'gold' },
  { code: '513100', name: '纳指ETF', group: 'overseas' },
]

function signedPct(v: number | null | undefined): string {
  if (v == null || !Number.isFinite(v)) return '--'
  return `${v > 0 ? '+' : ''}${v.toFixed(2)}%`
}

function signedMoney(v: number | null | undefined): string {
  if (v == null || !Number.isFinite(v)) return '--'
  return `${v > 0 ? '+' : v < 0 ? '-' : ''}¥${Math.abs(v).toLocaleString('zh-CN', { minimumFractionDigits: 2, maximumFractionDigits: 2 })}`
}

export default function PortfolioAnalyticsSection({ holdings, readOnly, refreshTick, onNotify, onError }: Props) {
  const { theme } = useTheme()
  const [tab, setTab] = useState<TabKey>('nav')
  const [analytics, setAnalytics] = useState<PortfolioAnalyticsView | null>(null)
  const [loading, setLoading] = useState(false)

  // 条件预警表单
  const [alertCode, setAlertCode] = useState<string>('')
  const [alertCond, setAlertCond] = useState<string>('PRICE_BELOW')
  const [alertThreshold, setAlertThreshold] = useState<string>('')
  const [alertNote, setAlertNote] = useState<string>('')
  const [savingAlert, setSavingAlert] = useState(false)

  // What-If 调仓沙盘
  const [deltaSharesByCode, setDeltaSharesByCode] = useState<Record<string, number>>({})
  const [newEtfCode, setNewEtfCode] = useState<string>('512890')
  const [newEtfAmount, setNewEtfAmount] = useState<string>('')
  const [simResult, setSimResult] = useState<WhatIfComparisonView | null>(null)
  const [simulating, setSimulating] = useState(false)

  // 周度复盘报告（ADR-031）
  const [weeklyData, setWeeklyData] = useState<WeeklyReviewView | null>(null)
  const [weeklyLoading, setWeeklyLoading] = useState(false)
  const [weeklyPushing, setWeeklyPushing] = useState(false)

  const loadWeeklyReview = useCallback(
    async (useAi = false) => {
      setWeeklyLoading(true)
      onError('')
      try {
        const res = await fetchPortfolioWeeklyReview(useAi)
        setWeeklyData(res)
        if (useAi) {
          onNotify(res.aiGenerated ? 'DeepSeek 已生成本周深度实盘复盘周报' : '已生成本周规则版实盘复盘周报')
        }
      } catch (err) {
        onError(err instanceof Error ? err.message : '加载实盘周报失败')
      } finally {
        setWeeklyLoading(false)
      }
    },
    [onError, onNotify],
  )

  useEffect(() => {
    if (tab === 'weekly' && !weeklyData && !weeklyLoading) {
      void loadWeeklyReview(false)
    }
  }, [tab, weeklyData, weeklyLoading, loadWeeklyReview])

  async function handlePushWeekly() {
    setWeeklyPushing(true)
    onError('')
    try {
      const res = await pushPortfolioWeeklyReview()
      const totalCh = (res.sentChannels ?? 0) + (res.failedChannels ?? 0)
      onNotify(`实盘复盘周报已推送（成功 ${res.sentChannels}/${totalCh} 个渠道）`)
    } catch (err) {
      onError(err instanceof Error ? err.message : '推送实盘周报失败')
    } finally {
      setWeeklyPushing(false)
    }
  }

  const loadAnalytics = useCallback(async () => {
    setLoading(true)
    try {
      const data = await fetchPortfolioAnalytics(90)
      setAnalytics(data)
    } catch {
      // 容错不打断主页面
    } finally {
      setLoading(false)
    }
  }, [])

  useEffect(() => {
    loadAnalytics()
  }, [loadAnalytics, refreshTick])

  useEffect(() => {
    if (!alertCode && holdings.length > 0) {
      setAlertCode(holdings[0].rawCode)
    }
  }, [holdings, alertCode])

  const buildNavChartOption = useCallback(
    (colors: ChartColors) => {
      const curve = analytics?.navCurve ?? []
      const dates = curve.map((p) => p.tradeDate.slice(5))
      return {
        tooltip: { trigger: 'axis' as const },
        legend: {
          data: ['我的实盘收益率(%)', '沪深300基准(%)'],
          bottom: 0,
          textStyle: { color: colors.muted },
        },
        grid: { left: 48, right: 20, top: 20, bottom: 36 },
        xAxis: { type: 'category' as const, data: dates, axisLabel: { color: colors.muted } },
        yAxis: {
          type: 'value' as const,
          axisLabel: { formatter: '{value}%', color: colors.muted },
          splitLine: { lineStyle: { color: colors.border, opacity: 0.45 } },
        },
        series: [
          {
            name: '我的实盘收益率(%)',
            type: 'line' as const,
            smooth: true,
            data: curve.map((p) => p.portfolioCumReturnPct),
            itemStyle: { color: colors.teal },
            lineStyle: { width: 2.5, color: colors.teal },
            symbolSize: 6,
          },
          {
            name: '沪深300基准(%)',
            type: 'line' as const,
            smooth: true,
            data: curve.map((p) => p.csi300CumReturnPct),
            itemStyle: { color: colors.accent },
            lineStyle: { width: 2, type: 'dashed' as const, color: colors.accent },
            symbolSize: 5,
          },
        ],
      }
    },
    [analytics],
  )

  async function handleCreateAlert(e: React.FormEvent) {
    e.preventDefault()
    const num = Number(alertThreshold)
    if (!alertCode.trim() || !Number.isFinite(num)) {
      onError('请选择标的并输入有效的触发阈值数字')
      return
    }
    const matched = holdings.find((h) => h.rawCode === alertCode.trim())
    setSavingAlert(true)
    onError('')
    try {
      await createPortfolioAlert({
        rawCode: alertCode.trim(),
        name: matched?.name || alertCode.trim(),
        conditionType: alertCond,
        thresholdValue: num,
        note: alertNote.trim() || undefined,
      })
      setAlertThreshold('')
      setAlertNote('')
      onNotify('已添加单标的条件预警闹钟，盘中命中将自动推送提醒')
      await loadAnalytics()
    } catch (err) {
      onError(err instanceof Error ? err.message : '创建预警失败')
    } finally {
      setSavingAlert(false)
    }
  }

  async function handleToggleAlert(id: number, enabled: boolean) {
    try {
      await togglePortfolioAlert(id, enabled)
      await loadAnalytics()
    } catch (err) {
      onError(err instanceof Error ? err.message : '切换预警失败')
    }
  }

  async function handleDeleteAlert(id: number) {
    try {
      await deletePortfolioAlert(id)
      onNotify('已移除该条件预警')
      await loadAnalytics()
    } catch (err) {
      onError(err instanceof Error ? err.message : '删除预警失败')
    }
  }

  async function handleRunWhatIf() {
    const adjs: WhatIfAdjustment[] = []
    for (const [code, delta] of Object.entries(deltaSharesByCode)) {
      if (delta && delta !== 0) {
        adjs.push({ rawCode: code, deltaShares: delta })
      }
    }
    const buyAmt = Number(newEtfAmount)
    if (newEtfCode && Number.isFinite(buyAmt) && buyAmt > 0) {
      const preset = QUICK_ADD_ETFS.find((e) => e.code === newEtfCode)
      adjs.push({
        rawCode: newEtfCode,
        name: preset?.name,
        assetGroup: preset?.group,
        deltaAmountYuan: buyAmt,
      })
    }
    if (adjs.length === 0) {
      onError('请先调整至少一只持仓的增减份额，或填写拟新买入 ETF 金额')
      return
    }
    setSimulating(true)
    onError('')
    try {
      const res = await simulatePortfolioWhatIf(adjs)
      setSimResult(res)
    } catch (err) {
      onError(err instanceof Error ? err.message : '模拟推演失败')
    } finally {
      setSimulating(false)
    }
  }

  const triggeredCount = (analytics?.alerts ?? []).filter((a) => a.currentlyTriggered).length

  return (
    <section className="pf-card pf-analytics-card" aria-label="实盘复盘、交易流水、条件预警与调仓沙盘">
      <div className="pf-card-head">
        <div>
          <h3 className="pf-card-title">实盘复盘中心 · 净值曲线 / 自动流水 / 条件预警 / 调仓沙盘</h3>
          <p className="pf-kpi-sub">
            每日收盘自动留存账户净值与沪深300基准对比，同花顺每次同步自动识别加减仓流水，下单前可用沙盘推演相关系数与攻守变化。
          </p>
        </div>
        <div className="pf-analytics-tabs">
          <button type="button" className={`pf-tab-btn ${tab === 'nav' ? 'active' : ''}`} onClick={() => setTab('nav')}>
            净值曲线与归因
          </button>
          <button type="button" className={`pf-tab-btn ${tab === 'trades' ? 'active' : ''}`} onClick={() => setTab('trades')}>
            自动交易流水（{analytics?.tradeLogs.length ?? 0}）
          </button>
          <button type="button" className={`pf-tab-btn ${tab === 'alerts' ? 'active' : ''}`} onClick={() => setTab('alerts')}>
            条件预警闹钟（{analytics?.alerts.length ?? 0}）
            {triggeredCount > 0 && <span className="pf-alert-dot-badge">{triggeredCount} 触发</span>}
          </button>
          <button type="button" className={`pf-tab-btn ${tab === 'whatif' ? 'active' : ''}`} onClick={() => setTab('whatif')}>
            调仓沙盘推演
          </button>
          <button type="button" className={`pf-tab-btn ${tab === 'weekly' ? 'active' : ''}`} onClick={() => setTab('weekly')}>
            周度复盘周报
          </button>
        </div>
      </div>

      {/* Tab 1: 净值曲线 vs 沪深300 & 盈亏归因 */}
      {tab === 'nav' && (
        <div className="pf-an-pane">
          {loading && !analytics ? (
            <div className="pf-empty">正在加载实盘净值复盘数据…</div>
          ) : (
            <>
              <div className="pf-an-kpi-row">
                <div className="pf-an-mini-kpi">
                  <span>区间实盘累计收益</span>
                  <strong className={`tabular-nums ${(analytics?.latestPortfolioReturnPct ?? 0) >= 0 ? 'pf-up' : 'pf-down'}`}>
                    {signedPct(analytics?.latestPortfolioReturnPct)}
                  </strong>
                </div>
                <div className="pf-an-mini-kpi">
                  <span>同期沪深300基准</span>
                  <strong className="tabular-nums">{signedPct(analytics?.latestCsi300ReturnPct)}</strong>
                </div>
                <div className="pf-an-mini-kpi">
                  <span>跑赢 / 跑输大盘（超额）</span>
                  <strong className={`tabular-nums ${(analytics?.latestExcessReturnPct ?? 0) >= 0 ? 'pf-up' : 'pf-down'}`}>
                    {signedPct(analytics?.latestExcessReturnPct)}
                  </strong>
                </div>
                <div className="pf-an-mini-kpi">
                  <span>记录区间最大回撤</span>
                  <strong className="tabular-nums pf-down">{signedPct(analytics?.maxDrawdownPct)}</strong>
                </div>
                <div className="pf-an-mini-kpi">
                  <span>已沉淀净值天数</span>
                  <strong className="tabular-nums">{analytics?.snapshotDays ?? 0} 天</strong>
                </div>
              </div>

              {(analytics?.navCurve.length ?? 0) >= 1 ? (
                <div className="pf-an-chart-wrap">
                  <EChart
                    buildOption={buildNavChartOption}
                    theme={theme}
                    height={260}
                    ariaLabel="个人实盘与沪深300收益率对比曲线"
                  />
                  {(analytics?.navCurve.length ?? 0) < 2 && (
                    <p className="pf-kpi-sub" style={{ textAlign: 'center', marginTop: 6 }}>
                      已拍下今日首日净值快照点；下周一起每个交易日 15:20 将自动累计记录，自动绘出连续对比曲线。
                    </p>
                  )}
                </div>
              ) : (
                <div className="pf-empty">导入持仓后将自动每日 15:20 留存净值快照并对比沪深 300 收益曲线。</div>
              )}

              {/* 单标的累计盈亏贡献排行 */}
              {analytics && analytics.pnlContributions.length > 0 && (
                <div>
                  <h4 className="pf-sub-heading">单只持仓累计盈亏贡献排行（一目了然谁赚谁亏）</h4>
                  <div className="pf-contrib-list">
                    {analytics.pnlContributions.map((c) => (
                      <div key={c.rawCode} className="pf-contrib-row">
                        <div className="pf-contrib-name">
                          <Link to={`/code-lookup?code=${c.rawCode}`} className="pf-code-link">
                            <strong>{c.name}</strong>
                          </Link>
                          <span className="pf-kpi-sub tabular-nums">
                            {c.rawCode} · 占比 {c.weightPct?.toFixed(1)}%
                          </span>
                        </div>
                        <div className={`pf-contrib-val tabular-nums ${c.pnlAmount >= 0 ? 'pf-up' : 'pf-down'}`}>
                          <strong>{signedMoney(c.pnlAmount)}</strong>
                          <span>（{signedPct(c.pnlPct)}）</span>
                        </div>
                      </div>
                    ))}
                  </div>
                </div>
              )}
            </>
          )}
        </div>
      )}

      {/* Tab 2: 同花顺同步自动 diff 交易流水 */}
      {tab === 'trades' && (
        <div className="pf-an-pane">
          {analytics && analytics.tradeLogs.length > 0 ? (
            <div className="pf-table-wrap">
              <table className="pf-table">
                <thead>
                  <tr>
                    <th>日期</th>
                    <th>标的</th>
                    <th>变动类型</th>
                    <th className="pf-num">份额变动</th>
                    <th className="pf-num">前后份额</th>
                    <th className="pf-num">参考均价 / 估算额</th>
                    <th>来源与摘要</th>
                  </tr>
                </thead>
                <tbody>
                  {analytics.tradeLogs.map((t) => (
                    <tr key={t.id}>
                      <td className="tabular-nums">{t.tradeDate}</td>
                      <td>
                        <strong>{t.name}</strong> <span className="pf-kpi-sub">{t.rawCode}</span>
                      </td>
                      <td>
                        <span className={`pf-tag ${t.deltaShares > 0 ? 'pf-tag-high' : 'pf-tag-low'}`}>
                          {t.actionLabel}
                        </span>
                      </td>
                      <td className={`pf-num tabular-nums ${t.deltaShares > 0 ? 'pf-up' : 'pf-down'}`}>
                        {t.deltaShares > 0 ? `+${t.deltaShares}` : t.deltaShares}
                      </td>
                      <td className="pf-num tabular-nums">
                        {t.beforeShares} → {t.afterShares}
                      </td>
                      <td className="pf-num tabular-nums">
                        {t.refPrice != null ? `¥${t.refPrice.toFixed(3)}` : '--'}
                        <div className="pf-kpi-sub">{t.estAmount != null ? `≈¥${t.estAmount.toFixed(0)}` : ''}</div>
                      </td>
                      <td className="pf-kpi-sub">
                        [{t.syncSource}] {t.note}
                      </td>
                    </tr>
                  ))}
                </tbody>
              </table>
            </div>
          ) : (
            <div className="pf-empty">
              暂无自动交易变动记录。每次您从同花顺重新导入持仓或手工增删份额时，系统会自动比对前后差异并生成加仓/减仓/清仓流水，无需手工记账。
            </div>
          )}
        </div>
      )}

      {/* Tab 3: 单标的条件预警闹钟 */}
      {tab === 'alerts' && (
        <div className="pf-an-pane">
          {!readOnly && (
            <form className="pf-alert-form" onSubmit={handleCreateAlert}>
              <select
                className="pf-input"
                value={alertCode}
                onChange={(e) => setAlertCode(e.target.value)}
                aria-label="选择预警标的"
              >
                {holdings.map((h) => (
                  <option key={h.rawCode} value={h.rawCode}>
                    {h.name}（{h.rawCode} · 现价 {h.livePrice?.toFixed(3) ?? '--'}）
                  </option>
                ))}
              </select>
              <select
                className="pf-input"
                value={alertCond}
                onChange={(e) => setAlertCond(e.target.value)}
                aria-label="选择预警条件"
              >
                {CONDITION_OPTIONS.map((c) => (
                  <option key={c.key} value={c.key}>
                    {c.label}
                  </option>
                ))}
              </select>
              <input
                type="number"
                step="0.001"
                className="pf-input"
                placeholder="触发阈值（如 0.85 或 15）"
                value={alertThreshold}
                onChange={(e) => setAlertThreshold(e.target.value)}
                required
              />
              <input
                type="text"
                className="pf-input"
                placeholder="备注纪律（如：跌破则分批补底仓）"
                value={alertNote}
                onChange={(e) => setAlertNote(e.target.value)}
              />
              <button type="submit" className="pf-btn pf-btn-primary" disabled={savingAlert || holdings.length === 0}>
                {savingAlert ? '保存中…' : '+ 添加条件预警'}
              </button>
            </form>
          )}

          {analytics && analytics.alerts.length > 0 ? (
            <div className="pf-alert-grid">
              {analytics.alerts.map((a) => (
                <div key={a.id} className={`pf-alert-card ${a.currentlyTriggered ? 'is-triggered' : ''}`}>
                  <div className="pf-alert-card-head">
                    <div>
                      <strong>{a.name}</strong> <span className="pf-kpi-sub">{a.rawCode}</span>
                    </div>
                    <span className={`pf-tag ${a.currentlyTriggered ? 'pf-tag-high' : 'pf-tag-neutral'}`}>
                      {a.currentlyTriggered ? '已触达阈值' : a.enabled ? '盘中监控中' : '已暂停'}
                    </span>
                  </div>
                  <div className="pf-alert-rule">
                    {a.conditionLabel} <strong>{a.thresholdValue}</strong> · {a.statusText}
                  </div>
                  {a.note && <div className="pf-kpi-sub">备注：{a.note}</div>}
                  {!readOnly && (
                    <div className="pf-alert-actions">
                      <button
                        type="button"
                        className="pf-btn pf-btn-sm"
                        onClick={() => handleToggleAlert(a.id, !a.enabled)}
                      >
                        {a.enabled ? '暂停' : '启用'}
                      </button>
                      <button
                        type="button"
                        className="pf-btn pf-btn-sm pf-btn-danger"
                        onClick={() => handleDeleteAlert(a.id)}
                      >
                        删除
                      </button>
                    </div>
                  )}
                </div>
              ))}
            </div>
          ) : (
            <div className="pf-empty">
              尚未设置单标的条件预警。例如可给黄金 ETF 设「IOPV 溢价回落至 0.5%」、给中概互联设「现价跌破 0.85」，工作日盘中 10:30 / 14:15 自动巡检并推送。
            </div>
          )}
        </div>
      )}

      {/* Tab 4: What-If 调仓沙盘推演 */}
      {tab === 'whatif' && (
        <div className="pf-an-pane">
          <div className="pf-whatif-editor">
            <div className="pf-whatif-list">
              {holdings.map((h) => {
                const delta = deltaSharesByCode[h.rawCode] ?? 0
                return (
                  <div key={h.rawCode} className="pf-whatif-row">
                    <div className="pf-whatif-info">
                      <strong>{h.name}</strong>
                      <span className="pf-kpi-sub tabular-nums">
                        现持 {h.shares} 份 · 占比 {h.weightPct.toFixed(1)}%
                      </span>
                    </div>
                    <div className="pf-whatif-btns">
                      <button
                        type="button"
                        className="pf-btn pf-btn-sm"
                        onClick={() =>
                          setDeltaSharesByCode((p) => ({ ...p, [h.rawCode]: -Math.round(h.shares * 0.5) }))
                        }
                      >
                        减半
                      </button>
                      <button
                        type="button"
                        className="pf-btn pf-btn-sm"
                        onClick={() =>
                          setDeltaSharesByCode((p) => ({ ...p, [h.rawCode]: -h.shares }))
                        }
                      >
                        清仓
                      </button>
                      <button
                        type="button"
                        className="pf-btn pf-btn-sm"
                        onClick={() =>
                          setDeltaSharesByCode((p) => ({ ...p, [h.rawCode]: Math.round(h.shares * 0.3) }))
                        }
                      >
                        +30%
                      </button>
                      <input
                        type="number"
                        className="pf-input pf-whatif-input tabular-nums"
                        value={delta}
                        onChange={(e) =>
                          setDeltaSharesByCode((p) => ({ ...p, [h.rawCode]: Number(e.target.value) || 0 }))
                        }
                        aria-label={`${h.name}拟变动份额`}
                      />
                    </div>
                  </div>
                )
              })}
            </div>

            <div className="pf-whatif-add-bar">
              <span className="pf-kpi-sub">同时模拟新买入未持有 ETF（选填）：</span>
              <select className="pf-input" value={newEtfCode} onChange={(e) => setNewEtfCode(e.target.value)}>
                {QUICK_ADD_ETFS.map((e) => (
                  <option key={e.code} value={e.code}>
                    {e.name}（{e.code}）
                  </option>
                ))}
              </select>
              <input
                type="number"
                className="pf-input"
                placeholder="拟买入金额（元，如 5000）"
                value={newEtfAmount}
                onChange={(e) => setNewEtfAmount(e.target.value)}
              />
              <button
                type="button"
                className="pf-btn pf-btn-primary"
                disabled={simulating}
                onClick={handleRunWhatIf}
              >
                {simulating ? '推演计算中…' : '运行调仓沙盘对比'}
              </button>
              <button
                type="button"
                className="pf-btn"
                onClick={() => {
                  setDeltaSharesByCode({})
                  setNewEtfAmount('')
                  setSimResult(null)
                }}
              >
                重置
              </button>
            </div>
          </div>

          {simResult && (
            <div className="pf-whatif-result">
              <div className="pf-whatif-compare-grid">
                <div className="pf-whatif-box">
                  <h4>调仓前（现状）</h4>
                  <div>健康分：<strong className="tabular-nums">{simResult.before.healthScore}</strong></div>
                  <div>风格：<strong>{simResult.before.styleExposure.styleLabel}</strong></div>
                  <div className="pf-kpi-sub tabular-nums">
                    成长 {simResult.before.styleExposure.growthPct}% / 均衡 {simResult.before.styleExposure.balancedPct}% / 防守 {simResult.before.styleExposure.defensePct}%
                  </div>
                  <div>最高单标的占比：<strong className="tabular-nums">{simResult.before.maxSingleWeightPct}%（{simResult.before.topSingleName}）</strong></div>
                  <div>高相关持仓对（≥0.75）：<strong className="tabular-nums">{simResult.before.highCorrelationPairCount} 对</strong></div>
                </div>
                <div className="pf-whatif-box is-after">
                  <h4>
                    调仓后（模拟）
                    <span className={`pf-tag ${simResult.healthScoreDelta >= 0 ? 'pf-tag-low' : 'pf-tag-high'}`}>
                      健康分 {simResult.healthScoreDelta >= 0 ? `+${simResult.healthScoreDelta}` : simResult.healthScoreDelta}
                    </span>
                  </h4>
                  <div>健康分：<strong className="tabular-nums">{simResult.after.healthScore}</strong></div>
                  <div>风格：<strong>{simResult.after.styleExposure.styleLabel}</strong></div>
                  <div className="pf-kpi-sub tabular-nums">
                    成长 {simResult.after.styleExposure.growthPct}% / 均衡 {simResult.after.styleExposure.balancedPct}% / 防守 {simResult.after.styleExposure.defensePct}%
                  </div>
                  <div>最高单标的占比：<strong className="tabular-nums">{simResult.after.maxSingleWeightPct}%（{simResult.after.topSingleName}）</strong></div>
                  <div>高相关持仓对（≥0.75）：<strong className="tabular-nums">{simResult.after.highCorrelationPairCount} 对</strong></div>
                </div>
              </div>
              <ul className="pf-detail-list">
                {simResult.summaryNotes.map((n, i) => (
                  <li key={i}>{n}</li>
                ))}
              </ul>
            </div>
          )}
        </div>
      )}

      {/* Tab 5: 每周五实盘复盘周报 */}
      {tab === 'weekly' && (
        <div className="pf-an-pane">
          <div className="pf-card-head">
            <div>
              <h4 className="pf-sub-heading" style={{ margin: 0 }}>
                {weeklyData?.weekLabel || '本周实盘复盘周报'}
                {weeklyData?.aiGenerated && <span className="pf-tag pf-tag-low" style={{ marginLeft: 8 }}>✦ DeepSeek 精炼</span>}
              </h4>
              <span className="pf-kpi-sub">
                每个交易日周五 16:00 自动归档并推送至已绑定的推送渠道（含 TWR 防转账真实收益、调仓复盘与下周财经日程预警）
              </span>
            </div>
            <div style={{ display: 'flex', gap: 8, flexWrap: 'wrap' }}>
              <button
                type="button"
                className="pf-btn pf-btn-sm pf-btn-accent"
                disabled={weeklyLoading || readOnly}
                onClick={() => void loadWeeklyReview(true)}
              >
                {weeklyLoading ? '生成中…' : '✦ DeepSeek 深度润色周报'}
              </button>
              <button
                type="button"
                className="pf-btn pf-btn-sm pf-btn-primary"
                disabled={weeklyPushing || readOnly}
                onClick={() => void handlePushWeekly()}
              >
                {weeklyPushing ? '推送中…' : '立即推送本周周报'}
              </button>
            </div>
          </div>

          {weeklyLoading && !weeklyData ? (
            <div className="pf-empty">正在汇总本周 TWR 净值、盈亏贡献、调仓流水与下周重磅日程…</div>
          ) : weeklyData ? (
            <>
              <div className="pf-an-kpi-row">
                <div className="pf-an-mini-kpi">
                  <span>本周真实收益 (TWR)</span>
                  <strong className={`tabular-nums ${(weeklyData.weekReturnPct ?? 0) >= 0 ? 'pf-up' : 'pf-down'}`}>
                    {signedPct(weeklyData.weekReturnPct)}
                  </strong>
                </div>
                <div className="pf-an-mini-kpi">
                  <span>同期沪深300</span>
                  <strong className="tabular-nums">{signedPct(weeklyData.csi300WeekReturnPct)}</strong>
                </div>
                <div className="pf-an-mini-kpi">
                  <span>本周超额收益</span>
                  <strong className={`tabular-nums ${(weeklyData.excessReturnPct ?? 0) >= 0 ? 'pf-up' : 'pf-down'}`}>
                    {signedPct(weeklyData.excessReturnPct)}
                  </strong>
                </div>
                <div className="pf-an-mini-kpi">
                  <span>本周调仓笔数</span>
                  <strong className="tabular-nums">{weeklyData.weekTrades.length} 笔</strong>
                </div>
                <div className="pf-an-mini-kpi">
                  <span>当前健康分</span>
                  <strong className="tabular-nums">{weeklyData.healthScore} / 100</strong>
                </div>
              </div>

              <div className="pf-ai-box">
                <ReactMarkdown>{weeklyData.summaryMarkdown}</ReactMarkdown>
              </div>
              <p className="pf-kpi-sub">{weeklyData.disclaimer}</p>
            </>
          ) : (
            <div className="pf-empty">暂无周报数据，点击上方按钮即可生成本周复盘周报。</div>
          )}
        </div>
      )}
    </section>
  )
}
