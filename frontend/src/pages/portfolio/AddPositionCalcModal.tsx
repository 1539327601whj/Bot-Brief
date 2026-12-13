import { useMemo, useState } from 'react'
import type { HoldingView } from '../../api/portfolio'

interface Props {
  holding: HoldingView | null
  totalAssets: number
  cashBalance: number
  maxSingleWeightPct: number
  onClose: () => void
}

const QUICK_AMOUNTS = [1000, 3000, 5000, 10000]

export default function AddPositionCalcModal({
  holding,
  totalAssets,
  cashBalance,
  maxSingleWeightPct,
  onClose,
}: Props) {
  const defaultPrice = holding?.livePrice && holding.livePrice > 0 ? holding.livePrice : holding?.avgCost ?? 1
  const [mode, setMode] = useState<'amount' | 'shares'>('amount')
  const [priceInput, setPriceInput] = useState<string>(defaultPrice.toFixed(4))
  const [amountInput, setAmountInput] = useState<string>('3000')
  const [sharesInput, setSharesInput] = useState<string>('1000')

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
                  当前可用现金 ¥{cashBalance.toFixed(2)}，补仓后预计剩余现金{' '}
                  <b>¥{result.remainingCash.toFixed(2)}</b>。
                </span>
              ) : (
                <span>
                  当前可用现金 ¥{cashBalance.toFixed(2)}，需额外银证转入约{' '}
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

        <p className="pf-kpi-sub" style={{ marginTop: 10 }}>
          说明：本测算仅作持仓成本与仓位占比的纯数学演算（未计微量手续费），不构成任何加减仓操作指令。
        </p>
      </div>
    </div>
  )
}
