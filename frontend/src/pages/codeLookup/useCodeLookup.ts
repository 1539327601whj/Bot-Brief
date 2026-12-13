import { useCallback, useEffect, useRef, useState } from 'react'
import api from '../../utils/api'
import {
  deletePageStateCache,
  dismissBackgroundTask,
  getPageStateCache,
  runBackgroundTask,
  setPageStateCache,
  useBackgroundTask,
} from '../../utils/backgroundTasks'
import {
  readRecentLookupEntries,
  rememberRecentLookup,
  type RecentLookupEntry,
} from '../../utils/investmentStore'
import type {
  BriefView,
  CoreView,
  DetailView,
  SeriesView,
  StatusView,
} from './types'

export type FailureKind = 'bad-input' | 'not-found' | 'rate-limited' | 'unavailable' | 'error'

export interface LookupFailure {
  kind: FailureKind
  status: number
  message: string
}

export const CODE_LOOKUP_QUERY_TASK = 'code-lookup:query'
export const CODE_LOOKUP_SYNC_TASK = 'code-lookup:sync'
export const CODE_LOOKUP_BRIEF_TASK = 'code-lookup:brief'
const CODE_LOOKUP_VIEW_CACHE = 'code-lookup:view'

interface CodeLookupCache {
  core: CoreView | null
  detail: DetailView | null
  status: StatusView | null
  brief: BriefView | null
  series: Record<string, SeriesView>
  notice: string
}

function readViewCache(): CodeLookupCache {
  return (
    getPageStateCache<CodeLookupCache>(CODE_LOOKUP_VIEW_CACHE) ?? {
      core: null,
      detail: null,
      status: null,
      brief: null,
      series: {},
      notice: '',
    }
  )
}

function patchViewCache(patch: Partial<CodeLookupCache>) {
  const prev = readViewCache()
  const next = { ...prev, ...patch }
  setPageStateCache(CODE_LOOKUP_VIEW_CACHE, next)
  return next
}

export function failureOf(error: unknown): LookupFailure {
  const response = (error as { response?: { data?: { code?: number; message?: string } } })?.response
  const status = response?.data?.code ?? (error as { response?: { status?: number } })?.response?.status ?? 500
  const message = response?.data?.message || (error as Error)?.message || '请求失败，请稍后再试'
  return { kind: kindOf(status), status, message }
}

function toFailure(error: unknown): LookupFailure {
  if (error && typeof error === 'object' && 'kind' in error && 'status' in error && 'message' in error) {
    return error as LookupFailure
  }
  return failureOf(error)
}

function kindOf(status: number): FailureKind {
  if (status === 400) return 'bad-input'
  if (status === 404) return 'not-found'
  if (status === 429) return 'rate-limited'
  if (status === 503) return 'unavailable'
  return 'error'
}

/**
 * 统一解包 `Result<T>`。HTTP 200 也可能带业务错误码，所以这里**必须看 body.code**，
 * 不能只看 axios 有没有抛异常。
 */
function unwrap<T>(payload: { code?: number; message?: string; data?: T } | undefined): T {
  if (payload?.code === 200 && payload.data !== undefined) return payload.data
  const status = payload?.code && payload.code !== 200 ? payload.code : 500
  throw { kind: kindOf(status), status, message: payload?.message || '查询未返回结果' } as LookupFailure
}

interface SeriesKey {
  kind: 'price' | 'valuation' | 'moneyflow'
  range: string
}

interface CoreLoadOptions {
  /** 后台同步完成/快照变化后的刷新：不打断当前画面，失败也不清空已有结论。 */
  quiet?: boolean
}

function sleep(ms: number) {
  return new Promise<void>(resolve => window.setTimeout(resolve, ms))
}

export function readRecentCodes(): string[] {
  return readRecentLookupEntries().map(item => item.code)
}

/** 在全局后台任务中执行同步等待，避免切页后轮询中断 */
function startBackgroundSyncWait(code: string, name?: string | null) {
  void runBackgroundTask<{ core: CoreView; detail: DetailView | null }>({
    key: CODE_LOOKUP_SYNC_TASK,
    title: `代码查询 · 后台补齐数据 (${name || code})`,
    route: '/code-lookup',
    detail: '正在拉取完整历史日线与财务快照，完成后自动更新诊断',
    dedupeRunning: false,
    executor: async () => {
      await sleep(4000)
      for (let attempt = 1; attempt <= 8; attempt += 1) {
        const res = await api.get('/code-lookup/v2/status', { params: { code } })
        const st = unwrap<StatusView>(res.data)
        patchViewCache({ status: st })
        if (!st.syncPending) {
          const coreRes = await api.get('/code-lookup/v2/core', { params: { code } })
          const freshCore = unwrap<CoreView>(coreRes.data)
          let freshDetail: DetailView | null = null
          try {
            const detailRes = await api.get('/code-lookup/v2/detail', {
              params: { code, snapshotId: freshCore.snapshotId },
            })
            freshDetail = unwrap<DetailView>(detailRes.data)
          } catch {
            // 明细失败保留 core
          }
          patchViewCache({
            core: freshCore,
            detail: freshDetail,
            brief: null,
            series: {},
            notice: '后台历史数据同步完成，已自动刷新首屏与明细。',
          })
          return { core: freshCore, detail: freshDetail }
        }
        if (attempt < 8) await sleep(6000)
      }
      const cur = readViewCache()
      if (cur.core) return { core: cur.core, detail: cur.detail }
      throw new Error('后台同步仍在进行中，稍后可重新查询')
    },
    summarize: ({ core }) => `${core.name || core.inputCode} 历史数据已补齐并更新结论`,
  }).catch(() => {
    // 后台同步失败不打断用户当前页面
  })
}

export function useCodeLookup() {
  const queryTask = useBackgroundTask<{ core: CoreView; detail: DetailView | null; notice: string }>(CODE_LOOKUP_QUERY_TASK)
  const syncTask = useBackgroundTask<{ core: CoreView; detail: DetailView | null }>(CODE_LOOKUP_SYNC_TASK)
  const briefTask = useBackgroundTask<BriefView>(CODE_LOOKUP_BRIEF_TASK)

  const initialCache = readViewCache()
  const [core, setCore] = useState<CoreView | null>(initialCache.core)
  const [coreFailure, setCoreFailure] = useState<LookupFailure | null>(null)

  const [detail, setDetail] = useState<DetailView | null>(initialCache.detail)
  const [detailLoading, setDetailLoading] = useState(false)
  const [detailFailure, setDetailFailure] = useState<LookupFailure | null>(null)

  const [status, setStatus] = useState<StatusView | null>(initialCache.status)
  const [brief, setBrief] = useState<BriefView | null>(initialCache.brief)
  const [briefFailure, setBriefFailure] = useState<LookupFailure | null>(null)

  const [series, setSeries] = useState<Record<string, SeriesView>>(initialCache.series)
  const [seriesLoading, setSeriesLoading] = useState<Record<string, boolean>>({})
  const [seriesFailure, setSeriesFailure] = useState<Record<string, LookupFailure>>({})

  const [notice, setNotice] = useState(initialCache.notice)
  const [recentItems, setRecentItems] = useState<RecentLookupEntry[]>(readRecentLookupEntries)
  const recent = recentItems.map(item => item.code)

  /** 每次用户发起新查询就自增；晚到的旧响应一律丢弃，避免两只标的的数字混在一页。 */
  const seq = useRef(0)

  const coreLoading = queryTask?.status === 'running'
  const briefLoading = briefTask?.status === 'running'

  // 当后台查询 / 后台同步 / AI 简报任务完成或切回页面时，自动同步最新缓存状态
  useEffect(() => {
    const cached = readViewCache()
    if (cached.core) setCore(cached.core)
    if (cached.detail !== undefined) setDetail(cached.detail)
    if (cached.status !== undefined) setStatus(cached.status)
    if (cached.brief !== undefined) setBrief(cached.brief)
    if (cached.notice !== undefined) setNotice(cached.notice)
    setRecentItems(readRecentLookupEntries())
  }, [queryTask?.status, queryTask?.runId, syncTask?.status, syncTask?.runId, briefTask?.status, briefTask?.runId])

  useEffect(() => {
    if (queryTask?.status === 'error' && queryTask.errorMessage) {
      setCoreFailure({
        kind: queryTask.errorCode === 'rate_limited' ? 'rate-limited' : 'error',
        status: queryTask.errorCode === 'rate_limited' ? 429 : 500,
        message: queryTask.errorMessage,
      })
    }
  }, [queryTask?.status, queryTask?.errorMessage, queryTask?.errorCode])

  useEffect(() => {
    if (briefTask?.status === 'error' && briefTask.errorMessage) {
      setBriefFailure({
        kind: briefTask.errorCode === 'rate_limited' ? 'rate-limited' : 'error',
        status: briefTask.errorCode === 'rate_limited' ? 429 : 500,
        message: briefTask.errorMessage,
      })
    }
  }, [briefTask?.status, briefTask?.errorMessage, briefTask?.errorCode])

  const resetForNewQuery = useCallback(() => {
    setDetail(null)
    setDetailFailure(null)
    setStatus(null)
    setBrief(null)
    setBriefFailure(null)
    setSeries({})
    setSeriesLoading({})
    setSeriesFailure({})
    setNotice('')
    dismissBackgroundTask(CODE_LOOKUP_BRIEF_TASK)
  }, [])

  const load = useCallback(async (rawCode: string, options: CoreLoadOptions = {}) => {
    const code = rawCode.trim()
    if (!code) return
    const token = ++seq.current
    if (!options.quiet) {
      resetForNewQuery()
      setCore(null)
      setCoreFailure(null)
      setDetailLoading(true)
    }
    try {
      const outcome = await runBackgroundTask<{ core: CoreView; detail: DetailView | null; notice: string }>({
        key: CODE_LOOKUP_QUERY_TASK,
        title: `代码查询 · ${code}`,
        route: '/code-lookup',
        detail: '正在拉取六维诊断、估值分位与参考区间',
        dedupeRunning: false,
        executor: async () => {
          const res = await api.get('/code-lookup/v2/core', { params: { code } })
          let currentCore = unwrap<CoreView>(res.data)
          rememberRecentLookup({ code, name: currentCore.name, assetType: currentCore.assetType })
          patchViewCache({
            core: currentCore,
            detail: null,
            status: null,
            brief: null,
            series: {},
            notice: '',
          })

          let currentDetail: DetailView | null = null
          let currentNotice = ''
          try {
            const detailRes = await api.get('/code-lookup/v2/detail', {
              params: { code, snapshotId: currentCore.snapshotId },
            })
            currentDetail = unwrap<DetailView>(detailRes.data)
            if (currentDetail.snapshotChanged) {
              currentNotice = '数据在明细加载期间已更新，已重新拉取首屏与明细。'
              const fresh = await api.get('/code-lookup/v2/core', { params: { code } })
              currentCore = unwrap<CoreView>(fresh.data)
              const next = await api.get('/code-lookup/v2/detail', {
                params: { code, snapshotId: currentCore.snapshotId },
              })
              currentDetail = unwrap<DetailView>(next.data)
            }
          } catch (detailErr) {
            if (token === seq.current) {
              setDetailFailure(toFailure(detailErr))
            }
          }
          patchViewCache({
            core: currentCore,
            detail: currentDetail,
            notice: currentNotice,
          })
          return { core: currentCore, detail: currentDetail, notice: currentNotice }
        },
        summarize: ({ core: c }) => `${c.name || c.inputCode}（${c.inputCode}）诊断已就绪`,
        classifyError: err => {
          const failure = toFailure(err)
          return {
            message: failure.message,
            code: failure.kind === 'rate-limited' ? 'rate_limited' : String(failure.status),
          }
        },
        onSuccess: ({ core: c }) => {
          if (c.syncPending) {
            startBackgroundSyncWait(code, c.name)
          }
        },
      })
      if (token !== seq.current) return
      setCore(outcome.core)
      setDetail(outcome.detail)
      setNotice(outcome.notice)
      setCoreFailure(null)
      setRecentItems(readRecentLookupEntries())
    } catch (e) {
      if (token !== seq.current) return
      const failure = toFailure(e)
      setCoreFailure(failure)
      if (!options.quiet && failure.kind !== 'rate-limited') setCore(null)
    } finally {
      if (token === seq.current) setDetailLoading(false)
    }
  }, [resetForNewQuery])

  /**
   * 序列按需拉取，结果按 `code:kind:range` 缓存。
   * **只读本地库**，所以切换标签页/区间不会产生行情源外呼；失败也不清空首屏。
   */
  const loadSeries = useCallback(async (kind: SeriesKey['kind'], range: string) => {
    if (!core) return
    const code = core.inputCode
    const key = `${code}:${kind}:${range}`
    if (series[key] || seriesLoading[key] || seriesFailure[key]) return
    const token = seq.current
    setSeriesLoading(prev => ({ ...prev, [key]: true }))
    try {
      const res = await api.get('/code-lookup/v2/series', {
        params: { code, kind, range },
      })
      const data = unwrap<SeriesView>(res.data)
      if (token !== seq.current) return
      setSeries(prev => {
        const next = { ...prev, [key]: data }
        patchViewCache({ series: next })
        return next
      })
      setSeriesFailure(prev => {
        const next = { ...prev }
        delete next[key]
        return next
      })
    } catch (e) {
      if (token !== seq.current) return
      const failure = toFailure(e)
      setSeriesFailure(prev => ({ ...prev, [key]: failure }))
    } finally {
      if (token === seq.current) {
        setSeriesLoading(prev => {
          const next = { ...prev }
          delete next[key]
          return next
        })
      }
    }
  }, [core, series, seriesLoading, seriesFailure])

  const runBrief = useCallback(async () => {
    if (!core) return
    setBriefFailure(null)
    const token = seq.current
    const targetCode = core.inputCode
    const targetName = core.name || targetCode
    const snapId = core.snapshotId
    try {
      const data = await runBackgroundTask<BriefView>({
        key: CODE_LOOKUP_BRIEF_TASK,
        title: `代码查询 · AI 简报 (${targetName})`,
        route: '/code-lookup',
        detail: `正在结合财务、估值与新闻生成 ${targetName}(${targetCode}) 综合简报`,
        executor: async () => {
          const res = await api.get('/code-lookup/v2/brief', {
            params: { code: targetCode, snapshotId: snapId },
            timeout: 90000,
          })
          return unwrap<BriefView>(res.data)
        },
        summarize: () => `${targetName}(${targetCode}) AI 综合简报已生成`,
        onSuccess: briefData => {
          const cur = readViewCache()
          if (cur.core?.inputCode === targetCode) {
            patchViewCache({ brief: briefData })
          }
        },
      })
      if (token !== seq.current) return
      setBrief(data)
    } catch (e) {
      if (token !== seq.current) return
      setBriefFailure(toFailure(e))
    }
  }, [core])

  const clear = useCallback(() => {
    seq.current += 1
    deletePageStateCache(CODE_LOOKUP_VIEW_CACHE)
    dismissBackgroundTask(CODE_LOOKUP_QUERY_TASK)
    dismissBackgroundTask(CODE_LOOKUP_SYNC_TASK)
    dismissBackgroundTask(CODE_LOOKUP_BRIEF_TASK)
    resetForNewQuery()
    setCore(null)
    setCoreFailure(null)
  }, [resetForNewQuery])

  return {
    core,
    coreLoading,
    coreFailure,
    detail,
    detailLoading,
    detailFailure,
    status,
    brief,
    briefLoading,
    briefFailure,
    series,
    seriesLoading,
    seriesFailure,
    notice,
    recent,
    recentItems,
    queryTask,
    syncTask,
    briefTask,
    load,
    loadSeries,
    runBrief,
    clear,
  }
}
