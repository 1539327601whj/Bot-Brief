export interface Price {
  date: string
  close: number
}
export type Series = Record<string, Price[]>
export interface Allocation {
  code: string
  weight: number
}

export function trailing(prices: Price[], date: string, days: number) {
  const last = prices[prices.length - 1]
  const first = prices[prices.length - days - 1]
  if (!first || last.date !== date || first.close <= 0) return null
  return 100 * (last.close / first.close - 1)
}

export function premiumRank(history: number[], window: number) {
  if (history.length < window) return null
  const last = history[history.length - 1]
  return (history.slice(-window).filter((p) => p <= last).length / window) * 100
}

export function commonDates(data: Series, weights: Allocation[]) {
  const sets = weights.map((w) => new Set((data[w.code] || []).map((p) => p.date)))
  return Array.from(sets[0] || [])
    .filter((d) => sets.every((s) => s.has(d)))
    .sort()
}

// Monthly deposits are external cash flows. Rebalance decisions use the previous common close.
export function simulate(
  data: Series,
  weights: Allocation[],
  monthly: number,
  feeBps: number,
  rule: 'fixed' | 'quarter' | 'drift',
  threshold: number,
) {
  if (
    weights.length < 1 ||
    new Set(weights.map((w) => w.code)).size !== weights.length ||
    weights.some((w) => !Number.isFinite(w.weight) || w.weight <= 0) ||
    Math.abs(weights.reduce((s, w) => s + w.weight, 0) - 100) > 1e-6
  )
    throw new Error('请选择不重复的 ETF，目标权重须为正数且合计 100%')
  if (
    ![monthly, feeBps, threshold].every(Number.isFinite) ||
    monthly <= 0 ||
    feeBps < 0 ||
    feeBps > 100 ||
    threshold <= 0 ||
    threshold > 100
  )
    throw new Error('请检查投入金额、费率与偏离阈值')
  const dates = commonDates(data, weights)
  if (dates.length < 20) throw new Error('所选产品共同有效的收盘日不足 20 天')
  const prices = weights.map((w) => new Map(data[w.code].map((p) => [p.date, p.close])))
  const shares = weights.map(() => 0)
  const fee = feeBps / 10000
  const sum = (v: number[]) => v.reduce((s, x) => s + x, 0)
  let month = '',
    invested = 0,
    costs = 0,
    nav = 1,
    peak = 1,
    drawdown = 0,
    value = 0,
    trades = 0
  let rebalanceNext = false
  const flows: { date: string; cash: number }[] = []
  const curve = dates.map((date) => {
    const px = prices.map((p) => p.get(date)!)
    if (px.some((p) => !Number.isFinite(p) || p <= 0)) throw new Error('日线含无效价格')
    const newMonth = date.slice(0, 7) !== month
    month = date.slice(0, 7)
    const deposit = newMonth ? monthly : 0
    const base = value + deposit
    if (deposit) flows.push({ date, cash: deposit })
    invested += deposit
    const rebalance =
      (rebalanceNext || (rule === 'quarter' && newMonth && [1, 4, 7, 10].includes(+month.slice(5)))) &&
      value > 0
    if (rebalance) {
      const before = shares.map((q, i) => q * px[i])
      // Solve post-fee portfolio value for two-sided proportional transaction costs.
      const gross = sum(before) + deposit
      let after = gross
      for (let n = 0; n < 10; n++)
        after = gross - fee * sum(weights.map((w, i) => Math.abs((after * w.weight) / 100 - before[i])))
      shares.forEach((_, i) => {
        shares[i] = (after * weights[i].weight) / 100 / px[i]
      })
      costs += gross - after
      trades++
    } else if (deposit) {
      const net = deposit / (1 + fee)
      shares.forEach((_, i) => {
        shares[i] += (net * weights[i].weight) / 100 / px[i]
      })
      costs += deposit - net
    }
    value = sum(shares.map((q, i) => q * px[i]))
    // Today’s contribution enters at the close and doesn't earn today's move.
    nav *= 1 + (value - base) / (base - deposit || deposit)
    peak = Math.max(peak, nav)
    drawdown = Math.min(drawdown, (nav / peak - 1) * 100)
    rebalanceNext =
      rule === 'drift' &&
      shares.some((q, i) => Math.abs(((q * px[i]) / value) * 100 - weights[i].weight) >= threshold)
    return { date, value, invested, nav }
  })
  const end = Date.parse(dates[dates.length - 1])
  const future = (r: number) =>
    sum(flows.map((f) => f.cash * (1 + r) ** ((end - Date.parse(f.date)) / 31536000000)))
  let lo = -0.999999,
    hi = 100
  const bracket = future(lo) <= value && future(hi) >= value
  for (let i = 0; i < 70; i++) {
    const mid = (lo + hi) / 2
    if (future(mid) > value) hi = mid
    else lo = mid
  }
  return { invested, value, drawdown, costs, trades, curve, annual: bracket ? (lo + hi) * 50 : null }
}

// 输入须为拆分调整后的每日份额和对应单位净值；金额按日估算，缺日时不跨缺口累加。
export function parseFlows(text: string, code: string, tradingDates: string[]) {
  const records = new Map<string, { units: number; nav: number }>()
  const lines = text.trim().split(/\r?\n/)
  if (lines.length > 5000) throw Error('一次最多导入 5,000 行')
  lines.forEach((line, i) => {
    if (!line.trim()) return
    const [symbol, date, size, net, ...extra] = line
      .trim()
      .split(/[,，\t]/)
      .map((s) => s.trim())
    if (i === 0 && ['代码', 'code', 'ETF代码'].includes(symbol)) return
    if (symbol !== code) throw Error('第 ' + (i + 1) + ' 行代码与当前 ETF 不符')
    if (
      !/^\d{4}-\d{2}-\d{2}$/.test(date) ||
      !Number.isFinite(Date.parse(date)) ||
      new Date(date).toISOString().slice(0, 10) !== date ||
      extra.length ||
      [size, net].some((v) => !/^\d+(\.\d+)?$/.test(v) || !Number.isFinite(+v) || +v <= 0)
    )
      throw Error('第 ' + (i + 1) + ' 行格式有误，请核对日期、份额和净值')
    if (records.has(date)) throw Error('日期重复 · ' + date)
    records.set(date, { units: +size, nav: +net })
  })
  const dates = [...tradingDates].sort().reverse()
  const start = dates.findIndex((d) => records.has(d))
  if (start < 0) throw Error('导入日期与当前 ETF 的本地收盘日不重合')
  const rows: { date: string; units: number; nav: number }[] = []
  for (const date of dates.slice(start)) {
    const record = records.get(date)
    if (!record) break
    rows.push({ date, ...record })
  }
  if (rows.length < 2) throw Error('至少需要两个连续且有本地行情的披露日')
  const changes = rows.slice(0, -1).map((r, i) => (r.units - rows[i + 1].units) * r.nav)
  let streak = 0
  for (const change of changes) {
    if (!change || Math.sign(change) !== Math.sign(changes[0])) break
    streak++
  }
  return {
    date: rows[0].date,
    streak: streak * Math.sign(changes[0]),
    windows: [1, 5, 20].map((n) => ({
      n,
      units: rows[n] ? rows[0].units - rows[n].units : null,
      amount: rows[n] ? changes.slice(0, n).reduce((a, b) => a + b, 0) : null,
    })),
  }
}
