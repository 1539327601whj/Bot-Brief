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
  buildAnchorSummaryTooltip,
  formatRoePct,
  formatValuationNum,
  formatValuationWindowTooltip,
  hasValidHorizonWindows,
  pePbSignalTone,
  resolveValuationBarMode,
  roeQualityBadge,
  valuationAnchorTone,
} = await loadTsModule('../src/utils/klineValuationView.ts')

const validWindow = {
  years: 10,
  label: '近10年',
  percentile: 27.8,
  medianPe: 1.45,
  avgPe: 1.5,
  minPe: 1.1,
  maxPe: 2.1,
  sampleCount: 517,
  fromDate: '2016-12-29',
  covered: true,
  actualSpanYears: 10,
}

const emptyWindow = {
  years: 10,
  label: '近10年',
  percentile: null,
  medianPe: null,
  avgPe: null,
  minPe: null,
  maxPe: null,
  sampleCount: 0,
  fromDate: null,
  covered: false,
  actualSpanYears: null,
}

test('resolveValuationBarMode 在双历史/单PB(亏损股)/无历史场景下正确切模', () => {
  const both = {
    available: true,
    hasHistory: true,
    currentPe: 13.08,
    windows: [validWindow],
    pbWindows: [validWindow],
  }
  assert.equal(resolveValuationBarMode(both, 'pe'), 'pe')
  assert.equal(resolveValuationBarMode(both, 'pb'), 'pb')

  // 亏损周期股：无 PE 历史但有多年 PB 历史 -> 必须自动落到 pb 视图
  const lossWithPb = {
    available: false,
    hasHistory: false,
    currentPe: null,
    windows: [emptyWindow],
    pbWindows: [validWindow],
  }
  assert.equal(resolveValuationBarMode(lossWithPb, 'pe'), 'pb')

  // 仅 PE 历史无 PB 历史 -> 固定 pe
  const peOnly = {
    available: true,
    hasHistory: true,
    currentPe: 22.1,
    windows: [validWindow],
    pbWindows: [],
  }
  assert.equal(resolveValuationBarMode(peOnly, 'pb'), 'pe')

  // 非权益或快照 -> notice
  const noticeOnly = {
    available: false,
    hasHistory: false,
    currentPe: null,
    windows: [emptyWindow],
    pbWindows: [],
  }
  assert.equal(resolveValuationBarMode(noticeOnly, 'pe'), 'notice')
  assert.equal(hasValidHorizonWindows([emptyWindow]), false)
  assert.equal(hasValidHorizonWindows([validWindow]), true)
})

test('估值主锚样式、交叉信号样式、ROE质量等级与缺失值格式化保持诚实不造0', () => {
  assert.equal(valuationAnchorTone('PB_ROE'), 'is-pb-roe')
  assert.equal(valuationAnchorTone('PE_ROE'), 'is-pe-roe')
  assert.equal(valuationAnchorTone('PE_GROWTH'), 'is-pe-growth')
  assert.equal(valuationAnchorTone('NON_EQUITY'), 'is-non-equity')

  assert.equal(pePbSignalTone('PE_HIGH_PB_LOW'), 'is-warn')
  assert.equal(pePbSignalTone('LOW_PB_LOW_ROE'), 'is-warn')
  assert.equal(pePbSignalTone('BOTH_LOW_SOLID_ROE'), 'is-low')

  assert.deepEqual(roeQualityBadge(15.2), { label: '盈利质量较强', tone: 'is-low' })
  assert.deepEqual(roeQualityBadge(9.3), { label: '盈利质量中性', tone: 'is-mid' })
  assert.deepEqual(roeQualityBadge(3.8), { label: 'ROE 偏低', tone: 'is-high' })
  assert.equal(roeQualityBadge(null), null)

  assert.equal(formatValuationNum(null), '--')
  assert.equal(formatValuationNum(1.3614), '1.36')
  assert.equal(formatRoePct(null), '--')
  assert.equal(formatRoePct(10.38), '10.4%')

  const tip = formatValuationWindowTooltip('PB', 1.36, validWindow)
  assert.ok(tip.includes('近10年 PB'))
  assert.ok(tip.includes('27.8%'))

  const summaryTip = buildAnchorSummaryTooltip({
    available: true,
    hasHistory: true,
    currentPe: 13.08,
    asOfDate: '2026-12-29',
    valuationZone: 'MID',
    valuationLabel: '10年适中',
    targetIndexCode: 'SH000300',
    targetIndexName: '沪深300',
    source: 'csindex',
    sourceLabel: '中证官网',
    frequency: 'daily',
    historyCount: 3850,
    historyFromDate: '2011-06-28',
    historyToDate: '2026-12-29',
    note: 'PE口径说明',
    windows: [validWindow],
    valuationAnchorCode: 'PE_ROE',
    valuationAnchorLabel: 'PE+ROE 并重',
    valuationAnchorNote: '盈利稳健',
    currentPb: 1.36,
    pbAsOfDate: '2026-12-29',
    pbPercentile: 27.8,
    pbPercentileLabel: '10年分位',
    pbSourceLabel: '蛋卷估值',
    currentRoe: 10.38,
    roeSourceLabel: '蛋卷估值',
    roeReportDate: '2026-12-29',
    pePbSignalCode: 'PE_HIGH_PB_LOW',
    pePbSignalLabel: 'PE高·PB低',
    pePbSignalNote: '交叉核验说明',
  })
  assert.ok(summaryTip.includes('PE+ROE 并重'))
  assert.ok(summaryTip.includes('PB：1.36'))
  assert.ok(summaryTip.includes('ROE：10.38%'))
  assert.ok(summaryTip.includes('PE高·PB低'))
})
