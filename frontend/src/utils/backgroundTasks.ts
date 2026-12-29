import { useEffect, useState, useSyncExternalStore } from 'react'
import {
  SESSION_CHANGED_EVENT,
  SESSION_CLEARED_EVENT,
  SessionChangedError,
  getAuthGeneration,
  isSessionChangedError,
} from './authSession'

export type BackgroundTaskStatus = 'running' | 'success' | 'error'

export interface BackgroundTaskRecord<T = unknown> {
  key: string
  title: string
  route: string
  status: BackgroundTaskStatus
  startedAt: number
  finishedAt: number | null
  durationMs: number | null
  detail?: string
  resultSummary?: string
  errorMessage?: string
  errorCode?: string
  data?: T
  meta?: Record<string, unknown>
  runId: number
  /** 用户是否已在对应页面或任务中心查看过已完成结果 */
  seen: boolean
  /** 跨页完成时弹出右下角提示卡片 */
  toastPending: boolean
}

export interface StartBackgroundTaskOptions<T> {
  key: string
  title: string
  route: string
  detail?: string
  meta?: Record<string, unknown>
  /** 同 key 已在运行时默认复用在途 Promise，防止重复触发 */
  dedupeRunning?: boolean
  executor: () => Promise<T>
  summarize?: (data: T) => string
  classifyError?: (err: unknown) => { message: string; code?: string }
  onSuccess?: (data: T) => void
  onError?: (message: string, code?: string) => void
}

const MAX_FINISHED_HISTORY = 16

const tasksMap = new Map<string, BackgroundTaskRecord>()
const inFlightPromises = new Map<string, Promise<unknown>>()
const pageStateCaches = new Map<string, unknown>()
const listeners = new Set<() => void>()

let ownerKey: string | null = null
let runSeq = 0
let cachedSnapshot: BackgroundTaskRecord[] = []

function routeMatches(pathname: string, route: string): boolean {
  if (!pathname || !route) return false
  if (route === '/') return pathname === '/'
  return pathname === route || pathname.startsWith(`${route}/`)
}

function isUserCurrentlyOnRoute(route: string): boolean {
  if (typeof window === 'undefined') return true
  return routeMatches(window.location.pathname, route)
}

function rebuildSnapshot() {
  const all = Array.from(tasksMap.values())
  all.sort((a, b) => {
    if (a.status === 'running' && b.status !== 'running') return -1
    if (a.status !== 'running' && b.status === 'running') return 1
    const ta = a.finishedAt ?? a.startedAt
    const tb = b.finishedAt ?? b.startedAt
    return tb - ta
  })
  cachedSnapshot = all
}

function pruneOldFinished() {
  const finished = Array.from(tasksMap.values())
    .filter(t => t.status !== 'running')
    .sort((a, b) => (b.finishedAt ?? b.startedAt) - (a.finishedAt ?? a.startedAt))
  if (finished.length <= MAX_FINISHED_HISTORY) return
  for (const stale of finished.slice(MAX_FINISHED_HISTORY)) {
    tasksMap.delete(stale.key)
  }
}

function notify() {
  rebuildSnapshot()
  for (const listener of listeners) {
    listener()
  }
}

function resetAllState() {
  tasksMap.clear()
  inFlightPromises.clear()
  pageStateCaches.clear()
  notify()
}

if (typeof window !== 'undefined') {
  window.addEventListener(SESSION_CLEARED_EVENT, () => {
    ownerKey = null
    resetAllState()
  })
  window.addEventListener(SESSION_CHANGED_EVENT, () => {
    ownerKey = null
    resetAllState()
  })
}

/**
 * 绑定当前登录会话标识（含账号 + 会话代际）。
 * 跨标签页切号、登出或同一账号退出后重登时自动清空前序会话的后台任务与页面缓存，避免串数据。
 */
export function syncBackgroundTasksOwner(userId: string | number | null | undefined) {
  const nextOwner = userId == null ? null : String(userId)
  if (ownerKey === nextOwner) return
  ownerKey = nextOwner
  resetAllState()
}

export function extractErrorInfo(err: unknown, fallback = '请求失败，请稍后重试'): { message: string; code?: string } {
  if (isSessionChangedError(err)) {
    return { message: '登录账号已切换或退出，前序任务已取消', code: 'session_changed' }
  }
  const e = err as {
    response?: { status?: number; data?: { code?: number; message?: string } }
    code?: string | number
    message?: string
  }
  const status = e?.response?.data?.code ?? e?.response?.status
  const message = e?.response?.data?.message || e?.message || fallback
  if (status === 429 || e?.code === 'rate_limited') {
    return { message: message || '行情源正在限流，请稍后再试', code: 'rate_limited' }
  }
  if (e?.code === 'ECONNABORTED' || /timeout/i.test(message)) {
    return { message: '请求等待超时，后端可能仍在处理，可稍后查看历史或重试', code: 'timeout' }
  }
  return { message, code: status ? String(status) : undefined }
}

export function runBackgroundTask<T>(options: StartBackgroundTaskOptions<T>): Promise<T> {
  const {
    key,
    title,
    route,
    detail,
    meta,
    dedupeRunning = true,
    executor,
    summarize,
    classifyError,
    onSuccess,
    onError,
  } = options

  const existing = tasksMap.get(key)
  if (dedupeRunning && existing?.status === 'running' && inFlightPromises.has(key)) {
    return inFlightPromises.get(key) as Promise<T>
  }

  const runId = ++runSeq
  const startedAt = Date.now()
  const capturedOwner = ownerKey
  const capturedGen = getAuthGeneration()

  const isSameSession = () => ownerKey === capturedOwner && getAuthGeneration() === capturedGen

  const record: BackgroundTaskRecord<T> = {
    key,
    title,
    route,
    status: 'running',
    startedAt,
    finishedAt: null,
    durationMs: null,
    detail,
    meta,
    runId,
    seen: true,
    toastPending: false,
  }
  tasksMap.set(key, record)
  notify()

  const promise = Promise.resolve()
    .then(() => executor())
    .then((data) => {
      // 账号变化、退出或同账号重登后严禁返回旧数据，显式 reject 阻止调用方 await 后把旧数据回写页面状态
      if (!isSameSession()) {
        throw new SessionChangedError()
      }
      const current = tasksMap.get(key)
      if (!current || current.runId !== runId) {
        throw new SessionChangedError()
      }
      const finishedAt = Date.now()
      const durationMs = Math.max(0, finishedAt - startedAt)
      const onRoute = isUserCurrentlyOnRoute(route)
      const updated: BackgroundTaskRecord<T> = {
        ...current,
        status: 'success',
        finishedAt,
        durationMs,
        data,
        resultSummary: summarize ? summarize(data) : '任务已完成，结果已就绪',
        errorMessage: undefined,
        errorCode: undefined,
        seen: onRoute,
        toastPending: !onRoute,
      }
      tasksMap.set(key, updated)
      pruneOldFinished()
      try {
        if (isSameSession()) {
          onSuccess?.(data)
        }
      } catch {
        // 回调容错，避免影响任务状态更新
      }
      notify()
      return data
    })
    .catch((err: unknown) => {
      if (!isSameSession() || isSessionChangedError(err)) {
        throw isSessionChangedError(err) ? err : new SessionChangedError()
      }
      const current = tasksMap.get(key)
      if (current && current.runId === runId) {
        const finishedAt = Date.now()
        const durationMs = Math.max(0, finishedAt - startedAt)
        const info = classifyError ? classifyError(err) : extractErrorInfo(err)
        const onRoute = isUserCurrentlyOnRoute(route)
        const updated: BackgroundTaskRecord = {
          ...current,
          status: 'error',
          finishedAt,
          durationMs,
          errorMessage: info.message,
          errorCode: info.code,
          seen: onRoute,
          toastPending: !onRoute,
        }
        tasksMap.set(key, updated)
        pruneOldFinished()
        try {
          if (isSameSession()) {
            onError?.(info.message, info.code)
          }
        } catch {
          // 回调容错
        }
        notify()
      }
      throw err
    })
    .finally(() => {
      if (inFlightPromises.get(key) === promise) {
        inFlightPromises.delete(key)
      }
    })

  inFlightPromises.set(key, promise)
  return promise
}

export function getBackgroundTask<T = unknown>(key: string): BackgroundTaskRecord<T> | undefined {
  return tasksMap.get(key) as BackgroundTaskRecord<T> | undefined
}

export function getAllBackgroundTasks(): BackgroundTaskRecord[] {
  return cachedSnapshot
}

export function markRouteTasksSeen(pathname: string) {
  let changed = false
  for (const [key, task] of tasksMap.entries()) {
    if (task.status !== 'running' && routeMatches(pathname, task.route) && (!task.seen || task.toastPending)) {
      tasksMap.set(key, { ...task, seen: true, toastPending: false })
      changed = true
    }
  }
  if (changed) notify()
}

export function markTaskSeen(key: string) {
  const task = tasksMap.get(key)
  if (!task || (task.seen && !task.toastPending)) return
  tasksMap.set(key, { ...task, seen: true, toastPending: false })
  notify()
}

export function dismissBackgroundTaskToast(key: string) {
  const task = tasksMap.get(key)
  if (!task || !task.toastPending) return
  tasksMap.set(key, { ...task, toastPending: false })
  notify()
}

export function dismissBackgroundTask(key: string) {
  const task = tasksMap.get(key)
  if (!task || task.status === 'running') return
  tasksMap.delete(key)
  notify()
}

export function clearFinishedBackgroundTasks() {
  let changed = false
  for (const [key, task] of tasksMap.entries()) {
    if (task.status !== 'running') {
      tasksMap.delete(key)
      changed = true
    }
  }
  if (changed) notify()
}

export function setPageStateCache<T>(key: string, value: T) {
  pageStateCaches.set(key, value)
}

export function getPageStateCache<T>(key: string): T | undefined {
  return pageStateCaches.get(key) as T | undefined
}

export function deletePageStateCache(key: string) {
  pageStateCaches.delete(key)
}

export function formatTaskDuration(ms: number | null | undefined): string {
  if (ms == null || !Number.isFinite(ms)) return ''
  const secs = Math.max(0.1, ms / 1000)
  if (secs < 60) return `${secs.toFixed(1)} 秒`
  const mins = Math.floor(secs / 60)
  const rem = Math.round(secs % 60)
  return rem > 0 ? `${mins} 分 ${rem} 秒` : `${mins} 分钟`
}

function subscribe(listener: () => void) {
  listeners.add(listener)
  return () => {
    listeners.delete(listener)
  }
}

export function useBackgroundTasks(): BackgroundTaskRecord[] {
  return useSyncExternalStore(subscribe, getAllBackgroundTasks, getAllBackgroundTasks)
}

export function useBackgroundTask<T = unknown>(key: string): BackgroundTaskRecord<T> | undefined {
  const all = useBackgroundTasks()
  return all.find(t => t.key === key) as BackgroundTaskRecord<T> | undefined
}

export function useRouteBackgroundTasks(route: string): BackgroundTaskRecord[] {
  const all = useBackgroundTasks()
  return all.filter(t => routeMatches(t.route, route) || routeMatches(route, t.route))
}

export function useElapsedSeconds(startedAt: number | null | undefined, active: boolean): number {
  const [now, setNow] = useState(() => Date.now())
  useEffect(() => {
    if (!active || !startedAt) return
    setNow(Date.now())
    const timer = window.setInterval(() => setNow(Date.now()), 500)
    return () => window.clearInterval(timer)
  }, [active, startedAt])
  if (!active || !startedAt) return 0
  return Math.max(0, (now - startedAt) / 1000)
}
