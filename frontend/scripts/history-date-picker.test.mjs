import { test } from 'node:test'
import assert from 'node:assert/strict'
import { readFileSync } from 'node:fs'
import ts from 'typescript'

const file = new URL('../src/utils/historyDatePickerNav.ts', import.meta.url)
const js = ts.transpileModule(readFileSync(file, 'utf8'), {
  compilerOptions: { module: ts.ModuleKind.ESNext, target: ts.ScriptTarget.ES2020 },
}).outputText
const {
  computeHistoryNavState,
  resolveStepPrevTarget,
  resolveStepNextTarget,
  resolveCalendarCellAction,
} = await import('data:text/javascript;base64,' + Buffer.from(js).toString('base64'))

const ARCHIVED_DATES = ['2026-12-23', '2026-12-24', '2026-12-25', '2026-12-28']
const TODAY = '2026-12-29'

test('盘中今日未归档时：停在历史日期 12-28 可点今天格子与右箭头回到今日实时', () => {
  // 1) 停在 12-28 时，右侧 › 可用且一步返回 ''（今日实时）
  const on28 = {
    value: '2026-12-28',
    sortedAsc: ARCHIVED_DATES,
    todayIso: TODAY,
    liveToday: true,
    hasLiveBackOption: true,
  }
  const st28 = computeHistoryNavState(on28)
  assert.equal(st28.isLiveTodaySelected, false)
  assert.equal(st28.canStepPrev, true)
  assert.equal(st28.canStepNext, true)
  assert.equal(resolveStepPrevTarget(on28), '2026-12-25')
  assert.equal(resolveStepNextTarget(on28), '')

  // 2) 日历网格中今天 12-29 虽然不在 archived 里，依然可点击并触发 'live'
  assert.equal(
    resolveCalendarCellAction({
      cellIso: TODAY,
      hasArchiveData: false,
      todayIso: TODAY,
      liveToday: true,
      allowEmptyDayClick: false,
    }),
    'live',
  )
  // 无归档的非今日（如 12-27 周日）仍保持禁用
  assert.equal(
    resolveCalendarCellAction({
      cellIso: '2026-12-27',
      hasArchiveData: false,
      todayIso: TODAY,
      liveToday: true,
      allowEmptyDayClick: false,
    }),
    null,
  )
})

test('今日实时态下：左箭头翻回最近历史日 12-28，右箭头禁用', () => {
  const onLive = {
    value: '',
    sortedAsc: ARCHIVED_DATES,
    todayIso: TODAY,
    liveToday: true,
    hasLiveBackOption: true,
  }
  const st = computeHistoryNavState(onLive)
  assert.equal(st.isLiveTodaySelected, true)
  assert.equal(st.canStepPrev, true)
  assert.equal(st.canStepNext, false)
  assert.equal(resolveStepPrevTarget(onLive), '2026-12-28')
  assert.equal(resolveStepNextTarget(onLive), null)
})

test('收盘后今天 12-29 已归档入库时：今日态点左箭头跳过今天直达 12-28，12-28 点右箭头回到今日实时', () => {
  const archivedWithToday = [...ARCHIVED_DATES, TODAY]
  const onLive = {
    value: '',
    sortedAsc: archivedWithToday,
    todayIso: TODAY,
    liveToday: true,
    hasLiveBackOption: true,
  }
  assert.equal(resolveStepPrevTarget(onLive), '2026-12-28')

  const on28 = {
    value: '2026-12-28',
    sortedAsc: archivedWithToday,
    todayIso: TODAY,
    liveToday: true,
    hasLiveBackOption: true,
  }
  assert.equal(resolveStepNextTarget(on28), '')
})

test('非 liveToday 模式（如资讯雷达指定某天）今天无数据时保持禁用不误点', () => {
  assert.equal(
    resolveCalendarCellAction({
      cellIso: TODAY,
      hasArchiveData: false,
      todayIso: TODAY,
      liveToday: false,
      allowEmptyDayClick: false,
    }),
    null,
  )
})
