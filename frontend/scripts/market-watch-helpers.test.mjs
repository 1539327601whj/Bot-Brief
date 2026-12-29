import { test } from 'node:test'
import assert from 'node:assert/strict'
import { readFileSync } from 'node:fs'
import ts from 'typescript'

const file = new URL('../src/utils/marketWatchHelpers.ts', import.meta.url)
const js = ts.transpileModule(readFileSync(file, 'utf8'), {
  compilerOptions: { module: ts.ModuleKind.ESNext, target: ts.ScriptTarget.ES2020 },
}).outputText
const {
  canonicalKlineIdentity,
  normalizeSectorLeaderSymbol,
  getBeijingTradingPhase,
  evaluateAutoRefreshTick,
  shouldCommitPulseSnapshot,
  buildPrioritizedRequestCodes,
  mergePersonalStocksAndEtfs,
} = await import(
  'data:text/javascript;base64,' + Buffer.from(js).toString('base64')
)

test('canonicalKlineIdentity 严格区分 SH000001 上证指数与 SZ000001/000001 平安银行且规范化股票/ETF前缀', () => {
  const shIdx = canonicalKlineIdentity('SH000001', 'INDEX')
  const shIdxBare = canonicalKlineIdentity('sh000001')
  const szStock = canonicalKlineIdentity('SZ000001', 'STOCK')
  const bareStock = canonicalKlineIdentity('000001', 'STOCK')
  const sinaStock = canonicalKlineIdentity('sh600036', 'STOCK')
  const etf = canonicalKlineIdentity('sh510300', 'ETF')
  const globalIdx = canonicalKlineIdentity('usIXIC', 'GLOBAL')

  assert.equal(shIdx.key, 'INDEX:SH000001')
  assert.equal(shIdxBare.key, 'INDEX:SH000001')
  assert.equal(shIdx.bareEquityCode, null)

  assert.equal(szStock.key, 'STOCK:000001')
  assert.equal(bareStock.key, 'STOCK:000001')
  assert.equal(szStock.bareEquityCode, '000001')
  assert.notEqual(shIdx.key, szStock.key)

  assert.equal(sinaStock.key, 'STOCK:600036')
  assert.equal(sinaStock.queryCode, '600036')
  assert.equal(sinaStock.bareEquityCode, '600036')

  assert.equal(etf.key, 'ETF:510300')
  assert.equal(etf.bareEquityCode, '510300')

  assert.equal(globalIdx.key, 'GLOBAL:usIXIC')
  assert.equal(globalIdx.bareEquityCode, null)
})

test('normalizeSectorLeaderSymbol 剥离新浪前缀、保留市场与 STOCK 类型并拒绝指数代码', () => {
  assert.deepEqual(normalizeSectorLeaderSymbol('sh600036'), {
    bareCode: '600036',
    market: 'SH',
    assetType: 'STOCK',
  })
  assert.deepEqual(normalizeSectorLeaderSymbol('sz002104'), {
    bareCode: '002104',
    market: 'SZ',
    assetType: 'STOCK',
  })
  assert.deepEqual(normalizeSectorLeaderSymbol('bj830799'), {
    bareCode: '830799',
    market: 'BJ',
    assetType: 'STOCK',
  })
  assert.equal(normalizeSectorLeaderSymbol('sh000001'), null)
  assert.equal(normalizeSectorLeaderSymbol('sz399001'), null)
  assert.equal(normalizeSectorLeaderSymbol('invalid'), null)
})

test('evaluateAutoRefreshTick 在午休跨 13:00、盘前跨 09:25 与切回可见节流时正确恢复自动刷新', () => {
  // 2026-12-29 周二 北京时间 12:15 (UTC 04:15) -> LUNCH_BREAK
  const lunchTime = new Date('2026-12-29T04:15:00Z')
  assert.equal(getBeijingTradingPhase(lunchTime), 'LUNCH_BREAK')

  // 跨过 13:00（北京时间 13:00 = UTC 05:00）：午休结束后应立即触发补刷
  const afternoonOpen = new Date('2026-12-29T05:00:00Z')
  const lunchResume = evaluateAutoRefreshTick({
    now: afternoonOpen,
    prevPhase: 'LUNCH_BREAK',
    lastFetchAtMs: lunchTime.getTime(),
    intervalMs: 300_000,
    minVisibilityGapMs: 60_000,
    trigger: 'timer',
    isVisible: true,
    autoRefresh: true,
    inFlight: false,
    rateLimited: false,
  })
  assert.equal(lunchResume.shouldRefresh, true)
  assert.equal(lunchResume.reason, 'lunch_resumed')

  // 盘前 09:10 打开，跨入 09:26 -> 自动恢复
  const preOpen = new Date('2026-12-29T01:10:00Z')
  const morningOpen = new Date('2026-12-29T01:26:00Z')
  const sessionOpen = evaluateAutoRefreshTick({
    now: morningOpen,
    prevPhase: 'PRE_OPEN',
    lastFetchAtMs: preOpen.getTime(),
    intervalMs: 300_000,
    minVisibilityGapMs: 60_000,
    trigger: 'timer',
    isVisible: true,
    autoRefresh: true,
    inFlight: false,
    rateLimited: false,
  })
  assert.equal(sessionOpen.shouldRefresh, true)
  assert.equal(sessionOpen.reason, 'session_opened')

  // 切回可见：20秒内被 60s 节流拦截，90秒后允许补刷
  const visTooSoon = evaluateAutoRefreshTick({
    now: new Date(afternoonOpen.getTime() + 20_000),
    prevPhase: 'AFTERNOON',
    lastFetchAtMs: afternoonOpen.getTime(),
    intervalMs: 300_000,
    minVisibilityGapMs: 60_000,
    trigger: 'visibility',
    isVisible: true,
    autoRefresh: true,
    inFlight: false,
    rateLimited: false,
  })
  assert.equal(visTooSoon.shouldRefresh, false)

  const visCatchup = evaluateAutoRefreshTick({
    now: new Date(afternoonOpen.getTime() + 90_000),
    prevPhase: 'AFTERNOON',
    lastFetchAtMs: afternoonOpen.getTime(),
    intervalMs: 300_000,
    minVisibilityGapMs: 60_000,
    trigger: 'visibility',
    isVisible: true,
    autoRefresh: true,
    inFlight: false,
    rateLimited: false,
  })
  assert.equal(visCatchup.shouldRefresh, true)
  assert.equal(visCatchup.reason, 'visibility_catchup')

  // 限流或休市日严禁触发
  const weekend = new Date('2026-12-27T05:30:00Z')
  assert.equal(
    evaluateAutoRefreshTick({
      now: weekend,
      prevPhase: 'WEEKEND',
      lastFetchAtMs: 0,
      intervalMs: 300_000,
      minVisibilityGapMs: 60_000,
      trigger: 'timer',
      isVisible: true,
      autoRefresh: true,
      inFlight: false,
      rateLimited: false,
    }).shouldRefresh,
    false,
  )
})

test('shouldCommitPulseSnapshot 拦阻旧用户、旧自选集合、旧序号、旧后台批次与更旧时间覆写', () => {
  const baseState = {
    currentUserId: '1',
    currentCodesSignature: '512660,515790',
    codesChangedAt: 2000,
    committedReqSeq: 5,
    committedTaskRunId: 3,
    committedGeneratedAt: '2026-12-29 14:10:00',
    committedCodesSignature: '512660,515790',
  }

  // 合法新快照通过
  assert.equal(
    shouldCommitPulseSnapshot(
      {
        userId: '1',
        codesSignature: '512660,515790',
        generatedAt: '2026-12-29 14:15:00',
        reqSeq: 6,
        taskRunId: 4,
        taskStartedAt: 2500,
      },
      baseState,
    ),
    true,
  )

  // 不同用户被拒
  assert.equal(
    shouldCommitPulseSnapshot(
      { userId: '2', codesSignature: '512660,515790', generatedAt: '2026-12-29 14:20:00', reqSeq: 9 },
      baseState,
    ),
    false,
  )

  // 旧自选集合被拒
  assert.equal(
    shouldCommitPulseSnapshot(
      { userId: '1', codesSignature: '512660', generatedAt: '2026-12-29 14:20:00', reqSeq: 9 },
      baseState,
    ),
    false,
  )

  // 旧序号被拒
  assert.equal(
    shouldCommitPulseSnapshot(
      { userId: '1', codesSignature: '512660,515790', generatedAt: '2026-12-29 14:20:00', reqSeq: 4 },
      baseState,
    ),
    false,
  )

  // 变更自选之前启动的后台任务回写被拒
  assert.equal(
    shouldCommitPulseSnapshot(
      {
        userId: '1',
        codesSignature: '512660,515790',
        generatedAt: '2026-12-29 14:20:00',
        taskRunId: 4,
        taskStartedAt: 1500,
      },
      baseState,
    ),
    false,
  )

  // 更旧 generatedAt 覆写较新快照被拒
  assert.equal(
    shouldCommitPulseSnapshot(
      { userId: '1', codesSignature: '512660,515790', generatedAt: '2026-12-29 14:05:00', reqSeq: 6 },
      baseState,
    ),
    false,
  )
})

test('buildPrioritizedRequestCodes 优先云端持仓、排除默认池后识别超限且云端清仓后绝不复活本地旧持仓', () => {
  const knownDefaults = new Set(['510300', '510500', '562500'])
  const holdingNonDefaults = Array.from({ length: 12 }, (_, i) => `51${String(1000 + i)}`)
  const watchNonDefaults = Array.from({ length: 5 }, (_, i) => `15${String(9100 + i)}`)

  // 1. 持仓 + 默认池 + 自选超过 15 只非默认池：默认池先排除，12 只真实持仓排最前，剩余 2 只自选进入溢出清单
  const plan = buildPrioritizedRequestCodes({
    cloudState: 'loaded',
    cloudHoldingCodes: ['510300', '562500', ...holdingNonDefaults],
    cloudWatchCodes: ['510500', ...watchNonDefaults],
    localCustomCodes: ['512660'],
    legacyLocalHoldings: ['159995'],
    legacyBenchmarks: ['512890'],
    knownDefaultPoolCodes: knownDefaults,
    maxCustomLimit: 15,
  })
  assert.equal(plan.nonDefaultCandidates.slice(0, 12).join(','), holdingNonDefaults.join(','))
  assert.equal(plan.nonDefaultCandidates.includes('510300'), false)
  assert.equal(plan.nonDefaultCandidates.includes('562500'), false)
  // 云端已加载成功时绝不复活 legacyLocalHoldings (159995)
  assert.equal(plan.nonDefaultCandidates.includes('159995'), false)
  assert.deepEqual(plan.estimatedOverflowCodes, [watchNonDefaults[3], watchNonDefaults[4], '512660'])

  // 2. 云端已成功返回空持仓（清仓）：严禁复活 localStorage 旧持仓
  const clearedPlan = buildPrioritizedRequestCodes({
    cloudState: 'loaded',
    cloudHoldingCodes: [],
    cloudWatchCodes: [],
    localCustomCodes: [],
    legacyLocalHoldings: ['159995'],
    legacyBenchmarks: ['512890'],
    knownDefaultPoolCodes: knownDefaults,
  })
  assert.deepEqual(clearedPlan.requestCodes, [])

  // 3. 云端请求失败：允许兼容本地旧组合
  const errorPlan = buildPrioritizedRequestCodes({
    cloudState: 'error',
    cloudHoldingCodes: [],
    cloudWatchCodes: [],
    localCustomCodes: [],
    legacyLocalHoldings: ['159995'],
    legacyBenchmarks: [],
    knownDefaultPoolCodes: knownDefaults,
  })
  assert.deepEqual(errorPlan.requestCodes, ['159995'])
})

test('mergePersonalStocksAndEtfs 合并持仓与自选重合标的并同时保留个股与 ETF', () => {
  const holdings = [
    {
      id: 1,
      instrumentCode: 'STOCK:600519',
      rawCode: '600519',
      assetType: 'STOCK',
      market: 'SH',
      name: '贵州茅台',
      assetGroup: 'stock_core',
      assetGroupLabel: 'A股个股',
      shares: 100,
      availableShares: 100,
      avgCost: 1500,
      totalCost: 150000,
      livePrice: 1530,
      prevClose: 1510,
      pctChange: 1.32,
      iopv: null,
      premiumRatePct: null,
      marketValue: 153000,
      pnl: 3000,
      pnlPct: 2.0,
      todayPnl: 2000,
      weightPct: 60,
      source: 'MANUAL',
      note: null,
      syncedAt: null,
      diagnosis: null,
    },
    {
      id: 2,
      instrumentCode: 'ETF:510300',
      rawCode: '510300',
      assetType: 'ETF',
      market: 'SH',
      name: '沪深300ETF',
      assetGroup: 'csi300',
      assetGroupLabel: '宽基指数',
      shares: 10000,
      availableShares: 10000,
      avgCost: 3.8,
      totalCost: 38000,
      livePrice: 3.74,
      prevClose: 3.76,
      pctChange: -0.53,
      iopv: 3.74,
      premiumRatePct: 0.02,
      marketValue: 37400,
      pnl: -600,
      pnlPct: -1.58,
      todayPnl: -200,
      weightPct: 40,
      source: 'MANUAL',
      note: null,
      syncedAt: null,
      diagnosis: null,
    },
  ]
  const watchlist = [
    {
      id: 10,
      rawCode: '510300',
      assetType: 'ETF',
      name: '沪深300ETF',
      note: '回踩击球',
      targetBuyPrice: 3.75,
      livePrice: 3.74,
      pctChange: -0.53,
      premiumRatePct: 0.02,
      distanceToTargetPct: -0.27,
      reachedTarget: true,
      updatedAt: '2026-12-29 14:00',
    },
    {
      id: 11,
      rawCode: '300750',
      assetType: 'STOCK',
      name: '宁德时代',
      note: '成长观察',
      targetBuyPrice: 240,
      livePrice: 252,
      pctChange: 2.8,
      premiumRatePct: null,
      distanceToTargetPct: 5.0,
      reachedTarget: false,
      updatedAt: '2026-12-29 14:00',
    },
  ]

  const rows = mergePersonalStocksAndEtfs(holdings, watchlist)
  assert.equal(rows.length, 3)

  const csi = rows.find(r => r.rawCode === '510300')
  assert.ok(csi)
  assert.equal(csi.isHeld, true)
  assert.equal(csi.isWatched, true)
  assert.equal(csi.reachedTarget, true)
  assert.equal(csi.pnlPct, -1.58)
  assert.equal(csi.targetBuyPrice, 3.75)

  const stockOnly = rows.find(r => r.rawCode === '300750')
  assert.ok(stockOnly)
  assert.equal(stockOnly.assetType, 'STOCK')
  assert.equal(stockOnly.isHeld, false)
  assert.equal(stockOnly.isWatched, true)

  // 已达击球价的 510300 异动分应排最高
  const sorted = [...rows].sort((a, b) => b.anomalyScore - a.anomalyScore)
  assert.equal(sorted[0].rawCode, '510300')
})
