import axios, { type InternalAxiosRequestConfig } from 'axios'
import { safeGetItem, safeRemoveItem } from './safeStorage'
import {
  SESSION_CHANGED_EVENT,
  SESSION_CLEARED_EVENT,
  SESSION_ID_KEY,
  SessionChangedError,
  TOKEN_KEY,
  USER_KEY,
  isSessionChangedError,
  notifySessionChanged,
  sessionGuard,
} from './authSession'

export {
  TOKEN_KEY,
  USER_KEY,
  SESSION_ID_KEY,
  SESSION_CLEARED_EVENT,
  SESSION_CHANGED_EVENT,
  SessionChangedError,
  isSessionChangedError,
}

interface AuthTrackedRequestConfig extends InternalAxiosRequestConfig {
  __publicAuth?: boolean
  __authGen?: number
  __authToken?: string | null
  __authSessionId?: string | null
  __cleanupAbort?: () => void
}

const api = axios.create({
  baseURL: '/api',
  timeout: 60000,
})

api.interceptors.request.use((rawConfig) => {
  const config = rawConfig as AuthTrackedRequestConfig
  const path = `${config.baseURL || ''}${config.url || ''}`
  const publicAuth = /\/auth\/(login|register|demo)(?:\?|$)/.test(path)
  config.__publicAuth = publicAuth

  if (publicAuth) {
    return config
  }

  const storageToken = safeGetItem(TOKEN_KEY)
  const storageSessionId = safeGetItem(SESSION_ID_KEY)

  // 发送前校验跨标签页身份漂移：若其他标签页已切号或退出而本页尚未同步，立即阻断本次请求（防止旧页借新账号执行写操作）
  if (sessionGuard.hasSessionDrift(storageToken, storageSessionId)) {
    notifySessionChanged('drift')
    return Promise.reject(new SessionChangedError())
  }

  const gen = sessionGuard.getGeneration()
  config.__authGen = gen
  config.__authToken = storageToken
  config.__authSessionId = storageSessionId

  if (storageToken && config.headers) {
    config.headers.Authorization = `Bearer ${storageToken}`
  }

  // 若调用方未自带 AbortSignal，按当前会话代际挂接 AbortController，切号/登出瞬间立即中止在途请求
  if (typeof AbortController !== 'undefined' && !config.signal) {
    const controller = new AbortController()
    config.signal = controller.signal
    config.__cleanupAbort = sessionGuard.registerAbortController(gen, controller)
  }

  return config
})

let validatingSession: { token: string; promise: Promise<void> } | null = null

function clearSession(token: string) {
  if (safeGetItem(TOKEN_KEY) !== token) return
  safeRemoveItem(TOKEN_KEY)
  safeRemoveItem(USER_KEY)
  safeRemoveItem(SESSION_ID_KEY)
  sessionGuard.transition(null, null)
  notifySessionChanged('logged_out')
  const path = window.location.pathname
  if (path !== '/login' && path !== '/register') window.location.href = '/login'
}

async function validateSession(token: string, expectedGen: number) {
  try {
    await axios.get('/api/auth/me', {
      timeout: 10000,
      headers: { Authorization: `Bearer ${token}` },
    })
  } catch (error) {
    if (sessionGuard.getGeneration() !== expectedGen) return
    if (axios.isAxiosError(error) && error.response?.status === 401) clearSession(token)
  }
}

function isTrackedRequestStale(config: AuthTrackedRequestConfig | undefined): boolean {
  if (!config || config.__publicAuth || config.__authGen == null) return false
  return !sessionGuard.isRequestStillCurrent(
    config.__authGen,
    config.__authToken ?? null,
    safeGetItem(TOKEN_KEY),
    safeGetItem(SESSION_ID_KEY),
    config.__authSessionId ?? null,
  )
}

api.interceptors.response.use(
  (resp) => {
    const config = resp?.config as AuthTrackedRequestConfig | undefined
    config?.__cleanupAbort?.()
    if (isTrackedRequestStale(config)) {
      return Promise.reject(new SessionChangedError())
    }
    return resp
  },
  (err) => {
    const config = err?.config as AuthTrackedRequestConfig | undefined
    config?.__cleanupAbort?.()

    if (isSessionChangedError(err)) {
      return Promise.reject(err)
    }

    // 会话已切换/退出期间被中止或晚到的旧请求错误，转为 SessionChangedError，绝不干扰新会话或触发新会话退出
    if (isTrackedRequestStale(config)) {
      return Promise.reject(new SessionChangedError())
    }

    if (err?.response?.status === 401) {
      const authorization = err?.config?.headers?.Authorization
      const failedToken = typeof authorization === 'string' && authorization.startsWith('Bearer ')
        ? authorization.slice(7)
        : null
      const currentToken = safeGetItem(TOKEN_KEY)
      const currentGen = sessionGuard.getGeneration()

      if (failedToken && failedToken === currentToken) {
        if (err?.config?.url === '/auth/me') {
          clearSession(failedToken)
        } else if (validatingSession?.token !== failedToken) {
          const promise = validateSession(failedToken, currentGen).finally(() => {
            if (validatingSession?.promise === promise) validatingSession = null
          })
          validatingSession = { token: failedToken, promise }
        }
      }
    }
    return Promise.reject(err)
  },
)

export default api
