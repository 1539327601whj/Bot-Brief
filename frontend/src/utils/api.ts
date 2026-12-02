import axios from 'axios'
import { safeGetItem, safeRemoveItem } from './safeStorage'

export const TOKEN_KEY = 'briefmind_token'
export const USER_KEY = 'briefmind_user'
export const SESSION_CLEARED_EVENT = 'briefmind:session-cleared'

const api = axios.create({
  baseURL: '/api',
  timeout: 60000,
})

api.interceptors.request.use((config) => {
  const token = safeGetItem(TOKEN_KEY)
  const path = `${config.baseURL || ''}${config.url || ''}`
  const publicAuth = /\/auth\/(login|register|demo)(?:\?|$)/.test(path)
  if (token && config.headers && !publicAuth) {
    config.headers.Authorization = `Bearer ${token}`
  }
  return config
})

let validatingSession: { token: string; promise: Promise<void> } | null = null

function clearSession(token: string) {
  if (safeGetItem(TOKEN_KEY) !== token) return
  safeRemoveItem(TOKEN_KEY)
  safeRemoveItem(USER_KEY)
  window.dispatchEvent(new CustomEvent(SESSION_CLEARED_EVENT))
  const path = window.location.pathname
  if (path !== '/login' && path !== '/register') window.location.href = '/login'
}

async function validateSession(token: string) {
  try {
    await axios.get('/api/auth/me', {
      timeout: 10000,
      headers: { Authorization: `Bearer ${token}` },
    })
  } catch (error) {
    if (axios.isAxiosError(error) && error.response?.status === 401) clearSession(token)
  }
}

api.interceptors.response.use(
  (resp) => resp,
  (err) => {
    if (err?.response?.status === 401) {
      const authorization = err?.config?.headers?.Authorization
      const failedToken = typeof authorization === 'string' && authorization.startsWith('Bearer ')
        ? authorization.slice(7)
        : null
      const currentToken = safeGetItem(TOKEN_KEY)

      if (failedToken && failedToken === currentToken) {
        if (err?.config?.url === '/auth/me') {
          clearSession(failedToken)
        } else if (validatingSession?.token !== failedToken) {
          const promise = validateSession(failedToken).finally(() => {
            if (validatingSession?.promise === promise) validatingSession = null
          })
          validatingSession = { token: failedToken, promise }
        }
      }
    }
    return Promise.reject(err)
  }
)

export default api
