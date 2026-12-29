export interface HistoryNavState {
  effectiveValue: string
  isLiveTodaySelected: boolean
  canStepPrev: boolean
  canStepNext: boolean
}

export interface HistoryNavInput {
  value: string
  sortedAsc: string[]
  todayIso: string
  liveToday: boolean
  hasLiveBackOption: boolean
}

/**
 * 计算日历选择器在当前选中值下的今日实时状态与左右快翻可用性。
 */
export function computeHistoryNavState(input: HistoryNavInput): HistoryNavState {
  const { value, sortedAsc, todayIso, liveToday, hasLiveBackOption } = input
  const isLiveTodaySelected = liveToday && (value === '' || value === todayIso)
  const effectiveValue = isLiveTodaySelected ? '' : value
  const currentIdx = effectiveValue ? sortedAsc.indexOf(effectiveValue) : -1

  const canStepPrev =
    sortedAsc.length > 0 &&
    (effectiveValue === ''
      ? !liveToday || sortedAsc.some(d => d < todayIso)
      : currentIdx > 0 || (currentIdx === -1 && sortedAsc[0] < effectiveValue))

  const canStepNext =
    sortedAsc.length > 0 &&
    effectiveValue !== '' &&
    (currentIdx >= 0
      ? currentIdx < sortedAsc.length - 1 || hasLiveBackOption
      : sortedAsc[sortedAsc.length - 1] > effectiveValue || hasLiveBackOption)

  return {
    effectiveValue,
    isLiveTodaySelected,
    canStepPrev,
    canStepNext,
  }
}

/**
 * 计算点击左侧「‹」快翻按钮后的目标日期（返回 null 表示不可翻）。
 */
export function resolveStepPrevTarget(input: HistoryNavInput): string | null {
  const { sortedAsc, todayIso, liveToday } = input
  const state = computeHistoryNavState(input)
  if (!state.canStepPrev) return null
  if (!state.effectiveValue) {
    if (liveToday) {
      for (let i = sortedAsc.length - 1; i >= 0; i--) {
        if (sortedAsc[i] < todayIso) return sortedAsc[i]
      }
    }
    return sortedAsc[sortedAsc.length - 1] ?? null
  }
  const idx = sortedAsc.indexOf(state.effectiveValue)
  if (idx > 0) return sortedAsc[idx - 1]
  for (let i = sortedAsc.length - 1; i >= 0; i--) {
    if (sortedAsc[i] < state.effectiveValue) return sortedAsc[i]
  }
  return null
}

/**
 * 计算点击右侧「›」快翻按钮后的目标：
 * - 返回具体 YYYY-MM-DD 表示跳到该历史日；
 * - 返回 '' 表示切回「今日实时 / 清除指定日」；
 * - 返回 null 表示不可翻。
 */
export function resolveStepNextTarget(input: HistoryNavInput): string | null {
  const { sortedAsc, todayIso, liveToday, hasLiveBackOption } = input
  const state = computeHistoryNavState(input)
  if (!state.canStepNext) return null
  const idx = sortedAsc.indexOf(state.effectiveValue)
  if (idx >= 0) {
    if (idx < sortedAsc.length - 1) {
      const nextIso = sortedAsc[idx + 1]
      return liveToday && nextIso === todayIso ? '' : nextIso
    }
    return hasLiveBackOption ? '' : null
  }
  for (let i = 0; i < sortedAsc.length; i++) {
    if (sortedAsc[i] > state.effectiveValue) {
      return liveToday && sortedAsc[i] === todayIso ? '' : sortedAsc[i]
    }
  }
  return hasLiveBackOption ? '' : null
}

/**
 * 判定日历网格中某一天是否可点击以及点击结果（返回 'live' | 'date' | null）。
 */
export function resolveCalendarCellAction(params: {
  cellIso: string
  hasArchiveData: boolean
  todayIso: string
  liveToday: boolean
  allowEmptyDayClick: boolean
}): 'live' | 'date' | null {
  const { cellIso, hasArchiveData, todayIso, liveToday, allowEmptyDayClick } = params
  if (liveToday && cellIso === todayIso) {
    return 'live'
  }
  if (hasArchiveData || allowEmptyDayClick) {
    return 'date'
  }
  return null
}
