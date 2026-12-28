import { test } from 'node:test'
import assert from 'node:assert/strict'
import { readFileSync } from 'node:fs'
import ts from 'typescript'

const file = new URL('../src/utils/globalKlineTransform.ts', import.meta.url)
const js = ts.transpileModule(readFileSync(file, 'utf8'), {
  compilerOptions: { module: ts.ModuleKind.ESNext, target: ts.ScriptTarget.ES2020 },
}).outputText
const {
  computePriceDistance,
  computeSinceBarStats,
  computeBetweenBarsStats,
  computeHorizonRangeStats,
  signedSqrtTransform,
  invertSignedSqrt,
  computeTightFlowAxisBounds,
  alignDualFlowAxisBounds,
} = await import(
  'data:text/javascript;base64,' + Buffer.from(js).toString('base64')
)

const sampleBars = [
  // 还原用户截图场景：该日下影线 0.779、收盘 0.825；次日起最低 0.790、最高 0.950；今日现价 0.821
  { tradeDate: '2026-11-18', open: 0.81, high: 0.84, low: 0.779, close: 0.825 },
  { tradeDate: '2026-11-19', open: 0.825, high: 0.86, low: 0.79, close: 0.85 },
  { tradeDate: '2026-12-02', open: 0.88, high: 0.95, low: 0.87, close: 0.93 },
  { tradeDate: '2026-12-25', open: 0.83, high: 0.835, low: 0.818, close: 0.821 },
]

test('computeSinceBarStats 支持任意鼠标价位并仅统计次日起的真实后续极值', () => {
  // 1) 光标停在 11-18 的自由价位 0.786 -> 现价 0.821
  const freeStats = computeSinceBarStats(sampleBars, 0, 0.821, 0.786, '点位')
  assert.ok(freeStats)
  assert.equal(freeStats.basePrice, 0.786)
  assert.equal(freeStats.baseLabel, '点位')
  assert.equal(freeStats.toPrice, 0.821)
  assert.ok(Math.abs(freeStats.pctChange - ((0.821 - 0.786) / 0.786) * 100) < 1e-6)
  // 次日起后续最高 0.950、最低 0.790（严禁混入 11-18 当日收盘前下影线 0.779）
  assert.equal(freeStats.periodHigh, 0.95)
  assert.equal(freeStats.periodLow, 0.79)
  assert.ok(Math.abs(freeStats.periodHighPct - ((0.95 - 0.786) / 0.786) * 100) < 1e-6)
  assert.ok(Math.abs(freeStats.periodLowPct - ((0.79 - 0.786) / 0.786) * 100) < 1e-6)

  // 2) 未传自定义价位时默认使用收盘价 0.825，且次日最低仍为 0.790（非当日 0.779）
  const closeStats = computeSinceBarStats(sampleBars, 0, 0.821)
  assert.ok(closeStats)
  assert.equal(closeStats.basePrice, 0.825)
  assert.equal(closeStats.periodLow, 0.79)
  assert.ok(Math.abs(closeStats.pctChange - ((0.821 - 0.825) / 0.825) * 100) < 1e-6)

  // 3) 精准锁定 11-18 最低价 0.779 -> 现价 0.821 (+5.39%)
  const lowStats = computeSinceBarStats(sampleBars, 0, 0.821, 0.779, '最低')
  assert.ok(lowStats)
  assert.ok(Math.abs(lowStats.pctChange - ((0.821 - 0.779) / 0.779) * 100) < 1e-6)
})

test('computeBetweenBarsStats 支持任意两点精准价位测距（含倒序与同日不同价位）', () => {
  // 正序：11-18(0.779) -> 12-02(0.950)
  const forward = computeBetweenBarsStats(sampleBars, 0, 2, 0.779, 0.95)
  assert.ok(forward)
  assert.equal(forward.fromDate, '2026-11-18')
  assert.equal(forward.toDate, '2026-12-02')
  assert.equal(forward.fromPrice, 0.779)
  assert.equal(forward.toPrice, 0.95)
  assert.equal(forward.barCount, 2)
  assert.ok(Math.abs(forward.pctChange - ((0.95 - 0.779) / 0.779) * 100) < 1e-6)

  // 倒序锚定：锚在 12-02(0.950)，鼠标移回 11-18(0.779)，按时间正序计算 11-18 -> 12-02
  const reverse = computeBetweenBarsStats(sampleBars, 2, 0, 0.95, 0.779)
  assert.ok(reverse)
  assert.equal(reverse.fromDate, '2026-11-18')
  assert.equal(reverse.toDate, '2026-12-02')
  assert.equal(reverse.fromPrice, 0.779)
  assert.equal(reverse.toPrice, 0.95)
  assert.ok(Math.abs(reverse.pctChange - forward.pctChange) < 1e-9)

  // 同日不同价位（如测单日下影线到上影线幅度）
  const sameDay = computeBetweenBarsStats(sampleBars, 0, 0, 0.779, 0.84)
  assert.ok(sameDay)
  assert.equal(sameDay.barCount, 0)
  assert.ok(Math.abs(sameDay.pctChange - ((0.84 - 0.779) / 0.779) * 100) < 1e-6)

  // 同日且同价位返回 null
  assert.equal(computeBetweenBarsStats(sampleBars, 0, 0, 0.825, 0.825), null)
})

test('computePriceDistance 正确处理有效与非法价位', () => {
  const res = computePriceDistance(0.821, 0.9)
  assert.ok(res)
  assert.ok(Math.abs(res.pctChange - ((0.9 - 0.821) / 0.821) * 100) < 1e-6)
  assert.equal(computePriceDistance(0, 0.9), null)
  assert.equal(computePriceDistance(-1, 0.9), null)
  assert.equal(computePriceDistance(null, 0.9), null)
})

test('signedSqrtTransform 与 invertSignedSqrt 保持符号、单调性与可逆性', () => {
  for (const v of [-1.5e10, -3.76e8, -2.7e7, 0, 8e7, 1.3e10]) {
    const t = signedSqrtTransform(v)
    assert.equal(Math.sign(t), Math.sign(v))
    const back = invertSignedSqrt(t)
    assert.ok(Math.abs(back - v) <= Math.max(1e-6, Math.abs(v) * 1e-9))
  }
  // 130亿 vs 4亿：线性比值 32.5:1，柔和均显后压缩为 ~5.7:1，小柱仍清晰可见且保持大柱更高
  const ratio = signedSqrtTransform(1.3e10) / signedSqrtTransform(4e8)
  assert.ok(ratio > 5 && ratio < 6)
})

test('computeTightFlowAxisBounds 按不同规模 ETF 自动收紧纵轴区间不浪费留白', () => {
  // 1. 巨型宽基（-80亿 ~ +130亿）：线性模式紧贴 -90亿 ~ +150亿（绝不胀到 -200亿 ~ +600亿）
  const giantLinear = computeTightFlowAxisBounds(-8e9, 1.3e10, 'linear')
  assert.equal(giantLinear.min, -9e9)
  assert.equal(giantLinear.max, 1.5e10)

  // 2. 中小规模 ETF（-1800万 ~ +2600万）：独立匹配千万级紧凑区间
  const smallLinear = computeTightFlowAxisBounds(-1.8e7, 2.6e7, 'linear')
  assert.equal(smallLinear.min, -2e7)
  assert.equal(smallLinear.max, 3e7)

  // 3. 单边净流入时也在负轴留出少量呼吸空间，不裁切 0 轴
  const oneSide = computeTightFlowAxisBounds(0, 5e8, 'compress')
  assert.ok(oneSide.max > 5e8 && oneSide.max < 6e8)
  assert.ok(oneSide.min < 0 && Math.abs(oneSide.min) < 1e8)
})

test('computeHorizonRangeStats 按 1/2/3/5年/全部联动独立极值，120根短窗锁定近1年并区分高低点先后顺序', () => {
  // 构造 600 根日 K：i=50 为 2年外更早低点 0.210；i=150 为 2年窗低点 0.326；后 252 根（近1年，i>=348）先底 0.480 后顶 1.517，最新 0.720
  const bars = []
  for (let i = 0; i < 600; i++) {
    const dt = `2025-01-${String((i % 28) + 1).padStart(2, '0')}`
    let high = 0.9
    let low = 0.75
    let close = 0.8
    if (i === 50) {
      low = 0.21
    } else if (i === 150) {
      low = 0.326
    } else if (i === 348) {
      // 近 1 年第一根：起涨前低点 0.480
      low = 0.48
    } else if (i === 480) {
      // 近 1 年高点 1.517
      high = 1.517
    } else if (i === 599) {
      high = 0.75
      low = 0.71
      close = 0.72
    }
    bars.push({ tradeDate: dt, high, low, close })
  }

  // 1) 1y 与 120 均按近 1 年（252 根）计算：低 0.480 早于高 1.517 -> lowAfterHigh=false（高于低点）
  const r1y = computeHorizonRangeStats(bars, '1y', 0.72)
  const r120 = computeHorizonRangeStats(bars, '120', 0.72)
  assert.ok(r1y && r120)
  assert.equal(r1y.windowLabel, '近 1 年')
  assert.equal(r1y.low, 0.48)
  assert.equal(r1y.high, 1.517)
  assert.equal(r1y.lowAfterHigh, false)
  assert.ok(Math.abs(r1y.aboveLowPct - 50) < 1e-6)
  assert.equal(r120.lockedFromShortPreset, true)
  assert.equal(r120.windowLabel, '近 1 年')
  assert.equal(r120.low, 0.48)
  assert.equal(r120.high, 1.517)

  // 2) 切换 2y（504 根，i>=96）后联动涵盖 0.326，但不越界到 2 年外的 0.210
  const r2y = computeHorizonRangeStats(bars, '2y', 0.72)
  assert.ok(r2y)
  assert.equal(r2y.windowLabel, '近 2 年')
  assert.equal(r2y.low, 0.326)
  assert.equal(r2y.high, 1.517)
  assert.equal(r2y.truncatedToAll, false)

  // 3) 切换 3y（600 < 756）时退回可用全部交易日并涵盖 0.210，标记 truncatedToAll=true
  const r3y = computeHorizonRangeStats(bars, '3y', 0.72)
  assert.ok(r3y)
  assert.equal(r3y.windowLabel, '近 3 年')
  assert.equal(r3y.low, 0.21)
  assert.equal(r3y.truncatedToAll, true)

  // 4) 先顶后底场景（如 159915）-> lowAfterHigh=true（距低反弹）
  const highFirst = [
    { tradeDate: '2026-06-25', high: 4.395, low: 4.1, close: 4.3 },
    { tradeDate: '2026-11-26', high: 2.3, low: 2.17, close: 2.2 },
    { tradeDate: '2026-12-25', high: 2.25, low: 2.19, close: 2.21 },
  ]
  const hf = computeHorizonRangeStats(highFirst, '1y', 2.21)
  assert.ok(hf)
  assert.equal(hf.lowAfterHigh, true)
  assert.equal(hf.low, 2.17)
  assert.equal(hf.high, 4.395)
})

test('alignDualFlowAxisBounds 严格对齐左右资金流双纵轴的 0 刻度线且完整覆盖数据极值', () => {
  const { left, right } = alignDualFlowAxisBounds(-10e8, 5e8, -2e8, 25e8, 'linear')
  const leftZeroRatio = -left.min / (left.max - left.min)
  const rightZeroRatio = -right.min / (right.max - right.min)
  assert.ok(Math.abs(leftZeroRatio - rightZeroRatio) < 1e-9, '左右双轴 0 线比例必须严格一致')
  assert.ok(left.min <= -10e8 && left.max >= 5e8)
  assert.ok(right.min <= -2e8 && right.max >= 25e8)
})
