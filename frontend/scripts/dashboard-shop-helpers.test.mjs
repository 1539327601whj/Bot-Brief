import test from 'node:test'
import assert from 'node:assert/strict'
import ts from 'typescript'
import fs from 'node:fs'
import path from 'node:path'
import { fileURLToPath } from 'node:url'

const __dirname = path.dirname(fileURLToPath(import.meta.url))
const srcPath = path.resolve(__dirname, '../src/utils/dashboardShopHelpers.ts')
const source = fs.readFileSync(srcPath, 'utf-8')
const transpiled = ts.transpileModule(source, {
  compilerOptions: { module: ts.ModuleKind.ESNext, target: ts.ScriptTarget.ES2022 },
}).outputText
const mod = await import(`data:text/javascript;base64,${Buffer.from(transpiled, 'utf-8').toString('base64')}`)

test('cockpit failure without cache returns error rather than fake empty holdings', () => {
  const slice = mod.resolveCockpitFailure(null, p => p.totalCount > 0, '502 Bad Gateway')
  assert.equal(slice.status, 'error')
  assert.equal(slice.data, null)
  assert.equal(slice.error, '502 Bad Gateway')
})

test('cockpit failure with fresh cache falls back to stale state with timestamp', () => {
  const now = Date.parse('2026-12-29T10:00:00.000Z')
  const cached = {
    savedAt: '2026-12-29T09:15:00.000Z',
    data: { totalCount: 3, totalAssets: 50000 },
  }
  const slice = mod.resolveCockpitFailure(cached, p => p.totalCount > 0, 'Timeout', 24 * 3600 * 1000, now)
  assert.equal(slice.status, 'stale')
  assert.equal(slice.data.totalCount, 3)
  assert.equal(slice.cachedAt, cached.savedAt)
})

test('cockpit failure with expired cache (>24h) returns error instead of stale', () => {
  const now = Date.parse('2026-12-29T10:00:00.000Z')
  const old = {
    savedAt: '2026-12-27T08:00:00.000Z',
    data: { totalCount: 3 },
  }
  const slice = mod.resolveCockpitFailure(old, p => p.totalCount > 0, 'Timeout', 24 * 3600 * 1000, now)
  assert.equal(slice.status, 'error')
  assert.equal(slice.data, null)
})

test('cockpit success distinguishes real empty holdings vs ready holdings', () => {
  const empty = mod.resolveCockpitSuccess({ totalCount: 0 }, p => p.totalCount > 0)
  assert.equal(empty.status, 'empty')

  const ready = mod.resolveCockpitSuccess({ totalCount: 2 }, p => p.totalCount > 0)
  assert.equal(ready.status, 'ready')
  assert.equal(ready.data.totalCount, 2)
})

test('cockpit cache key isolates different users and demo mode', () => {
  assert.notEqual(
    mod.cockpitCacheKey(1, false, 'portfolio'),
    mod.cockpitCacheKey(2, false, 'portfolio'),
  )
  assert.notEqual(
    mod.cockpitCacheKey(1, false, 'portfolio'),
    mod.cockpitCacheKey(1, true, 'portfolio'),
  )
})

test('shop compare hint handles missing previous, genuine zero previous, and normal rates', () => {
  const missing = mod.formatShopCompareHint(null, 'MISSING_PREVIOUS', 'sales')
  assert.equal(missing.tone, 'muted')
  assert.match(missing.text, /缺数据/)

  const prevZeroSales = mod.formatShopCompareHint(null, 'PREVIOUS_ZERO', 'sales')
  assert.equal(prevZeroSales.tone, 'up')
  assert.match(prevZeroSales.text, /¥0\.00/)
  assert.doesNotMatch(prevZeroSales.text, /100/)

  const prevZeroOrders = mod.formatShopCompareHint(null, 'PREVIOUS_ZERO', 'order')
  assert.equal(prevZeroOrders.tone, 'up')
  assert.match(prevZeroOrders.text, /0 单/)

  const up = mod.formatShopCompareHint(25, 'COMPARABLE', 'sales')
  assert.equal(up.text, '较前一日 +25.00%')
  assert.equal(up.tone, 'up')

  const down = mod.formatShopCompareHint(-12.5, 'COMPARABLE', 'order')
  assert.equal(down.text, '较前一日 -12.50%')
  assert.equal(down.tone, 'down')

  const flat = mod.formatShopCompareHint(0, 'COMPARABLE', 'sales')
  assert.equal(flat.text, '较前一日 0.00%')
  assert.equal(flat.tone, 'flat')
})

test('shop trend day classifier separates missing gap, genuine zero, and positive sales', () => {
  const missing = mod.classifyShopTrendDay({ date: '2026-12-28', hasData: false, salesAmount: null, orderCount: null }, 5000)
  assert.equal(missing.kind, 'missing')
  assert.equal(missing.heightPct, 0)
  assert.match(missing.tooltip, /缺失/)

  const zero = mod.classifyShopTrendDay({ date: '2026-12-27', hasData: true, salesAmount: 0, orderCount: 0 }, 5000)
  assert.equal(zero.kind, 'zero')
  assert.match(zero.tooltip, /真实 0 销售/)

  const data = mod.classifyShopTrendDay({ date: '2026-12-29', hasData: true, salesAmount: 2500, orderCount: 20 }, 5000)
  assert.equal(data.kind, 'data')
  assert.equal(data.heightPct, 50)
  assert.match(data.tooltip, /20 单/)
})
