import { test } from 'node:test'
import assert from 'node:assert/strict'
import { readFileSync } from 'node:fs'
import ts from 'typescript'

function loadTsModule(relPath) {
  const file = new URL(relPath, import.meta.url)
  const js = ts.transpileModule(readFileSync(file, 'utf8'), {
    compilerOptions: { module: ts.ModuleKind.ESNext, target: ts.ScriptTarget.ES2020 },
  }).outputText
  return import('data:text/javascript;base64,' + Buffer.from(js).toString('base64'))
}

const {
  STATIC_LAYER_ZLEVEL,
  INTERACTIVE_LAYER_ZLEVEL,
  DENSE_SERIES_THRESHOLD,
  buildPrimaryTurnoverBreadthOption,
  buildMarginRatioOption,
  buildBroadEtfDivergenceOption,
  buildStyleCrowdingOption,
  buildVolumeBjOption,
  buildMarginLeverageOption,
  buildSouthboundFlowOption,
  buildVolumeQualityDualTrackOption,
} = await loadTsModule('../src/pages/marketFlow/marketFlowCharts.ts')

const COLORS = {
  text: '#f4f7fb',
  muted: '#9aa4b5',
  subtle: '#667085',
  border: 'rgba(255,255,255,0.14)',
  accent: '#8b9cff',
  accentStrong: '#a8b2ff',
  accentSoft: 'rgba(139,156,255,0.14)',
  teal: '#00d4aa',
  success: '#3dd68c',
  warning: '#f5c451',
  danger: '#ff6b6b',
  up: '#ff4d4f',
  down: '#14b86a',
  surface: '#161b22',
  bg: '#0b0f19',
}

function makePoints(count, withBreadth = true) {
  const pts = []
  for (let i = 0; i < count; i++) {
    const pct = i % 2 === 0 ? 0.65 : -0.45
    pts.push({
      tradeDate: `2022-${String((Math.floor(i / 20) % 12) + 1).padStart(2, '0')}-${String((i % 28) + 1).padStart(2, '0')}`,
      shAmount: 5000e8,
      szAmount: 6000e8,
      bjAmount: 80e8,
      totalAmount: (10000 + (i % 50) * 100) * 1e8,
      totalAmountMa20: 11000e8,
      totalVolume: 9e8,
      shClose: 3100 + (i % 200),
      shPctChange: pct,
      szClose: 10200,
      szPctChange: pct,
      upCount: withBreadth && i >= count - 32 ? 3000 : null,
      downCount: withBreadth && i >= count - 32 ? 2000 : null,
      flatCount: withBreadth && i >= count - 32 ? 100 : null,
      upRatioPct: withBreadth && i >= count - 32 ? (i % 2 === 0 ? 62 : 34) : null,
      mainNetInflow: null,
      marginBalance: 1.8e12,
      marginFinanceBalance: 1.75e12,
      marginBuyAmount: 950e8,
      marginBuyRatioPct: 9.2,
      marginNetBuy: (i % 2 === 0 ? 25 : -18) * 1e8,
      southboundNetInflow: (i % 2 === 0 ? 40 : -20) * 1e8,
      southboundShNet: 20e8,
      southboundSzNet: 10e8,
      southboundDealAmount: 300e8,
      hs300Close: 3800 + (i % 100),
      csi1000Close: 6000 + (i % 150),
      styleRatio: 100 + (i % 10),
      broadEtfNetFlow: i >= count - 200 ? (i % 2 === 0 ? 15 : -10) * 1e8 : null,
      top5IndustrySharePct: i >= count - 32 ? 31.5 : null,
    })
  }
  return pts
}

function assertLayeredPerfOption(label, option, expectNoAnimation) {
  assert.equal(option.animation, !expectNoAnimation, `${label} animation`)
  assert.equal(option.tooltip.transitionDuration, 0, `${label} tooltip 应零拖尾`)
  assert.equal(option.axisPointer.zlevel, INTERACTIVE_LAYER_ZLEVEL, `${label} axisPointer 应在交互层`)
  assert.equal(option.axisPointer.triggerEmphasis, false, `${label} axisPointer 应禁用联动高亮重绘`)
  assert.equal(option.legend.zlevel, INTERACTIVE_LAYER_ZLEVEL, `${label} legend 应在交互层`)

  const slider = option.dataZoom.find((dz) => dz.type === 'slider')
  assert.ok(slider, `${label} 应存在 slider dataZoom`)
  assert.equal(slider.zlevel, INTERACTIVE_LAYER_ZLEVEL, `${label} slider 应在交互层`)

  const xAxes = Array.isArray(option.xAxis) ? option.xAxis : [option.xAxis]
  for (const ax of xAxes) {
    assert.equal(ax.zlevel, STATIC_LAYER_ZLEVEL, `${label} xAxis 应在静态层`)
    assert.equal(ax.axisPointer.zlevel, INTERACTIVE_LAYER_ZLEVEL, `${label} xAxis.axisPointer 应在交互层`)
  }

  for (const s of option.series) {
    assert.equal(s.zlevel, STATIC_LAYER_ZLEVEL, `${label} series(${s.name}) 应在静态层`)
    assert.equal(s.silent, true, `${label} series(${s.name}) 应静默避免悬停命中检测`)
    assert.equal(s.emphasis?.disabled, true, `${label} series(${s.name}) 应关闭 emphasis 重绘`)
    if (s.type === 'bar') {
      assert.equal(s.large, false, `${label} bar(${s.name}) 严禁启用 large:true 避免 Skia 500ms 悬崖与丢色`)
    }
  }
}

test('3年/5年(1250日)全套成交与资金流图表均禁用 large:true 并严格执行静/动 Canvas 分层', () => {
  const pts1250 = makePoints(1250, true)
  const pts1250NoBreadth = makePoints(1250, false)

  assert.equal(STATIC_LAYER_ZLEVEL, 0)
  assert.ok(INTERACTIVE_LAYER_ZLEVEL > STATIC_LAYER_ZLEVEL)
  assert.ok(1250 > DENSE_SERIES_THRESHOLD)

  const cases = [
    ['主图-含宽度联动', buildPrimaryTurnoverBreadthOption(pts1250, COLORS, 'sh', 'index')],
    ['主图-纯成交额', buildPrimaryTurnoverBreadthOption(pts1250NoBreadth, COLORS, 'hs300', 'index')],
    ['副图-杠杆情绪', buildMarginRatioOption(pts1250, COLORS)],
    ['副图-宽基ETF逆势', buildBroadEtfDivergenceOption(pts1250, COLORS)],
    ['副图-风格与抱团', buildStyleCrowdingOption(pts1250, COLORS)],
    ['副图-手数与北证50', buildVolumeBjOption(pts1250, COLORS)],
    ['Tab4-两融余额与净流入', buildMarginLeverageOption(pts1250, COLORS)],
    ['Tab4-港股通南向', buildSouthboundFlowOption(pts1250, COLORS)],
  ]

  for (const [label, opt] of cases) {
    // 宽基ETF逆势在测试数据中仅有 200 天，短于阈值保留动画；其余 1250 天均关闭动画
    const expectNoAnim = label !== '副图-宽基ETF逆势'
    assertLayeredPerfOption(label, opt, expectNoAnim)
  }
})

test('5年(1250日)主图完整保留逐日红涨绿跌柱色（不再被 large:true 吞成纯蓝紫）', () => {
  const pts1250 = makePoints(1250, true)
  const opt = buildPrimaryTurnoverBreadthOption(pts1250, COLORS, 'sh', 'index')
  const amtBar = opt.series[0]
  assert.equal(amtBar.large, false)
  assert.equal(amtBar.data.length, 1250)
  assert.equal(amtBar.data[0].itemStyle.color, COLORS.up)
  assert.equal(amtBar.data[1].itemStyle.color, COLORS.down)

  // 短区间（120日）仍保留入场动画
  const opt120 = buildPrimaryTurnoverBreadthOption(makePoints(120, true), COLORS, 'sh', 'index')
  assert.equal(opt120.animation, true)
})

test('量能成色双轨演变图在长区间禁用 large:true 并保持静/动分层且缺失留空不补 0', () => {
  const days = []
  for (let i = 0; i < 400; i++) {
    days.push({
      tradeDate: `2025-${String((Math.floor(i / 28) % 12) + 1).padStart(2, '0')}-${String((i % 28) + 1).padStart(2, '0')}`,
      totalAmount: 13000e8,
      amountDelta: 500e8,
      vsMa20Ratio: 1.05,
      shPctChange: 0.5,
      upRatioPct: 62,
      hs300PctChange: 0.4,
      csi1000PctChange: 1.1,
      styleSpreadPct: -0.7,
      coreBroadTurnover: 300e8,
      coreBroadTurnoverSharePct: 2.3,
      coreBroadVsMa20: 1.1,
      coreBroadAvgPremiumPct: null,
      broadEtfNetFlow: i % 10 === 0 ? null : (i % 3 === 0 ? 40e8 : -10e8),
      sectorEtfNetFlow: 15e8,
      safeHavenEtfNetFlow: -5e8,
      marginNetBuy: 20e8,
      organicNetFlow: i % 15 === 0 ? null : 35e8,
      t0Code: 'ORGANIC_EXPAND',
      t0Label: '内生扩散放量',
      t0Tone: 'organic',
      t0Summary: 'ok',
      t1Code: 'VERIFIED_ORGANIC',
      t1Label: '实锤内生进场',
      t1Tone: 'organic',
      t1Summary: 'ok',
      effectiveCode: 'VERIFIED_ORGANIC',
      effectiveLabel: '实锤内生进场',
      effectiveTone: 'organic',
      effectiveSummary: 'ok',
      verifiedByT1: true,
    })
  }
  const opt = buildVolumeQualityDualTrackOption(days, COLORS)
  assertLayeredPerfOption('量能成色双轨演变图', opt, true)
  // 第 0 个点 broadEtfNetFlow 为 null，必须保持 null 而不是 0
  assert.equal(opt.series[0].data[0].value, null)
  assert.equal(opt.series[1].data[0].value, null)
  assert.equal(opt.series[1].data[1].value, 35)
})
