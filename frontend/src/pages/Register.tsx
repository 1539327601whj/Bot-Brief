import { useState } from 'react'
import { Link, useNavigate } from 'react-router-dom'
import { useAuth } from '../context/AuthContext'
import { useTheme } from '../context/ThemeContext'
import BrandLogo from '../components/BrandLogo'
import AuthShowcase from '../components/AuthShowcase'
import {
  IconAdminKey,
  IconAlertTriangle,
  IconArrowRight,
  IconLock,
  IconMoon,
  IconSubscription,
  IconSun,
  IconUser,
} from '../components/Icons'
import './Auth.css'

export default function Register() {
  const { register } = useAuth()
  const { theme, toggleTheme } = useTheme()
  const nav = useNavigate()
  const [email, setEmail] = useState('')
  const [password, setPassword] = useState('')
  const [displayName, setDisplayName] = useState('')
  const [inviteCode, setInviteCode] = useState('')
  const [submitting, setSubmitting] = useState(false)
  const [error, setError] = useState('')

  const handleSubmit = async (e: React.FormEvent) => {
    e.preventDefault()
    setError('')
    setSubmitting(true)
    try {
      await register(email.trim(), password, displayName.trim(), inviteCode.trim())
      nav('/', { replace: true })
    } catch (err: any) {
      setError(err?.response?.data?.message || err?.message || '注册失败')
    } finally {
      setSubmitting(false)
    }
  }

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
            <h1>创建 BriefMind 账户</h1>
            <p className="auth-desc">凭管理员签发的邀请码开通专属简报订阅与工作台权限</p>
          </div>

          <form onSubmit={handleSubmit} className="auth-form">
            <label>
              <span>邮箱地址</span>
              <div className="auth-input-wrap">
                <span className="auth-input-icon"><IconSubscription size={16} /></span>
                <input
                  type="email"
                  value={email}
                  onChange={e => setEmail(e.target.value)}
                  placeholder="you@example.com"
                  autoComplete="email"
                  required
                />
              </div>
            </label>

            <label>
              <span>显示昵称</span>
              <div className="auth-input-wrap">
                <span className="auth-input-icon"><IconUser size={16} /></span>
                <input
                  type="text"
                  value={displayName}
                  onChange={e => setDisplayName(e.target.value)}
                  placeholder="工作台展示名称（最多 20 字）"
                  maxLength={20}
                  required
                />
              </div>
            </label>

            <label>
              <span>登录密码</span>
              <div className="auth-input-wrap">
                <span className="auth-input-icon"><IconLock size={16} /></span>
                <input
                  type="password"
                  value={password}
                  onChange={e => setPassword(e.target.value)}
                  placeholder="至少 6 位字符"
                  autoComplete="new-password"
                  minLength={6}
                  required
                />
              </div>
            </label>

            <label>
              <span>专属邀请码</span>
              <div className="auth-input-wrap">
                <span className="auth-input-icon"><IconAdminKey size={16} /></span>
                <input
                  type="text"
                  value={inviteCode}
                  onChange={e => setInviteCode(e.target.value.toUpperCase())}
                  placeholder="请输入邀请码（自动大写）"
                  required
                />
              </div>
            </label>

            {error && (
              <div className="auth-error" role="alert">
                <IconAlertTriangle size={15} />
                <span>{error}</span>
              </div>
            )}

            <button type="submit" className="auth-btn" disabled={submitting}>
              <span>{submitting ? '正在创建账户...' : '注册并进入工作台'}</span>
              {!submitting && <IconArrowRight size={16} />}
            </button>
          </form>

          <div className="auth-footer">
            已有账号？<Link to="/login">返回直接登录</Link>
          </div>
        </div>
      </div>
    </div>
  )
}
