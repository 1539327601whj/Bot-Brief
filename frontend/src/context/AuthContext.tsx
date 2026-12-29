import { createContext, useCallback, useContext, useEffect, useMemo, useRef, useState, type ReactNode } from 'react'
import api, {
  SESSION_CHANGED_EVENT,
  SESSION_CLEARED_EVENT,
  SESSION_ID_KEY,
  TOKEN_KEY,
  USER_KEY,
} from '../utils/api'
import {
  buildSessionScopeKey,
  buildUserSignature,
  classifySessionTransition,
  createSessionId,
  notifySessionChanged,
  sessionGuard,
} from '../utils/authSession'
import { safeGetItem, safeGetJson, safeRemoveItem, safeSetItem } from '../utils/safeStorage'

export interface UserInfo {
  id: number
  email: string
  displayName: string
  role: 'ADMIN' | 'USER'
  accountType: 'NORMAL' | 'DEMO'
}

interface AuthContextValue {
  user: UserInfo | null
  token: string | null
  sessionScopeKey: string | null
  loading: boolean
  authReady: boolean
  login: (email: string, password: string) => Promise<UserInfo>
  demoLogin: () => Promise<UserInfo>
  register: (email: string, password: string, displayName: string, inviteCode: string) => Promise<UserInfo>
  logout: () => void
  refresh: () => Promise<void>
}

const AuthContext = createContext<AuthContextValue | undefined>(undefined)

export function AuthProvider({ children }: { children: ReactNode }) {
  const [user, setUser] = useState<UserInfo | null>(() => safeGetJson<UserInfo>(USER_KEY))
  const [token, setToken] = useState<string | null>(() => safeGetItem(TOKEN_KEY))
  const [sessionId, setSessionId] = useState<string | null>(() => safeGetItem(SESSION_ID_KEY))
  const [sessionGen, setSessionGen] = useState<number>(() => sessionGuard.getGeneration())
  const [loading, setLoading] = useState(false)
  const [authReady, setAuthReady] = useState(() => !safeGetItem(TOKEN_KEY))

  const tokenRef = useRef<string | null>(token)
  const userRef = useRef<UserInfo | null>(user)
  const sessionIdRef = useRef<string | null>(sessionId)

  tokenRef.current = token
  userRef.current = user
  sessionIdRef.current = sessionId

  const persist = useCallback((t: string | null, u: UserInfo | null) => {
    const nextSessionId = t ? createSessionId() : null
    if (t) safeSetItem(TOKEN_KEY, t)
    else safeRemoveItem(TOKEN_KEY)
    if (nextSessionId) safeSetItem(SESSION_ID_KEY, nextSessionId)
    else safeRemoveItem(SESSION_ID_KEY)
    if (u) safeSetItem(USER_KEY, JSON.stringify(u))
    else safeRemoveItem(USER_KEY)

    const nextGen = sessionGuard.transition(t, nextSessionId)
    tokenRef.current = t
    userRef.current = u
    sessionIdRef.current = nextSessionId
    setToken(t)
    setUser(u)
    setSessionId(nextSessionId)
    setSessionGen(nextGen)
    setAuthReady(true)
    notifySessionChanged(t ? 'switched' : 'logged_out')
  }, [])

  const refresh = useCallback(async () => {
    const requestToken = safeGetItem(TOKEN_KEY)
    const requestSessionId = safeGetItem(SESSION_ID_KEY)
    if (!requestToken) return
    const requestGeneration = sessionGuard.getGeneration()
    const isCurrentSession = () => (
      sessionGuard.isRequestStillCurrent(
        requestGeneration,
        requestToken,
        safeGetItem(TOKEN_KEY),
        safeGetItem(SESSION_ID_KEY),
        requestSessionId,
      )
    )

    try {
      const res = await api.get('/auth/me')
      if (!isCurrentSession()) return
      if (res.data?.code === 200) {
        const info = res.data.data as UserInfo
        safeSetItem(USER_KEY, JSON.stringify(info))
        userRef.current = info
        setUser(info)
      } else if (res.data?.code === 401) {
        persist(null, null)
      }
    } catch (error) {
      if (!isCurrentSession()) return
      const status = (error as { response?: { status?: number } })?.response?.status
      if (status === 401) persist(null, null)
    }
  }, [persist])

  const reconcileFromStorage = useCallback(() => {
    const nextToken = safeGetItem(TOKEN_KEY)
    const nextSessionId = safeGetItem(SESSION_ID_KEY)
    const nextUser = safeGetJson<UserInfo>(USER_KEY)

    const transition = classifySessionTransition(
      {
        token: tokenRef.current,
        sessionId: sessionIdRef.current,
        userSignature: buildUserSignature(userRef.current),
      },
      {
        token: nextToken,
        sessionId: nextSessionId,
        userSignature: buildUserSignature(nextUser),
      },
    )

    if (transition === 'unchanged') return

    if (transition === 'profile_updated') {
      userRef.current = nextUser
      setUser(nextUser)
      return
    }

    if (transition === 'logged_out') {
      const nextGen = sessionGuard.transition(null, null)
      tokenRef.current = null
      userRef.current = null
      sessionIdRef.current = null
      setToken(null)
      setUser(null)
      setSessionId(null)
      setSessionGen(nextGen)
      setAuthReady(true)
      notifySessionChanged('logged_out')
      return
    }

    // switched（跨标签页切号、新登录、或同一账号退出后重新登录）
    const nextGen = sessionGuard.transition(nextToken, nextSessionId)
    tokenRef.current = nextToken
    userRef.current = nextUser
    sessionIdRef.current = nextSessionId
    setToken(nextToken)
    setUser(nextUser)
    setSessionId(nextSessionId)
    setSessionGen(nextGen)
    setAuthReady(false)
    notifySessionChanged('switched')
    void refresh().finally(() => {
      if (sessionGuard.getGeneration() === nextGen) {
        setAuthReady(true)
      }
    })
  }, [refresh])

  useEffect(() => {
    const storedToken = safeGetItem(TOKEN_KEY)
    if (storedToken) {
      refresh().finally(() => setAuthReady(true))
    }
  }, [refresh])

  useEffect(() => {
    const onCleared = () => {
      const nextGen = sessionGuard.getBoundToken() === null
        ? sessionGuard.getGeneration()
        : sessionGuard.transition(null, null)
      tokenRef.current = null
      userRef.current = null
      sessionIdRef.current = null
      setToken(null)
      setUser(null)
      setSessionId(null)
      setSessionGen(nextGen)
      setAuthReady(true)
    }

    const onStorage = (e: StorageEvent) => {
      if (
        e.key !== null
        && e.key !== TOKEN_KEY
        && e.key !== USER_KEY
        && e.key !== SESSION_ID_KEY
      ) {
        return
      }
      reconcileFromStorage()
    }

    const onSessionChanged = (e: Event) => {
      const detail = (e as CustomEvent<{ reason?: string }>).detail
      if (detail?.reason === 'drift') {
        reconcileFromStorage()
      }
    }

    const onVisibility = () => {
      if (document.visibilityState === 'visible') {
        reconcileFromStorage()
      }
    }

    window.addEventListener(SESSION_CLEARED_EVENT, onCleared)
    window.addEventListener(SESSION_CHANGED_EVENT, onSessionChanged)
    window.addEventListener('storage', onStorage)
    window.addEventListener('focus', reconcileFromStorage)
    document.addEventListener('visibilitychange', onVisibility)
    return () => {
      window.removeEventListener(SESSION_CLEARED_EVENT, onCleared)
      window.removeEventListener(SESSION_CHANGED_EVENT, onSessionChanged)
      window.removeEventListener('storage', onStorage)
      window.removeEventListener('focus', reconcileFromStorage)
      document.removeEventListener('visibilitychange', onVisibility)
    }
  }, [reconcileFromStorage])

  const login: AuthContextValue['login'] = async (email, password) => {
    setLoading(true)
    try {
      const res = await api.post('/auth/login', { email, password })
      if (res.data?.code !== 200) throw new Error(res.data?.message || '登录失败')
      const { token: t, user: u } = res.data.data
      persist(t, u)
      return u
    } finally {
      setLoading(false)
    }
  }

  const demoLogin: AuthContextValue['demoLogin'] = async () => {
    setLoading(true)
    try {
      const res = await api.post('/auth/demo')
      if (res.data?.code !== 200) throw new Error(res.data?.message || 'Demo 登录失败')
      const { token: t, user: u } = res.data.data
      persist(t, u)
      return u
    } finally {
      setLoading(false)
    }
  }

  const register: AuthContextValue['register'] = async (email, password, displayName, inviteCode) => {
    setLoading(true)
    try {
      const res = await api.post('/auth/register', { email, password, displayName, inviteCode })
      if (res.data?.code !== 200) throw new Error(res.data?.message || '注册失败')
      const { token: t, user: u } = res.data.data
      persist(t, u)
      return u
    } finally {
      setLoading(false)
    }
  }

  const logout = () => persist(null, null)

  const sessionScopeKey = useMemo(
    () => buildSessionScopeKey(user, sessionId, sessionGen),
    [user?.id, user?.accountType, sessionId, sessionGen],
  )

  return (
    <AuthContext.Provider value={{ user, token, sessionScopeKey, loading, authReady, login, demoLogin, register, logout, refresh }}>
      {children}
    </AuthContext.Provider>
  )
}

export function useAuth() {
  const ctx = useContext(AuthContext)
  if (!ctx) throw new Error('useAuth 必须在 AuthProvider 内使用')
  return ctx
}
