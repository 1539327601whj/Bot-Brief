import { test } from 'node:test'
import assert from 'node:assert/strict'
import { readFileSync } from 'node:fs'
import ts from 'typescript'

const file = new URL('../src/utils/globalBenchmarkTime.ts', import.meta.url)
const js = ts.transpileModule(readFileSync(file, 'utf8'), {
  compilerOptions: { module: ts.ModuleKind.ESNext, target: ts.ScriptTarget.ES2020 },
}).outputText
const {
  formatGlobalChipTime,
  summarizeGlobalFreshness,
  expectedMinBeijingDate,
} = await import(
  'data:text/javascript;base64,' + Buffer.from(js).toString('base64')
)

test('周三早盘前 08:56：美股昨夜收盘(美东12-29/北京12-30)与港股昨收(12-29)均判为新鲜，无误报', () => {
  // 北京时间 2026-12-30 08:56 = UTC 2026-12-30T00:56:00Z
  const wedMorning = new Date('2026-12-30T00:56:00Z')
  assert.equal(expectedMinBeijingDate('US', wedMorning), '2026-12-30')
  assert.equal(expectedMinBeijingDate('HK', wedMorning), '2026-12-29')
  assert.equal(expectedMinBeijingDate('JP', wedMorning), '2026-12-30')
  assert.equal(expectedMinBeijingDate('FX_FUTURES', wedMorning), '2026-12-29')

  const cards = [
    {
      symbol: 'usIXIC',
      name: '纳斯达克',
      regionTag: '美股隔夜',
      price: 24936.33,
      pctChange: -0.61,
      quoteTime: '2026-12-29 17:15:59',
      quoteTimeBeijing: '2026-12-30 06:15:59',
      marketTradeDate: '2026-12-29',
      timeSourceNote: '美东 2026-12-29 17:15（北京时间 2026-12-30 06:15）',
    },
    {
      symbol: 'gb_sox',
      name: '费城半导体',
      regionTag: '全球芯片',
      price: 9634.8,
      pctChange: -1.94,
      quoteTime: '2026-12-30 06:16:01',
      quoteTimeBeijing: '2026-12-30 06:16:01',
      marketTradeDate: '2026-12-29',
      timeSourceNote: '美东 2026-12-29 17:16（北京时间 2026-12-30 06:16）',
    },
    {
      symbol: 'hkHSI',
      name: '恒生指数',
      regionTag: '港股联动',
      price: 22496.09,
      pctChange: 0.5,
      quoteTime: '2026-12-29 18:31:05',
      quoteTimeBeijing: '2026-12-29 18:31:05',
      marketTradeDate: '2026-12-29',
      timeSourceNote: '北京时间 2026-12-29 18:31',
    },
    {
      symbol: 'fx_susdcnh',
      name: '离岸人民币',
      regionTag: '汇率风向',
      price: 6.6697,
      pctChange: -0.01,
      quoteTime: '2026-12-30 08:56:37',
      quoteTimeBeijing: '2026-12-30 08:56:37',
      marketTradeDate: '2026-12-30',
      timeSourceNote: '北京时间 2026-12-30 08:56',
    },
  ]

  const nasdaq = formatGlobalChipTime(cards[0], wedMorning)
  assert.equal(nasdaq.shortLabel, '12-30 06:15')
  assert.equal(nasdaq.stale, false)

  const hk = formatGlobalChipTime(cards[2], wedMorning)
  assert.equal(hk.shortLabel, '12-29 18:31')
  assert.equal(hk.stale, false)

  const summary = summarizeGlobalFreshness(cards, wedMorning)
  assert.equal(summary.usStale, false)
  assert.equal(summary.usLabel, '美股隔夜：美东 12-29（北京 12-30 06:16）')
  assert.equal(summary.otherLabel, '港股 12-29 · 亚太/期汇 12-30 08:56')
  assert.equal(summary.staleItems.length, 0)
})

test('周三早盘美股若停留在前天晚上(美东12-28/北京12-29)或新旧混杂，立即标滞后提醒', () => {
  const wedMorning = new Date('2026-12-30T00:56:00Z')
  const staleUsCard = {
    symbol: 'usIXIC',
    name: '纳斯达克',
    regionTag: '美股隔夜',
    price: 25000,
    pctChange: 0.4,
    quoteTime: '2026-12-28 17:15:59',
    quoteTimeBeijing: '2026-12-29 06:15:59',
    marketTradeDate: '2026-12-28',
  }
  const meta = formatGlobalChipTime(staleUsCard, wedMorning)
  assert.equal(meta.shortLabel, '12-29 06:15')
  assert.equal(meta.stale, true)

  const sumAllStale = summarizeGlobalFreshness([staleUsCard], wedMorning)
  assert.equal(sumAllStale.usStale, true)
  assert.match(sumAllStale.usLabel || '', /美东 12-28.*非最新收盘/)
  assert.equal(sumAllStale.staleItems.length, 1)

  const freshSox = {
    symbol: 'gb_sox',
    name: '费城半导体',
    regionTag: '全球芯片',
    price: 9634.8,
    pctChange: -1.94,
    quoteTime: '2026-12-30 06:16:01',
    quoteTimeBeijing: '2026-12-30 06:16:01',
    marketTradeDate: '2026-12-29',
  }
  const sumMixed = summarizeGlobalFreshness([staleUsCard, freshSox], wedMorning)
  assert.equal(sumMixed.usStale, true)
  assert.match(sumMixed.usLabel || '', /12-28~12-29.*日期不一致/)
})

test('周一早盘与旧缓存降级：周五美股收盘不误报滞后，旧 6 字段美东时间自动换算北京时间，缺日期明示时间缺失', () => {
  // 2026-12-28 周一北京时间 08:56 = UTC 2026-12-28T00:56:00Z
  const monMorning = new Date('2026-12-28T00:56:00Z')
  const legacyFriNasdaq = {
    symbol: 'usIXIC',
    name: '纳斯达克',
    regionTag: '美股隔夜',
    price: 25100,
    pctChange: 0.3,
    quoteTime: '2026-12-25 17:15:59', // 仅旧字段，无 quoteTimeBeijing
  }
  const meta = formatGlobalChipTime(legacyFriNasdaq, monMorning)
  assert.equal(meta.beijingDate, '2026-12-26')
  assert.equal(meta.shortLabel, '12-26 06:15')
  assert.equal(meta.stale, false)

  const missingDateFx = {
    symbol: 'fx_susdcnh',
    name: '离岸人民币',
    regionTag: '汇率风向',
    price: 6.67,
    pctChange: -0.01,
    quoteTime: '08:56:37',
  }
  const fxMeta = formatGlobalChipTime(missingDateFx, monMorning)
  assert.equal(fxMeta.missing, true)
  assert.equal(fxMeta.shortLabel, '时间缺失')
})
