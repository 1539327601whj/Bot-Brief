/**
 * 跨标签页会话代际、身份一致性与在途请求中止管理（B3）。
 *
 * 设计目标：
 * 1. 维护单调递增的 authGeneration，每次登录、切号、登出、同账号重登均递增；
 * 2. 绑定当前标签页已对齐的 token / sessionId，若其他标签页已切号或登出而本页尚未完成同步，
 *    立即拦截发出的业务请求（尤其是写操作），杜绝旧页面借用新账号 Token 提交；
 * 3. 按代际登记 AbortController，会话变化瞬间立刻中止前序会话的所有在途请求；
 * 4. 纯逻辑函数独立导出，便于离线单元测试全覆盖。
 */

export const TOKEN_KEY = 'briefmind_token'
export const USER_KEY = 'briefmind_user'
export const SESSION_ID_KEY = 'briefmind_session_id'
export const SESSION_CLEARED_EVENT = 'briefmind:session-cleared'
export const SESSION_CHANGED_EVENT = 'briefmind:session-changed'

export const SESSION_CHANGED_CODE = 'SESSION_CHANGED'

export class SessionChangedError extends Error {
  readonly code = SESSION_CHANGED_CODE
  readonly isSessionChanged = true

  constructor(message = '当前登录账号已切换或退出，已安全取消前序会话操作') {
    super(message)
    this.name = 'SessionChangedError'
  }
}

export function isSessionChangedError(err: unknown): boolean {
  if (!err || typeof err !== 'object') return false
  const e = err as { isSessionChanged?: boolean; code?: string; name?: string }
  return e.isSessionChanged === true
    || e.code === SESSION_CHANGED_CODE
    || e.name === 'SessionChangedError'
}

export type SessionTransitionKind = 'unchanged' | 'logged_out' | 'switched' | 'profile_updated'

export interface SessionSnapshot {
  token: string | null
  sessionId: string | null
  userSignature: string | null
}

export function buildUserSignature(
  user: { id?: number | string | null; accountType?: string | null; role?: string | null; displayName?: string | null } | null | undefined,
): string | null {
  if (!user || user.id == null) return null
  return `${user.accountType ?? ''}:${user.id}:${user.role ?? ''}:${user.displayName ?? ''}`
}

export function buildSessionScopeKey(
  user: { id?: number | string | null; accountType?: string | null } | null | undefined,
  sessionId: string | null,
  generation: number,
): string | null {
  if (!user || user.id == null) return null
  return `${user.accountType ?? 'USER'}:${user.id}:${sessionId || 'legacy'}:g${generation}`
}

/**
 * 纯函数：对比当前标签页已知会话快照与共享存储中的最新快照，判定跨标签页变化类型。
 * - token 清空 -> logged_out
 * - token 变化或 sessionId 变化（含同一账号退出后重新登录） -> switched
 * - token/sessionId 不变但用户档案变化 -> profile_updated
 */
export function classifySessionTransition(
  prev: SessionSnapshot,
  next: SessionSnapshot,
): SessionTransitionKind {
  if (!next.token) {
    return prev.token ? 'logged_out' : 'unchanged'
  }
  if (!prev.token) {
    return 'switched'
  }
  if (prev.token !== next.token) {
    return 'switched'
  }
  if (prev.sessionId !== next.sessionId) {
    return 'switched'
  }
  if (prev.userSignature !== next.userSignature) {
    return 'profile_updated'
  }
  return 'unchanged'
}

export function createSessionId(): string {
  const rand = Math.random().toString(36).slice(2, 10)
  return `${Date.now().toString(36)}-${rand}`
}

export interface SessionGuardState {
  generation: number
  boundToken: string | null
  boundSessionId: string | null
  controllers: Map<number, Set<AbortController>>
}

export function createSessionGuard(initialToken: string | null = null, initialSessionId: string | null = null) {
  const state: SessionGuardState = {
    generation: 1,
    boundToken: initialToken,
    boundSessionId: initialSessionId,
    controllers: new Map(),
  }

  function abortGeneration(gen: number) {
    const set = state.controllers.get(gen)
    if (!set) return
    state.controllers.delete(gen)
    for (const ctrl of set) {
      try {
        ctrl.abort()
      } catch {
        // 忽略单个 AbortController 异常
      }
    }
  }

  function abortAllPrevious(keepGen: number) {
    for (const gen of Array.from(state.controllers.keys())) {
      if (gen !== keepGen) {
        abortGeneration(gen)
      }
    }
  }

  return {
    getGeneration(): number {
      return state.generation
    },

    getBoundToken(): string | null {
      return state.boundToken
    },

    getBoundSessionId(): string | null {
      return state.boundSessionId
    },

    /** 切换或重置标签页绑定会话，递增代际并立即中止旧会话全部在途请求。 */
    transition(nextToken: string | null, nextSessionId: string | null): number {
      state.generation += 1
      state.boundToken = nextToken
      state.boundSessionId = nextSessionId
      abortAllPrevious(state.generation)
      return state.generation
    },

    /** 检查共享存储中的最新 token/sessionId 是否与本标签页当前绑定的会话一致。 */
    hasSessionDrift(storageToken: string | null, storageSessionId: string | null): boolean {
      if (state.boundToken !== storageToken) return true
      if (state.boundSessionId !== storageSessionId) return true
      return false
    },

    /** 检查某次请求发出时的代际与 token 在返回时刻是否仍属于当前有效会话。 */
    isRequestStillCurrent(
      requestGen: number,
      requestToken: string | null,
      storageToken: string | null,
      storageSessionId: string | null,
      requestSessionId: string | null,
    ): boolean {
      return requestGen === state.generation
        && state.boundToken === requestToken
        && storageToken === requestToken
        && state.boundSessionId === requestSessionId
        && storageSessionId === requestSessionId
    },

    registerAbortController(gen: number, controller: AbortController): () => void {
      if (gen !== state.generation) {
        try {
          controller.abort()
        } catch {
          // ignore
        }
        return () => {}
      }
      let set = state.controllers.get(gen)
      if (!set) {
        set = new Set()
        state.controllers.set(gen, set)
      }
      set.add(controller)
      return () => {
        const current = state.controllers.get(gen)
        if (!current) return
        current.delete(controller)
        if (current.size === 0) state.controllers.delete(gen)
      }
    },
  }
}

function readStorageRaw(key: string): string | null {
  try {
    if (typeof window === 'undefined' || !window.localStorage) return null
    return window.localStorage.getItem(key)
  } catch {
    return null
  }
}

export const sessionGuard = createSessionGuard(
  readStorageRaw(TOKEN_KEY),
  readStorageRaw(SESSION_ID_KEY),
)

export function getAuthGeneration(): number {
  return sessionGuard.getGeneration()
}

export function notifySessionChanged(reason: 'switched' | 'logged_out' | 'drift') {
  if (typeof window === 'undefined') return
  window.dispatchEvent(new CustomEvent(SESSION_CHANGED_EVENT, { detail: { reason } }))
  if (reason === 'logged_out') {
    window.dispatchEvent(new CustomEvent(SESSION_CLEARED_EVENT))
  }
}
