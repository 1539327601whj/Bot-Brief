import { useEffect, useMemo, useState } from 'react'
import type { HoldingDisciplineItem, HoldingView } from '../../api/portfolio'

interface Props {
  holding: HoldingView | null
  disciplinePlan?: HoldingDisciplineItem | null
  totalAssets: number
  cashBalance: number
  maxSingleWeightPct: number
  onCreateQuickAlert?: (req: {
    rawCode: string
    name: string
    conditionType: string
    thresholdValue: number
    note: string
  }) => Promise<void>
  onClose: () => void
}

const QUICK_AMOUNTS = [1000, 2000, 3000, 5000, 10000]

export default function AddPositionCalcModal({
  holding,
  disciplinePlan,
  totalAssets,
  cashBalance,
  maxSingleWeightPct,
  onCreateQuickAlert,
  onClose,
}: Props) {
  const defaultPrice = holding?.livePrice && holding.livePrice > 0 ? holding.livePrice : holding?.avgCost ?? 1
  const [mode, setMode] = useState<'amount' | 'shares'>('amount')
  const [priceInput, setPriceInput] = useState<string>(defaultPrice.toFixed(4))
  const [amountInput, setAmountInput] = useState<string>('2000')
  const [sharesInput, setSharesInput] = useState<string>('1000')
  const [savingAlertKey, setSavingAlertKey] = useState<string | null>(null)
  const [alertFeedback, setAlertFeedback] = useState<string>('')

  useEffect(() => {
    if (!holding) return
    const nextPrice = holding.livePrice && holding.livePrice > 0 ? holding.livePrice : holding.avgCost
    setPriceInput(nextPrice.toFixed(4))
    setAlertFeedback('')
  }, [holding?.rawCode, holding?.livePrice, holding?.avgCost])

  async function handleQuickAlert(kind: 'price' | 'ma20') {
    if (!holding || !onCreateQuickAlert) return
    const parsedPrice = Number(priceInput)
    if (kind === 'price' && (!Number.isFinite(parsedPrice) || parsedPrice <= 0)) return
    setSavingAlertKey(kind)
    setAlertFeedback('')
    try {
      if (kind === 'price') {
        await onCreateQuickAlert({
          rawCode: holding.rawCode,
          name: holding.name,
          conditionType: 'PRICE_BELOW',
          thresholdValue: Number(parsedPrice.toFixed(4)),
          note: result
            ? `左侧到价观察：测算拟补 ¥${result.addCost.toFixed(0)}（+${result.addShares}份）`
            : '左侧到价观察提醒',
        })
        setAlertFeedback(`已建立「现价跌破 ¥${parsedPrice.toFixed(3)}」条件闹钟 ✓`)
      } else {
        await onCreateQuickAlert({
          rawCode: holding.rawCode,
          name: holding.name,
          conditionType: 'RECLAIM_MA20',
          thresholdValue: 0,
          note: '右侧企稳观察：重新站回 20 日均线提醒',
        })
        setAlertFeedback('已建立「企稳重新站上 MA20」条件闹钟 ✓')
      }
    } finally {
      setSavingAlertKey(null)
    }
  }

  const result = useMemo(() => {
    if (!holding) return null
    const buyPrice = Number(priceInput)
    if (!Number.isFinite(buyPrice) || buyPrice <= 0) return null

    let addShares = 0
    if (mode === 'amount') {
      const amt = Number(amountInput)
      if (!Number.isFinite(amt) || amt <= 0) return null
      // 按 A 股/ETF 100 份整手向下取整
      addShares = Math.floor(amt / buyPrice / 100) * 100
      if (addShares <= 0 && amt >= buyPrice) {
        addShares = Math.floor(amt / buyPrice)
      }
    } else {
      const sh = Math.floor(Number(sharesInput))
      if (!Number.isFinite(sh) || sh <= 0) return null
      addShares = sh
    }
    if (addShares <= 0) return null

    const addCost = addShares * buyPrice
    const afterShares = holding.shares + addShares
    const afterTotalCost = holding.totalCost + addCost
    const afterAvgCost = afterTotalCost / afterShares
    const costDropPct = ((afterAvgCost - holding.avgCost) / holding.avgCost) * 100

    const refPrice = holding.livePrice && holding.livePrice > 0 ? holding.livePrice : buyPrice
    const beforeReboundPct = refPrice > 0 ? ((holding.avgCost - refPrice) / refPrice) * 100 : 0
    const afterReboundPct = refPrice > 0 ? ((afterAvgCost - refPrice) / refPrice) * 100 : 0

    const afterHoldingMv = afterShares * refPrice
    // 若账户现金足够，直接从可用现金转入，总资产不变；若超出现金则按增量新入资金测算
    const extraDeposit = Math.max(0, addCost - cashBalance)
    const afterTotalAssets = Math.max(totalAssets + extraDeposit, afterHoldingMv)
    const afterWeightPct = afterTotalAssets > 0 ? (afterHoldingMv / afterTotalAssets) * 100 : 0
    const remainingCash = cashBalance - addCost
    const overWeight = afterWeightPct > maxSingleWeightPct

    return {
      buyPrice,
      addShares,
      addCost,
      afterShares,
      afterTotalCost,
      afterAvgCost,
      costDropPct,
      beforeReboundPct,
      afterReboundPct,
      afterWeightPct,
      remainingCash,
      extraDeposit,
      overWeight,
    }
  }, [holding, mode, priceInput, amountInput, sharesInput, totalAssets, cashBalance, maxSingleWeightPct])

  if (!holding) return null

  return (
    <div className="pf-modal-backdrop" onClick={onClose}>
      <div
        className="pf-modal pf-modal-sm"
        onClick={(e) => e.stopPropagation()}
        role="dialog"
        aria-modal="true"
        aria-label="补仓与摊低成本计算器"
      >
        <div className="pf-modal-head">
          <div>
            <h3 className="pf-modal-title">
              补仓与摊低成本测算 · {holding.name}（{holding.rawCode}）
            </h3>
            <p className="pf-kpi-sub" style={{ marginTop: 4 }}>
              当前持有 {holding.shares.toLocaleString('zh-CN')} 份 · 成本价 ¥{holding.avgCost.toFixed(4)}
              {holding.livePrice != null && <> · 现价 ¥{holding.livePrice.toFixed(4)}</>}
              {' · '}占比 {holding.weightPct.toFixed(1)}%
            </p>
          </div>
          <button type="button" className="pf-btn pf-btn-sm" onClick={onClose}>
            关闭
          </button>
        </div>

        {/* 补仓前位置与趋势纪律自检栏 */}
        <div
          className="pf-calc-cash-line"
          style={{ marginTop: 10, display: 'flex', flexDirection: 'column', gap: 4 }}
        >
          <div style={{ display: 'flex', flexWrap: 'wrap', gap: 8, alignItems: 'center' }}>
            <strong>纪律自检：</strong>
            <span className="pf-tag pf-tag-neutral">
              位置：{holding.diagnosis?.positionLabel ?? '待补分位'}
              {holding.diagnosis?.pePercentile != null ? ` · PE分位 ${holding.diagnosis.pePercentile.toFixed(0)}%` : ''}
              {holding.diagnosis?.pricePercentile != null ? ` · 1年价位 ${holding.diagnosis.pricePercentile.toFixed(0)}%` : ''}
            </span>
            <span
              className={`pf-tag ${
                holding.diagnosis?.trendKey === 'DOWN'
                  ? 'pf-tag-warn'
                  : holding.diagnosis?.trendKey === 'UP'
                    ? 'pf-tag-low'
                    : 'pf-tag-neutral'
              }`}
            >
              均线：{holding.diagnosis?.trendLabel ?? '趋势待定'}
            </span>
            {holding.pnlPct != null && (
              <span className={`pf-tag ${holding.pnlPct <= -10 ? 'pf-tag-high' : 'pf-tag-neutral'} tabular-nums`}>
                当前浮盈：{holding.pnlPct >= 0 ? '+' : ''}
                {holding.pnlPct.toFixed(2)}%
              </span>
            )}
          </div>
          <span className="pf-kpi-sub">
            {holding.pnlPct != null && holding.pnlPct < 0 && holding.pnlPct > -8
              ? `距当前成本仅回撤 ${Math.abs(holding.pnlPct).toFixed(1)}%，间距偏窄，可核对是否过早消耗现金弹药。`
              : holding.diagnosis?.trendKey === 'DOWN'
                ? '当前运行于均线下方（均线承压），如属高波动窄基/主题可先观察缩量止跌或重新站回 MA20 信号。'
                : holding.diagnosis?.observationHint || '请结合账户可用现金水位与单标的上限分批评估节奏。'}
          </span>
          {disciplinePlan && (
            <div style={{ marginTop: 4, display: 'flex', flexDirection: 'column', gap: 3 }}>
              <span className={`pf-kpi-sub ${disciplinePlan.inCooldown ? 'pf-up' : ''}`} style={{ fontWeight: disciplinePlan.inCooldown ? 600 : 400 }}>
                {disciplinePlan.inCooldown ? '⚠️ ' : '✓ '}
                {disciplinePlan.cooldownNotice}
              </span>
              {disciplinePlan.thesis && (
                <span className="pf-kpi-sub">买入逻辑备忘：{disciplinePlan.thesis}</span>
              )}
            </div>
          )}
        </div>

        <div className="pf-calc-mode-tabs">
          <button
            type="button"
            className={`pf-tab-btn ${mode === 'amount' ? 'active' : ''}`}
            onClick={() => setMode('amount')}
          >
            按计划补仓金额（元）
          </button>
          <button
            type="button"
            className={`pf-tab-btn ${mode === 'shares' ? 'active' : ''}`}
            onClick={() => setMode('shares')}
          >
            按补仓份数（股/份）
          </button>
        </div>

        <div className="pf-form-grid" style={{ marginTop: 12 }}>
          <label className="pf-field">
            <span>拟补仓价格（元）</span>
            <input
              type="number"
              step="0.001"
              value={priceInput}
              onChange={(e) => setPriceInput(e.target.value)}
            />
          </label>
          {mode === 'amount' ? (
            <label className="pf-field">
              <span>计划投入金额（元）</span>
              <input
                type="number"
                step="500"
                value={amountInput}
                onChange={(e) => setAmountInput(e.target.value)}
              />
            </label>
          ) : (
            <label className="pf-field">
              <span>拟买入份数（100 整数倍）</span>
              <input
                type="number"
                step="100"
                value={sharesInput}
                onChange={(e) => setSharesInput(e.target.value)}
              />
            </label>
          )}
        </div>

        {mode === 'amount' && (
          <div className="pf-calc-quick-row">
            {QUICK_AMOUNTS.map((amt) => (
              <button
                key={amt}
                type="button"
                className={`pf-btn pf-btn-sm ${Number(amountInput) === amt ? 'pf-btn-primary' : ''}`}
                onClick={() => setAmountInput(String(amt))}
              >
                +¥{amt.toLocaleString('zh-CN')}
              </button>
            ))}
          </div>
        )}

        {result ? (
          <div className="pf-calc-result tabular-nums">
            <div className="pf-calc-grid">
              <div className="pf-calc-kpi">
                <span>预计买入份数 / 金额</span>
                <strong>
                  +{result.addShares.toLocaleString('zh-CN')} 份 · ¥{result.addCost.toFixed(0)}
                </strong>
                <span className="pf-kpi-sub">
                  补仓后共 {result.afterShares.toLocaleString('zh-CN')} 份
                </span>
              </div>
              <div className="pf-calc-kpi">
                <span>摊低后新成本价</span>
                <strong>¥{result.afterAvgCost.toFixed(4)}</strong>
                <span className={`pf-kpi-sub ${result.costDropPct <= 0 ? 'pf-down' : 'pf-up'}`}>
                  较原成本 {result.costDropPct >= 0 ? '+' : ''}
                  {result.costDropPct.toFixed(2)}%
                </span>
              </div>
              <div className="pf-calc-kpi">
                <span>回本所需涨幅变化</span>
                <strong>
                  {result.afterReboundPct > 0 ? `+${result.afterReboundPct.toFixed(2)}%` : '已浮盈'}
                </strong>
                <span className="pf-kpi-sub">
                  原需 {result.beforeReboundPct > 0 ? `+${result.beforeReboundPct.toFixed(2)}%` : '已浮盈'}
                </span>
              </div>
              <div className={`pf-calc-kpi ${result.overWeight ? 'is-warn' : ''}`}>
                <span>补仓后单标的占比</span>
                <strong className={result.overWeight ? 'pf-up' : ''}>
                  {result.afterWeightPct.toFixed(1)}%
                </strong>
                <span className="pf-kpi-sub">
                  {result.overWeight
                    ? `超过纪律上限 ${maxSingleWeightPct}%，注意分散`
                    : `位于 ${maxSingleWeightPct}% 上限以内`}
                </span>
              </div>
            </div>

            <div className="pf-calc-cash-line">
              {result.remainingCash >= 0 ? (
                <span>
                  当前可用现金 ¥{cashBalance.toFixed(2)}（按本次单笔金额可支撑约{' '}
                  <b>{Math.floor(cashBalance / Math.max(1, result.addCost))}</b> 次），补仓后预计剩余现金{' '}
                  <b>¥{result.remainingCash.toFixed(2)}</b>。
                </span>
              ) : (
                <span>
                  当前可用现金 ¥{cashBalance.toFixed(2)}（不足本次单笔补仓），需额外银证转入约{' '}
                  <b>¥{result.extraDeposit.toFixed(2)}</b>。
                </span>
              )}
            </div>
          </div>
        ) : (
          <div className="pf-empty" style={{ marginTop: 12 }}>
            请输入有效的补仓价格与金额/份数（至少够买 1 手）。
          </div>
        )}

        {onCreateQuickAlert && (
          <div style={{ marginTop: 12, display: 'flex', flexDirection: 'column', gap: 6 }}>
            <div style={{ display: 'flex', gap: 8, flexWrap: 'wrap' }}>
              <button
                type="button"
                className="pf-btn pf-btn-sm pf-btn-primary"
                disabled={savingAlertKey !== null || !Number.isFinite(Number(priceInput)) || Number(priceInput) <= 0}
                onClick={() => void handleQuickAlert('price')}
              >
                {savingAlertKey === 'price'
                  ? '保存中…'
                  : `设跌破 ¥${Number.isFinite(Number(priceInput)) ? Number(priceInput).toFixed(3) : '--'} 左侧提醒`}
              </button>
              <button
                type="button"
                className="pf-btn pf-btn-sm pf-btn-accent"
                disabled={savingAlertKey !== null}
                onClick={() => void handleQuickAlert('ma20')}
              >
                {savingAlertKey === 'ma20' ? '保存中…' : '设站回 MA20 右侧企稳提醒'}
              </button>
            </div>
            {alertFeedback && <span className="pf-kpi-sub pf-down">{alertFeedback}</span>}
          </div>
        )}

        <p className="pf-kpi-sub" style={{ marginTop: 10 }}>
          说明：本测算仅作持仓成本与仓位占比的纯数学演算（未计微量手续费），不构成任何加减仓操作指令。
        </p>
      </div>
    </div>
  )
}
