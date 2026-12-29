import type React from 'react'
import { lazy, Suspense, useCallback, useEffect, useMemo, useRef, useState } from 'react'
import { BrowserRouter, Routes, Route, Link, Navigate, useLocation, useNavigate } from 'react-router-dom'
import { AuthProvider, useAuth } from './context/AuthContext'
import { ThemeProvider, useTheme } from './context/ThemeContext'
import { ProtectedRoute, AdminRoute } from './components/ProtectedRoute'
import ErrorBoundary from './components/ErrorBoundary'
import BrandLogo from './components/BrandLogo'
import CommandPalette from './components/CommandPalette'
import UserMenu from './components/UserMenu'
import ViewScrollRestoration from './components/ViewScrollRestoration'
import { BackgroundTaskHeaderPill, BackgroundTaskToasts } from './components/BackgroundTaskDock'
import { markRouteTasksSeen, syncBackgroundTasksOwner, useBackgroundTasks } from './utils/backgroundTasks'
import {
  IconAdminKey,
  IconAiChat,
  IconArrowLeft,
  IconCalendar,
  IconChannels,
  IconChevronDown,
  IconChevronRight,
  IconClose,
  IconCodeLookup,
  IconContentGrowth,
  IconCreatorVideo,
  IconDashboard,
  IconLock,
  IconMarketFlow,
  IconMarketPulse,
  IconMarketQuotes,
  IconMenu,
  IconMoon,
  IconNewsRadar,
  IconNotifications,
  IconPortfolio,
  IconPricing,
  IconReports,
  IconShopAnalytics,
  IconSidebarToggle,
  IconSparkles,
  IconStockPick,
  IconStrategyLab,
  IconSubscription,
  IconSun,
} from './components/Icons'
import { goBackOr } from './utils/navigation'
import { safeGetItem, safeSetItem } from './utils/safeStorage'
import './Layout.css'

const Dashboard = lazy(() => import('./pages/Dashboard'))
const History = lazy(() => import('./pages/History'))
const ReportDetail = lazy(() => import('./pages/ReportDetail'))
const Subscription = lazy(() => import('./pages/Subscription'))
const Chat = lazy(() => import('./pages/Chat'))
const ContentGrowth = lazy(() => import('./pages/ContentGrowth'))
const Login = lazy(() => import('./pages/Login'))
const Register = lazy(() => import('./pages/Register'))
const PushChannels = lazy(() => import('./pages/PushChannels'))
const Notifications = lazy(() => import('./pages/Notifications'))
const MarketWatch = lazy(() => import('./pages/MarketWatch'))
const MarketFlowPage = lazy(() => import('./pages/marketFlow/MarketFlowPage'))
const MarketQuotesPage = lazy(() => import('./pages/marketQuotes/MarketQuotesPage'))
const StockPick = lazy(() => import('./pages/StockPick'))
const CodeLookupLegacy = lazy(() => import('./pages/CodeLookup'))
const CodeLookupV2Page = lazy(() => import('./pages/codeLookup/CodeLookupPage'))
const StrategyLabPage = lazy(() => import('./pages/strategyLab/StrategyLabPage'))
const PortfolioPage = lazy(() => import('./pages/portfolio/PortfolioPage'))
const NewsRadarPage = lazy(() => import('./pages/newsRadar/NewsRadarPage'))
const Pricing = lazy(() => import('./pages/Pricing'))
const CreatorTools = lazy(() => import('./pages/CreatorTools'))
const ShopAnalytics = lazy(() => import('./pages/ShopAnalytics'))
const Admin = lazy(() => import('./pages/Admin'))

const SIDEBAR_STORAGE_KEY = 'briefmind_sidebar_collapsed'

interface NavEntry {
  path: string
  label: string
  icon: React.ReactNode
  wip?: boolean
}

interface NavGroup {
  key: string
  title: string
  items: NavEntry[]
}

interface RouteMeta {
  group: string
  title: string
  subtitle?: string
}

function resolveRouteMeta(pathname: string): RouteMeta {
  if (pathname === '/') return { group: '总览与助手', title: '首页概览', subtitle: 'AI 简报、行情观察与投递健康总控台' }
  if (pathname.startsWith('/reports')) return { group: '总览与助手', title: '历史简报', subtitle: '按版次、日期与关键词检索归档内容' }
  if (pathname.startsWith('/report/')) return { group: '历史简报', title: '简报详情', subtitle: '同版次连续阅读与结构化正文' }
  if (pathname.startsWith('/chat')) return { group: '总览与助手', title: 'AI 对话', subtitle: '基于科技日报与市场观察的知识问答' }
  if (pathname.startsWith('/market-watch')) return { group: '投研与行情', title: '市场观察', subtitle: '大盘实时脉搏与主流 ETF 消息面研判' }
  if (pathname.startsWith('/market-flow')) return { group: '投研与行情', title: '成交与资金', subtitle: '全市场每日成交量温度计、ETF 份额净申赎、行业拥挤度与两融南向账本' }
  if (pathname.startsWith('/market-quotes')) return { group: '投研与行情', title: '市场行情', subtitle: '全市场 ETF、A 股个股、核心指数与全球跨市场专业 K 线看盘' }
  if (pathname.startsWith('/stock-pick')) return { group: '投研与行情', title: 'ETF 精选', subtitle: '指数估值、基金对比和组合研究' }
  if (pathname.startsWith('/code-lookup')) return { group: '投研与行情', title: '代码查询', subtitle: '规则决策、六维评分与参考区间诊断' }
  if (pathname.startsWith('/strategy-lab')) return { group: '投研与行情', title: '策略回测', subtitle: 'Python 策略沙箱回测、净值回撤对比与买卖点复盘' }
  if (pathname.startsWith('/portfolio')) return { group: '投研与行情', title: '我的持仓', subtitle: '同花顺持仓一键导入、零外呼估值体检与异动推送' }
  if (pathname.startsWith('/news-radar')) return { group: '投研与行情', title: '实时资讯', subtitle: '多源7×24实时爬取、利好利空标的映射与有效要闻筛选' }
  if (pathname.startsWith('/creator-tools')) return { group: '增长与经营', title: '短视频分析', subtitle: '多平台创作者账号与爆款选题导览' }
  if (pathname.startsWith('/content-growth')) return { group: '增长与经营', title: '内容增长', subtitle: '作品表现追踪、选题建议与改稿工作台' }
  if (pathname.startsWith('/shop-analytics')) return { group: '增长与经营', title: '店铺分析', subtitle: '经营指标监控、商品诊断与日报生成' }
  if (pathname.startsWith('/subscription')) return { group: '订阅与触达', title: '订阅管理', subtitle: '定制关注领域、推送时刻与星期排期' }
  if (pathname.startsWith('/channels')) return { group: '订阅与触达', title: '推送渠道', subtitle: '企业微信、飞书、钉钉与邮箱投递配置' }
  if (pathname.startsWith('/notifications')) return { group: '订阅与触达', title: '通知记录', subtitle: '到点生成进度与渠道投递日志审计' }
  if (pathname.startsWith('/pricing')) return { group: '权益与管理', title: '套餐权益', subtitle: '订阅方案与 AI 积分消耗说明' }
  if (pathname.startsWith('/admin')) return { group: '权益与管理', title: '邀请码管理', subtitle: '注册邀请码签发与核销状态管理' }
  return { group: '工作台', title: 'BriefMind' }
}

function PageFallback() {
  return (
    <div className="ui-page-skeleton" role="status" aria-label="页面加载中">
      <div className="ui-page-skeleton-hero">
        <div className="ui-skeleton" style={{ width: '18%', height: 14 }} />
        <div className="ui-skeleton" style={{ width: '38%', height: 28 }} />
        <div className="ui-skeleton" style={{ width: '56%', height: 14 }} />
      </div>
      <div className="ui-page-skeleton-grid">
        <div className="ui-page-skeleton-card">
          <div className="ui-skeleton" style={{ width: '42%', height: 16 }} />
          <div className="ui-skeleton" style={{ width: '88%', height: 22 }} />
          <div className="ui-skeleton" style={{ width: '100%', height: 56 }} />
        </div>
        <div className="ui-page-skeleton-card">
          <div className="ui-skeleton" style={{ width: '36%', height: 16 }} />
          <div className="ui-skeleton" style={{ width: '76%', height: 22 }} />
          <div className="ui-skeleton" style={{ width: '100%', height: 56 }} />
        </div>
        <div className="ui-page-skeleton-card">
          <div className="ui-skeleton" style={{ width: '40%', height: 16 }} />
          <div className="ui-skeleton" style={{ width: '68%', height: 22 }} />
          <div className="ui-skeleton" style={{ width: '100%', height: 56 }} />
        </div>
      </div>
    </div>
  )
}

// 侧边栏导航组件
function Sidebar({
  open,
  collapsed,
  onClose,
}: {
  open: boolean
  collapsed: boolean
  onClose: () => void
}) {
  const location = useLocation()
  const { user } = useAuth()
  const bgTasks = useBackgroundTasks()
  const nav = useNavigate()
  const [menuOpen, setMenuOpen] = useState(false)
  const closeMenu = useCallback(() => setMenuOpen(false), [])
  const closeButtonRef = useRef<HTMLButtonElement>(null)

  // 抽屉打开时锁住页面滚动，并支持 Esc 关闭。
  useEffect(() => {
    if (!open) return
    const previousOverflow = document.body.style.overflow
    document.body.style.overflow = 'hidden'
    const handleKeyDown = (event: KeyboardEvent) => {
      if (event.key === 'Escape') onClose()
    }
    document.addEventListener('keydown', handleKeyDown)
    closeButtonRef.current?.focus()
    return () => {
      document.body.style.overflow = previousOverflow
      document.removeEventListener('keydown', handleKeyDown)
    }
  }, [open, onClose])

  // 关闭后把焦点还给汉堡按钮，别留在已隐藏的抽屉里。
  const wasOpen = useRef(false)
  useEffect(() => {
    if (wasOpen.current && !open) document.getElementById('nav-toggle')?.focus()
    wasOpen.current = open
  }, [open])

  const canSeePublicDigest = user?.accountType === 'DEMO' || user?.role === 'ADMIN'
  const canSeeAdmin = user?.role === 'ADMIN' || user?.accountType === 'DEMO'

  const navGroups = useMemo<NavGroup[]>(() => {
    const groups: NavGroup[] = [
      {
        key: 'core',
        title: '总览与助手',
        items: [
          { path: '/', icon: <IconDashboard size={18} />, label: '首页概览' },
          { path: '/reports', icon: <IconReports size={18} />, label: '历史简报' },
          { path: '/chat', icon: <IconAiChat size={18} />, label: 'AI 对话' },
        ],
      },
    ]

    if (canSeePublicDigest) {
      groups.push({
        key: 'invest',
        title: '投研与行情',
        items: [
          { path: '/market-watch', icon: <IconMarketPulse size={18} />, label: '市场观察' },
          { path: '/market-flow', icon: <IconMarketFlow size={18} />, label: '成交与资金' },
          { path: '/market-quotes', icon: <IconMarketQuotes size={18} />, label: '市场行情' },
          { path: '/stock-pick', icon: <IconStockPick size={18} />, label: 'ETF 精选' },
          { path: '/code-lookup', icon: <IconCodeLookup size={18} />, label: '代码查询' },
          { path: '/portfolio', icon: <IconPortfolio size={18} />, label: '我的持仓' },
          { path: '/news-radar', icon: <IconNewsRadar size={18} />, label: '实时资讯' },
          { path: '/strategy-lab', icon: <IconStrategyLab size={18} />, label: '策略回测' },
        ],
      })
    } else if (user) {
      groups.push({
        key: 'invest',
        title: '投研与行情',
        items: [
          { path: '/market-quotes', icon: <IconMarketQuotes size={18} />, label: '市场行情' },
          { path: '/portfolio', icon: <IconPortfolio size={18} />, label: '我的持仓' },
          { path: '/news-radar', icon: <IconNewsRadar size={18} />, label: '实时资讯' },
        ],
      })
    }

    groups.push(
      {
        key: 'growth',
        title: '增长与经营',
        items: [
          { path: '/creator-tools', icon: <IconCreatorVideo size={18} />, label: '短视频分析' },
          { path: '/content-growth', icon: <IconContentGrowth size={18} />, label: '内容增长' },
          { path: '/shop-analytics', icon: <IconShopAnalytics size={18} />, label: '店铺分析' },
        ],
      },
      {
        key: 'delivery',
        title: '订阅与触达',
        items: [
          { path: '/subscription', icon: <IconSubscription size={18} />, label: '订阅管理' },
          { path: '/channels', icon: <IconChannels size={18} />, label: '推送渠道' },
          { path: '/notifications', icon: <IconNotifications size={18} />, label: '通知记录' },
        ],
      },
      {
        key: 'account',
        title: '权益与管理',
        items: [
          { path: '/pricing', icon: <IconPricing size={18} />, label: '套餐权益' },
          ...(canSeeAdmin ? [{ path: '/admin', icon: <IconAdminKey size={18} />, label: '邀请码管理' }] : []),
        ],
      },
    )

    return groups
  }, [canSeePublicDigest, canSeeAdmin])

  const isActive = (path: string) => {
    if (path === '/') return location.pathname === '/'
    if (path === '/reports' && location.pathname.startsWith('/report/')) return true
    return location.pathname.startsWith(path)
  }

  const handleUserClick = () => {
    if (user) {
      setMenuOpen(v => !v)
    } else {
      nav('/login')
    }
  }

  const initial = (user?.displayName || user?.email || '?').charAt(0).toUpperCase()
  const roleLabel = user
    ? (user.accountType === 'DEMO' ? '公开 Demo' : user.role === 'ADMIN' ? '管理员' : '标准账户')
    : '点击登录'

  return (
    <>
      <div
        className={`sidebar-scrim ${open ? 'is-open' : ''}`}
        onClick={onClose}
        aria-hidden="true"
      />
      <aside id="app-sidebar" className={`sidebar ${open ? 'is-open' : ''}`}>
        <div className="sidebar-logo">
          <Link to="/" className="sidebar-brand-link" onClick={onClose} title="BriefMind 工作台首页">
            <BrandLogo className="logo-icon" />
            <div className="logo-wordmark">
              <span className="logo-text">BriefMind</span>
              <span className="logo-sub">AI 投研与简报中枢</span>
            </div>
          </Link>
          <button
            ref={closeButtonRef}
            type="button"
            className="sidebar-close"
            onClick={onClose}
            aria-label="关闭导航菜单"
          >
            <IconClose size={18} />
          </button>
        </div>

        <nav className="sidebar-nav" aria-label="主导航">
          {navGroups.map(group => (
            <div key={group.key} className="nav-group">
              <div className="nav-group-header" aria-hidden={collapsed}>
                <span className="nav-group-title">{group.title}</span>
              </div>
              <div className="nav-group-items">
                {group.items.map(item => {
                  const active = isActive(item.path)
                  const routeTasks = bgTasks.filter(t => t.route === item.path)
                  const hasRunning = routeTasks.some(t => t.status === 'running')
                  const hasUnseenErr = !hasRunning && routeTasks.some(t => t.status === 'error' && !t.seen)
                  const hasUnseenDone = !hasRunning && !hasUnseenErr && routeTasks.some(t => t.status === 'success' && !t.seen)
                  return (
                    <Link
                      key={item.path}
                      to={item.path}
                      className={`nav-item ${active ? 'active' : ''}`}
                      onClick={onClose}
                      title={
                        hasRunning
                          ? `${item.label}（后台任务运行中）`
                          : hasUnseenDone
                            ? `${item.label}（后台任务已完成，点击查看）`
                            : collapsed
                              ? `${item.label}（${group.title}）`
                              : undefined
                      }
                    >
                      <span className="nav-icon">{item.icon}</span>
                      <span className="nav-label">{item.label}</span>
                      {hasRunning && (
                        <span className="nav-task-pill is-running">
                          <span className="bgt-dot is-running" aria-hidden="true" />
                          <span className="nav-task-pill-text">运行中</span>
                        </span>
                      )}
                      {hasUnseenDone && (
                        <span className="nav-task-pill is-done">
                          <span className="bgt-dot is-success" aria-hidden="true" />
                          <span className="nav-task-pill-text">已完成</span>
                        </span>
                      )}
                      {hasUnseenErr && (
                        <span className="nav-task-pill is-error">
                          <span className="bgt-dot is-error" aria-hidden="true" />
                          <span className="nav-task-pill-text">异常</span>
                        </span>
                      )}
                      {item.wip && <span className="nav-badge-wip">即将</span>}
                    </Link>
                  )
                })}
              </div>
            </div>
          ))}
        </nav>

        <UserMenu open={menuOpen} onClose={closeMenu} />

        <div
          className={`sidebar-user ${menuOpen ? 'active' : ''}`}
          onClick={handleUserClick}
          role="button"
          tabIndex={0}
          onKeyDown={e => {
            if (e.key === 'Enter' || e.key === ' ') {
              e.preventDefault()
              handleUserClick()
            }
          }}
          title={user ? `${user.displayName || user.email} · 点击打开账户菜单` : '点击去登录'}
        >
          <div className="user-avatar user-avatar-initial">
            {user ? initial : <IconLock size={16} />}
          </div>
          <div className="user-info">
            <span className="user-name">{user?.displayName || '未登录'}</span>
            <span className="user-role">{roleLabel}</span>
          </div>
          {user && (
            <span className="user-menu-caret">
              {menuOpen ? <IconChevronDown size={15} /> : <IconChevronRight size={15} />}
            </span>
          )}
        </div>
      </aside>
    </>
  )
}

// 顶部栏组件
function Header({
  navOpen,
  collapsed,
  onToggleNav,
  onToggleCollapse,
  onOpenCmd,
}: {
  navOpen: boolean
  collapsed: boolean
  onToggleNav: () => void
  onToggleCollapse: () => void
  onOpenCmd: () => void
}) {
  const location = useLocation()
  const navigate = useNavigate()
  const { user } = useAuth()
  const { theme, toggleTheme } = useTheme()
  const showBack = location.pathname !== '/'
  const canSeePublicDigest = user?.accountType === 'DEMO' || user?.role === 'ADMIN'
  const meta = resolveRouteMeta(location.pathname)

  const goBack = () => {
    goBackOr(navigate, '/')
  }

  const formattedDate = useMemo(
    () => new Date().toLocaleDateString('zh-CN', { month: 'long', day: 'numeric', weekday: 'short' }),
    [],
  )

  return (
    <header className="header-bar">
      <div className="header-left">
        <button
          type="button"
          className="sidebar-collapse-btn"
          onClick={onToggleCollapse}
          title={collapsed ? '展开侧边导航' : '收起侧边导航'}
          aria-label={collapsed ? '展开侧边导航' : '收起侧边导航'}
        >
          <IconSidebarToggle size={17} collapsed={collapsed} />
        </button>

        <button
          type="button"
          id="nav-toggle"
          className="nav-toggle"
          onClick={onToggleNav}
          aria-label={navOpen ? '关闭导航菜单' : '打开导航菜单'}
          aria-expanded={navOpen}
          aria-controls="app-sidebar"
        >
          {navOpen ? <IconClose size={19} /> : <IconMenu size={19} />}
        </button>

        {showBack && (
          <button type="button" className="header-back" onClick={goBack} aria-label="返回上一页">
            <IconArrowLeft size={14} />
            <span>返回</span>
          </button>
        )}

        <div className="header-heading">
          <div className="header-title-row">
            <span className="header-crumb">{meta.group}</span>
            <span className="header-crumb-sep" aria-hidden="true">/</span>
            <h1 className="header-title">{meta.title}</h1>
          </div>
          {meta.subtitle && <span className="header-subtitle-pill">{meta.subtitle}</span>}
        </div>
      </div>

      <div className="header-right">
        <BackgroundTaskHeaderPill />
        <div className="header-quick-actions">
          <button
            type="button"
            className="header-quick-pill"
            onClick={onOpenCmd}
            title="打开全站快捷投研指令框（Ctrl+K / ⌘K）"
          >
            <span>⌘K 快捷检索</span>
          </button>
          {canSeePublicDigest && !location.pathname.startsWith('/code-lookup') && (
            <Link to="/code-lookup" className="header-quick-pill">
              <IconCodeLookup size={14} />
              <span>代码查询</span>
            </Link>
          )}
          {!location.pathname.startsWith('/chat') && (
            <Link to="/chat" className="header-quick-pill accent">
              <IconSparkles size={14} />
              <span>AI 对话</span>
            </Link>
          )}
        </div>

        <span className="header-time">
          <IconCalendar size={14} />
          <span>{formattedDate}</span>
        </span>

        <button
          type="button"
          className="theme-toggle"
          onClick={toggleTheme}
          title={theme === 'dark' ? '切换为浅色主题' : '切换为深色主题'}
          aria-label={theme === 'dark' ? '切换到浅色模式' : '切换到深色模式'}
        >
          {theme === 'dark' ? <IconSun size={16} /> : <IconMoon size={16} />}
        </button>
      </div>
    </header>
  )
}

// 主布局（带侧边栏、顶栏），并要求登录
function MainLayout({ children }: { children: React.ReactNode }) {
  const location = useLocation()
  const { user, sessionScopeKey } = useAuth()
  const [navOpen, setNavOpen] = useState(false)
  const [cmdOpen, setCmdOpen] = useState(false)
  const [collapsed, setCollapsed] = useState(() => safeGetItem(SIDEBAR_STORAGE_KEY) === '1')
  const closeNav = useCallback(() => setNavOpen(false), [])

  // 绑定后台任务中心归属会话（含账号与代际），跨标签页切号、登出或同账号重登自动清空隔离
  useEffect(() => {
    syncBackgroundTasksOwner(sessionScopeKey ?? (user ? `${user.accountType}:${user.id}` : null))
  }, [sessionScopeKey, user?.id, user?.accountType])

  // 切回任务所在页面时消除顶栏与侧栏的未读角标，但保留任务结果供页面展示
  useEffect(() => {
    markRouteTasksSeen(location.pathname)
  }, [location.pathname])

  const toggleCollapse = useCallback(() => {
    setCollapsed(prev => {
      const next = !prev
      safeSetItem(SIDEBAR_STORAGE_KEY, next ? '1' : '0')
      return next
    })
  }, [])

  // 全局 Ctrl+K / Cmd+K 呼出快捷投研指令框
  useEffect(() => {
    const onKeyDown = (e: KeyboardEvent) => {
      if ((e.ctrlKey || e.metaKey) && e.key.toLowerCase() === 'k') {
        e.preventDefault()
        setCmdOpen(v => !v)
      }
    }
    window.addEventListener('keydown', onKeyDown)
    return () => window.removeEventListener('keydown', onKeyDown)
  }, [])

  // 换页后自动收起移动端抽屉，避免遮住新页面。
  useEffect(() => {
    setNavOpen(false)
  }, [location.pathname])

  // 拉宽到桌面时关掉移动端抽屉，防止状态残留。
  useEffect(() => {
    const query = window.matchMedia('(min-width: 1025px)')
    const handleChange = () => {
      if (query.matches) setNavOpen(false)
    }
    query.addEventListener?.('change', handleChange)
    return () => query.removeEventListener?.('change', handleChange)
  }, [])

  return (
    <ProtectedRoute>
      <ViewScrollRestoration />
      <div className={`app-layout${navOpen ? ' nav-open' : ''}${collapsed ? ' is-collapsed' : ''}`}>
        <Sidebar open={navOpen} collapsed={collapsed} onClose={closeNav} />
        <div className="main-wrapper">
          <Header
            navOpen={navOpen}
            collapsed={collapsed}
            onToggleNav={() => setNavOpen(v => !v)}
            onToggleCollapse={toggleCollapse}
            onOpenCmd={() => setCmdOpen(true)}
          />
          <main className="main-content" key={sessionScopeKey ?? 'anonymous'}>{children}</main>
        </div>
      </div>
      <CommandPalette open={cmdOpen} onClose={() => setCmdOpen(false)} />
      <BackgroundTaskToasts />
    </ProtectedRoute>
  )
}

export default function App() {
  return (
    <ThemeProvider>
      <AuthProvider>
        <ErrorBoundary>
          <BrowserRouter>
            <Suspense fallback={<PageFallback />}>
              <Routes>
                {/* 登录/注册页 —— 无侧栏 */}
                <Route path="/login" element={<Login />} />
                <Route path="/register" element={<Register />} />

                {/* 需登录后可访问 */}
                <Route path="/*" element={
                  <MainLayout>
                    <Suspense fallback={<PageFallback />}>
                      <Routes>
                        <Route path="/" element={<Dashboard />} />
                        <Route path="/reports" element={<History />} />
                        <Route path="/market-watch" element={<MarketWatch />} />
                        <Route path="/market-flow" element={<MarketFlowPage />} />
                        <Route path="/market-quotes" element={<MarketQuotesPage />} />
                        <Route path="/stock-pick" element={<StockPick />} />
                        <Route
                          path="/code-lookup"
                          element={import.meta.env.VITE_CODE_LOOKUP_V2 === 'false'
                            ? <CodeLookupLegacy />
                            : <CodeLookupV2Page />}
                        />
                        <Route path="/code-lookup/legacy" element={<CodeLookupLegacy />} />
                        <Route path="/strategy-lab" element={<StrategyLabPage />} />
                        <Route path="/portfolio" element={<PortfolioPage />} />
                        <Route path="/news-radar" element={<NewsRadarPage />} />
                        <Route path="/pricing" element={<Pricing />} />
                        <Route path="/creator-tools" element={<CreatorTools />} />
                        <Route path="/content-growth" element={<ContentGrowth />} />
                        <Route path="/shop-analytics" element={<ShopAnalytics />} />
                        <Route path="/report/:id" element={<ReportDetail />} />
                        <Route path="/subscription" element={<Subscription />} />
                        <Route path="/chat" element={<Chat />} />
                        <Route path="/channels" element={<PushChannels />} />
                        <Route path="/notifications" element={<Notifications />} />
                        <Route path="/admin" element={<AdminRoute><Admin /></AdminRoute>} />
                        <Route path="*" element={<Navigate to="/" replace />} />
                      </Routes>
                    </Suspense>
                  </MainLayout>
                } />
              </Routes>
            </Suspense>
          </BrowserRouter>
        </ErrorBoundary>
      </AuthProvider>
    </ThemeProvider>
  )
}
