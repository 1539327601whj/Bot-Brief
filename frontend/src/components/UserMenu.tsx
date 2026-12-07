import { useEffect, useRef } from 'react'
import { useNavigate } from 'react-router-dom'
import { useAuth } from '../context/AuthContext'
import { IconAdminKey, IconLogout, IconSwitchUser } from './Icons'
import './UserMenu.css'

interface UserMenuProps {
  open: boolean
  onClose: () => void
}

export default function UserMenu({ open, onClose }: UserMenuProps) {
  const { user, logout } = useAuth()
  const nav = useNavigate()
  const menuRef = useRef<HTMLDivElement>(null)

  useEffect(() => {
    if (!open) return
    const handleClickOutside = (e: MouseEvent) => {
      const target = e.target as Element | null
      if (target?.closest?.('.sidebar-user')) return
      if (menuRef.current && !menuRef.current.contains(target as Node)) {
        onClose()
      }
    }
    const t = setTimeout(() => document.addEventListener('mousedown', handleClickOutside), 0)
    return () => {
      clearTimeout(t)
      document.removeEventListener('mousedown', handleClickOutside)
    }
  }, [open, onClose])

  useEffect(() => {
    if (!open) return
    const onKey = (e: KeyboardEvent) => { if (e.key === 'Escape') onClose() }
    document.addEventListener('keydown', onKey)
    return () => document.removeEventListener('keydown', onKey)
  }, [open, onClose])

  if (!open || !user) return null

  const handleSwitch = () => {
    logout()
    onClose()
    nav('/login')
  }

  const handleLogout = () => {
    logout()
    onClose()
    nav('/login')
  }

  const initial = (user.displayName || user.email || '?').charAt(0).toUpperCase()

  return (
    <div className="user-menu" ref={menuRef} role="menu">
      <div className="user-menu-header">
        <div className="user-menu-avatar-lg">{initial}</div>
        <div className="user-menu-info">
          <div className="user-menu-name">{user.displayName}</div>
          <div className="user-menu-email" title={user.email}>{user.email}</div>
          <div className={`user-menu-role-badge ${user.accountType === 'DEMO' ? 'demo' : user.role === 'ADMIN' ? 'admin' : ''}`}>
            {user.accountType === 'DEMO' ? (
              '公开 Demo · 只读'
            ) : user.role === 'ADMIN' ? (
              <span className="user-menu-role-inline"><IconAdminKey size={12} /> 管理员</span>
            ) : (
              '标准账户'
            )}
          </div>
        </div>
      </div>

      <div className="user-menu-divider" />

      <button type="button" className="user-menu-item" onClick={handleSwitch}>
        <span className="user-menu-item-icon"><IconSwitchUser size={16} /></span>
        <div className="user-menu-item-text">
          <span>切换账户</span>
          <small>回到登录页，选择或登录其他账号</small>
        </div>
      </button>

      <button type="button" className="user-menu-item danger" onClick={handleLogout}>
        <span className="user-menu-item-icon"><IconLogout size={16} /></span>
        <div className="user-menu-item-text">
          <span>退出登录</span>
          <small>安全清除当前会话凭证</small>
        </div>
      </button>
    </div>
  )
}
