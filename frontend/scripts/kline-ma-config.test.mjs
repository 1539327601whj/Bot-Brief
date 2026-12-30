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
  DEFAULT_MA_CONFIGS,
  MA_MAX_COUNT,
  addCustomMaPeriod,
  cloneDefaultMaConfigs,
  removeMaPeriod,
  sanitizeMaConfigs,
  setMaVisibility,
  toggleAllMaVisibility,
  toggleQuickMaPreset,
  updateMaPeriod,
} = await loadTsModule('../src/utils/klineMaConfig.ts')

const { computeMaSeriesMap } = await loadTsModule('../src/utils/globalKlineTransform.ts')

test('sanitizeMaConfigs 过滤非法周期、去重排序并在空/损坏数据时回退默认 5/10/20/40/60', () => {
  assert.deepEqual(
    sanitizeMaConfigs(null).map(x => x.period),
    DEFAULT_MA_CONFIGS.map(x => x.period),
  )
  assert.deepEqual(
    sanitizeMaConfigs([]).map(x => x.period),
    [5, 10, 20, 40, 60],
  )

  const cleaned = sanitizeMaConfigs([
    { period: 250, visible: true, colorSlot: 6 },
    { period: 1, visible: true, colorSlot: 0 }, // < 2 非法
    { period: 501, visible: true, colorSlot: 1 }, // > 500 非法
    { period: 12.5, visible: true, colorSlot: 2 }, // 非整数非法
    { period: 120, visible: false, colorSlot: 5 },
    { period: 120, visible: true, colorSlot: 5 }, // 重复周期忽略
  ])
  assert.deepEqual(
    cleaned.map(x => ({ period: x.period, visible: x.visible })),
    [
      { period: 120, visible: false },
      { period: 250, visible: true },
    ],
  )
})

test('addCustomMaPeriod / updateMaPeriod / removeMaPeriod / toggleQuickMaPreset 正确校验范围、上限与排序', () => {
  let list = cloneDefaultMaConfigs()

  // 添加半年线 120 与年线 250，自动按周期升序并分配空闲颜色槽位
  const add120 = addCustomMaPeriod(list, '120')
  assert.equal(add120.error, undefined)
  assert.deepEqual(add120.next.map(x => x.period), [5, 10, 20, 40, 60, 120])
  assert.equal(new Set(add120.next.map(x => x.colorSlot)).size, 6)
  list = add120.next

  // 若已存在但隐藏，再次添加时自动勾选显示而非报错
  list = setMaVisibility(list, 120, false)
  const reShow120 = addCustomMaPeriod(list, 120)
  assert.equal(reShow120.error, undefined)
  assert.equal(reShow120.next.find(x => x.period === 120)?.visible, true)
  list = reShow120.next

  // 原地把 MA40 改为 MA30：保留原颜色槽位并重排
  const oldSlot40 = list.find(x => x.period === 40)?.colorSlot
  const upd = updateMaPeriod(list, 40, '30')
  assert.equal(upd.error, undefined)
  assert.deepEqual(upd.next.map(x => x.period), [5, 10, 20, 30, 60, 120])
  assert.equal(upd.next.find(x => x.period === 30)?.colorSlot, oldSlot40)
  list = upd.next

  // 非法范围与冲突拒绝
  assert.ok(addCustomMaPeriod(list, '1').error)
  assert.ok(addCustomMaPeriod(list, '600').error)
  assert.ok(updateMaPeriod(list, 30, '20').error)

  // 填满至 8 条上限后再添加被拦截
  list = addCustomMaPeriod(list, 250).next
  list = addCustomMaPeriod(list, 3).next
  assert.equal(list.length, MA_MAX_COUNT)
  assert.ok(addCustomMaPeriod(list, 144).error)

  // 快捷按钮移除与最小保留 1 条保护
  const afterToggle = toggleQuickMaPreset(list, 250)
  assert.equal(afterToggle.error, undefined)
  assert.equal(afterToggle.next.some(x => x.period === 250), false)

  const single = [{ period: 20, visible: true, colorSlot: 2 }]
  assert.ok(removeMaPeriod(single, 20).error)
})

test('toggleAllMaVisibility 记忆自定义勾选子集并支持一键隐藏与恢复', () => {
  let list = addCustomMaPeriod(cloneDefaultMaConfigs(), 120).next
  list = setMaVisibility(list, 10, false)
  list = setMaVisibility(list, 40, false)
  // 当前可见：5, 20, 60, 120
  const hidden = toggleAllMaVisibility(list, new Set())
  assert.equal(hidden.next.every(x => !x.visible), true)
  assert.deepEqual(Array.from(hidden.nextSavedPeriods).sort((a, b) => a - b), [5, 20, 60, 120])

  const restored = toggleAllMaVisibility(hidden.next, hidden.nextSavedPeriods)
  assert.deepEqual(
    restored.next.filter(x => x.visible).map(x => x.period),
    [5, 20, 60, 120],
  )
})

test('computeMaSeriesMap 按任意自定义周期精确计算均线价格，前期根数不足保持 null', () => {
  const bars = [
    { close: 1.0 },
    { close: 2.0 },
    { close: 3.0 },
    { close: 4.0 },
    { close: 5.0 },
    { close: 6.0 },
  ]
  const map = computeMaSeriesMap(bars, [3, 5, 120])
  assert.deepEqual(map.get(3), [null, null, 2.0, 3.0, 4.0, 5.0])
  assert.deepEqual(map.get(5), [null, null, null, null, 3.0, 4.0])
  assert.deepEqual(map.get(120), [null, null, null, null, null, null])
})
