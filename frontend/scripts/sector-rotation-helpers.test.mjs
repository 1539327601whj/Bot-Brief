import { test } from 'node:test'
import assert from 'node:assert/strict'
import { readFileSync } from 'node:fs'
import ts from 'typescript'

const file = new URL('../src/utils/sectorRotationHelpers.ts', import.meta.url)
const js = ts.transpileModule(readFileSync(file, 'utf8'), {
  compilerOptions: { module: ts.ModuleKind.ESNext, target: ts.ScriptTarget.ES2020 },
}).outputText
const {
  heatCellTier,
  formatShortDateLabel,
  formatYiMetric,
  formatSectorPct,
  computeBreadthWidths,
  breadthUpRatio,
  compareNullableNumber,
} = await import(
  'data:text/javascript;base64,' + Buffer.from(js).toString('base64')
)

test('heatCellTier 按 4 档红涨绿跌与平盘/空值准确分级', () => {
  assert.equal(heatCellTier(null), 'is-empty')
  assert.equal(heatCellTier(undefined), 'is-empty')
  assert.equal(heatCellTier(Number.NaN), 'is-empty')
  assert.equal(heatCellTier(0), 'is-flat')
  assert.equal(heatCellTier(-0.002), 'is-flat')
  assert.equal(heatCellTier(0.15), 'is-up-1')
  assert.equal(heatCellTier(0.4), 'is-up-2')
  assert.equal(heatCellTier(1.0), 'is-up-3')
  assert.equal(heatCellTier(2.45), 'is-up-4')
  assert.equal(heatCellTier(-0.2), 'is-down-1')
  assert.equal(heatCellTier(-0.85), 'is-down-2')
  assert.equal(heatCellTier(-1.26), 'is-down-3')
  assert.equal(heatCellTier(-3.92), 'is-down-4')
})

test('formatShortDateLabel / formatYiMetric / formatSectorPct 规范处理正负号、零值与缺失值', () => {
  assert.equal(formatShortDateLabel('2026-12-29'), '12-29')
  assert.equal(formatShortDateLabel(''), '—')

  assert.equal(formatYiMetric(null), '—')
  assert.equal(formatYiMetric(145.67), '145.7亿')
  assert.equal(formatYiMetric(12.345), '12.35亿')
  assert.equal(formatYiMetric(8.2, { signed: true }), '+8.20亿')
  assert.equal(formatYiMetric(-4.18, { signed: true }), '-4.18亿')

  assert.equal(formatSectorPct(null), '—')
  assert.equal(formatSectorPct(-0.001), '0.00%')
  assert.equal(formatSectorPct(0.99), '+0.99%')
  assert.equal(formatSectorPct(-3.92), '-3.92%')
})

test('computeBreadthWidths 与 compareNullableNumber 边界计算准确且空值始终沉底', () => {
  assert.deepEqual(computeBreadthWidths(0, 0, 0), { upPct: 0, flatPct: 0, downPct: 0 })
  const w = computeBreadthWidths(3, 1, 6)
  assert.equal(w.upPct, 30)
  assert.equal(w.flatPct, 10)
  assert.equal(w.downPct, 60)
  assert.equal(breadthUpRatio(3, 1, 6), 0.3)
  assert.equal(breadthUpRatio(0, 0, 0), -1)

  const arr = [null, -1.5, 2.3, undefined, 0.5]
  const desc = [...arr].sort((a, b) => compareNullableNumber(a, b, 'desc'))
  assert.deepEqual(desc.slice(0, 3), [2.3, 0.5, -1.5])
  assert.equal(desc[3] == null && desc[4] == null, true)

  const asc = [...arr].sort((a, b) => compareNullableNumber(a, b, 'asc'))
  assert.deepEqual(asc.slice(0, 3), [-1.5, 0.5, 2.3])
  assert.equal(asc[3] == null && asc[4] == null, true)
})
