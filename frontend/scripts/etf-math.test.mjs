import { test } from 'node:test'
import assert from 'node:assert/strict'
import { readFileSync } from 'node:fs'
import ts from 'typescript'

const file = new URL('../src/pages/etf/etfMath.ts', import.meta.url)
const js = ts.transpileModule(readFileSync(file, 'utf8'), {
  compilerOptions: { module: ts.ModuleKind.ESNext, target: ts.ScriptTarget.ES2020 },
}).outputText
const { simulate, trailing, premiumRank, parseFlows } = await import(
  'data:text/javascript;base64,' + Buffer.from(js).toString('base64')
)
const series = (fn) =>
  Array.from({ length: 120 }, (_, i) => ({
    date: new Date(Date.UTC(2026, 0, 1 + i)).toISOString().slice(0, 10),
    close: fn(i),
  }))
const flat = series(() => 10)
const pair = [
  { code: 'A', weight: 50 },
  { code: 'B', weight: 50 },
]
test('deposits are not profits and fixed prices preserve capital', () => {
  const r = simulate({ A: flat, B: flat }, pair, 1000, 0, 'quarter', 5)
  assert.equal(r.invested, 4000)
  assert.equal(r.value, r.invested)
  assert.ok(Math.abs(r.annual) < 1e-6)
  assert.equal(r.drawdown, 0)
  assert.equal(r.trades, 1)
})
test('deposits pay one-way fees and do not distort daily returns', () => {
  const r = simulate({ A: flat, B: flat }, pair, 1000, 5, 'fixed', 5)
  assert.ok(Math.abs(r.costs + r.value - r.invested) < 1e-7)
  const q = simulate({ A: series((i) => (i < 31 ? 10 : 9)), B: flat }, pair, 1000, 0, 'fixed', 5)
  assert.equal(q.curve[31].nav, 0.95)
})
test('drift rebalances next day only; a final close cannot execute a new signal', () => {
  const data = { A: series((i) => (i < 119 ? 10 : 20)), B: flat }
  assert.equal(simulate(data, pair, 1000, 0, 'drift', 5).trades, 0)
  data.A = series((i) => (i < 118 ? 10 : 20))
  assert.equal(simulate(data, pair, 1000, 0, 'drift', 5).trades, 1)
})
test('rejects invalid weights, duplicates and missing history', () => {
  assert.throws(() => simulate({ A: flat }, pair, 1000, 0, 'fixed', 5))
  assert.throws(() => simulate({ A: flat }, [pair[0], pair[0]], 1000, 0, 'fixed', 5))
  assert.throws(() => simulate({ A: flat }, [pair[0]], 1000, 0, 'fixed', 5))
})
test('incomplete or stale series stay missing', () => {
  assert.equal(trailing(flat, '2026-06-01', 5), null)
  assert.equal(trailing(flat, flat[119].date, 5), 0)
  assert.equal(premiumRank([-1, 2], 60), null)
  assert.equal(premiumRank([-1, 2, 0, 0.5], 4), 75)
})

test('flows use each day’s units delta times NAV, excluding missing intervals', () => {
  const dates = flat.slice(0, 7).map((p) => p.date)
  const lines = dates.map((d, i) => ['510300', d, 100 + i, i + 1].join(','))
  const result = parseFlows(lines.join('\n'), '510300', dates)
  assert.equal(result.windows[1].amount, 25)
  assert.equal(result.windows[2].amount, null)
  assert.equal(result.streak, 6)
  lines.splice(3, 1)
  assert.equal(parseFlows(lines.join('\n'), '510300', dates).windows[1].amount, null)
  assert.throws(() => parseFlows(lines.join('\n'), '510500', dates))
  assert.throws(() => parseFlows([...lines, lines[0]].join('\n'), '510300', dates))
})
