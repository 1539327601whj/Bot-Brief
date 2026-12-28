import { useCallback, useEffect, useMemo, useState, type FormEvent } from 'react'
import { Link } from 'react-router-dom'
import type { EChartsOption } from 'echarts'
import ReactMarkdown from 'react-markdown'
import EChart, { type ChartColors } from '../../components/EChart'
import { useTheme } from '../../context/ThemeContext'
import {
  backfillPortfolioHistory,
  confirmPortfolioImport,
  createPortfolioAlert,
  deletePortfolioHolding,
  fetchPortfolioDiscipline,
  fetchPortfolioOverview,
  fetchUserPushChannels,
  pushPortfolioReportNow,
  reclassifyPortfolioHoldings,
  runPortfolioAiDiagnosis,
  updatePortfolioSettings,
  upsertPortfolioHolding,
  type HoldingDisciplineItem,
  type HoldingView,
  type PortfolioAiDiagnosisResponse,
  type PortfolioOverviewView,
  type UserPushChannelOption,
} from '../../api/portfolio'
import { useAuth } from '../../context/AuthContext'
import { instrumentDetailPath } from '../../utils/navigation'
import { readPortfolio } from '../codeLookup/portfolio'
import PortfolioBriefingSection from './PortfolioBriefingSection'
import PortfolioAnalyticsSection from './PortfolioAnalyticsSection'
import TonghuashunImportModal from './TonghuashunImportModal'
import AddPositionCalcModal from './AddPositionCalcModal'
import MarketKlineTerminal, { type KlineSidebarItem } from '../../components/MarketKlineTerminal'
import TaskStatusBanner from '../../components/TaskStatusBanner'
import {
  runBackgroundTask,
  useBackgroundTask,
  useRouteBackgroundTasks,
} from '../../utils/backgroundTasks'
import './PortfolioPage.css'

const PORTFOLIO_BACKFILL_TASK = 'portfolio:backfill'
const PORTFOLIO_RECLASSIFY_TASK = 'portfolio:reclassify'
const PORTFOLIO_AI_DIAG_TASK = 'portfolio:ai-diagnosis'

function money(v: number | null | undefined) {
  if (v == null || !Number.isFinite(v)) return '--'
  return v.toLocaleString('zh-CN', { minimumFractionDigits: 2, maximumFractionDigits: 2 }) + ' 元'
}

function signedMoney(v: number | null | undefined) {
  if (v == null || !Number.isFinite(v)) return '--'
  const prefix = v > 0 ? '+' : ''
  return prefix + v.toLocaleString('zh-CN', { minimumFractionDigits: 2, maximumFractionDigits: 2 }) + ' 元'
}

function signedPct(v: number | null | undefined) {
  if (v == null || !Number.isFinite(v)) return '--'
  const prefix = v > 0 ? '+' : ''
  return `${prefix}${v.toFixed(2)}%`
}

function priceText(v: number | null | undefined) {
  if (v == null || !Number.isFinite(v)) return '--'
  return v >= 100 ? v.toFixed(2) : v.toFixed(3)
}

function pnlClass(v: number | null | undefined) {
  if (v == null || v === 0) return ''
  return v > 0 ? 'pf-up' : 'pf-down'
}

function syncSourceLabel(src: string | null | undefined) {
  switch (src) {
    case 'THS_CSV':
      return '同花顺文件导入'
    case 'THS_TEXT':
      return '同花顺文本导入'
    case 'SCREENSHOT_OCR':
      return '截图识图导入'
    case 'LOCAL_MIGRATE':
      return '本地仓位迁移'
    case 'MINIQMT':
      return 'miniQMT 自动同步'
    default:
      return '手动维护'
  }
}

/** 判断当前是否处于中国 A 股盘中实时行情窗口（北京时间周一至周五 09:25–11:35 / 12:55–15:05）。 */
function isChinaTradingHoursNow(): boolean {
  const now = new Date()
  // 转为北京时间（UTC+8）
  const bjMs = now.getTime() + (now.getTimezoneOffset() + 480) * 60_000
  const bj = new Date(bjMs)
  const day = bj.getDay()
  if (day === 0 || day === 6) return false
  const mins = bj.getHours() * 60 + bj.getMinutes()
  return (mins >= 9 * 60 + 25 && mins <= 11 * 60 + 35) || (mins >= 12 * 60 + 55 && mins <= 15 * 60 + 5)
}

const ALLOC_PALETTE_TOKENS = [
  { token: '--accent-strong', fallbackKey: 'accentStrong' as const },
  { token: '--teal', fallbackKey: 'teal' as const },
  { token: '--warning', fallbackKey: 'warning' as const },
  { token: '--purple', fallbackKey: 'accentStrong' as const },
  { token: '--danger', fallbackKey: 'danger' as const },
  { token: '--blue-sky', fallbackKey: 'accent' as const },
  { token: '--success', fallbackKey: 'success' as const },
  { token: '--text-subtle', fallbackKey: 'muted' as const },
  { token: '--violet', fallbackKey: 'accentStrong' as const },
  { token: '--blue-info', fallbackKey: 'accent' as const },
  { token: '--accent', fallbackKey: 'accent' as const },
  { token: '--danger-strong', fallbackKey: 'danger' as const },
]

function AllocationDonut({ overview }: { overview: PortfolioOverviewView }) {
  const { theme } = useTheme()
  const activeSlices = useMemo(
    () =>
      [...overview.allocations]
        .filter(a => a.marketValue > 0)
        .sort((a, b) => b.marketValue - a.marketValue),
    [overview.allocations],
  )

  const buildOption = useCallback(
    (colors: ChartColors): EChartsOption => {
      const styles = getComputedStyle(document.documentElement)
      const tok = (name: string, fb: string) => styles.getPropertyValue(name).trim() || fb
      const palette = ALLOC_PALETTE_TOKENS.map(item => tok(item.token, colors[item.fallbackKey]))
      const data = activeSlices.map(a => ({
        name: a.groupLabel,
        value: Number(a.marketValue.toFixed(2)),
      }))

      return {
        backgroundColor: 'transparent',
        color: palette,
        tooltip: {
          trigger: 'item',
          formatter: '{b}<br/>市值：{c} 元（{d}%）',
        },
        legend: { show: false },
        title: {
          text: activeSlices.length > 0 ? `${activeSlices.length} 类` : '暂无',
          subtext: '资产分布',
          left: 'center',
          top: 'middle',
          padding: 0,
          itemGap: 4,
          textStyle: {
            color: colors.text,
            fontSize: 17,
            fontWeight: 700,
          },
          subtextStyle: {
            color: colors.muted,
            fontSize: 11,
          },
        },
        series: [
          {
            name: '资产分布',
            type: 'pie',
            radius: ['35%', '56%'],
            center: ['50%', '50%'],
            minAngle: 8,
            avoidLabelOverlap: true,
            itemStyle: {
              borderRadius: 6,
              borderColor: tok('--bg-panel-solid', colors.surface),
              borderWidth: 2,
            },
            label: {
              show: activeSlices.length > 0,
              position: 'outside',
              alignTo: 'edge',
              edgeDistance: 6,
              distanceToLabelLine: 4,
              formatter: '{name|{b}}\n{pct|{d}%}',
              rich: {
                name: {
                  color: colors.text,
                  fontSize: 11.5,
                  fontWeight: 600,
                  lineHeight: 15,
                },
                pct: {
                  color: colors.muted,
                  fontSize: 11,
                  fontWeight: 500,
                  lineHeight: 14,
                },
              },
            },
            labelLine: {
              show: activeSlices.length > 0,
              length: 10,
              length2: 14,
              smooth: 0.15,
              lineStyle: {
                width: 1.2,
              },
            },
            labelLayout: {
              moveOverlap: 'shiftY',
            },
            emphasis: {
              scale: true,
              scaleSize: 5,
            },
            data: data.length > 0 ? data : [{ name: '暂无资产', value: 1 }],
          },
        ],
      }
    },
    [activeSlices],
  )

  return (
    <div className="pf-alloc-chart-col">
      <EChart buildOption={buildOption} theme={theme} height={300} ariaLabel="实盘资产分布图" className="pf-chart-box" />
    </div>
  )
}

export default function PortfolioPage() {
  const { user } = useAuth()
  const canSeeCodeLookup = user?.role === 'ADMIN' || user?.accountType === 'DEMO'
  const portfolioTasks = useRouteBackgroundTasks('/portfolio')
  const backfillTask = useBackgroundTask<{ overview: PortfolioOverviewView; details: string[]; summary: string }>(PORTFOLIO_BACKFILL_TASK)
  const reclassifyTask = useBackgroundTask<{ overview: PortfolioOverviewView; details: string[]; summary: string }>(PORTFOLIO_RECLASSIFY_TASK)
  const aiDiagTask = useBackgroundTask<PortfolioAiDiagnosisResponse>(PORTFOLIO_AI_DIAG_TASK)

  const [overview, setOverview] = useState<PortfolioOverviewView | null>(null)
  const [workspaceTab, setWorkspaceTab] = useState<'holdings' | 'briefing' | 'analytics'>('holdings')
  const [loading, setLoading] = useState(true)
  const [refreshing, setRefreshing] = useState(false)
  const [autoRefresh, setAutoRefresh] = useState(true)
  const [lastRefreshedAt, setLastRefreshedAt] = useState<string>('')
  const [message, setMessage] = useState('')
  const [error, setError] = useState('')

  const [importOpen, setImportOpen] = useState(false)
  const [settingsOpen, setSettingsOpen] = useState(false)
  const [editHolding, setEditHolding] = useState<HoldingView | null>(null)
  const [addModalOpen, setAddModalOpen] = useState(false)
  const [pushing, setPushing] = useState(false)
  const [pushPreview, setPushPreview] = useState<string | null>(null)
  const [channels, setChannels] = useState<UserPushChannelOption[]>([])
  const [showLogs, setShowLogs] = useState(false)
  const [actionDetails, setActionDetails] = useState<string[]>([])
  const [aiReport, setAiReport] = useState<PortfolioAiDiagnosisResponse | null>(
    () => (aiDiagTask?.status === 'success' ? (aiDiagTask.data ?? null) : null),
  )
  const [showCorrMatrix, setShowCorrMatrix] = useState(false)
  const [klineCode, setKlineCode] = useState<string | null>(null)
  const [extraKlineItems, setExtraKlineItems] = useState<KlineSidebarItem[]>([])

  const holdingKlineItems = useMemo<KlineSidebarItem[]>(() => {
    const base: KlineSidebarItem[] = (overview?.holdings ?? []).map(h => ({
      code: h.rawCode,
      name: h.name,
      subtitle: `${h.rawCode} · 浮盈 ${signedPct(h.pnlPct)}`,
      assetType: h.assetType === 'ETF' ? 'ETF' : 'STOCK',
      price: h.livePrice,
      pctChange: h.pctChange,
      priceScale: h.assetType === 'ETF' ? 3 : 2,
      costPrice: h.avgCost,
      badge: '持',
    }))
    if (extraKlineItems.length === 0) return base
    const exists = new Set(base.map(i => i.code.toUpperCase()))
    return [...extraKlineItems.filter(e => !exists.has(e.code.toUpperCase())), ...base]
  }, [overview?.holdings, extraKlineItems])

  const backfilling = backfillTask?.status === 'running'
  const reclassifying = reclassifyTask?.status === 'running'
  const aiLoading = aiDiagTask?.status === 'running'

  useEffect(() => {
    if (aiDiagTask?.status === 'success' && aiDiagTask.data) {
      setAiReport(aiDiagTask.data)
    }
  }, [aiDiagTask?.status, aiDiagTask?.runId, aiDiagTask?.data])

  useEffect(() => {
    if (backfillTask?.status === 'success' && backfillTask.data) {
      setOverview(backfillTask.data.overview)
      setActionDetails(backfillTask.data.details)
    }
  }, [backfillTask?.status, backfillTask?.runId, backfillTask?.data])

  useEffect(() => {
    if (reclassifyTask?.status === 'success' && reclassifyTask.data) {
      setOverview(reclassifyTask.data.overview)
      setActionDetails(reclassifyTask.data.details)
    }
  }, [reclassifyTask?.status, reclassifyTask?.runId, reclassifyTask?.data])

  // 手动添加/编辑表单状态
  const [formCode, setFormCode] = useState('')
  const [formName, setFormName] = useState('')
  const [formGroup, setFormGroup] = useState('stock_core')
  const [formShares, setFormShares] = useState('')
  const [formAvgCost, setFormAvgCost] = useState('')
  const [formNote, setFormNote] = useState('')
  const [formSkipTradeLog, setFormSkipTradeLog] = useState(false)
  const [savingHolding, setSavingHolding] = useState(false)

  // 监控设置弹窗状态
  const [setBroker, setSetBroker] = useState('')
  const [setCash, setSetCash] = useState('0')
  const [setMaxSingle, setSetMaxSingle] = useState('25')
  const [setMaxGroup, setSetMaxGroup] = useState('40')
  const [setPremiumWarn, setSetPremiumWarn] = useState('1.5')
  const [setStopLoss, setSetStopLoss] = useState('-12')
  const [setTakeProfit, setSetTakeProfit] = useState('25')
  const [setPushEnabled, setSetPushEnabled] = useState(false)
  const [setQuietEnabled, setSetQuietEnabled] = useState(true)
  const [setQuietStart, setSetQuietStart] = useState('22')
  const [setQuietEnd, setSetQuietEnd] = useState('7')
  const [setChannelIds, setSetChannelIds] = useState<number[]>([])
  const [setTargets, setSetTargets] = useState<Record<string, string>>({})
  const [savingSettings, setSavingSettings] = useState(false)
  const [calcHolding, setCalcHolding] = useState<HoldingView | null>(null)
  const [disciplineByCode, setDisciplineByCode] = useState<Record<string, HoldingDisciplineItem>>({})
  const [quickAlertHolding, setQuickAlertHolding] = useState<HoldingView | null>(null)
  const [quickAlertPrice, setQuickAlertPrice] = useState('')
  const [savingQuickAlert, setSavingQuickAlert] = useState(false)
  const [analyticsRefreshBump, setAnalyticsRefreshBump] = useState(0)

  const openQuickAlertModal = useCallback((h: HoldingView) => {
    const costMinus12 = h.avgCost * 0.88
    const liveMinus8 = h.livePrice && h.livePrice > 0 ? h.livePrice * 0.92 : costMinus12
    const suggested = h.livePrice && h.livePrice > 0 && h.livePrice < costMinus12 ? liveMinus8 : costMinus12
    setQuickAlertPrice(suggested > 0 ? suggested.toFixed(3) : '')
    setQuickAlertHolding(h)
  }, [])

  const submitQuickAlert = useCallback(
    async (req: { rawCode: string; name: string; conditionType: string; thresholdValue: number; note: string }) => {
      await createPortfolioAlert(req)
      setAnalyticsRefreshBump((n) => n + 1)
      setMessage(
        req.conditionType === 'RECLAIM_MA20'
          ? `已为 ${req.name} 建立「重新站上 MA20 企稳」条件预警闹钟`
          : `已为 ${req.name} 建立「现价跌破 ¥${req.thresholdValue.toFixed(3)}」条件预警闹钟`,
      )
    },
    [],
  )

  const loadOverview = useCallback(async (isRefresh = false, silent = false) => {
    if (!silent) {
      if (isRefresh) setRefreshing(true)
      else setLoading(true)
      setError('')
    }
    try {
      const data = await fetchPortfolioOverview()
      setOverview(data)
      const d = new Date()
      setLastRefreshedAt(
        `${String(d.getHours()).padStart(2, '0')}:${String(d.getMinutes()).padStart(2, '0')}:${String(d.getSeconds()).padStart(2, '0')}`,
      )
    } catch (err) {
      if (!silent) {
        setError(err instanceof Error ? err.message : '加载个人持仓总览失败')
      }
    } finally {
      if (!silent) {
        setLoading(false)
        setRefreshing(false)
      }
    }
  }, [])

  useEffect(() => {
    loadOverview(false)
    void fetchPortfolioDiscipline()
      .then(dash => {
        const map: Record<string, HoldingDisciplineItem> = {}
        for (const p of dash.plans ?? []) map[p.rawCode] = p
        setDisciplineByCode(map)
      })
      .catch(() => {})
  }, [loadOverview])

  // 交易时段每 60 秒自动静默刷新实时行情与持仓盈亏（休市或切后台自动静默不耗流）
  useEffect(() => {
    if (!autoRefresh) return
    const timer = window.setInterval(() => {
      if (document.visibilityState === 'visible' && isChinaTradingHoursNow()) {
        void loadOverview(true, true)
      }
    }, 60_000)
    return () => window.clearInterval(timer)
  }, [autoRefresh, loadOverview])

  // 检测浏览器 localStorage 旧 ETF 仓位是否可一键迁移上云
  const legacyLocalHoldings = useMemo(() => {
    if (!user?.id || !overview || overview.readOnly || overview.totalCount > 0) return []
    const legacy = readPortfolio(`briefmind_etf_portfolio_v1_${user.id}`)
    return legacy.holdings.filter(h => h.shares > 0 && h.cost > 0)
  }, [user?.id, overview])

  async function handleMigrateLegacy() {
    if (legacyLocalHoldings.length === 0) return
    setError('')
    setMessage('')
    try {
      const res = await confirmPortfolioImport({
        source: 'LOCAL_MIGRATE',
        syncMode: 'REPLACE',
        updateCashBalance: false,
        rows: legacyLocalHoldings.map(h => ({
          rawCode: h.code,
          name: h.name,
          assetGroup: h.group,
          shares: h.shares,
          avgCost: Number((h.cost / h.shares).toFixed(4)),
          totalCost: h.cost,
        })),
      })
      setMessage(`已将本地浏览器旧仓位迁移上云：${res.summary}`)
      await loadOverview(true)
    } catch (err) {
      setError(err instanceof Error ? err.message : '迁移本地仓位失败')
    }
  }

  function openAddModal(existing?: HoldingView) {
    setError('')
    if (existing) {
      setEditHolding(existing)
      setFormCode(existing.rawCode)
      setFormName(existing.name)
      setFormGroup(existing.assetGroup)
      setFormShares(String(existing.shares))
      setFormAvgCost(String(existing.avgCost))
      setFormNote(existing.note ?? '')
      setFormSkipTradeLog(false)
    } else {
      setEditHolding(null)
      setFormCode('')
      setFormName('')
      setFormGroup('stock_core')
      setFormShares('')
      setFormAvgCost('')
      setFormNote('')
      setFormSkipTradeLog(false)
    }
    setAddModalOpen(true)
  }

  async function handleSaveHolding(e: FormEvent) {
    e.preventDefault()
    setError('')
    setMessage('')
    const shares = Number(formShares)
    const avgCost = Number(formAvgCost)
    if (!/^[01345689]\d{5}$/.test(formCode.trim())) {
      setError('请输入有效的 6 位股票或 ETF 代码')
      return
    }
    if (!Number.isInteger(shares) || shares <= 0) {
      setError('持股/份额必须为正整数')
      return
    }
    if (!Number.isFinite(avgCost) || avgCost <= 0) {
      setError('成本价必须为正数')
      return
    }
    setSavingHolding(true)
    try {
      const updated = await upsertPortfolioHolding({
        code: formCode.trim(),
        name: formName.trim() || undefined,
        assetGroup: formGroup,
        shares,
        avgCost,
        note: formNote.trim() || undefined,
        skipTradeLog: formSkipTradeLog,
      })
      setOverview(updated)
      setAddModalOpen(false)
      setMessage(`已保存 ${formCode.trim()} 持仓记录并刷新诊断`)
    } catch (err) {
      setError(err instanceof Error ? err.message : '保存持仓失败')
    } finally {
      setSavingHolding(false)
    }
  }

  async function handleDeleteHolding(h: HoldingView) {
    if (!window.confirm(`确定从云端持仓中移除「${h.name}（${h.rawCode}）」吗？`)) return
    setError('')
    setMessage('')
    try {
      const updated = await deletePortfolioHolding(h.rawCode)
      setOverview(updated)
      setMessage(`已移除 ${h.name}（${h.rawCode}）`)
    } catch (err) {
      setError(err instanceof Error ? err.message : '删除持仓失败')
    }
  }

  async function openSettingsModal() {
    if (!overview) return
    const acc = overview.account
    setSetBroker(acc.brokerName)
    setSetCash(String(acc.cashBalance ?? 0))
    setSetMaxSingle(String(acc.maxSingleWeightPct ?? 25))
    setSetMaxGroup(String(acc.maxGroupWeightPct ?? 40))
    setSetPremiumWarn(String(acc.premiumWarnPct ?? 1.5))
    setSetStopLoss(String(acc.stopLossWarnPct ?? -12))
    setSetTakeProfit(String(acc.takeProfitWarnPct ?? 25))
    setSetPushEnabled(Boolean(acc.pushEnabled))
    setSetQuietEnabled(acc.quietHoursEnabled ?? true)
    setSetQuietStart(String(acc.quietStartHour ?? 22))
    setSetQuietEnd(String(acc.quietEndHour ?? 7))
    setSetChannelIds(acc.pushChannelIds ?? [])
    const targetMap: Record<string, string> = {}
    for (const g of overview.assetGroups) {
      const v = acc.targetAllocations?.[g.key]
      targetMap[g.key] = v != null ? String(v) : ''
    }
    targetMap.cash = acc.targetAllocations?.cash != null ? String(acc.targetAllocations.cash) : ''
    setSetTargets(targetMap)
    setSettingsOpen(true)
    const chList = await fetchUserPushChannels()
    setChannels(chList)
  }

  async function handleSaveSettings(e: FormEvent) {
    e.preventDefault()
    setError('')
    setMessage('')
    setSavingSettings(true)
    try {
      const targetAllocations: Record<string, number> = {}
      for (const [k, raw] of Object.entries(setTargets)) {
        const n = Number(raw)
        if (raw.trim() && Number.isFinite(n) && n > 0) {
          targetAllocations[k] = n
        }
      }
      const parseHour = (raw: string, fallback: number): number => {
        const trimmed = raw.trim()
        if (!trimmed) return fallback
        const parsed = Number(trimmed)
        return Number.isFinite(parsed) ? Math.max(0, Math.min(23, Math.trunc(parsed))) : fallback
      }
      const quietStart = parseHour(setQuietStart, 22)
      const quietEnd = parseHour(setQuietEnd, 7)
      if (setQuietEnabled && quietStart === quietEnd) {
        setError('夜间免打扰开始小时与结束小时不能相同（相同将导致免打扰静默失效）')
        setSavingSettings(false)
        return
      }
      await updatePortfolioSettings({
        brokerName: setBroker.trim() || '中国银河证券（同花顺）',
        cashBalance: Number(setCash) || 0,
        maxSingleWeightPct: Number(setMaxSingle) || 25,
        maxGroupWeightPct: Number(setMaxGroup) || 40,
        premiumWarnPct: Number(setPremiumWarn) || 1.5,
        stopLossWarnPct: Number(setStopLoss) || -12,
        takeProfitWarnPct: Number(setTakeProfit) || 25,
        pushEnabled: setPushEnabled,
        pushChannelIds: setChannelIds,
        quietHoursEnabled: setQuietEnabled,
        quietStartHour: quietStart,
        quietEndHour: quietEnd,
        targetAllocations,
      })
      setSettingsOpen(false)
      setMessage('监控规则、目标配比与自动推送设置已保存')
      await loadOverview(true)
    } catch (err) {
      setError(err instanceof Error ? err.message : '保存设置失败')
    } finally {
      setSavingSettings(false)
    }
  }

  async function handlePushNow() {
    setError('')
    setMessage('')
    setActionDetails([])
    setPushPreview(null)
    setPushing(true)
    try {
      const res = await pushPortfolioReportNow()
      setMessage(
        `持仓体检报告已发送：成功 ${res.sentChannels} 个渠道${res.failedChannels > 0 ? `，失败 ${res.failedChannels} 个` : ''}`,
      )
      setPushPreview(res.markdownPreview)
    } catch (err) {
      setError(err instanceof Error ? err.message : '发送体检报告失败')
    } finally {
      setPushing(false)
    }
  }

  async function handleBackfillHistory() {
    setError('')
    setMessage('')
    setActionDetails([])
    try {
      const packed = await runBackgroundTask<{ overview: PortfolioOverviewView; details: string[]; summary: string }>({
        key: PORTFOLIO_BACKFILL_TASK,
        title: '我的持仓 · 补齐历史行情与估值',
        route: '/portfolio',
        detail: '批量核查并补齐持仓标的前复权日线与估值历史',
        executor: async () => {
          const res = await backfillPortfolioHistory()
          const summary =
            `历史数据核查完成：共 ${res.totalChecked} 只持仓，本次新补齐 ${res.backfilledCount} 只，原本已齐全 ${res.alreadyReadyCount} 只` +
            (res.skippedOrFailedCount > 0 ? `，未补齐 ${res.skippedOrFailedCount} 只` : '')
          return { overview: res.overview, details: res.details, summary }
        },
        summarize: data => data.summary,
      })
      setOverview(packed.overview)
      setActionDetails(packed.details)
      setMessage(packed.summary)
    } catch (err) {
      setError(err instanceof Error ? err.message : '补齐持仓历史数据失败')
    }
  }

  async function handleReclassify() {
    setError('')
    setMessage('')
    setActionDetails([])
    try {
      const packed = await runBackgroundTask<{ overview: PortfolioOverviewView; details: string[]; summary: string }>({
        key: PORTFOLIO_RECLASSIFY_TASK,
        title: '我的持仓 · 智能校准资产分类',
        route: '/portfolio',
        detail: '按最新细分行业与指数规则重新校准持仓分类',
        executor: async () => {
          const res = await reclassifyPortfolioHoldings()
          const summary =
            res.updatedCount > 0
              ? `已按最新细分行业规则校准 ${res.updatedCount} 只持仓的资产分类`
              : '当前所有持仓均已匹配最新行业分类，无需调整'
          return { overview: res.overview, details: res.details, summary }
        },
        summarize: data => data.summary,
      })
      setOverview(packed.overview)
      setActionDetails(packed.details)
      setMessage(packed.summary)
    } catch (err) {
      setError(err instanceof Error ? err.message : '智能校准分类失败')
    }
  }

  async function handleAiDiagnosis() {
    setError('')
    setWorkspaceTab('analytics')
    try {
      const res = await runBackgroundTask<PortfolioAiDiagnosisResponse>({
        key: PORTFOLIO_AI_DIAG_TASK,
        title: '我的持仓 · 组合 AI 深度诊断',
        route: '/portfolio',
        detail: '正在计算相关性矩阵并调用 DeepSeek 生成组合诊断报告',
        executor: () => runPortfolioAiDiagnosis(),
        summarize: data => `${data.aiGenerated ? 'DeepSeek 深度版' : '规则量化版'}组合体检报告已生成`,
      })
      setAiReport(res)
    } catch (err) {
      setError(err instanceof Error ? err.message : '执行组合深度诊断失败')
    }
  }

  async function handleCopyAiReport() {
    if (!aiReport?.markdownReport) return
    try {
      await navigator.clipboard.writeText(aiReport.markdownReport)
      setMessage('已复制组合深度诊断报告（Markdown）到剪贴板')
    } catch {
      setError('当前浏览器不允许自动复制，请手动选中文本复制')
    }
  }

  if (loading && !overview) {
    return (
      <div className="pf-page">
        <div className="pf-card">
          <div className="pf-empty">正在加载云端持仓与实时估值体检...</div>
        </div>
      </div>
    )
  }

  if (!overview) {
    return (
      <div className="pf-page">
        <div className="pf-banner pf-banner-err">
          <span>{error || '无法加载个人持仓数据'}</span>
          <button type="button" className="pf-btn pf-btn-sm" onClick={() => loadOverview(false)}>
            重试
          </button>
        </div>
      </div>
    )
  }

  return (
    <div className="pf-page">
      {/* 顶部 Hero */}
      <section className="pf-hero">
        <div className="pf-hero-main">
          <div className="pf-eyebrow">
            <span>个人实盘持仓监控中心</span>
            <span className="pf-pill pf-pill-teal">{syncSourceLabel(overview.account.syncSource)}</span>
            {overview.demoMode && <span className="pf-pill pf-pill-demo">公开演示只读模式</span>}
            {overview.account.pushEnabled && (
              <span className="pf-pill pf-pill-teal">工作日 08:40 盘前 / 12:00 午间 / 15:38 盘后自动研判推送已开启</span>
            )}
          </div>
          <h2 className="pf-hero-title">{overview.account.brokerName}</h2>
          <p className="pf-hero-desc">
            最近同步：{overview.account.lastSyncAt || '尚未导入'} · 行情源：{overview.quoteSource}
            {overview.quoteAsOf ? `（${overview.quoteAsOf}）` : ''} · 复用本地数仓零外呼估值分位与实时 ETF 溢价风控
          </p>
        </div>

        <div className="pf-hero-actions">
          <button
            type="button"
            className="pf-btn pf-btn-primary"
            disabled={overview.readOnly}
            onClick={() => setImportOpen(true)}
          >
            同花顺导入（CSV / 截图 / 文本）
          </button>
          <button
            type="button"
            className="pf-btn"
            disabled={overview.readOnly}
            onClick={() => openAddModal()}
          >
            + 手动录入
          </button>
          <button
            type="button"
            className="pf-btn pf-btn-accent"
            disabled={aiLoading || overview.totalCount === 0}
            onClick={handleAiDiagnosis}
          >
            {aiLoading ? 'DeepSeek 诊断中...' : 'AI 组合深度诊断'}
          </button>
          <button
            type="button"
            className="pf-btn"
            disabled={overview.readOnly || pushing || overview.totalCount === 0}
            onClick={handlePushNow}
          >
            {pushing ? '发送中...' : '立即推送体检报告'}
          </button>
          <button
            type="button"
            className="pf-btn"
            disabled={overview.readOnly}
            onClick={openSettingsModal}
          >
            监控规则与推送设置
          </button>
          <label
            className="pf-auto-pill"
            title={
              isChinaTradingHoursNow()
                ? '当前为 A 股交易时段，已开启每 60 秒自动静默更新实时盈亏与 ETF 溢价'
                : '仅在 A 股交易时段（09:25–11:35 / 12:55–15:05）自动每 60 秒刷新，休市自动静默'
            }
          >
            <input
              type="checkbox"
              checked={autoRefresh}
              onChange={e => setAutoRefresh(e.target.checked)}
            />
            <span className={`pf-live-dot ${autoRefresh && isChinaTradingHoursNow() ? 'is-live' : ''}`} />
            <span>盘中 60s 自动刷新{lastRefreshedAt ? ` · ${lastRefreshedAt}` : ''}</span>
          </label>
          <button
            type="button"
            className="pf-btn"
            disabled={refreshing}
            onClick={() => loadOverview(true)}
          >
            {refreshing ? '刷新中...' : '刷新行情'}
          </button>
        </div>
      </section>

      <TaskStatusBanner tasks={portfolioTasks} showSuccess={true} showError={false} />

      {legacyLocalHoldings.length > 0 && (
        <div className="pf-banner pf-banner-info">
          <span>
            检测到您此前在「代码查询」页本地浏览器保存了 <strong>{legacyLocalHoldings.length} 只 ETF 持仓</strong>，可一键迁移至云端开启自动监控与推送。
          </span>
          <button type="button" className="pf-btn pf-btn-sm pf-btn-primary" onClick={handleMigrateLegacy}>
            一键迁移本地旧仓位上云
          </button>
        </div>
      )}

      {message && (
        <div className="pf-banner pf-banner-ok" style={{ flexDirection: 'column', alignItems: 'flex-start' }}>
          <div style={{ width: '100%', display: 'flex', justifyContent: 'space-between', alignItems: 'center', gap: 12 }}>
            <span>{message}</span>
            {actionDetails.length > 0 && (
              <button type="button" className="pf-btn pf-btn-sm" onClick={() => setActionDetails([])}>
                收起明细
              </button>
            )}
          </div>
          {actionDetails.length > 0 && (
            <ul className="pf-detail-list">
              {actionDetails.map((d, idx) => (
                <li key={idx}>{d}</li>
              ))}
            </ul>
          )}
        </div>
      )}
      {error && <div className="pf-banner pf-banner-err">{error}</div>}

      {/* 六宫格核心资产 KPI */}
      <section className="pf-kpi-grid" aria-label="持仓核心资产指标">
        <div className="pf-kpi-card">
          <span className="pf-kpi-label">账户总资产（含现金）</span>
          <span className="pf-kpi-value">{money(overview.totalAssets)}</span>
          <span className="pf-kpi-sub">持仓 {overview.totalCount} 只（实价覆盖 {overview.pricedCount}）</span>
        </div>
        <div className="pf-kpi-card">
          <span className="pf-kpi-label">最新持仓市值</span>
          <span className="pf-kpi-value">{money(overview.totalMarketValue)}</span>
          <span className="pf-kpi-sub">总仓位水位 {overview.positionRatioPct.toFixed(1)}%</span>
        </div>
        <div className="pf-kpi-card">
          <span className="pf-kpi-label">累计浮动盈亏</span>
          <span className={`pf-kpi-value ${pnlClass(overview.totalPnl)}`}>
            {signedMoney(overview.totalPnl)}
          </span>
          <span className={`pf-kpi-sub ${pnlClass(overview.totalPnlPct)}`}>
            盈亏率 {signedPct(overview.totalPnlPct)} · 成本 {money(overview.totalCost)}
          </span>
        </div>
        <div className="pf-kpi-card">
          <span className="pf-kpi-label">现持仓全天涨跌估算</span>
          <span className={`pf-kpi-value ${pnlClass(overview.todayPnl)}`}>
            {signedMoney(overview.todayPnl)}
          </span>
          <span className={`pf-kpi-sub ${pnlClass(overview.todayPnlPct)}`}>
            {signedPct(overview.todayPnlPct)} · 未扣除当日调仓前涨跌
          </span>
        </div>
        <div className="pf-kpi-card">
          <span className="pf-kpi-label">可用现金余额</span>
          <span className="pf-kpi-value">{money(overview.cashBalance)}</span>
          <span className="pf-kpi-sub">
            现金占比{' '}
            {overview.totalAssets > 0
              ? ((overview.cashBalance / overview.totalAssets) * 100).toFixed(1)
              : '0.0'}
            %
          </span>
        </div>
        <div className="pf-kpi-card">
          <span className="pf-kpi-label">组合健康评分</span>
          <span className="pf-kpi-value" style={{ color: 'var(--teal)' }}>
            {overview.health.score} / 100
          </span>
          <span className="pf-kpi-sub">
            {overview.health.gradeLabel} · {overview.alerts.length} 条监控提示
          </span>
        </div>
      </section>

      {/* 三工作区精简导航：默认首屏聚焦实盘持仓操作，消息研判与深度复盘分舱不拥挤 */}
      <nav className="pf-workspace-tabs" aria-label="持仓工作区切换">
        <button
          type="button"
          className={`pf-ws-tab ${workspaceTab === 'holdings' ? 'is-active' : ''}`}
          onClick={() => setWorkspaceTab('holdings')}
        >
          <span>实盘盯盘与操作</span>
          <em className="pf-ws-badge">{overview.totalCount} 只</em>
        </button>
        <button
          type="button"
          className={`pf-ws-tab ${workspaceTab === 'briefing' ? 'is-active' : ''}`}
          onClick={() => setWorkspaceTab('briefing')}
        >
          <span>消息研判与排雷</span>
          <em className="pf-ws-badge">三时段</em>
        </button>
        <button
          type="button"
          className={`pf-ws-tab ${workspaceTab === 'analytics' ? 'is-active' : ''}`}
          onClick={() => setWorkspaceTab('analytics')}
        >
          <span>深度复盘与推演</span>
          <em className="pf-ws-badge">净值/穿透/AI</em>
        </button>
      </nav>

      {/* ================= 工作区 1：实盘盯盘与操作（默认首屏） ================= */}
      {workspaceTab === 'holdings' && (
        <>
          {/* 持仓明细监控表（核心首屏前置） */}
          <section className="pf-card">
            <div className="pf-card-head">
              <div>
                <h3 className="pf-card-title">实盘持仓明细与逐只体检</h3>
                <span className="pf-card-sub">支持 A 股个股与 ETF 混排；点击「看K线」弹窗可一键在左侧切换全部持仓，点击标的名称直达标的深度研报</span>
              </div>
              {!overview.readOnly && (
                <div style={{ display: 'flex', flexWrap: 'wrap', gap: 8 }}>
                  {(() => {
                    const missingPosCount = overview.holdings.filter(
                      h => !h.diagnosis || h.diagnosis.positionKey === 'UNKNOWN',
                    ).length
                    return (
                      <button
                        type="button"
                        className={`pf-btn pf-btn-sm ${missingPosCount > 0 ? 'pf-btn-accent' : ''}`}
                        disabled={backfilling || overview.totalCount === 0}
                        onClick={handleBackfillHistory}
                        title="为本地暂无历史日线的持仓 ETF/股票温和补齐前复权日线以计算 1 年分位与均线趋势"
                      >
                        {backfilling
                          ? '正在补齐日线...'
                          : missingPosCount > 0
                            ? `一键补齐缺失分位（${missingPosCount} 只）`
                            : '检查补齐历史分位'}
                      </button>
                    )
                  })()}
                  <button
                    type="button"
                    className="pf-btn pf-btn-sm"
                    disabled={reclassifying || overview.totalCount === 0}
                    onClick={handleReclassify}
                    title="按细分行业规则自动将消费/养殖/地产/半导体/军工卫星等持仓重新归入对应类别"
                  >
                    {reclassifying ? '校准中...' : '智能校准行业分类'}
                  </button>
                  <button type="button" className="pf-btn pf-btn-sm pf-btn-primary" onClick={() => setImportOpen(true)}>
                    更新同花顺持仓
                  </button>
                  <button type="button" className="pf-btn pf-btn-sm" onClick={() => openAddModal()}>
                    + 新增一只
                  </button>
                </div>
              )}
            </div>

            {overview.holdings.length === 0 ? (
              <div className="pf-empty">
                <strong>您尚未导入任何云端持仓</strong>
                <span>点击「同花顺导入」上传银河/同花顺 PC 端导出的 CSV/XLS，或直接粘贴手机同花顺截图文字即可 5 秒开启监控。</span>
                {!overview.readOnly && (
                  <button type="button" className="pf-btn pf-btn-primary" onClick={() => setImportOpen(true)}>
                    立即导入同花顺持仓
                  </button>
                )}
              </div>
            ) : (
              <div className="pf-table-wrap">
                <table className="pf-table">
                  <thead>
                    <tr>
                      <th>标的 / 分类</th>
                      <th className="pf-num">持仓 / 可用</th>
                      <th className="pf-num">成本价 / 现价</th>
                      <th className="pf-num">最新市值 / 占比</th>
                      <th className="pf-num">今日涨跌</th>
                      <th className="pf-num">累计浮盈</th>
                      <th>本地估值与风控诊断</th>
                      <th className="pf-num">操作</th>
                    </tr>
                  </thead>
                  <tbody>
                    {overview.holdings.map(h => (
                      <tr key={h.instrumentCode}>
                        <td>
                          <div className="pf-stock-cell">
                            <Link to={instrumentDetailPath(h.rawCode, canSeeCodeLookup)} className="pf-stock-link">
                              {h.name}
                            </Link>
                            <div className="pf-stock-meta">
                              <span>{h.rawCode}</span>
                              <span className="pf-tag">{h.assetType === 'ETF' ? 'ETF' : '股票'}</span>
                              <span className="pf-tag">{h.assetGroupLabel}</span>
                              {h.diagnosis?.industry && <span className="pf-tag">{h.diagnosis.industry}</span>}
                            </div>
                          </div>
                        </td>
                        <td className="pf-num">
                          <div>{h.shares.toLocaleString('zh-CN')}</div>
                          <div className="pf-kpi-sub">
                            可用 {h.availableShares != null ? h.availableShares.toLocaleString('zh-CN') : '--'}
                          </div>
                        </td>
                        <td
                          className="pf-num"
                          style={{ cursor: 'pointer' }}
                          onClick={() => setKlineCode(h.rawCode)}
                          title={`点击查看 ${h.name}（${h.rawCode}）专业 K 线与持仓成本线`}
                        >
                          <div>{priceText(h.livePrice)}</div>
                          <div className="pf-kpi-sub">成本 {priceText(h.avgCost)}</div>
                          {h.assetType === 'ETF' && h.premiumRatePct != null && (
                            <div style={{ marginTop: 2 }}>
                              <span
                                className={`pf-tag ${
                                  h.premiumRatePct >= 3
                                    ? 'pf-tag-high'
                                    : h.premiumRatePct >= overview.account.premiumWarnPct
                                      ? 'pf-tag-warn'
                                      : ''
                                }`}
                              >
                                溢价 {signedPct(h.premiumRatePct)}
                              </span>
                            </div>
                          )}
                        </td>
                        <td className="pf-num">
                          <div>{money(h.marketValue)}</div>
                          <div className="pf-kpi-sub">占比 {h.weightPct.toFixed(2)}%</div>
                          <div className="pf-weight-bar">
                            <div
                              className="pf-weight-fill"
                              style={{ width: `${Math.min(100, h.weightPct)}%` }}
                            />
                          </div>
                        </td>
                        <td className={`pf-num ${pnlClass(h.pctChange)}`}>
                          <div>{signedPct(h.pctChange)}</div>
                          <div className="pf-kpi-sub">{signedMoney(h.todayPnl)}</div>
                        </td>
                        <td className={`pf-num ${pnlClass(h.pnl)}`}>
                          <div>{signedMoney(h.pnl)}</div>
                          <div className="pf-kpi-sub">{signedPct(h.pnlPct)}</div>
                        </td>
                        <td>
                          {h.diagnosis && (
                            <div className="pf-diag-cell">
                              <div className="pf-diag-tags">
                                <span
                                  className={`pf-tag ${
                                    h.diagnosis.positionKey === 'LOW'
                                      ? 'pf-tag-low'
                                      : h.diagnosis.positionKey === 'HIGH'
                                        ? 'pf-tag-high'
                                        : 'pf-tag-neutral'
                                  }`}
                                >
                                  {h.diagnosis.positionLabel}
                                </span>
                                {h.diagnosis.trendKey !== 'UNKNOWN' && (
                                  <span className="pf-tag">{h.diagnosis.trendLabel}</span>
                                )}
                                {h.diagnosis.pePercentile != null && (
                                  <span className="pf-tag">PE分位 {h.diagnosis.pePercentile.toFixed(0)}%</span>
                                )}
                                {h.diagnosis.pricePercentile != null && (
                                  <span className="pf-tag">1年价位 {h.diagnosis.pricePercentile.toFixed(0)}%</span>
                                )}
                                {h.diagnosis.pulseQuadrantLabel && (
                                  <span className="pf-tag pf-tag-neutral">{h.diagnosis.pulseQuadrantLabel}</span>
                                )}
                              </div>
                              <div className="pf-diag-hint">{h.diagnosis.observationHint}</div>
                            </div>
                          )}
                        </td>
                        <td className="pf-num">
                          <div style={{ display: 'inline-flex', gap: 6, flexWrap: 'wrap', justifyContent: 'flex-end' }}>
                            <button
                              type="button"
                              className="pf-btn pf-btn-sm pf-btn-accent"
                              onClick={() => setKlineCode(h.rawCode)}
                              title={`打开 ${h.name} 专业 K 线终端，并在左侧列出全部持仓以便一键切换`}
                            >
                              看K线
                            </button>
                            {!overview.readOnly && (
                              <>
                                <button
                                  type="button"
                                  className="pf-btn pf-btn-sm"
                                  onClick={() => setCalcHolding(h)}
                                  title="测算补仓后的新成本价、仓位占比与回本所需涨幅"
                                >
                                  补仓测算
                                </button>
                                <button
                                  type="button"
                                  className="pf-btn pf-btn-sm"
                                  onClick={() => openQuickAlertModal(h)}
                                  title="一键设置左侧跌到位提醒或右侧站回 MA20 企稳提醒"
                                >
                                  设提醒
                                </button>
                                <button type="button" className="pf-btn pf-btn-sm" onClick={() => openAddModal(h)}>
                                  编辑
                                </button>
                                <button
                                  type="button"
                                  className="pf-btn pf-btn-sm pf-btn-danger"
                                  onClick={() => handleDeleteHolding(h)}
                                >
                                  移除
                                </button>
                              </>
                            )}
                          </div>
                        </td>
                      </tr>
                    ))}
                  </tbody>
                </table>
              </div>
            )}
          </section>

          {/* 健康分拆解 + 实时监控预警 */}
          <section className="pf-diag-grid">
            <div className="pf-card">
              <div className="pf-card-head">
                <h3 className="pf-card-title">组合健康度体检</h3>
                <span className="pf-card-sub">4 维客观量化</span>
              </div>
              <div className="pf-health-score-row">
                <span className="pf-health-num">{overview.health.score}</span>
                <span className="pf-health-grade">{overview.health.gradeLabel}</span>
              </div>
              <div className="pf-health-bars">
                {[
                  ['分散程度', overview.health.diversificationScore],
                  ['仓位纪律', overview.health.positionDisciplineScore],
                  ['估值安全垫', overview.health.valuationMarginScore],
                  ['溢价与风控', overview.health.riskControlScore],
                ].map(([label, val]) => (
                  <div key={String(label)} className="pf-health-bar-item">
                    <span>{label}</span>
                    <div className="pf-bar-track">
                      <div className="pf-bar-fill" style={{ width: `${(Number(val) / 25) * 100}%` }} />
                    </div>
                    <span className="pf-num">{val}/25</span>
                  </div>
                ))}
              </div>
              <ul className="pf-checklist">
                {overview.health.checklist.map((item, idx) => (
                  <li key={idx}>{item}</li>
                ))}
              </ul>
            </div>

            <div className="pf-card">
              <div className="pf-card-head">
                <h3 className="pf-card-title">实时风险预警与复核清单</h3>
                <span className="pf-card-sub">
                  单标的上限 {overview.account.maxSingleWeightPct}% · 赛道上限 {overview.account.maxGroupWeightPct}% · ETF 溢价预警{' '}
                  {overview.account.premiumWarnPct}%
                </span>
              </div>

              {overview.alerts.length === 0 ? (
                <div className="pf-empty">
                  <span>当前所有持仓仓位分散度、ETF 溢价与回撤均在预设规则范围内。</span>
                </div>
              ) : (
                <div className="pf-alert-list">
                  {overview.alerts.map(a => (
                    <div key={a.id} className={`pf-alert-item pf-alert-${a.severity}`}>
                      <div className="pf-alert-top">
                        <span className="pf-alert-title">
                          <span className={`pf-sev-badge pf-sev-${a.severity}`}>
                            {a.severity === 'HIGH' ? '高优' : a.severity === 'WARN' ? '关注' : '提示'}
                          </span>
                          {a.title}
                        </span>
                        {a.rawCode && (
                          <Link to={instrumentDetailPath(a.rawCode, canSeeCodeLookup)} className="pf-btn pf-btn-sm">
                            去详情核验 →
                          </Link>
                        )}
                      </div>
                      <div className="pf-alert-detail">{a.detail}</div>
                      <div className="pf-alert-suggestion">复核建议：{a.suggestion}</div>
                    </div>
                  ))}
                </div>
              )}
            </div>
          </section>

          {/* 资产分布与目标再平衡 */}
          <section className="pf-card">
            <div className="pf-card-head">
              <div>
                <h3 className="pf-card-title">资产分布与目标配比再平衡核算</h3>
                <span className="pf-card-sub">可在「监控规则与推送设置」中设定各类资产目标权重，自动测算偏离度与参考调整额</span>
              </div>
              {!overview.readOnly && (
                <button type="button" className="pf-btn pf-btn-sm" onClick={openSettingsModal}>
                  编辑目标配比
                </button>
              )}
            </div>

            <div className="pf-alloc-grid">
              <AllocationDonut overview={overview} />
              <div className="pf-table-wrap">
                <table className="pf-table">
                  <thead>
                    <tr>
                      <th>资产类别</th>
                      <th className="pf-num">当前市值</th>
                      <th className="pf-num">实际占比</th>
                      <th className="pf-num">目标占比</th>
                      <th className="pf-num">偏离度</th>
                      <th className="pf-num">再平衡参考差额</th>
                    </tr>
                  </thead>
                  <tbody>
                    {overview.allocations.map(a => (
                      <tr key={a.groupKey}>
                        <td>
                          <strong>{a.groupLabel}</strong>
                        </td>
                        <td className="pf-num">{money(a.marketValue)}</td>
                        <td className="pf-num">{a.actualPct.toFixed(2)}%</td>
                        <td className="pf-num">{a.targetPct > 0 ? `${a.targetPct.toFixed(2)}%` : '未设'}</td>
                        <td className={`pf-num ${a.targetPct > 0 ? pnlClass(a.diffPct) : ''}`}>
                          {a.targetPct > 0 ? signedPct(a.diffPct) : '--'}
                        </td>
                        <td className="pf-num">
                          {a.targetPct > 0
                            ? a.suggestedDeltaAmount > 0
                              ? `欠配 +${money(a.suggestedDeltaAmount)}`
                              : a.suggestedDeltaAmount < 0
                                ? `超配 ${money(a.suggestedDeltaAmount)}`
                                : '基本平衡'
                            : '--'}
                        </td>
                      </tr>
                    ))}
                  </tbody>
                </table>
              </div>
            </div>
          </section>
        </>
      )}

      {/* ================= 工作区 2：消息研判与排雷 ================= */}
      {workspaceTab === 'briefing' && (
        <PortfolioBriefingSection
          hasHoldings={overview.totalCount > 0}
          readOnly={overview.readOnly}
          onNotify={msg => {
            setError('')
            setActionDetails([])
            setMessage(msg)
          }}
          onError={msg => setError(msg)}
        />
      )}

      {/* ================= 工作区 3：深度复盘与推演 ================= */}
      {workspaceTab === 'analytics' && (
        <>
          {/* 实盘复盘分析：每日净值曲线对比沪深300、自动交易流水、条件预警闹钟与调仓沙盘推演 */}
          <PortfolioAnalyticsSection
            holdings={overview.holdings}
            readOnly={overview.readOnly}
            refreshTick={overview.totalCount + analyticsRefreshBump}
            onNotify={(msg) => setMessage(msg)}
            onError={(err) => setError(err)}
          />

          {/* AI 组合深度诊断与近 60 日相关性体检 */}
          <section className="pf-card">
        <div className="pf-card-head">
          <div>
            <h3 className="pf-card-title">DeepSeek 组合深度诊断 & 近 60 交易日相关性体检</h3>
            <span className="pf-card-sub">
              量化隐藏的「同涨同跌」重叠持仓对与成长/防守风格占比，结合 DeepSeek 输出人话版组合体检与复核清单
            </span>
          </div>
          <div style={{ display: 'flex', flexWrap: 'wrap', gap: 8 }}>
            {aiReport && (
              <button type="button" className="pf-btn pf-btn-sm" onClick={handleCopyAiReport}>
                复制诊断报告
              </button>
            )}
            <button
              type="button"
              className="pf-btn pf-btn-sm pf-btn-accent"
              disabled={aiLoading || overview.totalCount === 0}
              onClick={handleAiDiagnosis}
            >
              {aiLoading ? 'DeepSeek 正在综合诊断（约 10–25 秒）...' : aiReport ? '重新生成深度诊断' : '一键生成组合深度诊断'}
            </button>
          </div>
        </div>

        {!aiReport ? (
          <div className="pf-empty">
            <span>
              点击「一键生成组合深度诊断」，系统将先基于本地日线算出你所有持仓间的 <strong>近 60 日收益率相关系数</strong>（识别看似分散实则高度联动的标的组合）与 <strong>攻守风格占比</strong>，再调用 DeepSeek 生成针对你当前实盘的深度体检。
            </span>
            <span className="pf-card-sub">提示：若尚有持仓显示「待补历史分位」，建议先点上方「一键补齐缺失分位」再生成诊断，相关性覆盖会更完整。</span>
          </div>
        ) : (
          <div style={{ display: 'flex', flexDirection: 'column', gap: 14 }}>
            {aiReport.fallbackNote && <div className="pf-banner pf-banner-info">{aiReport.fallbackNote}</div>}

            {/* 攻守风格暴露条 */}
            <div className="pf-style-bar-wrap">
              <div style={{ display: 'flex', flexWrap: 'wrap', justifyContent: 'space-between', gap: 8, fontSize: 13 }}>
                <strong>组合风格画像：{aiReport.styleExposure.styleLabel}</strong>
                <span className="pf-card-sub">
                  生成时间：{aiReport.generatedAt} · {aiReport.aiGenerated ? 'DeepSeek 深度研判' : '本地量化规则版'}
                </span>
              </div>
              <div className="pf-style-track" aria-label="成长/均衡/防守风格占比">
                <div
                  className="pf-style-seg-growth"
                  style={{ width: `${aiReport.styleExposure.growthPct}%` }}
                  title={`成长弹性 ${aiReport.styleExposure.growthPct}%`}
                />
                <div
                  className="pf-style-seg-balanced"
                  style={{ width: `${aiReport.styleExposure.balancedPct}%` }}
                  title={`均衡消费周期 ${aiReport.styleExposure.balancedPct}%`}
                />
                <div
                  className="pf-style-seg-defense"
                  style={{ width: `${aiReport.styleExposure.defensePct}%` }}
                  title={`防守缓冲 ${aiReport.styleExposure.defensePct}%`}
                />
              </div>
              <div className="pf-style-legend">
                <span>成长/弹性（科技/创业/海外/制造）：<strong>{aiReport.styleExposure.growthPct}%</strong></span>
                <span>均衡/顺周期（宽基/消费医药/地产金融/个股）：<strong>{aiReport.styleExposure.balancedPct}%</strong></span>
                <span>防守缓冲（红利/黄金/固收/现金）：<strong>{aiReport.styleExposure.defensePct}%</strong></span>
              </div>
            </div>

            {/* 高相关性持仓对 */}
            {aiReport.highCorrelationPairs.length > 0 && (
              <div style={{ display: 'flex', flexDirection: 'column', gap: 8 }}>
                <div style={{ display: 'flex', justifyContent: 'space-between', alignItems: 'center', gap: 8 }}>
                  <strong style={{ fontSize: 13.5 }}>
                    检出 {aiReport.highCorrelationPairs.length} 组显著同涨同跌持仓对（近 60 日相关系数 ≥ 0.55）
                  </strong>
                  {aiReport.matrixCodes.length >= 2 && (
                    <button
                      type="button"
                      className="pf-btn pf-btn-sm"
                      onClick={() => setShowCorrMatrix(v => !v)}
                    >
                      {showCorrMatrix ? '收起完整相关系数矩阵' : '展开完整相关系数矩阵'}
                    </button>
                  )}
                </div>
                <div className="pf-corr-pairs">
                  {aiReport.highCorrelationPairs.slice(0, 6).map(p => (
                    <div key={`${p.codeA}-${p.codeB}`} className={`pf-corr-pair-card pf-corr-pair-${p.riskLevel}`}>
                      <div style={{ display: 'flex', justifyContent: 'space-between', alignItems: 'center', gap: 6 }}>
                        <strong style={{ fontSize: 13 }}>
                          {p.nameA} × {p.nameB}
                        </strong>
                        <span className={`pf-tag ${p.riskLevel === 'HIGH' ? 'pf-tag-high' : 'pf-tag-warn'}`}>
                          相关系数 {p.correlation.toFixed(2)}
                        </span>
                      </div>
                      <span className="pf-card-sub">
                        近 {p.overlapDays} 个交易日同步统计 ·{' '}
                        {p.riskLevel === 'HIGH' ? '高度共振，建议合并核算仓位风险' : '中高度联动，波动易叠加'}
                      </span>
                    </div>
                  ))}
                </div>
              </div>
            )}

            {/* 完整 60 日相关系数热力表（可展开） */}
            {showCorrMatrix && aiReport.matrixCodes.length >= 2 && (
              <div className="pf-table-wrap">
                <table className="pf-corr-table">
                  <thead>
                    <tr>
                      <th>标的</th>
                      {aiReport.matrixNames.map((n, idx) => (
                        <th key={aiReport.matrixCodes[idx]}>{n}</th>
                      ))}
                    </tr>
                  </thead>
                  <tbody>
                    {aiReport.matrixNames.map((rowName, i) => (
                      <tr key={aiReport.matrixCodes[i]}>
                        <th style={{ textAlign: 'left' }}>{rowName}</th>
                        {aiReport.correlationMatrix[i]?.map((val, j) => {
                          const cls =
                            i === j
                              ? 'pf-corr-cell-self'
                              : val == null
                                ? ''
                                : val >= 0.75
                                  ? 'pf-corr-cell-high'
                                  : val >= 0.55
                                    ? 'pf-corr-cell-med'
                                    : val <= 0.2
                                      ? 'pf-corr-cell-low'
                                      : ''
                          return (
                            <td key={`${i}-${j}`} className={cls}>
                              {val == null ? '--' : val.toFixed(2)}
                            </td>
                          )
                        })}
                      </tr>
                    ))}
                  </tbody>
                </table>
              </div>
            )}

            {/* DeepSeek Markdown 诊断正文 */}
            <div className="pf-ai-markdown">
              <ReactMarkdown>{aiReport.markdownReport}</ReactMarkdown>
            </div>
          </div>
        )}
      </section>

      {/* 手动推送预览（如果有） */}
      {pushPreview && (
        <section className="pf-card">
          <div className="pf-card-head">
            <h3 className="pf-card-title">本次已推送体检简报预览</h3>
            <button type="button" className="pf-btn pf-btn-sm" onClick={() => setPushPreview(null)}>
              收起
            </button>
          </div>
          <pre
            style={{
              margin: 0,
              whiteSpace: 'pre-wrap',
              fontSize: 12.5,
              color: 'var(--text-muted)',
              lineHeight: 1.6,
            }}
          >
            {pushPreview}
          </pre>
        </section>
      )}

      {/* 同步审计日志 */}
      {overview.syncLogs.length > 0 && (
        <section className="pf-card">
          <div className="pf-card-head">
            <h3 className="pf-card-title">持仓同步记录（最近 {overview.syncLogs.length} 次）</h3>
            <button type="button" className="pf-btn pf-btn-sm" onClick={() => setShowLogs(v => !v)}>
              {showLogs ? '收起记录' : '展开记录'}
            </button>
          </div>
          {showLogs && (
            <div className="pf-table-wrap">
              <table className="pf-table">
                <thead>
                  <tr>
                    <th>同步时间</th>
                    <th>来源</th>
                    <th>模式</th>
                    <th className="pf-num">持仓只数</th>
                    <th className="pf-num">总成本</th>
                    <th>说明</th>
                  </tr>
                </thead>
                <tbody>
                  {overview.syncLogs.map(item => (
                    <tr key={item.id}>
                      <td>{item.createdAt || '--'}</td>
                      <td>{syncSourceLabel(item.syncSource)}</td>
                      <td>{item.syncMode === 'REPLACE' ? '全量覆盖' : '增量合并'}</td>
                      <td className="pf-num">{item.holdingsCount}</td>
                      <td className="pf-num">{money(item.totalCost)}</td>
                      <td>{item.summary}</td>
                    </tr>
                  ))}
                </tbody>
              </table>
            </div>
          )}
        </section>
      )}
        </>
      )}

      <p className="pf-disclaimer">{overview.disclaimer}</p>

      {/* 同花顺一键导入弹窗 */}
      <TonghuashunImportModal
        open={importOpen}
        assetGroups={overview.assetGroups}
        ocrCapability={overview.ocrCapability}
        existingHoldings={overview.holdings}
        onClose={() => setImportOpen(false)}
        onImported={async summary => {
          setMessage(summary)
          await loadOverview(true)
        }}
      />

      {/* 手动录入/编辑单只持仓弹窗 */}
      {addModalOpen && (
        <div className="pf-modal-backdrop" onClick={() => setAddModalOpen(false)}>
          <div className="pf-modal pf-modal-sm" onClick={e => e.stopPropagation()} role="dialog" aria-modal="true">
            <div className="pf-modal-head">
              <h3 className="pf-modal-title">{editHolding ? `编辑持仓 · ${editHolding.name}` : '手动录入单只持仓'}</h3>
              <button type="button" className="pf-btn pf-btn-sm" onClick={() => setAddModalOpen(false)}>
                关闭
              </button>
            </div>
            <form onSubmit={handleSaveHolding} className="pf-form-grid">
              <label className="pf-field">
                <span>6 位证券代码（股票或 ETF）</span>
                <input
                  className="pf-input"
                  value={formCode}
                  disabled={Boolean(editHolding)}
                  placeholder="如 510300 / 600519"
                  onChange={e => setFormCode(e.target.value)}
                  required
                />
              </label>
              <label className="pf-field">
                <span>证券简称（可留空自动匹配）</span>
                <input
                  className="pf-input"
                  value={formName}
                  placeholder="如 沪深300ETF"
                  onChange={e => setFormName(e.target.value)}
                />
              </label>
              <label className="pf-field">
                <span>资产分类</span>
                <select className="pf-select" value={formGroup} onChange={e => setFormGroup(e.target.value)}>
                  {overview.assetGroups.map(g => (
                    <option key={g.key} value={g.key}>
                      {g.label}
                    </option>
                  ))}
                </select>
              </label>
              <label className="pf-field">
                <span>持股 / 份额（正整数）</span>
                <input
                  className="pf-input"
                  type="number"
                  min={1}
                  step={1}
                  value={formShares}
                  onChange={e => setFormShares(e.target.value)}
                  required
                />
              </label>
              <label className="pf-field">
                <span>成本价（元）</span>
                <input
                  className="pf-input"
                  type="number"
                  min={0.0001}
                  step={0.001}
                  value={formAvgCost}
                  onChange={e => setFormAvgCost(e.target.value)}
                  required
                />
              </label>
              <label className="pf-field">
                <span>备注（可选）</span>
                <input
                  className="pf-input"
                  value={formNote}
                  placeholder="如 底仓长期持有"
                  onChange={e => setFormNote(e.target.value)}
                />
              </label>
              <label className="pf-field-full pf-check-row" style={{ marginTop: 2 }}>
                <input
                  type="checkbox"
                  checked={formSkipTradeLog}
                  onChange={e => setFormSkipTradeLog(e.target.checked)}
                />
                <span>仅校准成本/份额（不计入自动交易流水，适合录入纠错或分红除权修正）</span>
              </label>
              <div className="pf-field-full pf-modal-foot">
                <span className="pf-card-sub">保存后将立即刷新实时行情与本地估值诊断</span>
                <div style={{ display: 'flex', gap: 8 }}>
                  <button type="button" className="pf-btn" onClick={() => setAddModalOpen(false)}>
                    取消
                  </button>
                  <button type="submit" className="pf-btn pf-btn-primary" disabled={savingHolding}>
                    {savingHolding ? '保存中...' : '保存持仓'}
                  </button>
                </div>
              </div>
            </form>
          </div>
        </div>
      )}

      {/* 监控规则、目标配比与自动推送设置弹窗 */}
      {settingsOpen && (
        <div className="pf-modal-backdrop" onClick={() => setSettingsOpen(false)}>
          <div className="pf-modal" onClick={e => e.stopPropagation()} role="dialog" aria-modal="true">
            <div className="pf-modal-head">
              <h3 className="pf-modal-title">持仓监控阈值、目标配比与自动推送设置</h3>
              <button type="button" className="pf-btn pf-btn-sm" onClick={() => setSettingsOpen(false)}>
                关闭
              </button>
            </div>
            <form onSubmit={handleSaveSettings} style={{ display: 'flex', flexDirection: 'column', gap: 16 }}>
              <div className="pf-form-grid">
                <label className="pf-field">
                  <span>账户名称 / 券商备注</span>
                  <input className="pf-input" value={setBroker} onChange={e => setSetBroker(e.target.value)} />
                </label>
                <label className="pf-field">
                  <span>可用现金余额（元）</span>
                  <input
                    className="pf-input"
                    type="number"
                    min={0}
                    step={0.01}
                    value={setCash}
                    onChange={e => setSetCash(e.target.value)}
                  />
                </label>
                <label className="pf-field">
                  <span>单标的超配预警上限（%）</span>
                  <input
                    className="pf-input"
                    type="number"
                    min={5}
                    max={100}
                    step={1}
                    value={setMaxSingle}
                    onChange={e => setSetMaxSingle(e.target.value)}
                  />
                </label>
                <label className="pf-field">
                  <span>同类别赛道集中度上限（%）</span>
                  <input
                    className="pf-input"
                    type="number"
                    min={10}
                    max={100}
                    step={1}
                    value={setMaxGroup}
                    onChange={e => setSetMaxGroup(e.target.value)}
                  />
                </label>
                <label className="pf-field">
                  <span>ETF 场内溢价预警阈值（%）</span>
                  <input
                    className="pf-input"
                    type="number"
                    min={0.2}
                    max={15}
                    step={0.1}
                    value={setPremiumWarn}
                    onChange={e => setSetPremiumWarn(e.target.value)}
                  />
                </label>
                <label className="pf-field">
                  <span>单标的浮亏复核线（%，如 -12）</span>
                  <input
                    className="pf-input"
                    type="number"
                    min={-80}
                    max={-1}
                    step={1}
                    value={setStopLoss}
                    onChange={e => setSetStopLoss(e.target.value)}
                  />
                </label>
                <label className="pf-field">
                  <span>单标的浮盈提示线（%，如 25）</span>
                  <input
                    className="pf-input"
                    type="number"
                    min={5}
                    max={500}
                    step={1}
                    value={setTakeProfit}
                    onChange={e => setSetTakeProfit(e.target.value)}
                  />
                </label>
              </div>

              <div>
                <div className="pf-card-sub" style={{ marginBottom: 8 }}>
                  <strong>目标资产配置比例（%，留空表示不参与再平衡核算，各项之和不超过 100%）</strong>
                </div>
                <div className="pf-form-grid">
                  {[...overview.assetGroups, { key: 'cash', label: '可用现金' }].map(g => (
                    <label key={g.key} className="pf-field">
                      <span>{g.label}（%）</span>
                      <input
                        className="pf-input pf-input-sm"
                        type="number"
                        min={0}
                        max={100}
                        step={1}
                        placeholder="留空不限"
                        value={setTargets[g.key] ?? ''}
                        onChange={e => setSetTargets(prev => ({ ...prev, [g.key]: e.target.value }))}
                      />
                    </label>
                  ))}
                </div>
              </div>

              <div className="pf-guide-box">
                <label className="pf-check-row" style={{ marginBottom: 8 }}>
                  <input
                    type="checkbox"
                    checked={setPushEnabled}
                    onChange={e => setSetPushEnabled(e.target.checked)}
                  />
                  <strong>
                    开启工作日自动持仓研判推送（08:40 盘前策略 + 12:00 午间盘中 + 15:20 盘后复盘与精选 ETF + 盘中高频条件预警与异动提醒）
                  </strong>
                </label>
                <div className="pf-quiet-row">
                  <label className="pf-check-row">
                    <input
                      type="checkbox"
                      checked={setQuietEnabled}
                      onChange={e => setSetQuietEnabled(e.target.checked)}
                    />
                    <span>开启夜间免打扰（突发 L1 快讯与海外大事件落地静音，次日 08:40 早报统一汇总）</span>
                  </label>
                  {setQuietEnabled && (
                    <div className="pf-quiet-hours">
                      <span>静默时段：</span>
                      <input
                        type="number"
                        min={0}
                        max={23}
                        className="pf-quiet-input"
                        value={setQuietStart}
                        onChange={e => setSetQuietStart(e.target.value)}
                      />
                      <span>:00 至 次日</span>
                      <input
                        type="number"
                        min={0}
                        max={23}
                        className="pf-quiet-input"
                        value={setQuietEnd}
                        onChange={e => setSetQuietEnd(e.target.value)}
                      />
                      <span>:00</span>
                    </div>
                  )}
                </div>
                {channels.length === 0 ? (
                  <div>
                    当前未检测到已启用的推送渠道，可先前往 <Link to="/channels">推送渠道</Link> 配置企业微信、飞书、钉钉或邮箱。
                  </div>
                ) : (
                  <div style={{ display: 'flex', flexWrap: 'wrap', gap: 12, marginTop: 6 }}>
                    {channels
                      .filter(c => c.enabled)
                      .map(ch => {
                        const checked = setChannelIds.includes(ch.id)
                        return (
                          <label key={ch.id} className="pf-check-row">
                            <input
                              type="checkbox"
                              checked={checked}
                              onChange={e => {
                                if (e.target.checked) {
                                  setSetChannelIds(prev => [...prev, ch.id])
                                } else {
                                  setSetChannelIds(prev => prev.filter(id => id !== ch.id))
                                }
                              }}
                            />
                            <span>
                              {ch.name}（{ch.channelType}）
                            </span>
                          </label>
                        )
                      })}
                    <span className="pf-card-sub">（全部不勾选时默认发往您所有已启用的推送渠道）</span>
                  </div>
                )}
              </div>

              <div className="pf-modal-foot">
                <span className="pf-card-sub">配置即时生效并自动重算健康分与预警</span>
                <div style={{ display: 'flex', gap: 8 }}>
                  <button type="button" className="pf-btn" onClick={() => setSettingsOpen(false)}>
                    取消
                  </button>
                  <button type="submit" className="pf-btn pf-btn-primary" disabled={savingSettings}>
                    {savingSettings ? '保存中...' : '保存设置'}
                  </button>
                </div>
              </div>
            </form>
          </div>
        </div>
      )}

      {/* 补仓与摊低成本测算弹窗（ADR-034） */}
      <AddPositionCalcModal
        holding={calcHolding}
        disciplinePlan={calcHolding ? disciplineByCode[calcHolding.rawCode] ?? null : null}
        totalAssets={overview.totalAssets}
        cashBalance={overview.cashBalance}
        maxSingleWeightPct={
          (calcHolding && disciplineByCode[calcHolding.rawCode]?.maxWeightPct) ||
          overview.account.maxSingleWeightPct
        }
        onCreateQuickAlert={overview.readOnly ? undefined : submitQuickAlert}
        onClose={() => setCalcHolding(null)}
      />

      {/* 快捷双模式条件预警弹窗（左侧跌到位 + 右侧站回 MA20 企稳） */}
      {quickAlertHolding && !overview.readOnly && (
        <div className="pf-modal-backdrop" onClick={() => setQuickAlertHolding(null)}>
          <div
            className="pf-modal pf-modal-sm"
            onClick={(e) => e.stopPropagation()}
            role="dialog"
            aria-modal="true"
            aria-label="快捷设置条件预警闹钟"
          >
            <div className="pf-modal-head">
              <div>
                <h3 className="pf-modal-title">
                  快捷条件预警 · {quickAlertHolding.name}（{quickAlertHolding.rawCode}）
                </h3>
                <p className="pf-kpi-sub" style={{ marginTop: 4 }}>
                  成本 ¥{quickAlertHolding.avgCost.toFixed(3)}
                  {quickAlertHolding.livePrice != null && <> · 现价 ¥{quickAlertHolding.livePrice.toFixed(3)}</>}
                  {quickAlertHolding.diagnosis && <> · {quickAlertHolding.diagnosis.trendLabel}</>}
                </p>
              </div>
              <button type="button" className="pf-btn pf-btn-sm" onClick={() => setQuickAlertHolding(null)}>
                关闭
              </button>
            </div>

            <div className="pf-form-grid" style={{ marginTop: 12 }}>
              <label className="pf-field" style={{ gridColumn: '1 / -1' }}>
                <span>左侧到价提醒价（元，默认成本 -12% 或现价 -8%）</span>
                <input
                  type="number"
                  step="0.001"
                  value={quickAlertPrice}
                  onChange={(e) => setQuickAlertPrice(e.target.value)}
                />
              </label>
            </div>

            <div style={{ display: 'flex', gap: 8, flexWrap: 'wrap', marginTop: 14 }}>
              <button
                type="button"
                className="pf-btn pf-btn-primary"
                disabled={savingQuickAlert || !Number.isFinite(Number(quickAlertPrice)) || Number(quickAlertPrice) <= 0}
                onClick={async () => {
                  const p = Number(quickAlertPrice)
                  if (!Number.isFinite(p) || p <= 0) return
                  setSavingQuickAlert(true)
                  setError('')
                  try {
                    await submitQuickAlert({
                      rawCode: quickAlertHolding.rawCode,
                      name: quickAlertHolding.name,
                      conditionType: 'PRICE_BELOW',
                      thresholdValue: Number(p.toFixed(4)),
                      note: `左侧跌到位观察提醒（原成本 ¥${quickAlertHolding.avgCost.toFixed(3)}）`,
                    })
                    setQuickAlertHolding(null)
                  } catch (err) {
                    setError(err instanceof Error ? err.message : '创建预警失败')
                  } finally {
                    setSavingQuickAlert(false)
                  }
                }}
              >
                {savingQuickAlert ? '保存中…' : `设跌破 ¥${quickAlertPrice || '--'} 提醒`}
              </button>
              <button
                type="button"
                className="pf-btn pf-btn-accent"
                disabled={savingQuickAlert}
                onClick={async () => {
                  setSavingQuickAlert(true)
                  setError('')
                  try {
                    await submitQuickAlert({
                      rawCode: quickAlertHolding.rawCode,
                      name: quickAlertHolding.name,
                      conditionType: 'RECLAIM_MA20',
                      thresholdValue: 0,
                      note: '右侧企稳观察：重新站回 20 日均线提醒',
                    })
                    setQuickAlertHolding(null)
                  } catch (err) {
                    setError(err instanceof Error ? err.message : '创建预警失败')
                  } finally {
                    setSavingQuickAlert(false)
                  }
                }}
              >
                {savingQuickAlert ? '保存中…' : '设站回 MA20 企稳提醒'}
              </button>
            </div>

            <p className="pf-kpi-sub" style={{ marginTop: 10 }}>
              提示：盘中每 5 分钟自动巡检，命中后自动推送至您已启用的企业微信/飞书/钉钉/邮箱，并在下方「条件预警闹钟」统一管理。
            </p>
          </div>
        </div>
      )}

      {/* 持仓专业 K 线看盘弹窗：左侧自动展示全部实盘持仓，支持点击/↑↓ 联切与成本参考线（ADR-040） */}
      <MarketKlineTerminal
        mode="modal"
        open={klineCode !== null}
        activeCode={klineCode}
        items={holdingKlineItems}
        sidebarTitle="我的实盘持仓"
        sidebarPlaceholder="过滤持仓或输 6 位股票/ETF代码"
        enableRemoteSearch={true}
        isAdmin={user?.role === 'ADMIN'}
        onSelectCode={(code, extraItem) => {
          setKlineCode(code)
          if (extraItem) {
            const exists = (overview?.holdings ?? []).some(
              h => h.rawCode.toUpperCase() === code.toUpperCase(),
            )
            if (!exists) {
              setExtraKlineItems(prev => {
                const rest = prev.filter(p => p.code.toUpperCase() !== code.toUpperCase())
                return [extraItem, ...rest].slice(0, 8)
              })
            }
          }
        }}
        onClose={() => {
          setKlineCode(null)
          setExtraKlineItems([])
        }}
      />
    </div>
  )
}
