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
  SIGNAL_HORIZONS,
  entryExcessForHorizon,
  entryReturnForHorizon,
  filterHorizonsByViewMode,
  filterJournalEntries,
  formatRatePct,
  formatSignedPct,
  formatValuationBadge,
  pickDefaultFocusHorizon,
} = await loadTsModule('../src/utils/signalTrackingHelpers.ts')

test('filterHorizonsByViewMode 按全部/短线/波段中线正确切分 6 个验证周期', () => {
  assert.deepEqual(
    filterHorizonsByViewMode(SIGNAL_HORIZONS, 'ALL').map(h => h.days),
    [1, 3, 5, 10, 20, 60],
  )
  assert.deepEqual(
    filterHorizonsByViewMode(SIGNAL_HORIZONS, 'SHORT').map(h => h.days),
    [1, 3, 5],
  )
  assert.deepEqual(
    filterHorizonsByViewMode(SIGNAL_HORIZONS, 'SWING_MID').map(h => h.days),
    [10, 20, 60],
  )
})

test('pickDefaultFocusHorizon 优先选择已有结算样本的最优波段周期，无样本回退 T+20', () => {
  assert.equal(pickDefaultFocusHorizon({ settledCountsByHorizon: { 'T+1': 12, 'T+3': 6, 'T+20': 0 } }), 3)
  assert.equal(pickDefaultFocusHorizon({ settledCountsByHorizon: { 'T+1': 30, 'T+10': 15, 'T+20': 8 } }), 20)
  assert.equal(pickDefaultFocusHorizon({ settledCountsByHorizon: { 'T+1': 0, 'T+3': 0 } }), 20)
  assert.equal(pickDefaultFocusHorizon(null), 20)
})

test('filterJournalEntries 与单笔多周期取值、格式化保持诚实准确', () => {
  const entries = [
    {
      id: 1,
      signalDate: '2026-12-30',
      etfCode: '512480',
      etfName: '半导体ETF',
      sectorName: '科技与AI',
      signalType: 'BULLISH',
      signalLabel: '偏利好',
      sentimentScore: 60,
      basePrice: 1.05,
      valuationZone: 'LOW',
      valuationBasis: 'PE_PERCENTILE',
      valuationPercentile: 18.4,
      leadNewsTitle: '国产算力芯片订单大增',
      leadNewsTier: 'L1',
      legacy: false,
      t1ReturnPct: 1.8,
      t3ReturnPct: 3.2,
      t5ReturnPct: null,
      t10ReturnPct: null,
      t20ReturnPct: 9.5,
      t60ReturnPct: null,
      t1ExcessPct: 1.1,
      t3ExcessPct: 2.0,
      t5ExcessPct: null,
      t10ExcessPct: null,
      t20ExcessPct: 5.4,
      t60ExcessPct: null,
    },
    {
      id: 2,
      signalDate: '2026-12-29',
      etfCode: '512000',
      etfName: '券商ETF',
      sectorName: '金融与红利',
      signalType: 'BEARISH',
      signalLabel: '偏利空',
      sentimentScore: -40,
      basePrice: 0.46,
      valuationZone: 'HIGH',
      valuationBasis: 'PRICE_1Y',
      valuationPercentile: 82.0,
      leadNewsTitle: '融资收紧预期升温',
      leadNewsTier: 'L2',
      legacy: false,
      t1ReturnPct: -1.2,
      t3ReturnPct: null,
      t5ReturnPct: null,
      t10ReturnPct: null,
      t20ReturnPct: null,
      t60ReturnPct: null,
      t1ExcessPct: -0.9,
      t3ExcessPct: null,
      t5ExcessPct: null,
      t10ExcessPct: null,
      t20ExcessPct: null,
      t60ExcessPct: null,
    },
  ]

  assert.equal(entryReturnForHorizon(entries[0], 20), 9.5)
  assert.equal(entryExcessForHorizon(entries[0], 20), 5.4)
  assert.equal(entryReturnForHorizon(entries[0], 60), null)

  const onlyLowBull = filterJournalEntries(entries, {
    signalType: 'BULLISH',
    sectorName: '科技与AI',
    valuationZone: 'LOW',
    keyword: '算力',
  })
  assert.equal(onlyLowBull.length, 1)
  assert.equal(onlyLowBull[0].etfCode, '512480')

  assert.equal(formatSignedPct(1.8), '+1.80%')
  assert.equal(formatSignedPct(-0.5), '-0.50%')
  assert.equal(formatSignedPct(null), '--')
  assert.equal(formatRatePct(66.7), '66.7%')
  assert.equal(formatRatePct(null), '--')

  assert.deepEqual(formatValuationBadge('LOW', 'PE_PERCENTILE', 18.4), { label: '低估 18%', tone: 'is-low' })
  assert.deepEqual(formatValuationBadge('HIGH', 'PRICE_1Y', 82), { label: '价高 82%', tone: 'is-high' })
  assert.deepEqual(formatValuationBadge('UNKNOWN', 'NONE', null), { label: '未记估值', tone: 'is-unknown' })
})
