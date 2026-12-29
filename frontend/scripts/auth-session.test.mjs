import { test } from 'node:test'
import assert from 'node:assert/strict'
import { readFileSync } from 'node:fs'
import ts from 'typescript'

const authSessionFile = new URL('../src/utils/authSession.ts', import.meta.url)
const authSessionJs = ts.transpileModule(readFileSync(authSessionFile, 'utf8'), {
  compilerOptions: { module: ts.ModuleKind.ESNext, target: ts.ScriptTarget.ES2020 },
}).outputText
const authSession = await import('data:text/javascript;base64,' + Buffer.from(authSessionJs).toString('base64'))

const {
  SessionChangedError,
  isSessionChangedError,
  buildUserSignature,
  buildSessionScopeKey,
  classifySessionTransition,
  createSessionGuard,
} = authSession

test('跨标签页状态迁移：准确区分退出、切换账号、同账号退出后重登与仅资料变更', () => {
  const userA = buildUserSignature({ id: 1, accountType: 'NORMAL', role: 'ADMIN', displayName: '管理员' })
  const userARenamed = buildUserSignature({ id: 1, accountType: 'NORMAL', role: 'ADMIN', displayName: '管理员新名' })
  const userB = buildUserSignature({ id: 2, accountType: 'DEMO', role: 'USER', displayName: '演示账号' })

  // 1) 另一标签页退出
  assert.equal(
    classifySessionTransition(
      { token: 'tok-A1', sessionId: 'sid-1', userSignature: userA },
      { token: null, sessionId: null, userSignature: null },
    ),
    'logged_out',
  )

  // 2) 另一标签页切换为不同账号
  assert.equal(
    classifySessionTransition(
      { token: 'tok-A1', sessionId: 'sid-1', userSignature: userA },
      { token: 'tok-B1', sessionId: 'sid-2', userSignature: userB },
    ),
    'switched',
  )

  // 3) 同一账号退出后重新登录（userId 与 accountType 相同，但 token/sessionId 变化）
  assert.equal(
    classifySessionTransition(
      { token: 'tok-A1', sessionId: 'sid-1', userSignature: userA },
      { token: 'tok-A2', sessionId: 'sid-3', userSignature: userA },
    ),
    'switched',
  )
  assert.equal(
    classifySessionTransition(
      { token: 'tok-A1', sessionId: 'sid-1', userSignature: userA },
      { token: 'tok-A1', sessionId: 'sid-4', userSignature: userA },
    ),
    'switched',
  )

  // 4) 同一会话仅刷新展示名称，不触发强制重建
  assert.equal(
    classifySessionTransition(
      { token: 'tok-A1', sessionId: 'sid-1', userSignature: userA },
      { token: 'tok-A1', sessionId: 'sid-1', userSignature: userARenamed },
    ),
    'profile_updated',
  )

  // 5) 完全无变化
  assert.equal(
    classifySessionTransition(
      { token: 'tok-A1', sessionId: 'sid-1', userSignature: userA },
      { token: 'tok-A1', sessionId: 'sid-1', userSignature: userA },
    ),
    'unchanged',
  )
})

test('SessionGuard：检测跨标签页身份漂移并立即中止前序会话的全部在途请求', () => {
  const guard = createSessionGuard('tok-A', 'sid-A')
  const gen1 = guard.getGeneration()
  const ctrl1 = new AbortController()
  const ctrl2 = new AbortController()
  guard.registerAbortController(gen1, ctrl1)
  guard.registerAbortController(gen1, ctrl2)

  // 同会话无漂移
  assert.equal(guard.hasSessionDrift('tok-A', 'sid-A'), false)
  assert.equal(guard.isRequestStillCurrent(gen1, 'tok-A', 'tok-A', 'sid-A', 'sid-A'), true)

  // 另一标签页切换为 tok-B，在本标签页尚未同步前发起写请求 -> 立刻检测到漂移并拦截
  assert.equal(guard.hasSessionDrift('tok-B', 'sid-B'), true)
  assert.equal(guard.isRequestStillCurrent(gen1, 'tok-A', 'tok-B', 'sid-B', 'sid-A'), false)

  // 同步到新会话后，旧代际的所有 AbortController 必须全部触发 abort
  const gen2 = guard.transition('tok-B', 'sid-B')
  assert.equal(gen2, gen1 + 1)
  assert.equal(ctrl1.signal.aborted, true)
  assert.equal(ctrl2.signal.aborted, true)
  assert.equal(guard.hasSessionDrift('tok-B', 'sid-B'), false)
  assert.equal(guard.isRequestStillCurrent(gen1, 'tok-A', 'tok-B', 'sid-B', 'sid-A'), false)

  // 同账号退出后重新登录（即使 token 凑巧相同、sessionId 变了），旧请求也判定过期
  const gen3 = guard.transition('tok-B', 'sid-B2')
  assert.equal(gen3, gen2 + 1)
  assert.equal(guard.isRequestStillCurrent(gen2, 'tok-B', 'tok-B', 'sid-B2', 'sid-B'), false)
})

test('buildSessionScopeKey 与 SessionChangedError 识别', () => {
  const key1 = buildSessionScopeKey({ id: 1, accountType: 'NORMAL' }, 'sid-1', 2)
  const key2 = buildSessionScopeKey({ id: 1, accountType: 'NORMAL' }, 'sid-2', 3)
  assert.notEqual(key1, key2)
  assert.equal(buildSessionScopeKey(null, null, 1), null)

  const err = new SessionChangedError()
  assert.equal(isSessionChangedError(err), true)
  assert.equal(isSessionChangedError(new Error('other')), false)
})

test('backgroundTasks：跨账号切换后 reject 而非 return 旧数据，阻止 await 后回写页面状态', async () => {
  // 静态与行为双核验：确保 backgroundTasks.ts 存在切号 reject 守卫，不再 return data
  const bgSource = readFileSync(new URL('../src/utils/backgroundTasks.ts', import.meta.url), 'utf8')
  assert.equal(bgSource.includes('if (ownerKey !== capturedOwner) return data'), false)
  assert.equal(bgSource.includes('throw new SessionChangedError()'), true)
  assert.equal(bgSource.includes('SESSION_CHANGED_EVENT'), true)

  // 构造最小浏览器 window 事件环境直接验证 runBackgroundTask 行为
  const listeners = new Map()
  const mockWindow = {
    location: { pathname: '/market-watch' },
    addEventListener(type, fn) {
      if (!listeners.has(type)) listeners.set(type, new Set())
      listeners.get(type).add(fn)
    },
    removeEventListener(type, fn) {
      listeners.get(type)?.delete(fn)
    },
    dispatchEvent(evt) {
      for (const fn of listeners.get(evt.type) ?? []) fn(evt)
      return true
    },
  }
  const prevWindow = globalThis.window
  const prevCustomEvent = globalThis.CustomEvent
  globalThis.window = mockWindow
  globalThis.CustomEvent = class MockCustomEvent {
    constructor(type, init = {}) {
      this.type = type
      this.detail = init.detail
    }
  }

  try {
    // 将 backgroundTasks.ts 里的 './authSession' 内联替换为已加载的 authSession data URL，避免 Node 模块解析失败
    const authDataUrl = 'data:text/javascript;base64,' + Buffer.from(authSessionJs).toString('base64')
    const reactStubUrl =
      'data:text/javascript;base64,' +
      Buffer.from('export const useEffect=()=>{};export const useState=(v)=>[v,()=>{}];export const useSyncExternalStore=(_,g)=>g();').toString('base64')
    const patchedSrc = bgSource
      .replace("from 'react'", `from '${reactStubUrl}'`)
      .replace("from './authSession'", `from '${authDataUrl}'`)
    const bgJs = ts.transpileModule(patchedSrc, {
      compilerOptions: { module: ts.ModuleKind.ESNext, target: ts.ScriptTarget.ES2020 },
    }).outputText
    const bg = await import('data:text/javascript;base64,' + Buffer.from(bgJs).toString('base64'))

    // 1) 同会话内正常跨页任务：成功返回数据、触发 onSuccess、保留缓存
    bg.syncBackgroundTasksOwner('NORMAL:1:sid-1:g1')
    let okCount = 0
    const res1 = await bg.runBackgroundTask({
      key: 'test:ok',
      title: '测试正常任务',
      route: '/market-watch',
      executor: async () => ({ value: 'account-A' }),
      onSuccess: () => { okCount += 1 },
    })
    assert.deepEqual(res1, { value: 'account-A' })
    assert.equal(okCount, 1)
    assert.equal(bg.getBackgroundTask('test:ok')?.status, 'success')

    // 2) 任务在途期间切换到账号 B：必须 reject SessionChangedError，不能 resolve 旧数据，也不能污染 B 的任务表与回调
    let resolveInFlight
    let staleSuccessCalled = false
    let postAwaitCommitted = false
    const inFlightPromise = bg.runBackgroundTask({
      key: 'test:switch',
      title: '账号A在途任务',
      route: '/market-watch',
      executor: () => new Promise(r => { resolveInFlight = r }),
      onSuccess: () => { staleSuccessCalled = true },
    })

    // 等待微任务让 executor 启动并挂起
    await Promise.resolve()

    // 切到账号 B
    bg.syncBackgroundTasksOwner('DEMO:2:sid-2:g2')
    assert.equal(bg.getAllBackgroundTasks().length, 0)

    // 旧请求此刻返回
    resolveInFlight({ secret: 'from-account-A' })
    await assert.rejects(
      async () => {
        const data = await inFlightPromise
        if (data) postAwaitCommitted = true
      },
      (err) => isSessionChangedError(err),
    )
    assert.equal(staleSuccessCalled, false)
    assert.equal(postAwaitCommitted, false)
    assert.equal(bg.getBackgroundTask('test:switch'), undefined)
  } finally {
    globalThis.window = prevWindow
    globalThis.CustomEvent = prevCustomEvent
  }
})
