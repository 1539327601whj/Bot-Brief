import type React from 'react'

export interface IconProps extends React.SVGProps<SVGSVGElement> {
  size?: number | string
}

function SvgBase({ size = 18, children, ...props }: IconProps) {
  return (
    <svg
      width={size}
      height={size}
      viewBox="0 0 24 24"
      fill="none"
      stroke="currentColor"
      strokeWidth={1.75}
      strokeLinecap="round"
      strokeLinejoin="round"
      aria-hidden="true"
      focusable="false"
      {...props}
    >
      {children}
    </svg>
  )
}

/** 首页概览 - Bento 仪表盘网格 */
export function IconDashboard(props: IconProps) {
  return (
    <SvgBase {...props}>
      <rect x="3" y="3" width="7.5" height="9" rx="2" />
      <rect x="13.5" y="3" width="7.5" height="5.5" rx="2" />
      <rect x="13.5" y="11.5" width="7.5" height="9.5" rx="2" />
      <rect x="3" y="15" width="7.5" height="6" rx="2" />
    </SvgBase>
  )
}

/** 历史简报 - 简报文档集 */
export function IconReports(props: IconProps) {
  return (
    <SvgBase {...props}>
      <path d="M14.5 2H6a2 2 0 0 0-2 2v16a2 2 0 0 0 2 2h12a2 2 0 0 0 2-2V7.5L14.5 2z" />
      <polyline points="14 2 14 8 20 8" />
      <line x1="8" y1="13" x2="16" y2="13" />
      <line x1="8" y1="17" x2="13" y2="17" />
      <line x1="8" y1="9" x2="10" y2="9" />
    </SvgBase>
  )
}

/** 市场观察 - 大盘实时脉冲线 */
export function IconMarketPulse(props: IconProps) {
  return (
    <SvgBase {...props}>
      <path d="M22 12h-4l-3 7-4-14-3 7H2" />
    </SvgBase>
  )
}

/** 低估精选 - 投研筛选与靶心 */
export function IconStockPick(props: IconProps) {
  return (
    <SvgBase {...props}>
      <circle cx="12" cy="12" r="9" />
      <circle cx="12" cy="12" r="5" />
      <circle cx="12" cy="12" r="1.5" fill="currentColor" />
      <path d="M12 2v2M12 20v2M2 12h2M20 12h2" />
    </SvgBase>
  )
}

/** 代码查询 - 深度K线检索 */
export function IconCodeLookup(props: IconProps) {
  return (
    <SvgBase {...props}>
      <circle cx="11" cy="11" r="7.5" />
      <path d="m20 20-3.6-3.6" />
      <path d="M8.5 13v-2.5M11 13.5V8.5M13.5 12v-2" />
    </SvgBase>
  )
}

/** 套餐权益 - 钻石层叠 */
export function IconPricing(props: IconProps) {
  return (
    <SvgBase {...props}>
      <path d="M6 3h12l4 6-10 12L2 9Z" />
      <path d="M11 3 8 9l4 12 4-12-3-6" />
      <path d="M2 9h20" />
    </SvgBase>
  )
}

/** 短视频分析 - 视频帧与播放 */
export function IconCreatorVideo(props: IconProps) {
  return (
    <SvgBase {...props}>
      <rect x="2.5" y="4" width="19" height="16" rx="3" />
      <polygon points="10 9 15.5 12 10 15 10 9" />
    </SvgBase>
  )
}

/** 内容增长 - 上升趋势曲线 */
export function IconContentGrowth(props: IconProps) {
  return (
    <SvgBase {...props}>
      <polyline points="22 7 13.5 15.5 8.5 10.5 2 17" />
      <polyline points="16 7 22 7 22 13" />
    </SvgBase>
  )
}

/** 店铺分析 - 商业经营门店 */
export function IconShopAnalytics(props: IconProps) {
  return (
    <SvgBase {...props}>
      <path d="M6 2 3 6v14a2 2 0 0 0 2 2h14a2 2 0 0 0 2-2V6l-3-4Z" />
      <path d="M3 6h18" />
      <path d="M16 10a4 4 0 0 1-8 0" />
    </SvgBase>
  )
}

/** 订阅管理 - 定时订阅信箱 */
export function IconSubscription(props: IconProps) {
  return (
    <SvgBase {...props}>
      <rect x="3" y="4" width="18" height="16" rx="2.5" />
      <path d="m3 7 9 6 9-6" />
    </SvgBase>
  )
}

/** AI 对话 - 智能星芒会话 */
export function IconAiChat(props: IconProps) {
  return (
    <SvgBase {...props}>
      <path d="M21 11.5a8.38 8.38 0 0 1-.9 3.8 8.5 8.5 0 0 1-7.6 4.7 8.38 8.38 0 0 1-3.8-.9L3 21l1.9-5.7a8.38 8.38 0 0 1-.9-3.8 8.5 8.5 0 0 1 4.7-7.6 8.38 8.38 0 0 1 3.8-.9h.5a8.48 8.48 0 0 1 8 8v.5z" />
      <path d="M12 8.5v.01M9 11.5h6M10.5 14.5h3" />
    </SvgBase>
  )
}

/** 推送渠道 - 信号节点投递 */
export function IconChannels(props: IconProps) {
  return (
    <SvgBase {...props}>
      <circle cx="12" cy="12" r="2" />
      <path d="M16.24 7.76a6 6 0 0 1 0 8.49m-8.48-.01a6 6 0 0 1 0-8.49m11.31-2.82a10 10 0 0 1 0 14.14m-14.14 0a10 10 0 0 1 0-14.14" />
    </SvgBase>
  )
}

/** 通知记录 - 消息铃铛 */
export function IconNotifications(props: IconProps) {
  return (
    <SvgBase {...props}>
      <path d="M6 8a6 6 0 0 1 12 0c0 7 3 9 3 9H3s3-2 3-9" />
      <path d="M10.3 21a1.94 1.94 0 0 0 3.4 0" />
    </SvgBase>
  )
}

/** 邀请码管理 - 权限盾牌密钥 */
export function IconAdminKey(props: IconProps) {
  return (
    <SvgBase {...props}>
      <path d="M12 22s8-4 8-10V5l-8-3-8 3v7c0 6 8 10 8 10z" />
      <path d="m9 12 2 2 4-4" />
    </SvgBase>
  )
}

/** 侧边栏折叠/展开图标 */
export function IconSidebarToggle({ collapsed, ...props }: IconProps & { collapsed?: boolean }) {
  return (
    <SvgBase {...props}>
      <rect x="3" y="3" width="18" height="18" rx="2.5" />
      <line x1="9" y1="3" x2="9" y2="21" />
      {collapsed ? (
        <polyline points="13 9 16 12 13 15" />
      ) : (
        <polyline points="15 9 12 12 15 15" />
      )}
    </SvgBase>
  )
}

/** 菜单汉堡图标 */
export function IconMenu(props: IconProps) {
  return (
    <SvgBase {...props}>
      <line x1="4" y1="7" x2="20" y2="7" />
      <line x1="4" y1="12" x2="20" y2="12" />
      <line x1="4" y1="17" x2="20" y2="17" />
    </SvgBase>
  )
}

/** 关闭图标 */
export function IconClose(props: IconProps) {
  return (
    <SvgBase {...props}>
      <line x1="18" y1="6" x2="6" y2="18" />
      <line x1="6" y1="6" x2="18" y2="18" />
    </SvgBase>
  )
}

/** 太阳（浅色模式） */
export function IconSun(props: IconProps) {
  return (
    <SvgBase {...props}>
      <circle cx="12" cy="12" r="4" />
      <path d="M12 2v2M12 20v2m-7.07-17.07 1.41 1.41m11.32 11.32 1.41 1.41M2 12h2m16 0h2M6.34 17.66l-1.41 1.41M19.07 4.93l-1.41 1.41" />
    </SvgBase>
  )
}

/** 新月（深色模式） */
export function IconMoon(props: IconProps) {
  return (
    <SvgBase {...props}>
      <path d="M12 3a6 6 0 0 0 9 9 9 9 0 1 1-9-9Z" />
    </SvgBase>
  )
}

/** 日历 */
export function IconCalendar(props: IconProps) {
  return (
    <SvgBase {...props}>
      <rect x="3" y="4" width="18" height="18" rx="2.5" />
      <line x1="16" y1="2" x2="16" y2="6" />
      <line x1="8" y1="2" x2="8" y2="6" />
      <line x1="3" y1="10" x2="21" y2="10" />
    </SvgBase>
  )
}

/** 时钟 */
export function IconClock(props: IconProps) {
  return (
    <SvgBase {...props}>
      <circle cx="12" cy="12" r="9" />
      <polyline points="12 7 12 12 15.5 14" />
    </SvgBase>
  )
}

/** 星芒（AI / 个性化简报） */
export function IconSparkles(props: IconProps) {
  return (
    <SvgBase {...props}>
      <path d="m12 3-1.9 5.8a2 2 0 0 1-1.3 1.3L3 12l5.8 1.9a2 2 0 0 1 1.3 1.3L12 21l1.9-5.8a2 2 0 0 1 1.3-1.3L21 12l-5.8-1.9a2 2 0 0 1-1.3-1.3L12 3Z" />
      <path d="M5 3v4M3 5h4M19 17v4M17 19h4" />
    </SvgBase>
  )
}

/** 早报（日出） */
export function IconSunrise(props: IconProps) {
  return (
    <SvgBase {...props}>
      <path d="M12 2v6" />
      <path d="m4.93 10.93 1.41 1.41" />
      <path d="M2 18h2" />
      <path d="M20 18h2" />
      <path d="m19.07 10.93-1.41 1.41" />
      <path d="M22 22H2" />
      <path d="m8 6 4-4 4 4" />
      <path d="M16 18a4 4 0 0 0-8 0" />
    </SvgBase>
  )
}

/** 晚报（星月） */
export function IconEveningMoon(props: IconProps) {
  return (
    <SvgBase {...props}>
      <path d="M12 3a6 6 0 0 0 9 9 9 9 0 1 1-9-9Z" />
      <path d="M19 3v4M21 5h-4" />
    </SvgBase>
  )
}

/** 柱状行情图（ETF 日报） */
export function IconBarChart(props: IconProps) {
  return (
    <SvgBase {...props}>
      <line x1="18" y1="20" x2="18" y2="10" />
      <line x1="12" y1="20" x2="12" y2="4" />
      <line x1="6" y1="20" x2="6" y2="14" />
    </SvgBase>
  )
}

/** 焦点靶标（今日重点） */
export function IconFocus(props: IconProps) {
  return (
    <SvgBase {...props}>
      <circle cx="12" cy="12" r="9" />
      <circle cx="12" cy="12" r="4" />
      <line x1="21" y1="12" x2="18" y2="12" />
      <line x1="6" y1="12" x2="3" y2="12" />
      <line x1="12" y1="6" x2="12" y2="3" />
      <line x1="12" y1="21" x2="12" y2="18" />
    </SvgBase>
  )
}

/** 警告/异常提醒 */
export function IconAlertTriangle(props: IconProps) {
  return (
    <SvgBase {...props}>
      <path d="m21.73 18-8-14a2 2 0 0 0-3.48 0l-8 14A2 2 0 0 0 4 21h16a2 2 0 0 0 1.73-3Z" />
      <line x1="12" y1="9" x2="12" y2="13" />
      <line x1="12" y1="17" x2="12.01" y2="17" />
    </SvgBase>
  )
}

/** 正常/完成勾选 */
export function IconCheckCircle(props: IconProps) {
  return (
    <SvgBase {...props}>
      <circle cx="12" cy="12" r="9" />
      <path d="m8.5 12.5 2.3 2.3 4.7-4.8" />
    </SvgBase>
  )
}

/** 热点火焰 */
export function IconFlame(props: IconProps) {
  return (
    <SvgBase {...props}>
      <path d="M8.5 14.5A2.5 2.5 0 0 0 11 12c0-1.38-.5-2-1-3-1.072-2.143-.224-4.054 2-6 .5 2.5 2 4.9 4 6.5 2 1.6 3 3.5 3 5.5a7 7 0 1 1-14 0c0-1.153.433-2.294 1-3a2.5 2.5 0 0 0 2.5 2.5z" />
    </SvgBase>
  )
}

/** 箭头：左 / 右 / 右上 */
export function IconArrowLeft(props: IconProps) {
  return (
    <SvgBase {...props}>
      <line x1="19" y1="12" x2="5" y2="12" />
      <polyline points="12 19 5 12 12 5" />
    </SvgBase>
  )
}

export function IconArrowRight(props: IconProps) {
  return (
    <SvgBase {...props}>
      <line x1="5" y1="12" x2="19" y2="12" />
      <polyline points="12 5 19 12 12 19" />
    </SvgBase>
  )
}

export function IconChevronRight(props: IconProps) {
  return (
    <SvgBase {...props}>
      <polyline points="9 18 15 12 9 6" />
    </SvgBase>
  )
}

export function IconChevronDown(props: IconProps) {
  return (
    <SvgBase {...props}>
      <polyline points="6 9 12 15 18 9" />
    </SvgBase>
  )
}

/** 发送按钮 */
export function IconSend(props: IconProps) {
  return (
    <SvgBase {...props}>
      <line x1="22" y1="2" x2="11" y2="13" />
      <polygon points="22 2 15 22 11 13 2 9 22 2" />
    </SvgBase>
  )
}

/** 复制与已复制 */
export function IconCopy(props: IconProps) {
  return (
    <SvgBase {...props}>
      <rect x="9" y="9" width="13" height="13" rx="2" />
      <path d="M5 15H4a2 2 0 0 1-2-2V4a2 2 0 0 1 2-2h9a2 2 0 0 1 2 2v1" />
    </SvgBase>
  )
}

export function IconCheck(props: IconProps) {
  return (
    <SvgBase {...props}>
      <polyline points="20 6 9 17 4 12" />
    </SvgBase>
  )
}

/** 清空/删除 */
export function IconTrash(props: IconProps) {
  return (
    <SvgBase {...props}>
      <path d="M3 6h18" />
      <path d="M19 6v14c0 1-1 2-2 2H7c-1 0-2-1-2-2V6" />
      <path d="M8 6V4c0-1 1-2 2-2h4c1 0 2 1 2 2v2" />
    </SvgBase>
  )
}

/** 用户 / 锁 / 切换 / 退出 */
export function IconUser(props: IconProps) {
  return (
    <SvgBase {...props}>
      <path d="M19 21v-2a4 4 0 0 0-4-4H9a4 4 0 0 0-4 4v2" />
      <circle cx="12" cy="7" r="4" />
    </SvgBase>
  )
}

export function IconLock(props: IconProps) {
  return (
    <SvgBase {...props}>
      <rect x="3" y="11" width="18" height="11" rx="2" />
      <path d="M7 11V7a5 5 0 0 1 10 0v4" />
    </SvgBase>
  )
}

export function IconSwitchUser(props: IconProps) {
  return (
    <SvgBase {...props}>
      <path d="M17 2.1l4 4-4 4" />
      <path d="M3 12.2v-2a4 4 0 0 1 4-4h14" />
      <path d="M7 21.9l-4-4 4-4" />
      <path d="M21 11.8v2a4 4 0 0 1-4 4H3" />
    </SvgBase>
  )
}

export function IconLogout(props: IconProps) {
  return (
    <SvgBase {...props}>
      <path d="M9 21H5a2 2 0 0 1-2-2V5a2 2 0 0 1 2-2h4" />
      <polyline points="16 17 21 12 16 7" />
      <line x1="21" y1="12" x2="9" y2="12" />
    </SvgBase>
  )
}

/** 策略回测 - 代码尖括号与净值曲线实验室 */
export function IconStrategyLab(props: IconProps) {
  return (
    <SvgBase {...props}>
      <rect x="3" y="3" width="18" height="18" rx="3" />
      <polyline points="7 15.5 10.5 12 13.5 14 17.5 8.5" />
      <polyline points="14.5 8.5 17.5 8.5 17.5 11.5" />
      <path d="M7 8h3" />
    </SvgBase>
  )
}

/** 我的持仓 - 实盘资产组合与盾牌监控 */
export function IconPortfolio(props: IconProps) {
  return (
    <SvgBase {...props}>
      <rect x="3" y="7" width="18" height="13" rx="2.5" />
      <path d="M8 7V5a2 2 0 0 1 2-2h4a2 2 0 0 1 2 2v2" />
      <path d="M3 12h18" />
      <path d="M10 12v2.5h4V12" />
    </SvgBase>
  )
}

/** 实时资讯 - 多源快讯与信号雷达 */
export function IconNewsRadar(props: IconProps) {
  return (
    <SvgBase {...props}>
      <path d="M4 19a2 2 0 0 0 2 2h12a2 2 0 0 0 2-2V7a2 2 0 0 0-2-2h-3" />
      <path d="M4 19V5a2 2 0 0 1 2-2h5" />
      <path d="M8 10h8" />
      <path d="M8 14h5" />
      <path d="M8 18h4" />
      <circle cx="17.5" cy="5.5" r="1.5" fill="currentColor" stroke="none" />
      <path d="M15 2.5a5 5 0 0 1 5.5 5.5" />
    </SvgBase>
  )
}

/** 成交与资金 - 成交柱与真实资金流向 */
export function IconMarketFlow(props: IconProps) {
  return (
    <SvgBase {...props}>
      <path d="M4 19h16" />
      <rect x="5" y="12" width="3" height="7" rx="0.8" />
      <rect x="10.5" y="8" width="3" height="11" rx="0.8" />
      <rect x="16" y="10" width="3" height="9" rx="0.8" />
      <path d="M5 7l4-2.5 5 2 5-3" />
    </SvgBase>
  )
}

/** 市场行情 - 专业蜡烛图 K 线终端 */
export function IconMarketQuotes(props: IconProps) {
  return (
    <SvgBase {...props}>
      <path d="M6 4v3M6 15v5" />
      <rect x="4.2" y="7" width="3.6" height="8" rx="0.8" />
      <path d="M12 3v3M12 13v7" />
      <rect x="10.2" y="6" width="3.6" height="7" rx="0.8" />
      <path d="M18 6v3M18 16v4" />
      <rect x="16.2" y="9" width="3.6" height="7" rx="0.8" />
    </SvgBase>
  )
}

/** 根据简报版次返回统一的精致 SVG 图标 */
export function EditionSvgIcon({ edition, size = 18 }: { edition?: string; size?: number }) {
  if (edition === 'morning') return <IconSunrise size={size} />
  if (edition === 'evening') return <IconEveningMoon size={size} />
  if (edition === 'personal') return <IconSparkles size={size} />
  if (edition === 'market_watch_pulse') return <IconChannels size={size} />
  if (edition === 'market_watch_morning' || edition === 'etf_morning') return <IconContentGrowth size={size} />
  if (edition === 'market_watch_evening' || edition === 'etf_evening') return <IconBarChart size={size} />
  return <IconReports size={size} />
}
