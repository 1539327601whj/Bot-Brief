import { useCallback, useEffect, useMemo, useRef, useState } from 'react'
import { createPortal } from 'react-dom'
import {
  computeHistoryNavState,
  resolveCalendarCellAction,
  resolveStepNextTarget,
  resolveStepPrevTarget,
} from '../utils/historyDatePickerNav'
import './HistoryDatePicker.css'

export interface HistoryDateMeta {
  /** ISO 日期 YYYY-MM-DD */
  date: string
  /** 悬停或底部预览显示的当日简明摘要 */
  summary?: string
  /** 可选极短标记 */
  badge?: string
}

export interface HistoryDatePickerProps {
  /** 当前选中日期 YYYY-MM-DD；空字符串表示「实时 / 全部」默认态 */
  value: string
  /** 选择日期回调；传入空字符串表示切回「实时 / 清除指定日期」 */
  onChange: (date: string) => void
  /** 所有存在历史归档数据的日期列表（支持纯字符串或带摘要对象） */
  availableDates: Array<string | HistoryDateMeta>
  /** 触发器前缀文案，如「历史回看」 */
  label?: string
  /** 当 value === '' 时显示的主文案，如「今日实时」「指定某天」 */
  emptyLabel?: string
  /** 选中日期时的后缀文案，如「收盘归档」 */
  selectedSuffix?: string
  /** 日历底部是否提供「今日实时 / 全部」快捷复位按钮 */
  liveOptionLabel?: string
  /** 是否将「今天（北京时间）」始终视为可点击的实时日期（即使今天尚未落库归档也能从历史日直点今天返回） */
  liveToday?: boolean
  /** 悬停「今天」格子（且今天尚未归档）时展示的说明文案 */
  liveTodaySummary?: string
  /** 是否允许点击无数据的日期，默认 false（禁用无数据日防止误点空白） */
  allowEmptyDayClick?: boolean
  /** 是否在触发器左右显示「上一有数据日 / 下一有数据日」快翻按钮，默认 true */
  showStepButtons?: boolean
  /** 弹窗水平对齐偏好 */
  align?: 'left' | 'right'
  /** 尺寸紧凑度 */
  size?: 'sm' | 'md'
  /** 无障碍标签 */
  ariaLabel?: string
  /** 禁用 */
  disabled?: boolean
}

const WEEKDAYS = ['一', '二', '三', '四', '五', '六', '日'] as const
const ISO_RE = /^\d{4}-\d{2}-\d{2}$/
const POPOVER_WIDTH = 316
const POPOVER_EST_HEIGHT = 388

function getTodayBeijingIso(): string {
  const now = new Date()
  const bj = new Date(now.getTime() + (now.getTimezoneOffset() + 480) * 60_000)
  const y = bj.getFullYear()
  const m = String(bj.getMonth() + 1).padStart(2, '0')
  const d = String(bj.getDate()).padStart(2, '0')
  return `${y}-${m}-${d}`
}

function parseYm(iso: string): { year: number; month: number } | null {
  if (!ISO_RE.test(iso)) return null
  const year = Number(iso.slice(0, 4))
  const month = Number(iso.slice(5, 7))
  if (!Number.isFinite(year) || !Number.isFinite(month) || month < 1 || month > 12) return null
  return { year, month }
}

function pad2(n: number): string {
  return n < 10 ? `0${n}` : String(n)
}

interface DayCell {
  iso: string
  day: number
  inCurrentMonth: boolean
}

function buildMonthCells(year: number, month: number): DayCell[] {
  const firstUtc = new Date(Date.UTC(year, month - 1, 1))
  // 周一=0 .. 周日=6
  const startOffset = (firstUtc.getUTCDay() + 6) % 7
  const daysInMonth = new Date(Date.UTC(year, month, 0)).getUTCDate()
  const prevMonthDate = new Date(Date.UTC(year, month - 1, 0))
  const prevYear = prevMonthDate.getUTCFullYear()
  const prevMonth = prevMonthDate.getUTCMonth() + 1
  const prevDays = prevMonthDate.getUTCDate()

  const nextMonthDate = new Date(Date.UTC(year, month, 1))
  const nextYear = nextMonthDate.getUTCFullYear()
  const nextMonth = nextMonthDate.getUTCMonth() + 1

  const cells: DayCell[] = []
  for (let i = startOffset - 1; i >= 0; i--) {
    const day = prevDays - i
    cells.push({
      iso: `${prevYear}-${pad2(prevMonth)}-${pad2(day)}`,
      day,
      inCurrentMonth: false,
    })
  }
  for (let day = 1; day <= daysInMonth; day++) {
    cells.push({
      iso: `${year}-${pad2(month)}-${pad2(day)}`,
      day,
      inCurrentMonth: true,
    })
  }
  const remainder = cells.length % 7
  const trailing = remainder === 0 ? 0 : 7 - remainder
  for (let day = 1; day <= trailing; day++) {
    cells.push({
      iso: `${nextYear}-${pad2(nextMonth)}-${pad2(day)}`,
      day,
      inCurrentMonth: false,
    })
  }
  return cells
}

export default function HistoryDatePicker({
  value,
  onChange,
  availableDates,
  label,
  emptyLabel = '选择日期',
  selectedSuffix,
  liveOptionLabel,
  liveToday = false,
  liveTodaySummary = '今日实时数据（点击返回今天）',
  allowEmptyDayClick = false,
  showStepButtons = true,
  align = 'right',
  size = 'md',
  ariaLabel = '历史日期日历选择器',
  disabled = false,
}: HistoryDatePickerProps) {
  const todayIso = useMemo(() => getTodayBeijingIso(), [])
  const liveBackLabel = liveOptionLabel || (liveToday ? '回到今天' : undefined)

  // 归一化可用日期映射（升序排列，便于直接取最早/最新/上一日/下一日）
  const { metaMap, sortedAsc, yearCounts, monthCountsByYear } = useMemo(() => {
    const map = new Map<string, HistoryDateMeta>()
    for (const item of availableDates) {
      const meta: HistoryDateMeta =
        typeof item === 'string' ? { date: item.trim() } : { ...item, date: item.date.trim() }
      if (!ISO_RE.test(meta.date)) continue
      const existing = map.get(meta.date)
      if (!existing) {
        map.set(meta.date, meta)
      } else if (meta.summary && existing.summary && !existing.summary.includes(meta.summary)) {
        map.set(meta.date, { ...existing, summary: `${existing.summary} · ${meta.summary}` })
      } else if (meta.summary && !existing.summary) {
        map.set(meta.date, { ...existing, summary: meta.summary })
      }
    }
    const asc = Array.from(map.keys()).sort()
    const yCounts = new Map<number, number>()
    const mCounts = new Map<number, Map<number, number>>()
    for (const iso of asc) {
      const y = Number(iso.slice(0, 4))
      const m = Number(iso.slice(5, 7))
      yCounts.set(y, (yCounts.get(y) ?? 0) + 1)
      let byMonth = mCounts.get(y)
      if (!byMonth) {
        byMonth = new Map<number, number>()
        mCounts.set(y, byMonth)
      }
      byMonth.set(m, (byMonth.get(m) ?? 0) + 1)
    }
    return { metaMap: map, sortedAsc: asc, yearCounts: yCounts, monthCountsByYear: mCounts }
  }, [availableDates])

  const earliestDate = sortedAsc.length > 0 ? sortedAsc[0] : ''
  const latestDate = sortedAsc.length > 0 ? sortedAsc[sortedAsc.length - 1] : ''
  const todayHasArchive = metaMap.has(todayIso)
  const isLiveTodaySelected = liveToday && (value === '' || value === todayIso)

  const initialAnchor = useMemo(() => {
    return (
      parseYm(value) ??
      (liveToday ? parseYm(todayIso) : null) ??
      parseYm(latestDate) ??
      parseYm(todayIso) ?? { year: 2026, month: 12 }
    )
  }, [value, liveToday, latestDate, todayIso])

  const [open, setOpen] = useState(false)
  const [viewYear, setViewYear] = useState<number>(initialAnchor.year)
  const [viewMonth, setViewMonth] = useState<number>(initialAnchor.month)
  const [hoverDate, setHoverDate] = useState<string>('')
  const [coords, setCoords] = useState<{ top: number; left: number; openUp: boolean }>({
    top: 0,
    left: 0,
    openUp: false,
  })

  const triggerWrapRef = useRef<HTMLDivElement | null>(null)
  const popoverRef = useRef<HTMLDivElement | null>(null)

  const syncPosition = useCallback(() => {
    const el = triggerWrapRef.current
    if (!el || typeof window === 'undefined') return
    const rect = el.getBoundingClientRect()
    const vw = window.innerWidth
    const vh = window.innerHeight
    let left = align === 'right' ? rect.right - POPOVER_WIDTH : rect.left
    left = Math.max(10, Math.min(left, vw - POPOVER_WIDTH - 10))
    const spaceBelow = vh - rect.bottom
    const openUp = spaceBelow < POPOVER_EST_HEIGHT && rect.top > spaceBelow
    const top = openUp
      ? Math.max(10, rect.top - POPOVER_EST_HEIGHT - 6)
      : Math.min(vh - POPOVER_EST_HEIGHT - 10, rect.bottom + 6)
    setCoords({ top, left, openUp })
  }, [align])

  const openPopover = () => {
    if (disabled) return
    const anchor =
      parseYm(value) ??
      (liveToday ? parseYm(todayIso) : null) ??
      parseYm(latestDate) ??
      parseYm(todayIso)
    if (anchor) {
      setViewYear(anchor.year)
      setViewMonth(anchor.month)
    }
    setHoverDate('')
    syncPosition()
    setOpen(true)
  }

  const togglePopover = () => {
    if (open) setOpen(false)
    else openPopover()
  }

  useEffect(() => {
    if (!open) return
    const onMouseDown = (e: MouseEvent) => {
      const t = e.target as Node | null
      if (triggerWrapRef.current?.contains(t) || popoverRef.current?.contains(t)) return
      setOpen(false)
    }
    const onKeyDown = (e: KeyboardEvent) => {
      if (e.key === 'Escape') setOpen(false)
    }
    const onViewportChange = () => syncPosition()
    document.addEventListener('mousedown', onMouseDown)
    window.addEventListener('keydown', onKeyDown)
    window.addEventListener('resize', onViewportChange)
    window.addEventListener('scroll', onViewportChange, true)
    return () => {
      document.removeEventListener('mousedown', onMouseDown)
      window.removeEventListener('keydown', onKeyDown)
      window.removeEventListener('resize', onViewportChange)
      window.removeEventListener('scroll', onViewportChange, true)
    }
  }, [open, syncPosition])

  const yearOptions = useMemo(() => {
    const todayYear = Number(todayIso.slice(0, 4))
    const minY = earliestDate ? Math.min(Number(earliestDate.slice(0, 4)), todayYear) : todayYear - 1
    const maxY = latestDate ? Math.max(Number(latestDate.slice(0, 4)), todayYear) : todayYear
    const startY = Math.min(minY, viewYear)
    const endY = Math.max(maxY, viewYear)
    const years: number[] = []
    for (let y = endY; y >= startY; y--) {
      years.push(y)
    }
    return years
  }, [earliestDate, latestDate, todayIso, viewYear])

  const cells = useMemo(() => buildMonthCells(viewYear, viewMonth), [viewYear, viewMonth])

  const currentMonthAvailableCount = monthCountsByYear.get(viewYear)?.get(viewMonth) ?? 0

  const shiftMonth = (delta: number) => {
    let nextMonth = viewMonth + delta
    let nextYear = viewYear
    while (nextMonth > 12) {
      nextMonth -= 12
      nextYear += 1
    }
    while (nextMonth < 1) {
      nextMonth += 12
      nextYear -= 1
    }
    setViewYear(nextYear)
    setViewMonth(nextMonth)
  }

  const pickDate = (iso: string) => {
    onChange(iso)
    const ym = parseYm(iso)
    if (ym) {
      setViewYear(ym.year)
      setViewMonth(ym.month)
    }
    setOpen(false)
  }

  const pickLiveToday = () => {
    // 统一用空字符串触发父级切回「今日实时 / 最新默认态」；日历视图锚定回今天所在年月
    onChange('')
    const ym = parseYm(todayIso)
    if (ym) {
      setViewYear(ym.year)
      setViewMonth(ym.month)
    }
    setOpen(false)
  }

  // 上一有数据日 / 下一有数据日快翻（开启 liveToday 时，最新历史归档日再往右可直达今日实时，今日实时往左可直达最新历史归档日）
  const navInput = {
    value,
    sortedAsc,
    todayIso,
    liveToday,
    hasLiveBackOption: Boolean(liveBackLabel),
  }
  const { effectiveValue, canStepPrev, canStepNext } = computeHistoryNavState(navInput)
  const currentIdx = effectiveValue ? sortedAsc.indexOf(effectiveValue) : -1

  const handleStepPrev = () => {
    if (disabled) return
    const target = resolveStepPrevTarget(navInput)
    if (target) pickDate(target)
  }

  const handleStepNext = () => {
    if (disabled) return
    const target = resolveStepNextTarget(navInput)
    if (target === null) return
    if (target === '') {
      pickLiveToday()
    } else {
      pickDate(target)
    }
  }

  const previewDate =
    hoverDate ||
    (value && metaMap.has(value) ? value : liveToday && isLiveTodaySelected ? todayIso : '')
  const previewMeta: HistoryDateMeta | undefined = previewDate
    ? metaMap.get(previewDate) ??
      (liveToday && previewDate === todayIso ? { date: todayIso, summary: liveTodaySummary } : undefined)
    : undefined

  const triggerText = value
    ? selectedSuffix && !(liveToday && value === todayIso && !todayHasArchive)
      ? `${value} ${selectedSuffix}`
      : value
    : emptyLabel

  const popoverNode = open ? (
    <div
      ref={popoverRef}
      className={`hdp-popover ${coords.openUp ? 'is-up' : ''}`}
      style={{ top: coords.top, left: coords.left, width: POPOVER_WIDTH }}
      role="dialog"
      aria-label={ariaLabel}
    >
      {/* 顶部覆盖跨度提示 */}
      <div className="hdp-coverage">
        {sortedAsc.length > 0 ? (
          <>
            <span className="hdp-cov-dot" aria-hidden="true" />
            <span>
              已存 <strong>{sortedAsc.length}</strong> 天
            </span>
            <span className="hdp-cov-span tabular-nums">
              {earliestDate === latestDate ? earliestDate : `${earliestDate} ~ ${latestDate}`}
            </span>
          </>
        ) : (
          <span className="hdp-cov-empty">暂无历史归档记录</span>
        )}
      </div>

      {/* 年份 / 月份选择器 + 翻页 */}
      <div className="hdp-nav">
        <button
          type="button"
          className="hdp-nav-btn"
          onClick={() => setViewYear(y => y - 1)}
          title="上一年"
          aria-label="上一年"
        >
          «
        </button>
        <button
          type="button"
          className="hdp-nav-btn"
          onClick={() => shiftMonth(-1)}
          title="上一月"
          aria-label="上一月"
        >
          ‹
        </button>

        <div className="hdp-ym-selects">
          <select
            className="hdp-ym-select"
            value={viewYear}
            onChange={e => setViewYear(Number(e.target.value))}
            aria-label="选择年份"
          >
            {yearOptions.map(y => {
              const cnt = yearCounts.get(y) ?? 0
              return (
                <option key={y} value={y}>
                  {y}年{cnt > 0 ? ` (${cnt}天)` : ''}
                </option>
              )
            })}
          </select>

          <select
            className="hdp-ym-select"
            value={viewMonth}
            onChange={e => setViewMonth(Number(e.target.value))}
            aria-label="选择月份"
          >
            {Array.from({ length: 12 }, (_, idx) => {
              const m = idx + 1
              const cnt = monthCountsByYear.get(viewYear)?.get(m) ?? 0
              return (
                <option key={m} value={m}>
                  {m}月{cnt > 0 ? ` · ${cnt}天` : ''}
                </option>
              )
            })}
          </select>
        </div>

        <button
          type="button"
          className="hdp-nav-btn"
          onClick={() => shiftMonth(1)}
          title="下一月"
          aria-label="下一月"
        >
          ›
        </button>
        <button
          type="button"
          className="hdp-nav-btn"
          onClick={() => setViewYear(y => y + 1)}
          title="下一年"
          aria-label="下一年"
        >
          »
        </button>
      </div>

      {/* 星期表头 */}
      <div className="hdp-weekdays" aria-hidden="true">
        {WEEKDAYS.map(w => (
          <span key={w}>{w}</span>
        ))}
      </div>

      {/* 日期网格：清晰区分有信息日、今日实时与无信息日 */}
      <div className="hdp-grid" role="grid">
        {cells.map(cell => {
          const meta = metaMap.get(cell.iso)
          const hasData = Boolean(meta)
          const isToday = cell.iso === todayIso
          const isLiveTodayCell = isToday && liveToday
          const isSelected = Boolean(
            (value && value === cell.iso) || (isLiveTodayCell && isLiveTodaySelected),
          )
          const cellAction = resolveCalendarCellAction({
            cellIso: cell.iso,
            hasArchiveData: hasData,
            todayIso,
            liveToday,
            allowEmptyDayClick,
          })
          const clickable = cellAction !== null

          return (
            <button
              key={cell.iso}
              type="button"
              role="gridcell"
              aria-selected={isSelected}
              disabled={!clickable}
              className={[
                'hdp-day',
                cell.inCurrentMonth ? '' : 'is-outside',
                hasData ? 'has-data' : isLiveTodayCell ? 'is-live-today' : 'no-data',
                isToday ? 'is-today' : '',
                isSelected ? 'is-selected' : '',
              ]
                .filter(Boolean)
                .join(' ')}
              title={
                hasData
                  ? `${cell.iso}${meta?.summary ? ` · ${meta.summary}` : ' · 有历史数据'}`
                  : isLiveTodayCell
                    ? `${cell.iso} · ${liveTodaySummary}`
                    : `${cell.iso} · 暂无记录`
              }
              onMouseEnter={() => {
                if (hasData || isLiveTodayCell) setHoverDate(cell.iso)
              }}
              onMouseLeave={() => {
                if (hoverDate === cell.iso) setHoverDate('')
              }}
              onClick={() => {
                if (cellAction === 'live') {
                  pickLiveToday()
                } else if (cellAction === 'date') {
                  pickDate(cell.iso)
                }
              }}
            >
              <span className="hdp-day-num tabular-nums">{cell.day}</span>
              <span
                className={`hdp-day-dot ${hasData ? 'is-on' : isLiveTodayCell ? 'is-live' : ''}`}
                aria-hidden="true"
              />
            </button>
          )
        })}
      </div>

      {/* 当日摘要或图例条 */}
      <div className="hdp-info-bar">
        {previewMeta ? (
          <span className="hdp-preview" title={previewMeta.summary || previewMeta.date}>
            <strong className="tabular-nums">{previewMeta.date}</strong>
            {previewMeta.summary ? ` · ${previewMeta.summary}` : ' · 已有历史记录'}
          </span>
        ) : (
          <div className="hdp-legend">
            <span className="hdp-legend-item">
              <i className="hdp-dot-sample is-on" />
              有数据（本月 {currentMonthAvailableCount} 天）
            </span>
            <span className="hdp-legend-item is-muted">
              <i className="hdp-dot-sample" />
              无数据
            </span>
          </div>
        )}
      </div>

      {/* 底部快捷跳转：最早一天 / 最新一天 / （可选）回到今天或清除 */}
      <div className="hdp-footer">
        <button
          type="button"
          className={`hdp-foot-btn ${earliestDate && effectiveValue === earliestDate ? 'is-current' : ''}`}
          disabled={!earliestDate}
          onClick={() => earliestDate && pickDate(earliestDate)}
          title={earliestDate ? `跳到最早有数据的一天：${earliestDate}` : '暂无历史记录'}
        >
          ⏮ 最早一天
        </button>
        <button
          type="button"
          className={`hdp-foot-btn ${latestDate && effectiveValue === latestDate ? 'is-current' : ''}`}
          disabled={!latestDate}
          onClick={() => latestDate && (liveToday && latestDate === todayIso ? pickLiveToday() : pickDate(latestDate))}
          title={latestDate ? `跳到最新已归档的一天：${latestDate}` : '暂无历史记录'}
        >
          {liveToday && !todayHasArchive ? '⏭ 最新归档' : '⏭ 最新一天'}
        </button>
        {liveBackLabel && (
          <button
            type="button"
            className={`hdp-foot-btn is-live ${(liveToday ? isLiveTodaySelected : value === '') ? 'is-current' : ''}`}
            onClick={pickLiveToday}
            title={`切换回${liveBackLabel}`}
          >
            {liveBackLabel}
          </button>
        )}
      </div>
    </div>
  ) : null

  return (
    <div
      ref={triggerWrapRef}
      className={`hdp-root ${size === 'sm' ? 'is-sm' : ''} ${open ? 'is-open' : ''}`}
    >
      {label && <span className="hdp-prefix-label">{label}</span>}

      <div className="hdp-control-group">
        {showStepButtons && sortedAsc.length > 0 && (
          <button
            type="button"
            className="hdp-step-btn"
            disabled={disabled || !canStepPrev}
            onClick={handleStepPrev}
            title="前一个有数据的日期"
            aria-label="前一个有数据的日期"
          >
            ‹
          </button>
        )}

        <button
          type="button"
          className={`hdp-trigger ${value ? 'has-value' : 'is-empty'}`}
          disabled={disabled}
          onClick={togglePopover}
          aria-haspopup="dialog"
          aria-expanded={open}
          aria-label={ariaLabel}
          title={
            sortedAsc.length > 0
              ? `点击展开日历（已存档 ${sortedAsc.length} 天：${earliestDate} ~ ${latestDate}）`
              : '点击展开历史日历'
          }
        >
          <svg
            className="hdp-cal-icon"
            viewBox="0 0 16 16"
            fill="none"
            stroke="currentColor"
            strokeWidth="1.4"
            aria-hidden="true"
          >
            <rect x="2" y="3" width="12" height="11" rx="2" />
            <path d="M5 1.7v2.4M11 1.7v2.4M2 6.5h12" strokeLinecap="round" />
            <circle cx="5.5" cy="9.6" r="0.9" fill="currentColor" stroke="none" />
            <circle cx="8" cy="9.6" r="0.9" fill="currentColor" stroke="none" />
            <circle cx="10.5" cy="9.6" r="0.9" fill="currentColor" stroke="none" />
          </svg>
          <span className="hdp-trigger-text tabular-nums">{triggerText}</span>
          {sortedAsc.length > 0 && (
            <span className="hdp-count-pill tabular-nums">{sortedAsc.length}日</span>
          )}
          <span className="hdp-caret" aria-hidden="true">
            ▾
          </span>
        </button>

        {showStepButtons && sortedAsc.length > 0 && (
          <button
            type="button"
            className="hdp-step-btn"
            disabled={disabled || !canStepNext}
            onClick={handleStepNext}
            title={
              effectiveValue && currentIdx === sortedAsc.length - 1 && liveBackLabel
                ? `返回${liveBackLabel}`
                : '后一个有数据的日期'
            }
            aria-label="后一个有数据的日期"
          >
            ›
          </button>
        )}
      </div>

      {popoverNode && typeof document !== 'undefined' ? createPortal(popoverNode, document.body) : null}
    </div>
  )
}
