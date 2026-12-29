import { useCallback, useEffect, useState } from 'react'
import { Link } from 'react-router-dom'
import ReactMarkdown from 'react-markdown'
import EChart, { type ChartColors } from '../../components/EChart'
import { useTheme } from '../../context/ThemeContext'
import {
  addPortfolioCashflow,
  batchSyncPortfolioWatchlist,
  createPortfolioAlert,
  deletePortfolioAlert,
  deletePortfolioCashflow,
  deletePortfolioTradeLog,
  deletePortfolioTradeLogs,
  deletePortfolioWatchlist,
  fetchPortfolioAnalytics,
  fetchPortfolioAnnouncements,
  fetchPortfolioDiscipline,
  fetchPortfolioLookthrough,
  fetchPortfolioWatchlist,
  fetchPortfolioWeeklyReview,
  pushPortfolioWeeklyReview,
  simulatePortfolioWhatIf,
  togglePortfolioAlert,
  upsertPortfolioHoldingPlan,
  upsertPortfolioWatchlist,
  type AnnouncementRadarResponse,
  type DisciplineDashboardView,
  type HoldingView,
  type LookthroughResponse,
  type PortfolioAnalyticsView,
  type WatchlistItemView,
  type WeeklyReviewView,
  type WhatIfAdjustment,
  type WhatIfComparisonView,
} from '../../api/portfolio'
import { useAuth } from '../../context/AuthContext'
import { readWatchlistEtfs } from '../../utils/investmentStore'
import { instrumentDetailPath } from '../../utils/navigation'
import { safeHttpUrl } from '../../utils/safeUrl'
import { runBackgroundTask, useBackgroundTask } from '../../utils/backgroundTasks'

const PORTFOLIO_WEEKLY_AI_TASK = 'portfolio:weekly-ai'
const PORTFOLIO_ANN_REFRESH_TASK = 'portfolio:announcements'

interface Props {
  holdings: HoldingView[]
  readOnly: boolean
  refreshTick: number
  onNotify: (msg: string) => void
  onError: (msg: string) => void
}

type TabKey = 'nav' | 'discipline' | 'lookthrough' | 'watchlist' | 'announcements' | 'trades' | 'alerts' | 'whatif' | 'weekly'

const CONDITION_OPTIONS = [
  { key: 'PRICE_BELOW', label: '现价跌破（元）' },
  { key: 'PRICE_ABOVE', label: '现价涨破（元）' },
  { key: 'RECLAIM_MA20', label: '企稳重新站上 MA20（偏离 %）' },
  { key: 'PE_PCT_BELOW', label: 'PE 分位低于（%）' },
  { key: 'PREMIUM_BELOW', label: 'IOPV 溢价回落至（%）' },
  { key: 'PREMIUM_ABOVE', label: 'IOPV 溢价高于（%）' },
  { key: 'PNL_PCT_BELOW', label: '累计浮亏触及（%）' },
  { key: 'PNL_PCT_ABOVE', label: '累计浮盈达到（%）' },
]

const QUICK_ADD_ETFS = [
  { code: '512890', name: '红利低波ETF', group: 'dividend' },
  { code: '510300', name: '沪深300ETF', group: 'csi300' },
  { code: '518880', name: '黄金ETF', group: 'gold' },
  { code: '513100', name: '纳指ETF', group: 'overseas' },
]

function signedPct(v: number | null | undefined): string {
  if (v == null || !Number.isFinite(v)) return '--'
  return `${v > 0 ? '+' : ''}${v.toFixed(2)}%`
}

function signedMoney(v: number | null | undefined): string {
  if (v == null || !Number.isFinite(v)) return '--'
  return `${v > 0 ? '+' : v < 0 ? '-' : ''}¥${Math.abs(v).toLocaleString('zh-CN', { minimumFractionDigits: 2, maximumFractionDigits: 2 })}`
}

export default function PortfolioAnalyticsSection({ holdings, readOnly, refreshTick, onNotify, onError }: Props) {
  const { theme } = useTheme()
  const { user } = useAuth()
  const canSeeCodeLookup = user?.role === 'ADMIN' || user?.accountType === 'DEMO'
  const [tab, setTab] = useState<TabKey>('nav')
  const [analytics, setAnalytics] = useState<PortfolioAnalyticsView | null>(null)
  const [loading, setLoading] = useState(false)

  // V33 交易纪律计划 + 出入金/分红/已实现盈亏账本
  const [discipline, setDiscipline] = useState<DisciplineDashboardView | null>(null)
  const [disciplineLoading, setDisciplineLoading] = useState(false)
  const [planCode, setPlanCode] = useState('')
  const [planThesis, setPlanThesis] = useState('')
  const [planStepPct, setPlanStepPct] = useState('8')
  const [planCoolDays, setPlanCoolDays] = useState('5')
  const [planMaxW, setPlanMaxW] = useState('')
  const [savingPlan, setSavingPlan] = useState(false)
  const [cfType, setCfType] = useState<'DEPOSIT' | 'WITHDRAW' | 'DIVIDEND' | 'REALIZED_PNL'>('REALIZED_PNL')
  const [cfDate, setCfDate] = useState(() => new Date().toISOString().slice(0, 10))
  const [cfCode, setCfCode] = useState('')
  const [cfName, setCfName] = useState('')
  const [cfAmount, setCfAmount] = useState('')
  const [cfNote, setCfNote] = useState('')
  const [savingCf, setSavingCf] = useState(false)

  // #5 底层重仓股穿透
  const [lookthrough, setLookthrough] = useState<LookthroughResponse | null>(null)
  const [lookthroughLoading, setLookthroughLoading] = useState(false)

  // #6 云端自选观察池
  const [watchlist, setWatchlist] = useState<WatchlistItemView[]>([])
  const [watchlistLoading, setWatchlistLoading] = useState(false)
  const [watchCode, setWatchCode] = useState('')
  const [watchName, setWatchName] = useState('')
  const [watchTargetPrice, setWatchTargetPrice] = useState('')
  const [watchNote, setWatchNote] = useState('')
  const [watchAutoAlert, setWatchAutoAlert] = useState(true)
  const [savingWatch, setSavingWatch] = useState(false)
  const [disabledAlertPrompt, setDisabledAlertPrompt] = useState<{
    alertId: number | null
    code: string
    priceText: string
    message: string
    externalPushNote: string | null
  } | null>(null)
  const [enablingDisabledAlert, setEnablingDisabledAlert] = useState(false)

  // #8 巨潮官方公告防雷雷达
  const weeklyAiTask = useBackgroundTask<WeeklyReviewView>(PORTFOLIO_WEEKLY_AI_TASK)
  const annRefreshTask = useBackgroundTask<AnnouncementRadarResponse>(PORTFOLIO_ANN_REFRESH_TASK)
  const [announcements, setAnnouncements] = useState<AnnouncementRadarResponse | null>(
    () => (annRefreshTask?.status === 'success' ? (annRefreshTask.data ?? null) : null),
  )
  const [annLoadingState, setAnnLoadingState] = useState(false)
  const annLoading = annLoadingState || annRefreshTask?.status === 'running'

  // 条件预警表单
  const [alertCode, setAlertCode] = useState<string>('')
  const [alertCond, setAlertCond] = useState<string>('PRICE_BELOW')
  const [alertThreshold, setAlertThreshold] = useState<string>('')
  const [alertNote, setAlertNote] = useState<string>('')
  const [savingAlert, setSavingAlert] = useState(false)

  // 自动交易流水清理勾选状态
  const [selectedTradeIds, setSelectedTradeIds] = useState<number[]>([])
  const [deletingTrades, setDeletingTrades] = useState(false)

  // What-If 调仓沙盘
  const [deltaSharesByCode, setDeltaSharesByCode] = useState<Record<string, number>>({})
  const [newEtfCode, setNewEtfCode] = useState<string>('512890')
  const [newEtfAmount, setNewEtfAmount] = useState<string>('')
  const [simResult, setSimResult] = useState<WhatIfComparisonView | null>(null)
  const [simulating, setSimulating] = useState(false)

  // 周度复盘报告（ADR-031）
  const [weeklyData, setWeeklyData] = useState<WeeklyReviewView | null>(
    () => (weeklyAiTask?.status === 'success' ? (weeklyAiTask.data ?? null) : null),
  )
  const [weeklyLoadingState, setWeeklyLoadingState] = useState(false)
  const weeklyLoading = weeklyLoadingState || weeklyAiTask?.status === 'running'
  const [weeklyPushing, setWeeklyPushing] = useState(false)

  useEffect(() => {
    if (weeklyAiTask?.status === 'success' && weeklyAiTask.data) {
      setWeeklyData(weeklyAiTask.data)
    }
  }, [weeklyAiTask?.status, weeklyAiTask?.runId, weeklyAiTask?.data])

  useEffect(() => {
    if (annRefreshTask?.status === 'success' && annRefreshTask.data) {
      setAnnouncements(annRefreshTask.data)
    }
  }, [annRefreshTask?.status, annRefreshTask?.runId, annRefreshTask?.data])

  const loadWeeklyReview = useCallback(
    async (useAi = false) => {
      onError('')
      if (useAi) {
        try {
          const res = await runBackgroundTask<WeeklyReviewView>({
            key: PORTFOLIO_WEEKLY_AI_TASK,
            title: '我的持仓 · 生成 AI 复盘周报',
            route: '/portfolio',
            detail: '正在汇总本周盈亏归因、调仓记录并由 DeepSeek 生成深度复盘',
            executor: () => fetchPortfolioWeeklyReview(true),
            summarize: data => (data.aiGenerated ? 'DeepSeek 本周深度实盘复盘周报已生成' : '本周规则版复盘周报已生成'),
          })
          setWeeklyData(res)
          onNotify(res.aiGenerated ? 'DeepSeek 已生成本周深度实盘复盘周报' : '已生成本周规则版实盘复盘周报')
        } catch (err) {
          onError(err instanceof Error ? err.message : '加载实盘周报失败')
        }
        return
      }
      setWeeklyLoadingState(true)
      try {
        const res = await fetchPortfolioWeeklyReview(false)
        setWeeklyData(res)
      } catch (err) {
        onError(err instanceof Error ? err.message : '加载实盘周报失败')
      } finally {
        setWeeklyLoadingState(false)
      }
    },
    [onError, onNotify],
  )

  useEffect(() => {
    if (tab === 'weekly' && !weeklyData && !weeklyLoading) {
      void loadWeeklyReview(false)
    }
  }, [tab, weeklyData, weeklyLoading, loadWeeklyReview])

  const loadLookthrough = useCallback(async () => {
    setLookthroughLoading(true)
    try {
      setLookthrough(await fetchPortfolioLookthrough())
    } catch (err) {
      onError(err instanceof Error ? err.message : '加载底层重仓股穿透失败')
    } finally {
      setLookthroughLoading(false)
    }
  }, [onError])

  const loadWatchlist = useCallback(async () => {
    setWatchlistLoading(true)
    try {
      setWatchlist(await fetchPortfolioWatchlist())
    } catch {
      // 容错不打断主页面
    } finally {
      setWatchlistLoading(false)
    }
  }, [])

  const loadAnnouncements = useCallback(
    async (refresh = false) => {
      onError('')
      if (refresh) {
        try {
          const res = await runBackgroundTask<AnnouncementRadarResponse>({
            key: PORTFOLIO_ANN_REFRESH_TASK,
            title: '我的持仓 · 同步巨潮官方公告',
            route: '/portfolio',
            detail: '正在拉取持仓个股、云端自选与 ETF 穿透头号重仓股近 30 天官方公告',
            executor: () => fetchPortfolioAnnouncements(30, true),
            summarize: data => `已更新 ${data.totalCount} 条官方公告（高危防雷 ${data.riskAlertCount} 条）`,
          })
          setAnnouncements(res)
          onNotify(res.note)
        } catch (err) {
          onError(err instanceof Error ? err.message : '加载巨潮官方公告失败')
        }
        return
      }
      setAnnLoadingState(true)
      try {
        const res = await fetchPortfolioAnnouncements(30, false)
        setAnnouncements(res)
      } catch (err) {
        onError(err instanceof Error ? err.message : '加载巨潮官方公告失败')
      } finally {
        setAnnLoadingState(false)
      }
    },
    [onError, onNotify],
  )

  useEffect(() => {
    void loadWatchlist()
  }, [loadWatchlist, refreshTick])

  useEffect(() => {
    if (tab === 'lookthrough' && !lookthrough && !lookthroughLoading) {
      void loadLookthrough()
    }
    if (tab === 'announcements' && !announcements && !annLoading) {
      void loadAnnouncements(false)
    }
  }, [tab, lookthrough, lookthroughLoading, loadLookthrough, announcements, annLoading, loadAnnouncements])

  async function handleAddWatchlist(e: React.FormEvent) {
    e.preventDefault()
    const cleanCode = watchCode.trim()
    if (!/^[01345689]\d{5}$/.test(cleanCode)) {
      onError('请输入 6 位有效 A 股或 ETF 代码')
      return
    }
    const targetNum = watchTargetPrice.trim() ? Number(watchTargetPrice) : null
    if (targetNum !== null && (!Number.isFinite(targetNum) || targetNum <= 0)) {
      onError('心理击球价需为正数')
      return
    }
    setSavingWatch(true)
    setDisabledAlertPrompt(null)
    onError('')
    try {
      const wantAlert = Boolean(watchAutoAlert && targetNum)
      const list = await upsertPortfolioWatchlist({
        rawCode: cleanCode,
        name: watchName.trim() || undefined,
        note: watchNote.trim() || undefined,
        targetBuyPrice: targetNum,
        createPriceAlert: wantAlert,
      })
      setWatchlist(list)
      setWatchCode('')
      setWatchName('')
      setWatchTargetPrice('')
      setWatchNote('')

      if (!wantAlert) {
        onNotify(`已将 ${cleanCode} 加入云端自选观察池`)
      } else {
        const savedItem = list.find((w) => w.rawCode.toUpperCase() === cleanCode.toUpperCase())
        const status = savedItem?.priceAlertStatus
        const pushSuffix =
          savedItem?.externalPushReady === false && savedItem.externalPushNote
            ? `（${savedItem.externalPushNote}）`
            : ''
        if (status === 'CREATED') {
          onNotify(`已将 ${cleanCode} 加入云端自选，并创建现价跌破 ¥${targetNum} 到价提醒${pushSuffix}`)
          await loadAnalytics()
        } else if (status === 'ALREADY_ACTIVE') {
          onNotify(`已将 ${cleanCode} 保存至云端自选（¥${targetNum} 已有生效中的到价提醒，无需重复创建）${pushSuffix}`)
          await loadAnalytics()
        } else if (status === 'EXISTING_DISABLED') {
          setDisabledAlertPrompt({
            alertId: savedItem?.priceAlertId ?? null,
            code: cleanCode,
            priceText: `¥${targetNum}`,
            message:
              savedItem?.priceAlertMessage ||
              `击球价 ¥${targetNum} 已保存，但该价位已存在一条已停用的提醒，目前不会触发通知。`,
            externalPushNote:
              savedItem?.externalPushReady === false ? (savedItem.externalPushNote ?? null) : null,
          })
          await loadAnalytics()
        } else {
          onError(
            savedItem?.priceAlertMessage ||
              `${cleanCode} 已加入云端自选，但到价提醒创建失败，请前往「预警闹钟」手动核对`,
          )
        }
      }
    } catch (err) {
      onError(err instanceof Error ? err.message : '保存自选标的失败')
    } finally {
      setSavingWatch(false)
    }
  }

  async function handleEnableDisabledWatchAlert() {
    if (!disabledAlertPrompt?.alertId || enablingDisabledAlert) return
    setEnablingDisabledAlert(true)
    onError('')
    try {
      await togglePortfolioAlert(disabledAlertPrompt.alertId, true)
      const pushSuffix = disabledAlertPrompt.externalPushNote
        ? `（${disabledAlertPrompt.externalPushNote}）`
        : ''
      onNotify(`已重新启用 ${disabledAlertPrompt.code} 在 ${disabledAlertPrompt.priceText} 的到价提醒${pushSuffix}`)
      setDisabledAlertPrompt(null)
      await loadAnalytics()
    } catch (err) {
      onError(err instanceof Error ? err.message : '重新启用提醒失败，请稍后重试')
    } finally {
      setEnablingDisabledAlert(false)
    }
  }

  async function handleMigrateLocalWatchlist() {
    const localCodes = readWatchlistEtfs(user?.id)
    if (localCodes.length === 0) {
      onNotify('当前浏览器暂无旧本地自选 ETF 记录需要迁移')
      return
    }
    setSavingWatch(true)
    try {
      const list = await batchSyncPortfolioWatchlist(localCodes.map((c) => ({ rawCode: c, assetType: 'ETF' })))
      setWatchlist(list)
      onNotify(`已将浏览器本地 ${localCodes.length} 只自选 ETF 同步上云`)
    } catch (err) {
      onError(err instanceof Error ? err.message : '同步本地自选失败')
    } finally {
      setSavingWatch(false)
    }
  }

  async function handleDeleteWatchlist(code: string) {
    try {
      const list = await deletePortfolioWatchlist(code)
      setWatchlist(list)
      onNotify(`已从云端自选移出 ${code}`)
    } catch (err) {
      onError(err instanceof Error ? err.message : '移除自选失败')
    }
  }

  async function handlePushWeekly() {
    setWeeklyPushing(true)
    onError('')
    try {
      const res = await pushPortfolioWeeklyReview()
      const totalCh = (res.sentChannels ?? 0) + (res.failedChannels ?? 0)
      onNotify(`实盘复盘周报已推送（成功 ${res.sentChannels}/${totalCh} 个渠道）`)
    } catch (err) {
      onError(err instanceof Error ? err.message : '推送实盘周报失败')
    } finally {
      setWeeklyPushing(false)
    }
  }

  const loadAnalytics = useCallback(async () => {
    setLoading(true)
    try {
      const data = await fetchPortfolioAnalytics(90)
      setAnalytics(data)
    } catch {
      // 容错不打断主页面
    } finally {
      setLoading(false)
    }
  }, [])

  useEffect(() => {
    loadAnalytics()
  }, [loadAnalytics, refreshTick])

  useEffect(() => {
    if (!alertCode && holdings.length > 0) {
      setAlertCode(holdings[0].rawCode)
    }
  }, [holdings, alertCode])

  useEffect(() => {
    const validIds = new Set((analytics?.tradeLogs ?? []).map((t) => t.id))
    setSelectedTradeIds((prev) => prev.filter((id) => validIds.has(id)))
  }, [analytics?.tradeLogs])

  async function handleDeleteSingleTrade(id: number, label: string) {
    if (readOnly || deletingTrades) return
    setDeletingTrades(true)
    onError('')
    try {
      await deletePortfolioTradeLog(id)
      setWeeklyData(null)
      onNotify(`已删除误判流水：${label}`)
      await loadAnalytics()
    } catch (err) {
      onError(err instanceof Error ? err.message : '删除交易流水失败')
    } finally {
      setDeletingTrades(false)
    }
  }

  async function handleDeleteSelectedTrades() {
    if (readOnly || deletingTrades || selectedTradeIds.length === 0) return
    if (!window.confirm(`确认删除已勾选的 ${selectedTradeIds.length} 条交易流水吗？删除后不会影响当前持仓。`)) {
      return
    }
    setDeletingTrades(true)
    onError('')
    try {
      const removed = await deletePortfolioTradeLogs({ ids: selectedTradeIds })
      setSelectedTradeIds([])
      setWeeklyData(null)
      onNotify(`已批量删除 ${removed} 条交易流水`)
      await loadAnalytics()
    } catch (err) {
      onError(err instanceof Error ? err.message : '批量删除交易流水失败')
    } finally {
      setDeletingTrades(false)
    }
  }

  async function handleClearDateTrades(dateStr: string, count: number) {
    if (readOnly || deletingTrades) return
    if (!window.confirm(`确认清空 ${dateStr} 当天的全部 ${count} 条交易流水吗？仅清理流水记录，不会改动当前持仓。`)) {
      return
    }
    setDeletingTrades(true)
    onError('')
    try {
      const removed = await deletePortfolioTradeLogs({ date: dateStr })
      setSelectedTradeIds([])
      setWeeklyData(null)
      onNotify(`已清空 ${dateStr} 的 ${removed} 条交易流水`)
      await loadAnalytics()
    } catch (err) {
      onError(err instanceof Error ? err.message : '清空当日流水失败')
    } finally {
      setDeletingTrades(false)
    }
  }

  async function handleClearAllTrades() {
    if (readOnly || deletingTrades) return
    if (!window.confirm('确认清空全部自动交易流水吗？仅清空流水记录，不会影响您当前的云端持仓。')) {
      return
    }
    setDeletingTrades(true)
    onError('')
    try {
      const removed = await deletePortfolioTradeLogs({ clearAll: true })
      setSelectedTradeIds([])
      setWeeklyData(null)
      onNotify(`已清空全部 ${removed} 条交易流水`)
      await loadAnalytics()
    } catch (err) {
      onError(err instanceof Error ? err.message : '清空全部流水失败')
    } finally {
      setDeletingTrades(false)
    }
  }

  const loadDiscipline = useCallback(async () => {
    setDisciplineLoading(true)
    try {
      const res = await fetchPortfolioDiscipline()
      setDiscipline(res)
    } catch (err) {
      onError(err instanceof Error ? err.message : '加载实盘交易纪律与账本失败')
    } finally {
      setDisciplineLoading(false)
    }
  }, [onError])

  useEffect(() => {
    if (tab === 'discipline' && !discipline && !disciplineLoading) {
      void loadDiscipline()
    }
  }, [tab, discipline, disciplineLoading, loadDiscipline])

  async function handleSavePlan(e: React.FormEvent) {
    e.preventDefault()
    if (!planCode.trim()) return
    const h = holdings.find(x => x.rawCode === planCode.trim())
    setSavingPlan(true)
    onError('')
    try {
      const next = await upsertPortfolioHoldingPlan({
        rawCode: planCode.trim(),
        name: h?.name || planCode.trim(),
        thesis: planThesis.trim() || undefined,
        addStepPct: Number(planStepPct) || 8,
        minAddIntervalDays: Number(planCoolDays) || 5,
        maxWeightPct: planMaxW.trim() ? Number(planMaxW) : null,
      })
      setDiscipline(next)
      setPlanThesis('')
      onNotify(`已保存 ${h?.name || planCode} 的交易纪律计划与冷静期规则`)
    } catch (err) {
      onError(err instanceof Error ? err.message : '保存交易纪律计划失败')
    } finally {
      setSavingPlan(false)
    }
  }

  async function handleAddCashflow(e: React.FormEvent) {
    e.preventDefault()
    const amt = Number(cfAmount)
    if (!Number.isFinite(amt) || amt === 0) {
      onError('请输入非零金额（已实现盈亏支持负值表示止损）')
      return
    }
    setSavingCf(true)
    onError('')
    try {
      const next = await addPortfolioCashflow({
        flowDate: cfDate || undefined,
        flowType: cfType,
        rawCode: cfCode.trim() || undefined,
        name: cfName.trim() || undefined,
        amount: amt,
        note: cfNote.trim() || undefined,
      })
      setDiscipline(next)
      setCfAmount('')
      setCfNote('')
      onNotify('已登记实盘资金/分红/已实现盈亏账本记录')
    } catch (err) {
      onError(err instanceof Error ? err.message : '登记账本记录失败')
    } finally {
      setSavingCf(false)
    }
  }

  async function handleDeleteCashflow(id: number) {
    if (readOnly) return
    try {
      const next = await deletePortfolioCashflow(id)
      setDiscipline(next)
      onNotify('已删除该条账本记录')
    } catch (err) {
      onError(err instanceof Error ? err.message : '删除账本记录失败')
    }
  }

  const buildNavChartOption = useCallback(
    (colors: ChartColors) => {
      const curve = analytics?.navCurve ?? []
      const dates = curve.map((p) => p.tradeDate.slice(5))
      return {
        tooltip: { trigger: 'axis' as const },
        legend: {
          data: ['我的实盘收益率(%)', '沪深300基准(%)'],
          bottom: 0,
          textStyle: { color: colors.muted },
        },
        grid: { left: 48, right: 20, top: 20, bottom: 36 },
        xAxis: { type: 'category' as const, data: dates, axisLabel: { color: colors.muted } },
        yAxis: {
          type: 'value' as const,
          axisLabel: { formatter: '{value}%', color: colors.muted },
          splitLine: { lineStyle: { color: colors.border, opacity: 0.45 } },
        },
        series: [
          {
            name: '我的实盘收益率(%)',
            type: 'line' as const,
            smooth: true,
            data: curve.map((p) => p.portfolioCumReturnPct),
            itemStyle: { color: colors.teal },
            lineStyle: { width: 2.5, color: colors.teal },
            symbolSize: 6,
          },
          {
            name: '沪深300基准(%)',
            type: 'line' as const,
            smooth: true,
            data: curve.map((p) => p.csi300CumReturnPct),
            itemStyle: { color: colors.accent },
            lineStyle: { width: 2, type: 'dashed' as const, color: colors.accent },
            symbolSize: 5,
          },
        ],
      }
    },
    [analytics],
  )

  async function handleCreateAlert(e: React.FormEvent) {
    e.preventDefault()
    const num = Number(alertThreshold)
    if (!alertCode.trim() || !Number.isFinite(num)) {
      onError('请选择标的并输入有效的触发阈值数字')
      return
    }
    const matched = holdings.find((h) => h.rawCode === alertCode.trim())
    setSavingAlert(true)
    onError('')
    try {
      await createPortfolioAlert({
        rawCode: alertCode.trim(),
        name: matched?.name || alertCode.trim(),
        conditionType: alertCond,
        thresholdValue: num,
        note: alertNote.trim() || undefined,
      })
      setAlertThreshold('')
      setAlertNote('')
      onNotify('已添加单标的条件预警闹钟，盘中命中将自动推送提醒')
      await loadAnalytics()
    } catch (err) {
      onError(err instanceof Error ? err.message : '创建预警失败')
    } finally {
      setSavingAlert(false)
    }
  }

  async function handleToggleAlert(id: number, enabled: boolean) {
    try {
      await togglePortfolioAlert(id, enabled)
      await loadAnalytics()
    } catch (err) {
      onError(err instanceof Error ? err.message : '切换预警失败')
    }
  }

  async function handleDeleteAlert(id: number) {
    try {
      await deletePortfolioAlert(id)
      onNotify('已移除该条件预警')
      await loadAnalytics()
    } catch (err) {
      onError(err instanceof Error ? err.message : '删除预警失败')
    }
  }

  async function handleRunWhatIf() {
    const adjs: WhatIfAdjustment[] = []
    for (const [code, delta] of Object.entries(deltaSharesByCode)) {
      if (delta && delta !== 0) {
        adjs.push({ rawCode: code, deltaShares: delta })
      }
    }
    const buyAmt = Number(newEtfAmount)
    if (newEtfCode && Number.isFinite(buyAmt) && buyAmt > 0) {
      const preset = QUICK_ADD_ETFS.find((e) => e.code === newEtfCode)
      adjs.push({
        rawCode: newEtfCode,
        name: preset?.name,
        assetGroup: preset?.group,
        deltaAmountYuan: buyAmt,
      })
    }
    if (adjs.length === 0) {
      onError('请先调整至少一只持仓的增减份额，或填写拟新买入 ETF 金额')
      return
    }
    setSimulating(true)
    onError('')
    try {
      const res = await simulatePortfolioWhatIf(adjs)
      setSimResult(res)
    } catch (err) {
      onError(err instanceof Error ? err.message : '模拟推演失败')
    } finally {
      setSimulating(false)
    }
  }

  const triggeredCount = (analytics?.alerts ?? []).filter((a) => a.currentlyTriggered).length

  return (
    <section className="pf-card pf-analytics-card" aria-label="实盘复盘、交易流水、条件预警与调仓沙盘">
      <div className="pf-card-head">
        <div>
          <h3 className="pf-card-title">实盘复盘中心 · 净值曲线 / 自动流水 / 条件预警 / 调仓沙盘</h3>
          <p className="pf-kpi-sub">
            每日收盘自动留存账户净值与沪深300基准对比，同花顺每次同步自动识别加减仓流水，下单前可用沙盘推演相关系数与攻守变化。
          </p>
        </div>
        <div className="pf-analytics-tabs">
          <button type="button" className={`pf-tab-btn ${tab === 'nav' ? 'active' : ''}`} onClick={() => setTab('nav')}>
            净值曲线与归因
          </button>
          <button type="button" className={`pf-tab-btn ${tab === 'lookthrough' ? 'active' : ''}`} onClick={() => setTab('lookthrough')}>
            底层重仓穿透
          </button>
          <button type="button" className={`pf-tab-btn ${tab === 'watchlist' ? 'active' : ''}`} onClick={() => setTab('watchlist')}>
            云端自选池（{watchlist.length}）
          </button>
          <button type="button" className={`pf-tab-btn ${tab === 'announcements' ? 'active' : ''}`} onClick={() => setTab('announcements')}>
            巨潮公告防雷
            {(announcements?.riskAlertCount ?? 0) > 0 && (
              <span className="pf-alert-dot-badge">{announcements?.riskAlertCount} 雷</span>
            )}
          </button>
          <button type="button" className={`pf-tab-btn ${tab === 'trades' ? 'active' : ''}`} onClick={() => setTab('trades')}>
            自动交易流水（{analytics?.tradeLogs.length ?? 0}）
          </button>
          <button type="button" className={`pf-tab-btn ${tab === 'alerts' ? 'active' : ''}`} onClick={() => setTab('alerts')}>
            条件预警闹钟（{analytics?.alerts.length ?? 0}）
            {triggeredCount > 0 && <span className="pf-alert-dot-badge">{triggeredCount} 触发</span>}
          </button>
          <button type="button" className={`pf-tab-btn ${tab === 'whatif' ? 'active' : ''}`} onClick={() => setTab('whatif')}>
            调仓沙盘推演
          </button>
          <button type="button" className={`pf-tab-btn ${tab === 'weekly' ? 'active' : ''}`} onClick={() => setTab('weekly')}>
            周度复盘周报
          </button>
          <button type="button" className={`pf-tab-btn ${tab === 'discipline' ? 'active' : ''}`} onClick={() => setTab('discipline')}>
            交易纪律与账本
          </button>
        </div>
      </div>

      {/* Tab 1: 净值曲线 vs 沪深300 & 盈亏归因 */}
      {tab === 'nav' && (
        <div className="pf-an-pane">
          {loading && !analytics ? (
            <div className="pf-empty">正在加载实盘净值复盘数据…</div>
          ) : (
            <>
              <div className="pf-an-kpi-row">
                <div className="pf-an-mini-kpi">
                  <span>区间累计收益估算</span>
                  <strong className={`tabular-nums ${(analytics?.latestPortfolioReturnPct ?? 0) >= 0 ? 'pf-up' : 'pf-down'}`}>
                    {signedPct(analytics?.latestPortfolioReturnPct)}
                  </strong>
                </div>
                <div className="pf-an-mini-kpi">
                  <span>同期沪深300基准</span>
                  <strong className="tabular-nums">{signedPct(analytics?.latestCsi300ReturnPct)}</strong>
                </div>
                <div className="pf-an-mini-kpi">
                  <span>跑赢 / 跑输大盘（超额）</span>
                  <strong className={`tabular-nums ${(analytics?.latestExcessReturnPct ?? 0) >= 0 ? 'pf-up' : 'pf-down'}`}>
                    {signedPct(analytics?.latestExcessReturnPct)}
                  </strong>
                </div>
                <div className="pf-an-mini-kpi">
                  <span>记录区间最大回撤</span>
                  <strong className="tabular-nums pf-down">{signedPct(analytics?.maxDrawdownPct)}</strong>
                </div>
                <div className="pf-an-mini-kpi">
                  <span>已沉淀净值天数</span>
                  <strong className="tabular-nums">{analytics?.snapshotDays ?? 0} 天</strong>
                </div>
              </div>

              <p className="pf-kpi-sub">仅展示连续有效的收盘区间，调仓缺少实际成交明细或快照断档时重设起点。基准为 510300，缺价时对应超额留空。</p>
              {(analytics?.navCurve.length ?? 0) >= 1 ? (
                <div className="pf-an-chart-wrap">
                  <EChart
                    buildOption={buildNavChartOption}
                    theme={theme}
                    height={260}
                    ariaLabel="个人实盘与沪深300收益率对比曲线"
                  />
                  {(analytics?.navCurve.length ?? 0) < 2 && (
                    <p className="pf-kpi-sub" style={{ textAlign: 'center', marginTop: 6 }}>
                      当前区间只有一个有效收盘点，累计两个连续交易日后可查看区间变化。
                    </p>
                  )}
                </div>
              ) : (
                <div className="pf-empty">导入持仓后将自动每日 15:20 留存净值快照并对比沪深 300 收益曲线。</div>
              )}

              {/* 单标的累计盈亏贡献排行 */}
              {analytics && analytics.pnlContributions.length > 0 && (
                <div>
                  <h4 className="pf-sub-heading">单只持仓累计盈亏贡献排行（一目了然谁赚谁亏）</h4>
                  <div className="pf-contrib-list">
                    {analytics.pnlContributions.map((c) => (
                      <div key={c.rawCode} className="pf-contrib-row">
                        <div className="pf-contrib-name">
                          <Link to={instrumentDetailPath(c.rawCode, canSeeCodeLookup)} className="pf-code-link">
                            <strong>{c.name}</strong>
                          </Link>
                          <span className="pf-kpi-sub tabular-nums">
                            {c.rawCode} · 占比 {c.weightPct?.toFixed(1)}%
                          </span>
                        </div>
                        <div className={`pf-contrib-val tabular-nums ${c.pnlAmount >= 0 ? 'pf-up' : 'pf-down'}`}>
                          <strong>{signedMoney(c.pnlAmount)}</strong>
                          <span>（{signedPct(c.pnlPct)}）</span>
                        </div>
                      </div>
                    ))}
                  </div>
                </div>
              )}
            </>
          )}
        </div>
      )}

      {/* Tab 2: 同花顺同步自动 diff 交易流水 */}
      {tab === 'trades' && (
        <div className="pf-an-pane">
          {analytics && analytics.tradeLogs.length > 0 ? (
            <>
              {!readOnly && (() => {
                const latestDate = analytics.tradeLogs[0]?.tradeDate
                const latestDateCount = latestDate
                  ? analytics.tradeLogs.filter((x) => x.tradeDate === latestDate).length
                  : 0
                return (
                  <div className="pf-card-head" style={{ marginBottom: 10 }}>
                    <span className="pf-kpi-sub">
                      自动比对导入前后份额差异生成；若是分图导入或修正代码造成的误判流水，可直接清理（不影响当前持仓，避免污染净值归因与周报）。
                    </span>
                    <div style={{ display: 'flex', gap: 8, flexWrap: 'wrap', flexShrink: 0 }}>
                      {selectedTradeIds.length > 0 && (
                        <button
                          type="button"
                          className="pf-btn pf-btn-sm pf-btn-danger"
                          disabled={deletingTrades}
                          onClick={() => void handleDeleteSelectedTrades()}
                        >
                          删除已选 ({selectedTradeIds.length})
                        </button>
                      )}
                      {latestDate && latestDateCount > 0 && (
                        <button
                          type="button"
                          className="pf-btn pf-btn-sm"
                          disabled={deletingTrades}
                          onClick={() => void handleClearDateTrades(latestDate, latestDateCount)}
                        >
                          清空 {latestDate} 流水 ({latestDateCount})
                        </button>
                      )}
                      <button
                        type="button"
                        className="pf-btn pf-btn-sm pf-btn-danger"
                        disabled={deletingTrades}
                        onClick={() => void handleClearAllTrades()}
                      >
                        清空全部
                      </button>
                    </div>
                  </div>
                )
              })()}
              <div className="pf-table-wrap">
                <table className="pf-table">
                  <thead>
                    <tr>
                      {!readOnly && (
                        <th style={{ width: 34 }}>
                          <input
                            type="checkbox"
                            aria-label="全选当前交易流水"
                            checked={
                              analytics.tradeLogs.length > 0 &&
                              selectedTradeIds.length === analytics.tradeLogs.length
                            }
                            onChange={(e) =>
                              setSelectedTradeIds(
                                e.target.checked ? analytics.tradeLogs.map((t) => t.id) : [],
                              )
                            }
                          />
                        </th>
                      )}
                      <th>日期</th>
                      <th>标的</th>
                      <th>变动类型</th>
                      <th className="pf-num">份额变动</th>
                      <th className="pf-num">前后份额</th>
                      <th className="pf-num">参考均价 / 估算额</th>
                      <th>来源与摘要</th>
                      {!readOnly && <th className="pf-num">操作</th>}
                    </tr>
                  </thead>
                  <tbody>
                    {analytics.tradeLogs.map((t) => (
                      <tr key={t.id}>
                        {!readOnly && (
                          <td>
                            <input
                              type="checkbox"
                              aria-label={`选择 ${t.name} ${t.actionLabel}`}
                              checked={selectedTradeIds.includes(t.id)}
                              onChange={(e) =>
                                setSelectedTradeIds((prev) =>
                                  e.target.checked ? [...prev, t.id] : prev.filter((id) => id !== t.id),
                                )
                              }
                            />
                          </td>
                        )}
                        <td className="tabular-nums">{t.tradeDate}</td>
                        <td>
                          <strong>{t.name}</strong> <span className="pf-kpi-sub">{t.rawCode}</span>
                        </td>
                        <td>
                          <span className={`pf-tag ${t.deltaShares > 0 ? 'pf-tag-high' : 'pf-tag-low'}`}>
                            {t.actionLabel}
                          </span>
                        </td>
                        <td className={`pf-num tabular-nums ${t.deltaShares > 0 ? 'pf-up' : 'pf-down'}`}>
                          {t.deltaShares > 0 ? `+${t.deltaShares}` : t.deltaShares}
                        </td>
                        <td className="pf-num tabular-nums">
                          {t.beforeShares} → {t.afterShares}
                        </td>
                        <td className="pf-num tabular-nums">
                          {t.refPrice != null ? `¥${t.refPrice.toFixed(3)}` : '--'}
                          <div className="pf-kpi-sub">{t.estAmount != null ? `≈¥${t.estAmount.toFixed(0)}` : ''}</div>
                        </td>
                        <td className="pf-kpi-sub">
                          [{t.syncSource}] {t.note}
                        </td>
                        {!readOnly && (
                          <td className="pf-num">
                            <button
                              type="button"
                              className="pf-btn pf-btn-sm pf-btn-danger"
                              disabled={deletingTrades}
                              onClick={() => void handleDeleteSingleTrade(t.id, `${t.name} ${t.actionLabel}`)}
                            >
                              删除
                            </button>
                          </td>
                        )}
                      </tr>
                    ))}
                  </tbody>
                </table>
              </div>
            </>
          ) : (
            <div className="pf-empty">
              暂无自动交易变动记录。每次您从同花顺重新导入持仓或手工增删份额时，系统会自动比对前后差异并生成加仓/减仓/清仓流水，无需手工记账。
            </div>
          )}
        </div>
      )}

      {/* Tab 3: 单标的条件预警闹钟 */}
      {tab === 'alerts' && (
        <div className="pf-an-pane">
          {!readOnly && (
            <form className="pf-alert-form" onSubmit={handleCreateAlert}>
              <select
                className="pf-input"
                value={alertCode}
                onChange={(e) => setAlertCode(e.target.value)}
                aria-label="选择预警标的"
              >
                {holdings.length > 0 && (
                  <optgroup label="我的实盘持仓">
                    {holdings.map((h) => (
                      <option key={`h-${h.rawCode}`} value={h.rawCode}>
                        {h.name}（{h.rawCode} · 现价 {h.livePrice?.toFixed(3) ?? '--'}）
                      </option>
                    ))}
                  </optgroup>
                )}
                {watchlist.length > 0 && (
                  <optgroup label="云端自选观察池（未持仓也能到价提醒）">
                    {watchlist
                      .filter((w) => !holdings.some((h) => h.rawCode === w.rawCode))
                      .map((w) => (
                        <option key={`w-${w.rawCode}`} value={w.rawCode}>
                          [自选] {w.name}（{w.rawCode} · 现价 {w.livePrice?.toFixed(3) ?? '--'}）
                        </option>
                      ))}
                  </optgroup>
                )}
              </select>
              <select
                className="pf-input"
                value={alertCond}
                onChange={(e) => {
                  const next = e.target.value
                  setAlertCond(next)
                  if (next === 'RECLAIM_MA20' && !alertThreshold.trim()) {
                    setAlertThreshold('0')
                  }
                }}
                aria-label="选择预警条件"
              >
                {CONDITION_OPTIONS.map((c) => (
                  <option key={c.key} value={c.key}>
                    {c.label}
                  </option>
                ))}
              </select>
              <input
                type="number"
                step="0.001"
                className="pf-input"
                placeholder={
                  alertCond === 'RECLAIM_MA20'
                    ? '偏离%（0 = 站回 MA20 即提醒）'
                    : '触发阈值（如 0.85 或 15）'
                }
                value={alertThreshold}
                onChange={(e) => setAlertThreshold(e.target.value)}
                required
              />
              <input
                type="text"
                className="pf-input"
                placeholder="备注纪律（如：跌破则分批补底仓）"
                value={alertNote}
                onChange={(e) => setAlertNote(e.target.value)}
              />
              <button type="submit" className="pf-btn pf-btn-primary" disabled={savingAlert || (holdings.length === 0 && watchlist.length === 0)}>
                {savingAlert ? '保存中…' : '+ 添加条件预警'}
              </button>
            </form>
          )}

          {analytics && analytics.alerts.length > 0 ? (
            <div className="pf-alert-grid">
              {analytics.alerts.map((a) => (
                <div key={a.id} className={`pf-alert-card ${a.currentlyTriggered ? 'is-triggered' : ''}`}>
                  <div className="pf-alert-card-head">
                    <div>
                      <strong>{a.name}</strong> <span className="pf-kpi-sub">{a.rawCode}</span>
                    </div>
                    <span className={`pf-tag ${a.currentlyTriggered ? 'pf-tag-high' : 'pf-tag-neutral'}`}>
                      {a.currentlyTriggered ? '已触达阈值' : a.enabled ? '盘中监控中' : '已暂停'}
                    </span>
                  </div>
                  <div className="pf-alert-rule">
                    {a.conditionLabel} <strong>{a.thresholdValue}</strong> · {a.statusText}
                  </div>
                  {a.note && <div className="pf-kpi-sub">备注：{a.note}</div>}
                  {!readOnly && (
                    <div className="pf-alert-actions">
                      <button
                        type="button"
                        className="pf-btn pf-btn-sm"
                        onClick={() => handleToggleAlert(a.id, !a.enabled)}
                      >
                        {a.enabled ? '暂停' : '启用'}
                      </button>
                      <button
                        type="button"
                        className="pf-btn pf-btn-sm pf-btn-danger"
                        onClick={() => handleDeleteAlert(a.id)}
                      >
                        删除
                      </button>
                    </div>
                  )}
                </div>
              ))}
            </div>
          ) : (
            <div className="pf-empty">
              尚未设置单标的条件预警。支持同时给「已持仓」与「云端自选观察池」设现价跌破、IOPV 溢价回落等条件，工作日盘中每 5 分钟轻量自动巡检并推送。
            </div>
          )}
        </div>
      )}

      {/* Tab 4: What-If 调仓沙盘推演 */}
      {tab === 'whatif' && (
        <div className="pf-an-pane">
          <div className="pf-whatif-editor">
            <div className="pf-whatif-list">
              {holdings.map((h) => {
                const delta = deltaSharesByCode[h.rawCode] ?? 0
                return (
                  <div key={h.rawCode} className="pf-whatif-row">
                    <div className="pf-whatif-info">
                      <strong>{h.name}</strong>
                      <span className="pf-kpi-sub tabular-nums">
                        现持 {h.shares} 份 · 占比 {h.weightPct.toFixed(1)}%
                      </span>
                    </div>
                    <div className="pf-whatif-btns">
                      <button
                        type="button"
                        className="pf-btn pf-btn-sm"
                        onClick={() =>
                          setDeltaSharesByCode((p) => ({ ...p, [h.rawCode]: -Math.round(h.shares * 0.5) }))
                        }
                      >
                        减半
                      </button>
                      <button
                        type="button"
                        className="pf-btn pf-btn-sm"
                        onClick={() =>
                          setDeltaSharesByCode((p) => ({ ...p, [h.rawCode]: -h.shares }))
                        }
                      >
                        清仓
                      </button>
                      <button
                        type="button"
                        className="pf-btn pf-btn-sm"
                        onClick={() =>
                          setDeltaSharesByCode((p) => ({ ...p, [h.rawCode]: Math.round(h.shares * 0.3) }))
                        }
                      >
                        +30%
                      </button>
                      <input
                        type="number"
                        className="pf-input pf-whatif-input tabular-nums"
                        value={delta}
                        onChange={(e) =>
                          setDeltaSharesByCode((p) => ({ ...p, [h.rawCode]: Number(e.target.value) || 0 }))
                        }
                        aria-label={`${h.name}拟变动份额`}
                      />
                    </div>
                  </div>
                )
              })}
            </div>

            <div className="pf-whatif-add-bar">
              <span className="pf-kpi-sub">同时模拟新买入未持有 ETF（选填）：</span>
              <select className="pf-input" value={newEtfCode} onChange={(e) => setNewEtfCode(e.target.value)}>
                {QUICK_ADD_ETFS.map((e) => (
                  <option key={e.code} value={e.code}>
                    {e.name}（{e.code}）
                  </option>
                ))}
              </select>
              <input
                type="number"
                className="pf-input"
                placeholder="拟买入金额（元，如 5000）"
                value={newEtfAmount}
                onChange={(e) => setNewEtfAmount(e.target.value)}
              />
              <button
                type="button"
                className="pf-btn pf-btn-primary"
                disabled={simulating}
                onClick={handleRunWhatIf}
              >
                {simulating ? '推演计算中…' : '运行调仓沙盘对比'}
              </button>
              <button
                type="button"
                className="pf-btn"
                onClick={() => {
                  setDeltaSharesByCode({})
                  setNewEtfAmount('')
                  setSimResult(null)
                }}
              >
                重置
              </button>
            </div>
          </div>

          {simResult && (
            <div className="pf-whatif-result">
              <div className="pf-whatif-compare-grid">
                <div className="pf-whatif-box">
                  <h4>调仓前（现状）</h4>
                  <div>健康分：<strong className="tabular-nums">{simResult.before.healthScore}</strong></div>
                  <div>风格：<strong>{simResult.before.styleExposure.styleLabel}</strong></div>
                  <div className="pf-kpi-sub tabular-nums">
                    成长 {simResult.before.styleExposure.growthPct}% / 均衡 {simResult.before.styleExposure.balancedPct}% / 防守 {simResult.before.styleExposure.defensePct}%
                  </div>
                  <div>最高单标的占比：<strong className="tabular-nums">{simResult.before.maxSingleWeightPct}%（{simResult.before.topSingleName}）</strong></div>
                  <div>高相关持仓对（≥0.75）：<strong className="tabular-nums">{simResult.before.highCorrelationPairCount} 对</strong></div>
                </div>
                <div className="pf-whatif-box is-after">
                  <h4>
                    调仓后（模拟）
                    <span className={`pf-tag ${simResult.healthScoreDelta >= 0 ? 'pf-tag-low' : 'pf-tag-high'}`}>
                      健康分 {simResult.healthScoreDelta >= 0 ? `+${simResult.healthScoreDelta}` : simResult.healthScoreDelta}
                    </span>
                  </h4>
                  <div>健康分：<strong className="tabular-nums">{simResult.after.healthScore}</strong></div>
                  <div>风格：<strong>{simResult.after.styleExposure.styleLabel}</strong></div>
                  <div className="pf-kpi-sub tabular-nums">
                    成长 {simResult.after.styleExposure.growthPct}% / 均衡 {simResult.after.styleExposure.balancedPct}% / 防守 {simResult.after.styleExposure.defensePct}%
                  </div>
                  <div>最高单标的占比：<strong className="tabular-nums">{simResult.after.maxSingleWeightPct}%（{simResult.after.topSingleName}）</strong></div>
                  <div>高相关持仓对（≥0.75）：<strong className="tabular-nums">{simResult.after.highCorrelationPairCount} 对</strong></div>
                </div>
              </div>
              <ul className="pf-detail-list">
                {simResult.summaryNotes.map((n, i) => (
                  <li key={i}>{n}</li>
                ))}
              </ul>
            </div>
          )}
        </div>
      )}

      {/* Tab 5: 每周五实盘复盘周报 */}
      {tab === 'weekly' && (
        <div className="pf-an-pane">
          <div className="pf-card-head">
            <div>
              <h4 className="pf-sub-heading" style={{ margin: 0 }}>
                {weeklyData?.weekLabel || '本周实盘复盘周报'}
                {weeklyData?.aiGenerated && <span className="pf-tag pf-tag-low" style={{ marginLeft: 8 }}>✦ DeepSeek 精炼</span>}
              </h4>
              <span className="pf-kpi-sub">
                每个交易日周五 16:00 自动归档并推送至已绑定的推送渠道（含 TWR 防转账真实收益、调仓复盘与下周财经日程预警）
              </span>
            </div>
            <div style={{ display: 'flex', gap: 8, flexWrap: 'wrap' }}>
              <button
                type="button"
                className="pf-btn pf-btn-sm pf-btn-accent"
                disabled={weeklyLoading || readOnly}
                onClick={() => void loadWeeklyReview(true)}
              >
                {weeklyLoading ? '生成中…' : '✦ DeepSeek 深度润色周报'}
              </button>
              <button
                type="button"
                className="pf-btn pf-btn-sm pf-btn-primary"
                disabled={weeklyPushing || readOnly}
                onClick={() => void handlePushWeekly()}
              >
                {weeklyPushing ? '推送中…' : '立即推送本周周报'}
              </button>
            </div>
          </div>

          {weeklyLoading && !weeklyData ? (
            <div className="pf-empty">正在汇总本周 TWR 净值、盈亏贡献、调仓流水与下周重磅日程…</div>
          ) : weeklyData ? (
            <>
              <div className="pf-an-kpi-row">
                <div className="pf-an-mini-kpi">
                  <span>本周真实收益 (TWR)</span>
                  <strong className={`tabular-nums ${(weeklyData.weekReturnPct ?? 0) >= 0 ? 'pf-up' : 'pf-down'}`}>
                    {signedPct(weeklyData.weekReturnPct)}
                  </strong>
                </div>
                <div className="pf-an-mini-kpi">
                  <span>同期沪深300</span>
                  <strong className="tabular-nums">{signedPct(weeklyData.csi300WeekReturnPct)}</strong>
                </div>
                <div className="pf-an-mini-kpi">
                  <span>本周超额收益</span>
                  <strong className={`tabular-nums ${(weeklyData.excessReturnPct ?? 0) >= 0 ? 'pf-up' : 'pf-down'}`}>
                    {signedPct(weeklyData.excessReturnPct)}
                  </strong>
                </div>
                <div className="pf-an-mini-kpi">
                  <span>本周调仓笔数</span>
                  <strong className="tabular-nums">{weeklyData.weekTrades.length} 笔</strong>
                </div>
                <div className="pf-an-mini-kpi">
                  <span>当前健康分</span>
                  <strong className="tabular-nums">{weeklyData.healthScore} / 100</strong>
                </div>
              </div>

              <div className="pf-ai-box">
                <ReactMarkdown>{weeklyData.summaryMarkdown}</ReactMarkdown>
              </div>
              <p className="pf-kpi-sub">{weeklyData.disclaimer}</p>
            </>
          ) : (
            <div className="pf-empty">暂无周报数据，点击上方按钮即可生成本周复盘周报。</div>
          )}
        </div>
      )}

      {/* Tab 6: 持仓 ETF 底层重仓股穿透分析（ADR-034） */}
      {tab === 'lookthrough' && (
        <div className="pf-an-pane">
          <div className="pf-card-head">
            <div>
              <h4 className="pf-sub-heading" style={{ margin: 0 }}>
                ETF 底层前十大重仓股聚合穿透（零外呼）
              </h4>
              <span className="pf-kpi-sub">
                {lookthrough?.summaryNote || '合并穿透您所有持仓 ETF 与直持个股的底层成分权重，一眼看穿有没有买重同一批核心公司。'}
              </span>
            </div>
            <button type="button" className="pf-btn pf-btn-sm" disabled={lookthroughLoading} onClick={() => void loadLookthrough()}>
              {lookthroughLoading ? '穿透计算中…' : '重新穿透计算'}
            </button>
          </div>
          {lookthroughLoading && !lookthrough ? (
            <div className="pf-empty">正在聚合穿透各持仓 ETF 底层成分股…</div>
          ) : lookthrough && (lookthrough.topUnderlyings.length > 0 || (lookthrough.hiddenOverlaps?.length ?? 0) > 0) ? (
            <>
              {(lookthrough.hiddenOverlaps?.length ?? 0) > 0 && (
                <div className="pf-alerts-list" style={{ marginBottom: 14 }}>
                  {lookthrough.hiddenOverlaps!.map((ho) => (
                    <div key={`${ho.groupLabel}-${ho.holdingCodes.join('-')}`} className="pf-alert-item pf-alert-warn">
                      <div className="pf-alert-head">
                        <span className="pf-badge pf-badge-warn">隐性重叠提示</span>
                        <strong>
                          {ho.groupLabel} · 合计占比 {ho.combinedWeightPct.toFixed(1)}%
                          {ho.correlation60d != null ? ` · 近 60 日相关性 ${ho.correlation60d.toFixed(2)}` : ''}
                        </strong>
                      </div>
                      <p className="pf-alert-detail">
                        涉及持仓：{ho.holdingNames.map((n, i) => `${n}（${ho.holdingCodes[i] ?? ''}）`).join(' + ')}
                      </p>
                      <p className="pf-alert-suggest">{ho.reason}</p>
                    </div>
                  ))}
                </div>
              )}
              {lookthrough.topUnderlyings.length > 0 && (
                <>
              <div className="pf-an-kpi-row">
                <div className="pf-an-mini-kpi">
                  <span>已穿透持仓</span>
                  <strong className="tabular-nums">
                    {lookthrough.penetratedHoldingsCount} / {lookthrough.totalHoldingsCount} 只
                  </strong>
                </div>
                <div className="pf-an-mini-kpi">
                  <span>有数据的持仓市值占比</span>
                  <strong className="tabular-nums">{lookthrough.penetratedAssetsPct}%</strong>
                </div>
                <div className="pf-an-mini-kpi">
                  <span>已识别底层资产占比</span>
                  <strong className="tabular-nums">{lookthrough.identifiedAssetsPct}%</strong>
                </div>
                <div className="pf-an-mini-kpi">
                  <span>多只 ETF 重叠重仓股</span>
                  <strong className={`tabular-nums ${lookthrough.overlapStockCount > 0 ? 'pf-up' : ''}`}>
                    {lookthrough.overlapStockCount} 只
                  </strong>
                </div>
                <div className="pf-an-mini-kpi">
                  <span>已知最大重仓股</span>
                  <strong>{lookthrough.topUnderlyings[0].stockName}</strong>
                </div>
                <div className="pf-an-mini-kpi">
                  <span>头号底层暴露</span>
                  <strong className="tabular-nums">{lookthrough.topUnderlyings[0].portfolioWeightPct}%</strong>
                </div>
              </div>
              <div className="pf-lt-list">
                {lookthrough.topUnderlyings.map((u, idx) => (
                  <div key={`${u.stockCode}-${u.stockName}`} className={`pf-lt-row ${u.overlapped ? 'is-overlap' : ''}`}>
                    <div className="pf-lt-main">
                      <span className="pf-lt-rank tabular-nums">#{idx + 1}</span>
                      <div>
                        <div className="pf-lt-name">
                          <Link to={instrumentDetailPath(u.stockCode, canSeeCodeLookup)} className="pf-code-link">
                            <strong>{u.stockName}</strong> <span className="pf-kpi-sub">{u.stockCode}</span>
                          </Link>
                          {u.overlapped && (
                            <span className="pf-tag pf-tag-high">跨 {u.sourceCount} 只持仓重叠</span>
                          )}
                        </div>
                        <div className="pf-lt-contribs">
                          {u.contributions.map((c) => (
                            <span key={`${u.stockCode}-${c.holdingCode}`} className="pf-tag pf-tag-neutral tabular-nums">
                              {c.holdingName} 占 {c.effectivePortfolioPct}%（¥{c.effectiveValueYuan.toFixed(0)}）
                            </span>
                          ))}
                        </div>
                      </div>
                    </div>
                    <div className="pf-lt-val tabular-nums">
                      <strong>{u.portfolioWeightPct.toFixed(2)}%</strong>
                      <span className="pf-kpi-sub">约 ¥{u.effectiveValueYuan.toLocaleString('zh-CN', { maximumFractionDigits: 0 })}</span>
                    </div>
                  </div>
                ))}
              </div>
                </>
              )}
            </>
          ) : (
            <div className="pf-empty">暂无可穿透的底层成分股数据（商品/黄金 ETF 或尚未同步指数成分股的标的会跳过）。</div>
          )}
        </div>
      )}

      {/* Tab 7: 云端自选观察池（打通实时资讯与未持仓到价闹钟，ADR-034） */}
      {tab === 'watchlist' && (
        <div className="pf-an-pane">
          <div className="pf-card-head">
            <div>
              <h4 className="pf-sub-heading" style={{ margin: 0 }}>
                云端自选观察池 · 看中标的 → 设心理击球价 → 跌到位自动推送
              </h4>
              <span className="pf-kpi-sub">
                跨电脑/手机云端同步，支持一键带入「实时资讯」过滤及盘中每 5 分钟到价条件提醒。
              </span>
            </div>
            {!readOnly && (
              <button type="button" className="pf-btn pf-btn-sm" disabled={savingWatch} onClick={() => void handleMigrateLocalWatchlist()}>
                同步浏览器旧自选上云
              </button>
            )}
          </div>

          {!readOnly && (
            <form className="pf-watch-form" onSubmit={handleAddWatchlist}>
              <input
                type="text"
                className="pf-input"
                placeholder="6位代码（如 510300 / 600519）"
                value={watchCode}
                onChange={(e) => setWatchCode(e.target.value)}
                required
              />
              <input
                type="text"
                className="pf-input"
                placeholder="简称（留空自动识别）"
                value={watchName}
                onChange={(e) => setWatchName(e.target.value)}
              />
              <input
                type="number"
                step="0.001"
                className="pf-input"
                placeholder="心理击球价（元，可选）"
                value={watchTargetPrice}
                onChange={(e) => setWatchTargetPrice(e.target.value)}
              />
              <input
                type="text"
                className="pf-input"
                placeholder="观察理由/备注"
                value={watchNote}
                onChange={(e) => setWatchNote(e.target.value)}
              />
              <label className="pf-check-row">
                <input
                  type="checkbox"
                  checked={watchAutoAlert}
                  onChange={(e) => setWatchAutoAlert(e.target.checked)}
                />
                <span>同步建到价提醒</span>
              </label>
              <button type="submit" className="pf-btn pf-btn-primary" disabled={savingWatch}>
                {savingWatch ? '保存中…' : '+ 加入云端自选'}
              </button>
            </form>
          )}

          {disabledAlertPrompt && (
            <div
              className="pf-banner pf-banner-warn"
              role="status"
              style={{
                display: 'flex',
                flexWrap: 'wrap',
                alignItems: 'center',
                justifyContent: 'space-between',
                gap: 10,
                marginBottom: 12,
              }}
            >
              <span>
                ⚠️ {disabledAlertPrompt.message}
                {disabledAlertPrompt.externalPushNote ? `（${disabledAlertPrompt.externalPushNote}）` : ''}
              </span>
              <span style={{ display: 'inline-flex', gap: 8 }}>
                {disabledAlertPrompt.alertId != null && (
                  <button
                    type="button"
                    className="pf-btn pf-btn-sm pf-btn-primary"
                    disabled={enablingDisabledAlert}
                    onClick={() => void handleEnableDisabledWatchAlert()}
                  >
                    {enablingDisabledAlert ? '启用中…' : '重新启用提醒'}
                  </button>
                )}
                <button
                  type="button"
                  className="pf-btn pf-btn-sm"
                  onClick={() => setDisabledAlertPrompt(null)}
                >
                  保持关闭
                </button>
              </span>
            </div>
          )}

          {watchlistLoading && watchlist.length === 0 ? (
            <div className="pf-empty">正在加载云端自选观察池与实时行情…</div>
          ) : watchlist.length > 0 ? (
            <div className="pf-alert-grid">
              {watchlist.map((w) => (
                <div key={w.rawCode} className={`pf-alert-card ${w.reachedTarget ? 'is-triggered' : ''}`}>
                  <div className="pf-alert-card-head">
                    <div>
                      <Link to={instrumentDetailPath(w.rawCode, canSeeCodeLookup)} className="pf-code-link">
                        <strong>{w.name}</strong>
                      </Link>{' '}
                      <span className="pf-kpi-sub">{w.rawCode} · {w.assetType}</span>
                    </div>
                    {w.reachedTarget ? (
                      <span className="pf-tag pf-tag-low">已达击球价</span>
                    ) : w.pctChange != null ? (
                      <span className={`tabular-nums ${w.pctChange >= 0 ? 'pf-up' : 'pf-down'}`}>
                        {signedPct(w.pctChange)}
                      </span>
                    ) : null}
                  </div>
                  <div className="pf-alert-rule tabular-nums">
                    现价 <strong>{w.livePrice != null ? `¥${w.livePrice.toFixed(3)}` : '--'}</strong>
                    {w.targetBuyPrice != null && (
                      <>
                        {' · '}击球价 <strong>¥{w.targetBuyPrice.toFixed(3)}</strong>
                        {w.distanceToTargetPct != null && (
                          <span className="pf-kpi-sub">
                            （距目标 {w.distanceToTargetPct >= 0 ? '+' : ''}{w.distanceToTargetPct.toFixed(1)}%）
                          </span>
                        )}
                      </>
                    )}
                  </div>
                  {w.note && <div className="pf-kpi-sub">备注：{w.note}</div>}
                  <div className="pf-alert-actions">
                    <Link to={`/news-radar?target=${encodeURIComponent(w.rawCode)}`} className="pf-btn pf-btn-sm">
                      看相关资讯
                    </Link>
                    {!readOnly && (
                      <button type="button" className="pf-btn pf-btn-sm pf-btn-danger" onClick={() => void handleDeleteWatchlist(w.rawCode)}>
                        移除
                      </button>
                    )}
                  </div>
                </div>
              ))}
            </div>
          ) : (
            <div className="pf-empty">云端自选观察池暂为空，可输入任意看中的 ETF 或个股代码并设好心理击球价，跌到位盘中自动提醒。</div>
          )}
        </div>
      )}

      {/* Tab 8: 巨潮官方一手公告防雷雷达（ADR-034） */}
      {tab === 'announcements' && (
        <div className="pf-an-pane">
          <div className="pf-card-head">
            <div>
              <h4 className="pf-sub-heading" style={{ margin: 0 }}>
                巨潮官方一手公告防雷雷达（直持个股 + 云端自选 + ETF 穿透龙头）
              </h4>
              <span className="pf-kpi-sub">
                {announcements?.note || '仅筛选业绩预告、增持回购、分红派息、减持计划与监管问询/立案等高价值一手公告，滤除水公告。'}
              </span>
            </div>
            <button
              type="button"
              className="pf-btn pf-btn-sm pf-btn-primary"
              disabled={annLoading || readOnly}
              onClick={() => void loadAnnouncements(true)}
            >
              {annLoading ? '拉取巨潮公告中…' : '立即刷新巨潮公告'}
            </button>
          </div>

          {annLoading && !announcements ? (
            <div className="pf-empty">正在从巨潮资讯网核验关注个股近 30 天一手官方公告…</div>
          ) : announcements && announcements.items.length > 0 ? (
            <div className="pf-ann-list">
              {announcements.items.map((a) => {
                const safePdf = safeHttpUrl(a.pdfUrl)
                return (
                  <div key={a.announcementId} className={`pf-ann-row is-${a.polarity.toLowerCase()}`}>
                    <div className="pf-ann-top">
                      <span className={`pf-tag ${a.polarity === 'BEARISH' ? 'pf-tag-high' : a.polarity === 'BULLISH' ? 'pf-tag-low' : 'pf-tag-neutral'}`}>
                        {a.polarityLabel} · {a.category}
                      </span>
                      <Link to={instrumentDetailPath(a.secCode, canSeeCodeLookup)} className="pf-code-link">
                        <strong>{a.secName}</strong> <span className="pf-kpi-sub">{a.secCode}</span>
                      </Link>
                      <span className="pf-tag pf-tag-neutral">{a.relationTag}</span>
                      <span className="pf-kpi-sub tabular-nums" style={{ marginLeft: 'auto' }}>{a.publishTime}</span>
                    </div>
                    <div className="pf-ann-title">
                      {safePdf ? (
                        <a href={safePdf} target="_blank" rel="noopener noreferrer" className="pf-code-link">
                          {a.title} ↗
                        </a>
                      ) : (
                        <span>{a.title}</span>
                      )}
                    </div>
                  </div>
                )
              })}
            </div>
          ) : (
            <div className="pf-empty">近 30 天内您的关联个股暂无高风险或重大催化公告（可点击右上角「立即刷新巨潮公告」拉取最新一手披露）。</div>
          )}
        </div>
      )}

      {/* Tab 9: 交易纪律（买入逻辑/冷静期/补仓台阶）与银证出入金/分红/已实现盈亏账本 */}
      {tab === 'discipline' && (
        <div className="pf-an-pane" style={{ display: 'flex', flexDirection: 'column', gap: 16 }}>
          {disciplineLoading && !discipline ? (
            <div className="pf-empty">正在加载实盘交易纪律与已实现盈亏账本…</div>
          ) : discipline ? (
            <>
              <div className="pf-an-kpi-row">
                <div className="pf-an-mini-kpi">
                  <span>真实综合总收益（含已实现+分红）</span>
                  <strong className={`tabular-nums ${discipline.summary.trueTotalReturnYuan >= 0 ? 'pf-up' : 'pf-down'}`}>
                    {signedMoney(discipline.summary.trueTotalReturnYuan)}
                  </strong>
                </div>
                <div className="pf-an-mini-kpi">
                  <span>当前持仓浮盈</span>
                  <strong className={`tabular-nums ${discipline.summary.currentUnrealizedPnl >= 0 ? 'pf-up' : 'pf-down'}`}>
                    {signedMoney(discipline.summary.currentUnrealizedPnl)}
                  </strong>
                </div>
                <div className="pf-an-mini-kpi">
                  <span>累计已实现盈亏</span>
                  <strong className={`tabular-nums ${discipline.summary.totalRealizedPnl >= 0 ? 'pf-up' : 'pf-down'}`}>
                    {signedMoney(discipline.summary.totalRealizedPnl)}
                  </strong>
                </div>
                <div className="pf-an-mini-kpi">
                  <span>累计现金分红</span>
                  <strong className="tabular-nums pf-up">{signedMoney(discipline.summary.totalDividend)}</strong>
                </div>
                <div className="pf-an-mini-kpi">
                  <span>累计净银证入金</span>
                  <strong className="tabular-nums">¥{discipline.summary.netCashIn.toLocaleString('zh-CN', { minimumFractionDigits: 2 })}</strong>
                </div>
              </div>

              {/* 1. 单标的交易纪律计划与冷静期状态 */}
              <div>
                <h4 className="pf-sub-heading" style={{ marginBottom: 8 }}>单标的买入逻辑与补仓冷静期纪律</h4>
                {!readOnly && holdings.length > 0 && (
                  <form onSubmit={handleSavePlan} className="pf-inline-form" style={{ marginBottom: 10 }}>
                    <select className="pf-select" value={planCode} onChange={e => setPlanCode(e.target.value)} required>
                      <option value="">选择持仓标的…</option>
                      {holdings.map(h => (
                        <option key={h.rawCode} value={h.rawCode}>{h.name}（{h.rawCode}）</option>
                      ))}
                    </select>
                    <input
                      className="pf-input"
                      style={{ flex: '1 1 200px' }}
                      placeholder="买入核心逻辑 / 退出条件（如：低估宽基跌8%补一批）"
                      value={planThesis}
                      onChange={e => setPlanThesis(e.target.value)}
                    />
                    <input
                      className="pf-input"
                      style={{ width: 96 }}
                      type="number"
                      min={1}
                      max={50}
                      step={0.5}
                      value={planStepPct}
                      onChange={e => setPlanStepPct(e.target.value)}
                      title="补仓最小跌幅台阶(%)"
                      placeholder="跌幅台阶%"
                    />
                    <input
                      className="pf-input"
                      style={{ width: 90 }}
                      type="number"
                      min={0}
                      max={180}
                      value={planCoolDays}
                      onChange={e => setPlanCoolDays(e.target.value)}
                      title="最短冷静期(天)"
                      placeholder="冷静期天"
                    />
                    <input
                      className="pf-input"
                      style={{ width: 96 }}
                      type="number"
                      min={1}
                      max={100}
                      step={1}
                      value={planMaxW}
                      onChange={e => setPlanMaxW(e.target.value)}
                      title="单标的上限仓位%(可选)"
                      placeholder="上限仓位%"
                    />
                    <button type="submit" className="pf-btn pf-btn-sm pf-btn-primary" disabled={savingPlan}>
                      {savingPlan ? '保存中…' : '保存纪律计划'}
                    </button>
                  </form>
                )}

                {discipline.plans.length > 0 ? (
                  <div className="pf-table-wrap">
                    <table className="pf-table">
                      <thead>
                        <tr>
                          <th>标的</th>
                          <th>买入逻辑 / 退出备忘</th>
                          <th className="pf-num">跌幅台阶 / 冷静期</th>
                          <th>最近买入 / 当前状态</th>
                        </tr>
                      </thead>
                      <tbody>
                        {discipline.plans.map(p => (
                          <tr key={p.rawCode}>
                            <td>
                              <strong>{p.name}</strong> <span className="pf-kpi-sub">{p.rawCode}</span>
                            </td>
                            <td style={{ maxWidth: 320, whiteSpace: 'normal' }}>{p.thesis || '未填写逻辑备忘'}</td>
                            <td className="pf-num">
                              跌 ≥{p.addStepPct}% · 隔 {p.minAddIntervalDays} 天
                              {p.maxWeightPct != null && <div className="pf-kpi-sub">仓位上限 {p.maxWeightPct}%</div>}
                            </td>
                            <td style={{ maxWidth: 360, whiteSpace: 'normal' }}>
                              <span className={`pf-tag ${p.inCooldown ? 'pf-tag-warn' : 'pf-tag-low'}`}>
                                {p.inCooldown ? '冷静期/间距未满' : '纪律放行'}
                              </span>{' '}
                              <span className="pf-kpi-sub">{p.cooldownNotice}</span>
                            </td>
                          </tr>
                        ))}
                      </tbody>
                    </table>
                  </div>
                ) : (
                  <div className="pf-empty">暂无持仓纪律计划，可为每只持仓设定补仓跌幅台阶与冷静期。</div>
                )}
              </div>

              {/* 2. 银证出入金 / 现金分红 / 已实现盈亏账本 */}
              <div>
                <h4 className="pf-sub-heading" style={{ marginBottom: 8 }}>银证出入金、现金分红与已实现盈亏账本</h4>
                {!readOnly && (
                  <form onSubmit={handleAddCashflow} className="pf-inline-form" style={{ marginBottom: 10 }}>
                    <input className="pf-input" type="date" value={cfDate} onChange={e => setCfDate(e.target.value)} style={{ width: 138 }} />
                    <select className="pf-select" value={cfType} onChange={e => setCfType(e.target.value as typeof cfType)}>
                      <option value="REALIZED_PNL">已实现盈亏（正盈负亏）</option>
                      <option value="DIVIDEND">现金分红</option>
                      <option value="DEPOSIT">银证转入</option>
                      <option value="WITHDRAW">银证转出</option>
                    </select>
                    <input className="pf-input" style={{ width: 96 }} placeholder="代码(可选)" value={cfCode} onChange={e => setCfCode(e.target.value)} />
                    <input className="pf-input" style={{ width: 120 }} placeholder="标的/摘要" value={cfName} onChange={e => setCfName(e.target.value)} />
                    <input className="pf-input" style={{ width: 118 }} type="number" step="0.01" placeholder="金额(元)" value={cfAmount} onChange={e => setCfAmount(e.target.value)} required />
                    <input className="pf-input" style={{ flex: '1 1 140px' }} placeholder="备注(可选)" value={cfNote} onChange={e => setCfNote(e.target.value)} />
                    <button type="submit" className="pf-btn pf-btn-sm pf-btn-primary" disabled={savingCf}>
                      {savingCf ? '登记中…' : '+ 记一笔'}
                    </button>
                  </form>
                )}

                {discipline.cashflows.length > 0 ? (
                  <div className="pf-table-wrap">
                    <table className="pf-table">
                      <thead>
                        <tr>
                          <th>日期</th>
                          <th>类型</th>
                          <th>标的 / 摘要</th>
                          <th className="pf-num">金额（元）</th>
                          <th>备注</th>
                          {!readOnly && <th className="pf-num">操作</th>}
                        </tr>
                      </thead>
                      <tbody>
                        {discipline.cashflows.map(cf => (
                          <tr key={cf.id}>
                            <td className="tabular-nums">{cf.flowDate}</td>
                            <td><span className="pf-tag pf-tag-neutral">{cf.flowTypeLabel}</span></td>
                            <td>
                              {cf.name || cf.rawCode || '--'}
                              {cf.rawCode && cf.name && <span className="pf-kpi-sub"> ({cf.rawCode})</span>}
                            </td>
                            <td className={`pf-num tabular-nums ${cf.flowType === 'WITHDRAW' || cf.amount < 0 ? 'pf-down' : 'pf-up'}`}>
                              {cf.flowType === 'REALIZED_PNL' ? signedMoney(cf.amount) : `¥${Math.abs(cf.amount).toLocaleString('zh-CN', { minimumFractionDigits: 2 })}`}
                            </td>
                            <td>{cf.note || '--'}</td>
                            {!readOnly && (
                              <td className="pf-num">
                                <button type="button" className="pf-btn pf-btn-sm pf-btn-danger" onClick={() => void handleDeleteCashflow(cf.id)}>
                                  删除
                                </button>
                              </td>
                            )}
                          </tr>
                        ))}
                      </tbody>
                    </table>
                  </div>
                ) : (
                  <div className="pf-empty">暂无资金/分红/已实现盈亏账本记录，登记清仓盈亏与 ETF 分红后可自动核算真实综合收益。</div>
                )}
              </div>
            </>
          ) : (
            <div className="pf-empty">点击加载交易纪律与已实现盈亏账本。</div>
          )}
        </div>
      )}
    </section>
  )
}
