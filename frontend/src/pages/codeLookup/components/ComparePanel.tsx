import { useCallback, useEffect, useState, type FormEvent } from 'react'
import { Link } from 'react-router-dom'
import api from '../../../utils/api'
import {
  clearCompareBasket,
  INVESTMENT_SYNC_EVENT,
  readCompareBasket,
  setCompareBasket,
  toggleCompareEntry,
  type CompareEntry,
} from '../../../utils/investmentStore'
import { assetTypeLabel, num, ratioPct, signedPct, yi } from '../format'
import { compareReturns } from '../portfolio'
import type { CoreView, PricePoint, SeriesView } from '../types'

interface ComparePreset {
  key: string
  label: string
  items: CompareEntry[]
}

const PRESETS: ComparePreset[] = [
  {
    key: 'broad',
    label: '宽基三剑客',
    items: [
      { code: '510300', name: '沪深300ETF', assetType: 'ETF' },
      { code: '510500', name: '中证500ETF', assetType: 'ETF' },
      { code: '159915', name: '创业板ETF', assetType: 'ETF' },
    ],
  },
  {
    key: 'tech',
    label: '硬科技赛道 PK',
    items: [
      { code: '588000', name: '科创50ETF', assetType: 'ETF' },
      { code: '512480', name: '半导体ETF', assetType: 'ETF' },
      { code: '515070', name: '人工智能ETF', assetType: 'ETF' },
    ],
  },
  {
    key: 'dividend',
    label: '红利长持 PK',
    items: [
      { code: '510880', name: '红利ETF', assetType: 'ETF' },
      { code: '512890', name: '红利低波ETF', assetType: 'ETF' },
    ],
  },
  {
    key: 'overseas',
    label: '海外与黄金 PK',
    items: [
      { code: '513100', name: '纳指ETF', assetType: 'ETF' },
      { code: '513500', name: '标普500ETF', assetType: 'ETF' },
      { code: '513180', name: '恒生科技ETF', assetType: 'ETF' },
      { code: '518880', name: '黄金ETF', assetType: 'ETF' },
    ],
  },
]

interface LoadedSlot {
  code: string
  core: CoreView | null
  prices: PricePoint[]
  error: string | null
  loading: boolean
}

export default function ComparePanel({
  userId,
  defaultOpen = false,
  onSelectCode,
}: {
  userId?: number
  defaultOpen?: boolean
  onSelectCode?: (code: string) => void
}) {
  const [basket, setBasket] = useState<CompareEntry[]>(() => readCompareBasket(userId))
  const [open, setOpen] = useState<boolean>(defaultOpen || basket.length >= 2)
  const [addInput, setAddInput] = useState('')
  const [hint, setHint] = useState('')
  const [slots, setSlots] = useState<Record<string, LoadedSlot>>({})

  useEffect(() => {
    if (defaultOpen) setOpen(true)
  }, [defaultOpen])

  useEffect(() => {
    const sync = () => {
      const latest = readCompareBasket(userId)
      setBasket(latest)
      if (latest.length >= 2) setOpen(true)
    }
    window.addEventListener('storage', sync)
    window.addEventListener(INVESTMENT_SYNC_EVENT, sync)
    return () => {
      window.removeEventListener('storage', sync)
      window.removeEventListener(INVESTMENT_SYNC_EVENT, sync)
    }
  }, [userId])

  const loadSlot = useCallback(async (code: string) => {
    setSlots(prev => ({
      ...prev,
      [code]: { code, core: prev[code]?.core ?? null, prices: prev[code]?.prices ?? [], error: null, loading: true },
    }))
    try {
      const [coreRes, seriesRes] = await Promise.allSettled([
        api.get('/code-lookup/v2/core', { params: { code } }),
        api.get('/code-lookup/v2/series', { params: { code, kind: 'price', range: '1y', interval: '1d' } }),
      ])
      if (coreRes.status === 'rejected' || coreRes.value.data?.code !== 200 || !coreRes.value.data?.data) {
        const msg =
          coreRes.status === 'fulfilled'
            ? coreRes.value.data?.message || '未取到数据'
            : (coreRes.reason as { response?: { data?: { message?: string } } })?.response?.data?.message || '读取失败'
        setSlots(prev => ({
          ...prev,
          [code]: { code, core: null, prices: [], error: msg, loading: false },
        }))
        return
      }
      const coreData = coreRes.value.data.data as CoreView
      let pricePoints: PricePoint[] = []
      if (seriesRes.status === 'fulfilled' && seriesRes.value.data?.code === 200) {
        const sv = seriesRes.value.data.data as SeriesView | undefined
        if (sv?.interval === '1d' && Array.isArray(sv.price)) {
          pricePoints = sv.price
        }
      }
      setSlots(prev => ({
        ...prev,
        [code]: { code, core: coreData, prices: pricePoints, error: null, loading: false },
      }))
    } catch {
      setSlots(prev => ({
        ...prev,
        [code]: { code, core: null, prices: [], error: '查询异常', loading: false },
      }))
    }
  }, [])

  // 面板展开时按需拉取尚未加载的对比标的
  useEffect(() => {
    if (!open || basket.length === 0) return
    for (const item of basket) {
      const existing = slots[item.code]
      if (!existing) {
        void loadSlot(item.code)
      }
    }
  }, [open, basket, slots, loadSlot])

  function handleAddCode(e: FormEvent) {
    e.preventDefault()
    const raw = addInput.trim().toUpperCase()
    if (!raw) return
    if (!/^(?:(?:SH|SZ|BJ)?\d{6}|NDX|SP500|GDAXI|HSFML|H3\d{4})$/i.test(raw)) {
      setHint('请输入 6 位股票/ETF 代码（如 512480、600519）或指数代码')
      return
    }
    if (basket.some(b => b.code === raw)) {
      setHint(`${raw} 已在对比栏中`)
      setAddInput('')
      return
    }
    const res = toggleCompareEntry(userId, { code: raw })
    if (res.limitReached) {
      setHint('最多同时并排对比 4 只标的，请先移除一只再添加')
      return
    }
    setHint('')
    setAddInput('')
    setOpen(true)
  }

  function applyPreset(preset: ComparePreset) {
    setHint('')
    setCompareBasket(userId, preset.items)
    setOpen(true)
  }

  const activeItems = basket.map(b => ({
    entry: b,
    slot: slots[b.code] ?? null,
    core: slots[b.code]?.core ?? null,
  }))

  return (
    <section className="cl-subcard cl-compare-panel" aria-label="同赛道与多标的并排 PK 对比">
      <div className="cl-compare-head">
        <div>
          <h3>
            同赛道 / 多标的并排 PK 工作台
            {basket.length > 0 && <span className="cl-compare-count">{basket.length}/4</span>}
          </h3>
          <p className="cl-note">
            横向对比最多 4 只 ETF 或个股的估值分位、3/5 年年化、最大回撤修复、实时折溢价与 60 日收益相关性（不同估值源的原始 PE 不做直接横比）。
          </p>
        </div>
        <button type="button" className="cl-btn" onClick={() => setOpen(v => !v)}>
          {open ? '收起对比面板' : `展开 PK 对比${basket.length > 0 ? ` (${basket.length})` : ''}`}
        </button>
      </div>

      <div className="cl-compare-presets">
        <span className="cl-note">一键同赛道模板：</span>
        {PRESETS.map(p => (
          <button key={p.key} type="button" className="cl-chip" onClick={() => applyPreset(p)}>
            {p.label}
          </button>
        ))}
      </div>

      {open && (
        <>
          <div className="cl-compare-bar">
            <form onSubmit={handleAddCode} className="cl-compare-add-form">
              <input
                value={addInput}
                onChange={e => setAddInput(e.target.value)}
                placeholder="输入代码添加对比（如 512480 / 159915 / 600519）"
                maxLength={12}
                aria-label="添加对比代码"
              />
              <button type="submit" className="cl-btn cl-btn-primary" disabled={basket.length >= 4}>
                + 加入对比
              </button>
            </form>

            {basket.length > 0 && (
              <div className="cl-compare-chips">
                {basket.map(item => {
                  const loadedName = slots[item.code]?.core?.name || item.name
                  return (
                    <span key={item.code} className="cl-compare-chip">
                      <button
                        type="button"
                        className="cl-compare-chip-main"
                        onClick={() => onSelectCode?.(item.code)}
                        title="点击在上方加载该标的完整诊断"
                      >
                        {loadedName ? `${loadedName} (${item.code})` : item.code}
                      </button>
                      <button
                        type="button"
                        className="cl-compare-chip-del"
                        aria-label={`移除 ${item.code}`}
                        onClick={() => toggleCompareEntry(userId, item)}
                      >
                        ✕
                      </button>
                    </span>
                  )
                })}
                <button
                  type="button"
                  className="cl-btn"
                  onClick={() => {
                    clearCompareBasket(userId)
                    setHint('')
                  }}
                >
                  清空
                </button>
              </div>
            )}
          </div>

          {hint && <p className="cl-note">{hint}</p>}

          {basket.length === 0 ? (
            <p className="cl-note">
              可点击上方「一键同赛道模板」，或在「低估精选」「代码查询」任意标的上点「+ 加入 PK 对比」。
            </p>
          ) : (
            <>
              <div className="cl-table-wrap" style={{ marginTop: 10 }}>
                <table className="cl-table cl-compare-table">
                  <thead>
                    <tr>
                      <th>对比维度</th>
                      {activeItems.map(({ entry, core }) => (
                        <th key={entry.code}>
                          <div className="cl-compare-col-head">
                            {onSelectCode ? (
                              <button
                                type="button"
                                className="cl-inline-link-btn"
                                onClick={() => onSelectCode(entry.code)}
                              >
                                {core?.name || entry.name || entry.code}
                              </button>
                            ) : (
                              <Link to={`/code-lookup?code=${entry.code}`} className="cl-inline-link">
                                {core?.name || entry.name || entry.code}
                              </Link>
                            )}
                            <code>{entry.code}</code>
                          </div>
                        </th>
                      ))}
                    </tr>
                  </thead>
                  <tbody>
                    <tr>
                      <th scope="row">类型 / 行业</th>
                      {activeItems.map(({ entry, slot, core }) => (
                        <td key={entry.code}>
                          {slot?.loading
                            ? '读取中…'
                            : slot?.error
                              ? slot.error
                              : core
                                ? `${assetTypeLabel(core.assetType)}${core.industry ? ` · ${core.industry}` : ''}`
                                : '—'}
                        </td>
                      ))}
                    </tr>
                    <tr>
                      <th scope="row">最新价 / 当日涨跌</th>
                      {activeItems.map(({ entry, core }) => {
                        const digits = core?.assetType === 'ETF' ? 3 : 2
                        const pct = core?.quote?.pctChange ?? null
                        return (
                          <td key={entry.code}>
                            {core?.quote?.price != null ? num(core.quote.price, digits) : '—'}{' '}
                            {pct != null && (
                              <span className={pct > 0 ? 'cl-up-text' : pct < 0 ? 'cl-down-text' : ''}>
                                ({signedPct(pct)})
                              </span>
                            )}
                          </td>
                        )
                      })}
                    </tr>
                    <tr>
                      <th scope="row">规则结论 · 位置 / 行动</th>
                      {activeItems.map(({ entry, core }) => (
                        <td key={entry.code}>
                          {core?.decision
                            ? `${core.decision.position.label} · ${core.decision.action.label}`
                            : core?.verdict?.label || '—'}
                        </td>
                      ))}
                    </tr>
                    <tr>
                      <th scope="row">六维综合分</th>
                      {activeItems.map(({ entry, core }) => (
                        <td key={entry.code}>
                          {core?.verdict?.score != null
                            ? `${num(core.verdict.score, 1)}（覆盖 ${ratioPct(core.verdict.coverage)}）`
                            : core?.verdict?.withheldReason || '暂缓评级'}
                        </td>
                      ))}
                    </tr>
                    <tr>
                      <th scope="row">PE(TTM) / 自身历史分位</th>
                      {activeItems.map(({ entry, core }) => (
                        <td key={entry.code}>
                          {core?.valuation?.peTtm != null ? num(core.valuation.peTtm, 2) : '—'} /{' '}
                          <b>{core?.valuation?.pePercentile != null ? `${num(core.valuation.pePercentile, 1)}%` : '—'}</b>
                          {core?.valuation?.sourceLabel && (
                            <div className="cl-note">{core.valuation.sourceLabel}</div>
                          )}
                        </td>
                      ))}
                    </tr>
                    <tr>
                      <th scope="row">ETF 实时折溢价 / IOPV</th>
                      {activeItems.map(({ entry, core }) => {
                        if (core?.assetType !== 'ETF') return <td key={entry.code}>不适用</td>
                        const prem = core.quote?.premiumRatePct
                        const iopv = core.quote?.iopv
                        return (
                          <td key={entry.code} className={prem != null && prem >= 3 ? 'cl-up-text' : ''}>
                            {prem != null ? signedPct(prem) : '—'}
                            {iopv != null ? ` (IOPV ${num(iopv, 4)})` : ''}
                          </td>
                        )
                      })}
                    </tr>
                    <tr>
                      <th scope="row">一年价格分位 / 对 MA250</th>
                      {activeItems.map(({ entry, core }) => {
                        const p1y = core?.technical?.pricePercentile1y
                        const ma250 = core?.technical?.ma250
                        const price = core?.technical?.price ?? core?.quote?.price
                        const vs250 = ma250 && price ? ((price - ma250) / ma250) * 100 : null
                        return (
                          <td key={entry.code}>
                            {p1y != null ? `${num(p1y, 1)}%` : '—'} / {vs250 != null ? signedPct(vs250, 1) : '—'}
                          </td>
                        )
                      })}
                    </tr>
                    <tr>
                      <th scope="row">近 3 年 / 5 年年化 (CAGR)</th>
                      {activeItems.map(({ entry, core }) => {
                        const lt = core?.decision?.longTerm
                        return (
                          <td key={entry.code}>
                            {lt?.threeYearCagrPct != null ? signedPct(lt.threeYearCagrPct, 1) : '样本不足'} /{' '}
                            {lt?.fiveYearCagrPct != null ? signedPct(lt.fiveYearCagrPct, 1) : '样本不足'}
                          </td>
                        )
                      })}
                    </tr>
                    <tr>
                      <th scope="row">3 年最大回撤及修复</th>
                      {activeItems.map(({ entry, core }) => {
                        const lt = core?.decision?.longTerm
                        if (lt?.threeYearMaxDrawdownPct == null) return <td key={entry.code}>样本不足</td>
                        return (
                          <td key={entry.code}>
                            {num(lt.threeYearMaxDrawdownPct, 1)}%（
                            {lt.drawdownRecovered === true ? '已修复' : lt.drawdownRecovered === false ? '未回前高' : '未确认'}）
                          </td>
                        )
                      })}
                    </tr>
                    <tr>
                      <th scope="row">市值或规模 / 当日成交额</th>
                      {activeItems.map(({ entry, core }) => {
                        const cap = core?.quote?.marketCap
                        const amt = core?.quote?.amount
                        return (
                          <td key={entry.code}>
                            {cap != null ? yi(cap) : '—'} / {amt != null ? yi(amt) : '—'}
                          </td>
                        )
                      })}
                    </tr>
                    <tr>
                      <th scope="row">底层盈利同比 / 质量</th>
                      {activeItems.map(({ entry, core }) => {
                        if (core?.assetType === 'ETF' && core.etfResearch && !core.etfResearch.gold) {
                          const e = core.etfResearch.earnings
                          return (
                            <td key={entry.code}>
                              {e.profitYoy != null
                                ? `成分净利 ${signedPct(e.profitYoy, 1)}（覆盖 ${num(e.sampleWeight, 0)}%）`
                                : e.note || '待确认'}
                            </td>
                          )
                        }
                        const qualityDim = core?.dimensions.find(d => d.key === 'quality')
                        const growthDim = core?.dimensions.find(d => d.key === 'growth')
                        const earningsDim = core?.dimensions.find(d => d.key === 'earnings')
                        const parts: string[] = []
                        if (qualityDim?.score != null) parts.push(`质量 ${num(qualityDim.score, 1)}`)
                        if (growthDim?.score != null) parts.push(`成长 ${num(growthDim.score, 1)}`)
                        if (parts.length === 0 && earningsDim?.score != null) {
                          parts.push(`成份盈利 ${num(earningsDim.score, 1)}`)
                        }
                        return (
                          <td key={entry.code}>
                            {parts.length > 0 ? `${parts.join(' · ')} 分` : '—'}
                          </td>
                        )
                      })}
                    </tr>
                  </tbody>
                </table>
              </div>

              {activeItems.filter(a => (a.slot?.prices.length ?? 0) >= 60).length >= 2 && (
                <div className="cl-compare-corr">
                  <h4>60 个交易日收益相关性与相对强弱</h4>
                  <div className="cl-table-wrap">
                    <table className="cl-table">
                      <thead>
                        <tr>
                          <th>标的对</th>
                          <th>60 日相关系数</th>
                          <th>前者相对后者超额</th>
                          <th>同跌 / 后者下跌天数</th>
                          <th>对齐窗口</th>
                        </tr>
                      </thead>
                      <tbody>
                        {activeItems.flatMap((first, idx) =>
                          activeItems.slice(idx + 1).map(second => {
                            const res = compareReturns(
                              first.slot?.prices ?? [],
                              second.slot?.prices ?? [],
                              60,
                            )
                            const nameA = first.core?.name || first.entry.name || first.entry.code
                            const nameB = second.core?.name || second.entry.name || second.entry.code
                            return (
                              <tr key={`${first.entry.code}-${second.entry.code}`}>
                                <th scope="row">
                                  {nameA} / {nameB}
                                </th>
                                <td>{res?.correlation != null ? num(res.correlation, 2) : '样本不足'}</td>
                                <td>{res ? `${res.relative > 0 ? '+' : ''}${num(res.relative, 2)} 个百分点` : '—'}</td>
                                <td>{res ? `${res.bothDown} / ${res.down}` : '—'}</td>
                                <td>{res ? `${res.from} 至 ${res.to}` : '—'}</td>
                              </tr>
                            )
                          }),
                        )}
                      </tbody>
                    </table>
                  </div>
                </div>
              )}
            </>
          )}
        </>
      )}
    </section>
  )
}
