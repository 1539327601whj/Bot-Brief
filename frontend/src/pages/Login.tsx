import { useState } from 'react'
import { Link, useLocation, useNavigate } from 'react-router-dom'
import { useAuth } from '../context/AuthContext'
import { useTheme } from '../context/ThemeContext'
import BrandLogo from '../components/BrandLogo'
import AuthShowcase from '../components/AuthShowcase'
import {
  IconAdminKey,
  IconAlertTriangle,
  IconArrowLeft,
  IconArrowRight,
  IconClose,
  IconLock,
  IconMoon,
  IconSparkles,
  IconSubscription,
  IconSun,
} from '../components/Icons'
import {
  listSavedAccounts,
  saveAccount,
  removeSavedAccount,
  type SavedAccount,
} from '../utils/savedAccounts'
import './Auth.css'

type Mode = 'list' | 'form'

function authErrorMessage(err: any, fallback: string) {
  const data = err?.response?.data
  const bodyMessage = typeof data?.message === 'string' ? data.message.trim() : ''
  if (bodyMessage) return bodyMessage
  const springError = typeof data?.error === 'string' ? data.error.trim() : ''
  if (springError && springError !== 'Internal Server Error') return springError
  const status = err?.response?.status
  if (status === 500) return '服务器登录接口异常。请检查后端是否在运行，以及数据库、JWT_SECRET 是否正常。'
  if (status === 502 || status === 503 || status === 504) return '后端暂时不可用，请稍后再试'
  if (!err?.response) return '无法连接服务器，请确认后端已启动'
  return err?.message || fallback
}

export default function Login() {
  const { login, demoLogin } = useAuth()
  const { theme, toggleTheme } = useTheme()
  const nav = useNavigate()
  const location = useLocation()
  const rawFrom = (location.state as { from?: { pathname?: string; search?: string; hash?: string } } | null)?.from
  const redirectTo = rawFrom?.pathname && rawFrom.pathname.startsWith('/') && !rawFrom.pathname.startsWith('//')
    && rawFrom.pathname !== '/login' && rawFrom.pathname !== '/register'
    ? `${rawFrom.pathname}${rawFrom.search || ''}${rawFrom.hash || ''}`
    : '/'

  const [saved, setSaved] = useState<SavedAccount[]>(() => listSavedAccounts())
  const [mode, setMode] = useState<Mode>(() =>
    listSavedAccounts().length > 0 ? 'list' : 'form'
  )

  const [email, setEmail] = useState('')
  const [password, setPassword] = useState('')
  const [rememberAccount, setRememberAccount] = useState(true)
  const [submitting, setSubmitting] = useState(false)
  const [error, setError] = useState('')

  const hasSaved = saved.length > 0
  const showBackButton = mode === 'form' && hasSaved

  const persistAfterLogin = (userEmail: string, userInfo: any) => {
    if (!rememberAccount) {
      removeSavedAccount(userEmail)
      return
    }
    saveAccount({
      email: userEmail,
      displayName: userInfo?.displayName || userEmail,
      role: userInfo?.role || 'USER',
      lastLoginAt: new Date().toISOString(),
    })
  }

  const handleFormSubmit = async (e: React.FormEvent) => {
    e.preventDefault()
    if (submitting) return
    setError('')
    setSubmitting(true)
    try {
      const info = await login(email.trim(), password)
      persistAfterLogin(email.trim(), info)
      nav(redirectTo, { replace: true })
    } catch (err: any) {
      setError(authErrorMessage(err, '登录失败'))
    } finally {
      setSubmitting(false)
    }
  }

  const handleDemoLogin = async () => {
    if (submitting) return
    setError('')
    setSubmitting(true)
    try {
      await demoLogin()
      nav(redirectTo, { replace: true })
    } catch (err: any) {
      setError(authErrorMessage(err, 'Demo 登录失败'))
    } finally {
      setSubmitting(false)
    }
  }

  const handleAccountClick = (a: SavedAccount) => {
    if (submitting) return
    setEmail(a.email)
    setPassword('')
    setRememberAccount(true)
    setError('')
    setMode('form')
    setTimeout(() => {
      const el = document.querySelector<HTMLInputElement>('input[name="password"]')
      el?.focus()
    }, 50)
  }

  const handleDelete = (e: React.MouseEvent, emailToDelete: string) => {
    e.stopPropagation()
    if (!confirm(`确定要删除已保存的账户 ${emailToDelete} 吗？\n（这只会删除本地记录，不影响账户本身）`)) return
    removeSavedAccount(emailToDelete)
    const next = listSavedAccounts()
    setSaved(next)
    if (next.length === 0) setMode('form')
  }

  const goToNewAccount = () => {
    setEmail('')
    setPassword('')
    setRememberAccount(true)
    setError('')
    setMode('form')
  }

  const backToList = () => {
    setError('')
    setMode('list')
  }

  const initialOf = (a: SavedAccount) =>
    (a.displayName || a.email || '?').charAt(0).toUpperCase()

  return (
    <div className="auth-page">
      <div className="auth-shell">
        <AuthShowcase />

        <div className="auth-card">
          <div className="auth-topbar">
            <div className="auth-mobile-brand">
              <BrandLogo className="auth-logo" title="BriefMind logo" />
              <div>
                <span className="auth-mobile-name">BriefMind</span>
                <span className="auth-mobile-sub">AI 投研与简报工作台</span>
              </div>
            </div>
            <button
              type="button"
              className="auth-theme-btn"
              onClick={toggleTheme}
              title={theme === 'dark' ? '切换为浅色主题' : '切换为深色主题'}
              aria-label={theme === 'dark' ? '切换到浅色模式' : '切换到深色模式'}
            >
              {theme === 'dark' ? <IconSun size={16} /> : <IconMoon size={16} />}
            </button>
          </div>

          <div className="auth-header">
            <h1>{mode === 'list' ? '选择账户继续' : '欢迎回到 BriefMind'}</h1>
            <p className="auth-desc">
              {mode === 'list'
                ? '点击已保存的账户快速预填邮箱，或切换其他账户登录'
                : '登录你的个人工作台，同步查看 AI 简报与投研观察'}
            </p>
          </div>

          {mode === 'list' ? (
            <>
              <div className="account-list">
                {saved.map(a => (
                  <div
                    key={a.email}
                    className="account-card"
                    onClick={() => handleAccountClick(a)}
                    role="button"
                    tabIndex={0}
                    onKeyDown={e => {
                      if (e.key === 'Enter' || e.key === ' ') {
                        e.preventDefault()
                        handleAccountClick(a)
                      }
                    }}
                  >
                    <div className="account-avatar">{initialOf(a)}</div>
                    <div className="account-info">
                      <div className="account-name">
                        <span>{a.displayName || a.email}</span>
                        {a.role === 'ADMIN' && (
                          <span className="account-badge admin">
                            <IconAdminKey size={11} /> 管理员
                          </span>
                        )}
                      </div>
                      <div className="account-email" title={a.email}>{a.email}</div>
                    </div>
                    <span className="account-enter-arrow" aria-hidden="true">
                      <IconArrowRight size={15} />
                    </span>
                    <button
                      type="button"
                      className="account-delete"
                      title="移除此本地保存记录（不影响账户本身）"
                      aria-label={`移除账户 ${a.email}`}
                      onClick={e => handleDelete(e, a.email)}
                    >
                      <IconClose size={13} />
                    </button>
                  </div>
                ))}
              </div>

              {error && (
                <div className="auth-error" role="alert">
                  <IconAlertTriangle size={15} />
                  <span>{error}</span>
                </div>
              )}

              <button type="button" className="auth-btn-secondary" onClick={goToNewAccount}>
                + 使用其他邮箱账户登录
              </button>
            </>
          ) : (
            <form onSubmit={handleFormSubmit} className="auth-form" autoComplete="on">
              <label>
                <span>邮箱地址</span>
                <div className="auth-input-wrap">
                  <span className="auth-input-icon"><IconSubscription size={16} /></span>
                  <input
                    name="email"
                    type="email"
                    value={email}
                    onChange={e => setEmail(e.target.value)}
                    placeholder="you@example.com"
                    autoComplete="username email"
                    required
                  />
                </div>
              </label>

              <label>
                <span>登录密码</span>
                <div className="auth-input-wrap">
                  <span className="auth-input-icon"><IconLock size={16} /></span>
                  <input
                    name="password"
                    type="password"
                    value={password}
                    onChange={e => setPassword(e.target.value)}
                    placeholder="请输入至少 6 位密码"
                    autoComplete="current-password"
                    minLength={6}
                    required
                  />
                </div>
              </label>

              <label className="remember-check standalone">
                <input
                  type="checkbox"
                  checked={rememberAccount}
                  onChange={e => setRememberAccount(e.target.checked)}
                />
                <span>
                  记住此账户
                  <small>仅在本地保存邮箱记录，便于下次一键选择</small>
                </span>
              </label>

              {error && (
                <div className="auth-error" role="alert">
                  <IconAlertTriangle size={15} />
                  <span>{error}</span>
                </div>
              )}

              <button type="submit" className="auth-btn" disabled={submitting}>
                <span>{submitting ? '正在验证并登录...' : '进入工作台'}</span>
                {!submitting && <IconArrowRight size={16} />}
              </button>

              {showBackButton && (
                <button type="button" className="auth-btn-secondary" onClick={backToList}>
                  <IconArrowLeft size={14} />
                  <span>返回已保存账户列表</span>
                </button>
              )}
            </form>
          )}

          <div className="auth-demo-entry">
            <div className="auth-demo-divider"><span>免账号快速预览</span></div>
            <button type="button" className="auth-demo-btn" onClick={handleDemoLogin} disabled={submitting}>
              <IconSparkles size={15} />
              <span>{submitting ? '正在载入演示空间...' : '一键体验公开 Demo 工作台'}</span>
            </button>
            <small>真实公开简报 + 合成账户状态 · 只读安全浏览</small>
          </div>

          <div className="auth-footer">
            还没有账号？<Link to="/register">使用邀请码注册</Link>
          </div>
        </div>
      </div>
    </div>
  )
}
