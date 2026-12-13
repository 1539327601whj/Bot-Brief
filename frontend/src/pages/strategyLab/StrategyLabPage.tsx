import type React from 'react'
import { useCallback, useEffect, useMemo, useRef, useState } from 'react'
import { Link } from 'react-router-dom'
import {
  deleteSavedStrategyApi,
  fetchBacktestBootstrap,
  fetchPaperNavCurveApi,
  fetchPortfolioEtfs,
  generateStrategyWithAi,
  getBacktestRun,
  getSavedStrategy,
  listBacktestRuns,
  listSavedStrategies,
  runPaperTradingNowApi,
  runStrategyBacktest,
  saveStrategyApi,
  searchEtfCandidates,
  togglePaperTradingApi,
  validateStrategyCode,
  type BacktestRunDetail,
  type BacktestRunSummary,
  type EtfSearchCandidate,
  type FeeConfig,
  type PaperNavCurveView,
  type PaperTradingStateView,
  type RecommendedEtfOption,
  type SavedStrategySummary,
  type StrategyTemplateItem,
  type ValidateStrategyResult,
} from '../../api/strategyBacktest'
import EChart, { type ChartColors } from '../../components/EChart'
import TaskStatusBanner from '../../components/TaskStatusBanner'
import { useTheme } from '../../context/ThemeContext'
import {
  getPageStateCache,
  runBackgroundTask,
  setPageStateCache,
  useBackgroundTask,
} from '../../utils/backgroundTasks'
import { EquityDrawdownChart, SymbolTradeChart, YearlyReturnChart } from './BacktestCharts'
import Robustness from '../etf/Robustness'
import './StrategyLab.css'

const STRATEGY_BACKTEST_TASK = 'strategy-lab:backtest'
const STRATEGY_AI_GEN_TASK = 'strategy-lab:ai-generate'
const STRATEGY_PAPER_RUN_TASK = 'strategy-lab:paper-run'
const STRATEGY_LAB_DRAFT_CACHE = 'strategy-lab:draft'

interface StrategyLabDraft {
  activeTemplateKey: string
  currentStrategyId: number | null
  strategyName: string
  strategyDesc: string
  code: string
  symbols: string[]
  benchmark: string
  startDate: string
  endDate: string
  activeRangeTag: '1y' | '3y' | '5y' | '10y' | 'custom'
  initialCapital: number
  executionMode: 'NEXT_OPEN' | 'SAME_CLOSE'
  feeConfig: FeeConfig
  paramsObj: Record<string, unknown>
  paperCandidate: boolean
  currentRun: BacktestRunDetail | null
  aiExplanation: string
}

interface AiGenPayload {
  code: string
  explanation?: string | null
  valid: boolean
  validationWarning?: string | null
  meta?: {
    name?: string
    description?: string
    symbols?: string[]
    benchmark?: string
    params?: Record<string, unknown>
  }
}

function todayIso(): string {
  const d = new Date()
  const yyyy = d.getFullYear()
  const mm = String(d.getMonth() + 1).padStart(2, '0')
  const dd = String(d.getDate()).padStart(2, '0')
  return `${yyyy}-${mm}-${dd}`
}

function yearsAgoIso(years: number): string {
  const d = new Date()
  d.setFullYear(d.getFullYear() - years)
  const yyyy = d.getFullYear()
  const mm = String(d.getMonth() + 1).padStart(2, '0')
  const dd = String(d.getDate()).padStart(2, '0')
  return `${yyyy}-${mm}-${dd}`
}

function fmtPct(v: number | null | undefined, signed = true): string {
  if (v === null || v === undefined || Number.isNaN(v)) return '样本不足'
  const prefix = signed && v > 0 ? '+' : ''
  return `${prefix}${v.toFixed(2)}%`
}

function fmtNum(v: number | null | undefined, digits = 2): string {
  if (v === null || v === undefined || Number.isNaN(v)) return '—'
  return v.toFixed(digits)
}

function fmtMoney(v: number | null | undefined): string {
  if (v === null || v === undefined || Number.isNaN(v)) return '—'
  return `¥${v.toLocaleString('zh-CN', { minimumFractionDigits: 2, maximumFractionDigits: 2 })}`
}

const DEFAULT_FEE: FeeConfig = {
  commissionRate: 0.0001,
  slippageRate: 0.0005,
  minCommission: 0,
  tPlusOne: true,
  lotSize: 100,
}

const AI_IDEA_PRESETS = [
  '在沪深300(510300)、创业板(159915)、纳指(513100)和黄金(518880)之间每10个交易日按20日动量轮动，持有最强的1只；若全部跌破60日均线则空仓避险。',
  '保留50%红利低波ETF(512890)长期底仓，另外50%资金在创业板ETF(159915)站上20日均线且RSI<75时买入，从高点回撤超8%或跌破20日线时卖出波段仓。',
  '在当前代码基础上优化风控：增加单标的持仓最高价回撤10%移动止损，并在每次买卖reason中写明当时的指标数值。',
]

export default function StrategyLabPage() {
  const { theme } = useTheme()
  const backtestTask = useBackgroundTask<BacktestRunDetail>(STRATEGY_BACKTEST_TASK)
  const aiGenTask = useBackgroundTask<AiGenPayload>(STRATEGY_AI_GEN_TASK)
  const paperRunTask = useBackgroundTask<{ id: number; name: string; state: PaperTradingStateView }>(STRATEGY_PAPER_RUN_TASK)
  const cachedDraft = useMemo(() => getPageStateCache<StrategyLabDraft>(STRATEGY_LAB_DRAFT_CACHE), [])

  const [loadingInit, setLoadingInit] = useState(true)
  const [templates, setTemplates] = useState<StrategyTemplateItem[]>([])
  const [aiPromptSpec, setAiPromptSpec] = useState('')
  const [recommendedEtfs, setRecommendedEtfs] = useState<RecommendedEtfOption[]>([])
  const [canExecute, setCanExecute] = useState(false)
  const [demoReadOnly, setDemoReadOnly] = useState(false)
  const [aiAvailable, setAiAvailable] = useState(false)

  // 当前编辑中的策略状态（优先恢复用户本会话的跨页草稿与运行结果）
  const [activeTemplateKey, setActiveTemplateKey] = useState<string>(() => cachedDraft?.activeTemplateKey ?? '')
  const [currentStrategyId, setCurrentStrategyId] = useState<number | null>(() => cachedDraft?.currentStrategyId ?? null)
  const [strategyName, setStrategyName] = useState(() => cachedDraft?.strategyName ?? '多 ETF 动量强弱轮动 + 均线避险')
  const [strategyDesc, setStrategyDesc] = useState(() => cachedDraft?.strategyDesc ?? '')
  const [code, setCode] = useState(() => cachedDraft?.code ?? '')
  const [symbols, setSymbols] = useState<string[]>(() => cachedDraft?.symbols ?? ['510300', '159915', '513100', '518880'])
  const [benchmark, setBenchmark] = useState(() => cachedDraft?.benchmark ?? '510300')
  const [startDate, setStartDate] = useState(() => cachedDraft?.startDate ?? yearsAgoIso(3))
  const [endDate, setEndDate] = useState(() => cachedDraft?.endDate ?? todayIso())
  const [activeRangeTag, setActiveRangeTag] = useState<'1y' | '3y' | '5y' | '10y' | 'custom'>(
    () => cachedDraft?.activeRangeTag ?? '3y',
  )
  const [initialCapital, setInitialCapital] = useState<number>(() => cachedDraft?.initialCapital ?? 100000)
  const [executionMode, setExecutionMode] = useState<'NEXT_OPEN' | 'SAME_CLOSE'>(
    () => cachedDraft?.executionMode ?? 'NEXT_OPEN',
  )
  const [feeConfig, setFeeConfig] = useState<FeeConfig>(() => cachedDraft?.feeConfig ?? DEFAULT_FEE)
  const [paramsObj, setParamsObj] = useState<Record<string, unknown>>(() => cachedDraft?.paramsObj ?? {})
  const [jsonParamMode, setJsonParamMode] = useState(false)
  const [paramsJsonText, setParamsJsonText] = useState(() => JSON.stringify(cachedDraft?.paramsObj ?? {}, null, 2))
  const [paperCandidate, setPaperCandidate] = useState(() => cachedDraft?.paperCandidate ?? false)

  // 校验、运行与列表状态
  const [validation, setValidation] = useState<ValidateStrategyResult | null>(null)
  const [validating, setValidating] = useState(false)
  const [saving, setSaving] = useState(false)
  const [savedStrategies, setSavedStrategies] = useState<SavedStrategySummary[]>([])
  const [runHistory, setRunHistory] = useState<BacktestRunSummary[]>([])
  const [currentRun, setCurrentRun] = useState<BacktestRunDetail | null>(() => {
    if (backtestTask?.status === 'success' && backtestTask.data) return backtestTask.data
    return cachedDraft?.currentRun ?? null
  })

  // UI 交互状态
  const [banner, setBanner] = useState<{ kind: 'info' | 'warn' | 'error' | 'ok'; text: string } | null>(null)
  const [isDraggingFile, setIsDraggingFile] = useState(false)
  const [showPromptModal, setShowPromptModal] = useState(false)
  const [showAiDrawer, setShowAiDrawer] = useState(false)
  const [aiPromptInput, setAiPromptInput] = useState('')
  const [aiExplanation, setAiExplanation] = useState(() => cachedDraft?.aiExplanation ?? '')

  const running = backtestTask?.status === 'running'
  const aiGenerating = aiGenTask?.status === 'running'
  const lastBacktestRunId = useRef<number>(backtestTask?.status === 'success' ? backtestTask.runId : 0)
  const lastAiGenRunId = useRef<number>(aiGenTask?.status === 'success' ? aiGenTask.runId : 0)
  const lastPaperRunId = useRef<number>(paperRunTask?.status === 'success' ? paperRunTask.runId : 0)

  // ETF 搜索与实盘持仓导入
  const [etfQuery, setEtfQuery] = useState('')
  const [etfCandidates, setEtfCandidates] = useState<EtfSearchCandidate[]>([])
  const [searchingEtf, setSearchingEtf] = useState(false)
  const [importingPortfolio, setImportingPortfolio] = useState(false)
  const [portfolioNameMap, setPortfolioNameMap] = useState<Record<string, string>>({})
  const [realPortfolioWeightByCode, setRealPortfolioWeightByCode] = useState<Record<string, { name: string; weightPct: number }>>({})

  // 二期模拟盘跟踪交互状态
  const [paperBusyId, setPaperBusyId] = useState<number | null>(null)
  const [paperResultOverride, setPaperResultOverride] = useState<Record<number, PaperTradingStateView>>({})
  const [openNavId, setOpenNavId] = useState<number | null>(null)
  const [paperNavById, setPaperNavById] = useState<Record<number, PaperNavCurveView>>({})
  const [paperNavLoadingId, setPaperNavLoadingId] = useState<number | null>(null)

  // 报告区 Tab 状态
  const [chartTab, setChartTab] = useState<'equity' | 'trades_on_price' | 'yearly'>('equity')
  const [selectedChartSymbol, setSelectedChartSymbol] = useState<string>('')
  const [detailTab, setDetailTab] = useState<'trades' | 'positions' | 'logs' | 'history'>('trades')
  const [tradeFilterSymbol, setTradeFilterSymbol] = useState<string>('ALL')

  const fileInputRef = useRef<HTMLInputElement | null>(null)
  const gutterRef = useRef<HTMLDivElement | null>(null)
  const resultAnchorRef = useRef<HTMLDivElement | null>(null)

  const etfNameMap = useMemo(() => {
    const m = new Map<string, string>()
    for (const item of recommendedEtfs) {
      m.set(item.code, item.name)
    }
    for (const [k, v] of Object.entries(portfolioNameMap)) {
      if (v) m.set(k, v)
    }
    if (currentRun?.report?.symbolSeries) {
      for (const [k, v] of Object.entries(currentRun.report.symbolSeries)) {
        if (v?.name) m.set(k, v.name)
      }
    }
    return m
  }, [recommendedEtfs, portfolioNameMap, currentRun])

  const syncParamsState = useCallback((nextParams: Record<string, unknown>) => {
    setParamsObj(nextParams)
    setParamsJsonText(JSON.stringify(nextParams, null, 2))
  }, [])

  const applyTemplate = useCallback(
    (tpl: StrategyTemplateItem) => {
      setActiveTemplateKey(tpl.key)
      setCurrentStrategyId(null)
      setStrategyName(tpl.name)
      setStrategyDesc(tpl.description)
      setCode(tpl.code)
      setSymbols(tpl.symbols)
      setBenchmark(tpl.benchmark || '510300')
      syncParamsState(tpl.params || {})
      setValidation(null)
      setBanner(null)
    },
    [syncParamsState],
  )

  const refreshSavedLists = useCallback(async () => {
    try {
      const [stratRes, runsRes] = await Promise.all([listSavedStrategies(), listBacktestRuns(null, 20)])
      if (stratRes.code === 200 && Array.isArray(stratRes.data)) {
        setSavedStrategies(stratRes.data)
      }
      if (runsRes.code === 200 && Array.isArray(runsRes.data)) {
        setRunHistory(runsRes.data)
      }
    } catch {
      // 忽略静默列表刷新失败
    }
  }, [])

  // 初始化加载
  useEffect(() => {
    let cancelled = false
    async function init() {
      setLoadingInit(true)
      try {
        const res = await fetchBacktestBootstrap()
        if (cancelled) return
        if (res.code !== 200 || !res.data) {
          setBanner({ kind: 'error', text: res.message || '加载策略回测工作台失败' })
          return
        }
        const data = res.data
        setTemplates(data.templates || [])
        setAiPromptSpec(data.aiPromptSpec || '')
        setRecommendedEtfs(data.recommendedEtfs || [])
        setCanExecute(Boolean(data.canExecute))
        setDemoReadOnly(Boolean(data.demoReadOnly))
        setAiAvailable(Boolean(data.aiAvailable))
        const existingDraft = getPageStateCache<StrategyLabDraft>(STRATEGY_LAB_DRAFT_CACHE)
        if (data.defaultFeeConfig && !existingDraft?.code) {
          setFeeConfig(data.defaultFeeConfig)
        }
        if (data.templates && data.templates.length > 0 && !existingDraft?.code) {
          applyTemplate(data.templates[0])
        }
        if (data.demoSampleRun && !existingDraft?.currentRun) {
          setCurrentRun(data.demoSampleRun)
          const firstSym = data.demoSampleRun.symbols?.[0] || '510300'
          setSelectedChartSymbol(firstSym)
        }
        if (data.canExecute) {
          await refreshSavedLists()
          fetchPortfolioEtfs()
            .then(pfRes => {
              if (!cancelled && pfRes.code === 200 && Array.isArray(pfRes.data)) {
                const map: Record<string, { name: string; weightPct: number }> = {}
                const names: Record<string, string> = {}
                for (const item of pfRes.data) {
                  map[item.code] = { name: item.name, weightPct: item.weightPct }
                  if (item.name) names[item.code] = item.name
                }
                setRealPortfolioWeightByCode(map)
                setPortfolioNameMap(prev => ({ ...prev, ...names }))
              }
            })
            .catch(() => {})
        }
      } catch (err: unknown) {
        if (!cancelled) {
          const msg = err instanceof Error ? err.message : '网络请求异常'
          setBanner({ kind: 'error', text: `加载策略回测初始化失败：${msg}` })
        }
      } finally {
        if (!cancelled) setLoadingInit(false)
      }
    }
    void init()
    return () => {
      cancelled = true
    }
  }, [applyTemplate, refreshSavedLists])

  // ETF 联想搜索防抖
  useEffect(() => {
    const q = etfQuery.trim()
    if (!q) {
      setEtfCandidates([])
      return
    }
    const timer = window.setTimeout(async () => {
      setSearchingEtf(true)
      try {
        const list = await searchEtfCandidates(q)
        setEtfCandidates(list.slice(0, 10))
      } catch {
        setEtfCandidates([])
      } finally {
        setSearchingEtf(false)
      }
    }, 260)
    return () => window.clearTimeout(timer)
  }, [etfQuery])

  // 当回测结果更新时，确保选中的单标的复盘代码有效
  useEffect(() => {
    const syms = currentRun?.report?.symbols
    if (syms && syms.length > 0 && !syms.includes(selectedChartSymbol)) {
      setSelectedChartSymbol(syms[0])
    }
  }, [currentRun, selectedChartSymbol])

  // 实时保存编辑草稿与当前回测结果到用户会话缓存，切页后原样恢复
  useEffect(() => {
    if (loadingInit || !code) return
    setPageStateCache<StrategyLabDraft>(STRATEGY_LAB_DRAFT_CACHE, {
      activeTemplateKey,
      currentStrategyId,
      strategyName,
      strategyDesc,
      code,
      symbols,
      benchmark,
      startDate,
      endDate,
      activeRangeTag,
      initialCapital,
      executionMode,
      feeConfig,
      paramsObj,
      paperCandidate,
      currentRun,
      aiExplanation,
    })
  }, [
    loadingInit,
    activeTemplateKey,
    currentStrategyId,
    strategyName,
    strategyDesc,
    code,
    symbols,
    benchmark,
    startDate,
    endDate,
    activeRangeTag,
    initialCapital,
    executionMode,
    feeConfig,
    paramsObj,
    paperCandidate,
    currentRun,
    aiExplanation,
  ])

  // 后台沙箱回测 / AI 生成代码 / 模拟盘核算完成后自动同步到页面
  useEffect(() => {
    if (backtestTask?.status === 'success' && backtestTask.data && backtestTask.runId !== lastBacktestRunId.current) {
      lastBacktestRunId.current = backtestTask.runId
      setCurrentRun(backtestTask.data)
      void refreshSavedLists()
    }
  }, [backtestTask?.status, backtestTask?.runId, backtestTask?.data, refreshSavedLists])

  useEffect(() => {
    if (aiGenTask?.status === 'success' && aiGenTask.data && aiGenTask.runId !== lastAiGenRunId.current) {
      lastAiGenRunId.current = aiGenTask.runId
      const d = aiGenTask.data
      setCode(d.code)
      setAiExplanation(d.explanation || '')
      const meta = d.meta || {}
      if (meta.name) setStrategyName(meta.name)
      if (meta.description) setStrategyDesc(meta.description)
      if (Array.isArray(meta.symbols) && meta.symbols.length > 0) setSymbols(meta.symbols)
      if (meta.benchmark) setBenchmark(meta.benchmark)
      if (meta.params && typeof meta.params === 'object') syncParamsState(meta.params)
    }
  }, [aiGenTask?.status, aiGenTask?.runId, aiGenTask?.data, syncParamsState])

  useEffect(() => {
    if (paperRunTask?.status === 'success' && paperRunTask.data && paperRunTask.runId !== lastPaperRunId.current) {
      lastPaperRunId.current = paperRunTask.runId
      setPaperResultOverride(prev => ({ ...prev, [paperRunTask.data!.id]: paperRunTask.data!.state }))
      void refreshSavedLists()
    }
  }, [paperRunTask?.status, paperRunTask?.runId, paperRunTask?.data, refreshSavedLists])

  const handleValidateAndExtract = useCallback(
    async (sourceCode: string, applyExtractedMeta: boolean, fileTitleHint?: string) => {
      if (!canExecute) return
      setValidating(true)
      try {
        const res = await validateStrategyCode(sourceCode)
        if (res.code === 200 && res.data) {
          setValidation(res.data)
          if (res.data.valid) {
            const meta = res.data.meta || {}
            if (applyExtractedMeta) {
              if (meta.name) {
                setStrategyName(meta.name)
              } else if (fileTitleHint) {
                setStrategyName(fileTitleHint)
              }
              if (meta.description) setStrategyDesc(meta.description)
              if (Array.isArray(meta.symbols) && meta.symbols.length > 0) {
                setSymbols(meta.symbols)
              }
              if (meta.benchmark) setBenchmark(meta.benchmark)
              if (meta.params && typeof meta.params === 'object') {
                syncParamsState(meta.params)
              }
            }
            setBanner({
              kind: 'ok',
              text: applyExtractedMeta
                ? '策略代码已通过 AST 安全白名单校验，并自动同步 STRATEGY_META 中的标的池与默认参数。'
                : '策略代码语法与安全沙箱校验通过！',
            })
          } else {
            setBanner({
              kind: 'error',
              text: res.data.error || '策略代码未通过安全或语法检查',
            })
          }
        } else {
          setBanner({ kind: 'error', text: res.message || '代码校验失败' })
        }
      } catch (err: unknown) {
        const msg = err instanceof Error ? err.message : '校验请求失败'
        setBanner({ kind: 'error', text: msg })
      } finally {
        setValidating(false)
      }
    },
    [canExecute, syncParamsState],
  )

  const readUploadedPyFile = useCallback(
    (file: File) => {
      if (file.size > 64 * 1024) {
        setBanner({ kind: 'error', text: '策略文件不能超过 64 KB' })
        return
      }
      const reader = new FileReader()
      reader.onload = () => {
        const content = typeof reader.result === 'string' ? reader.result : ''
        if (!content.trim()) {
          setBanner({ kind: 'error', text: '上传的文件内容为空' })
          return
        }
        const cleanFileName = file.name.replace(/\.(py|txt)$/i, '').trim()
        setActiveTemplateKey('')
        setCurrentStrategyId(null)
        setCode(content)
        if (cleanFileName) {
          setStrategyName(cleanFileName)
        }
        if (canExecute) {
          void handleValidateAndExtract(content, true, cleanFileName)
        } else {
          setBanner({
            kind: 'warn',
            text: '已载入策略文件内容预览；当前为公开演示只读账号，请使用管理员账号登录以运行沙箱回测。',
          })
        }
      }
      reader.readAsText(file, 'utf-8')
    },
    [canExecute, handleValidateAndExtract],
  )

  const handleFileInputChange = (e: React.ChangeEvent<HTMLInputElement>) => {
    const file = e.target.files?.[0]
    if (file) {
      readUploadedPyFile(file)
    }
    e.target.value = ''
  }

  const handleDropFile = (e: React.DragEvent<HTMLDivElement>) => {
    e.preventDefault()
    setIsDraggingFile(false)
    const file = e.dataTransfer.files?.[0]
    if (file) {
      readUploadedPyFile(file)
    }
  }

  const handleCopyPromptSpec = async () => {
    if (!aiPromptSpec) return
    try {
      await navigator.clipboard.writeText(aiPromptSpec)
      setBanner({
        kind: 'ok',
        text: '已复制「AI 策略编写规范 Prompt」！可直接粘贴给 Cursor / Claude / ChatGPT / DeepSeek 编写 .py 策略代码，生成后拖入下方编辑器即可回测。',
      })
    } catch {
      setShowPromptModal(true)
    }
  }

  const handleDownloadPy = () => {
    const blob = new Blob([code], { type: 'text/x-python;charset=utf-8' })
    const url = URL.createObjectURL(blob)
    const a = document.createElement('a')
    const safeTitle = (strategyName || 'etf_strategy').replace(/[\\/:*?"<>|\s]+/g, '_')
    a.href = url
    a.download = `${safeTitle}.py`
    a.click()
    URL.revokeObjectURL(url)
  }

  const parseEffectiveParams = (): Record<string, unknown> | null => {
    if (!jsonParamMode) return paramsObj
    try {
      const parsed = JSON.parse(paramsJsonText || '{}')
      if (parsed && typeof parsed === 'object' && !Array.isArray(parsed)) {
        setParamsObj(parsed as Record<string, unknown>)
        return parsed as Record<string, unknown>
      }
      setBanner({ kind: 'error', text: '策略参数 JSON 必须是对象格式，例如 {"lookback": 20}' })
      return null
    } catch (e: unknown) {
      const msg = e instanceof Error ? e.message : 'JSON 语法错误'
      setBanner({ kind: 'error', text: `策略参数 JSON 解析失败：${msg}` })
      return null
    }
  }

  const handleRunBacktest = async () => {
    if (!canExecute) {
      setBanner({ kind: 'warn', text: '公开演示账号为只读模式，请使用管理员账号登录以运行回测。' })
      return
    }
    if (symbols.length === 0) {
      setBanner({ kind: 'error', text: '请至少添加 1 只回测 ETF 标的' })
      return
    }
    const effectiveParams = parseEffectiveParams()
    if (!effectiveParams) return

    setBanner(null)
    const runTitle = strategyName.trim() || '未命名 ETF 策略'
    try {
      const data = await runBackgroundTask<BacktestRunDetail>({
        key: STRATEGY_BACKTEST_TASK,
        title: `策略回测 · ${runTitle}`,
        route: '/strategy-lab',
        detail: `${symbols.length} 只 ETF · ${startDate} ~ ${endDate}`,
        executor: async () => {
          const res = await runStrategyBacktest({
            strategyId: currentStrategyId,
            strategyName: runTitle,
            code,
            symbols,
            benchmark: benchmark.trim() || symbols[0],
            startDate,
            endDate,
            initialCapital,
            executionMode,
            params: effectiveParams,
            feeConfig,
          })
          if (res.code !== 200 || !res.data) {
            throw new Error(res.message || '回测请求未成功')
          }
          return res.data
        },
        summarize: d =>
          d.status === 'FAILED'
            ? `运行失败：${d.errorMessage || '请检查沙箱日志'}`
            : `回测完成（${d.startDate} ~ ${d.endDate}，耗时 ${d.durationMs} ms）`,
        onSuccess: d => {
          const prev = getPageStateCache<StrategyLabDraft>(STRATEGY_LAB_DRAFT_CACHE)
          if (prev) setPageStateCache(STRATEGY_LAB_DRAFT_CACHE, { ...prev, currentRun: d })
        },
      })
      setCurrentRun(data)
      if (data.status === 'FAILED') {
        setBanner({
          kind: 'error',
          text: data.errorMessage || '策略运行出错，请检查沙箱日志或代码行号提示',
        })
      } else {
        setBanner({
          kind: 'ok',
          text: `沙箱回测完成（耗时 ${data.durationMs} ms，区间 ${data.startDate} ~ ${data.endDate}）`,
        })
        setTimeout(() => {
          resultAnchorRef.current?.scrollIntoView({ behavior: 'smooth', block: 'start' })
        }, 80)
      }
      await refreshSavedLists()
    } catch (err: unknown) {
      const anyErr = err as { response?: { data?: { message?: string } }; message?: string }
      const msg = anyErr?.response?.data?.message || anyErr?.message || '回测运行失败'
      setBanner({ kind: 'error', text: msg })
    }
  }

  const handleSaveStrategy = async (saveAsNew = false) => {
    if (!canExecute) return
    const effectiveParams = parseEffectiveParams()
    if (!effectiveParams) return
    if (!strategyName.trim()) {
      setBanner({ kind: 'error', text: '请先填写策略名称再保存' })
      return
    }
    setSaving(true)
    try {
      const res = await saveStrategyApi({
        id: saveAsNew ? null : currentStrategyId,
        name: strategyName.trim(),
        description: strategyDesc.trim() || undefined,
        code,
        symbols,
        benchmark: benchmark.trim() || symbols[0],
        params: effectiveParams,
        feeConfig,
        paperTradingEnabled: paperCandidate,
      })
      if (res.code === 200 && res.data) {
        setCurrentStrategyId(res.data.id)
        setActiveTemplateKey('')
        setBanner({
          kind: 'ok',
          text: `策略「${res.data.name}」已保存入库${paperCandidate ? '（已标记为二期模拟盘候选）' : ''}！`,
        })
        await refreshSavedLists()
      } else {
        setBanner({ kind: 'error', text: res.message || '保存策略失败' })
      }
    } catch (err: unknown) {
      const anyErr = err as { response?: { data?: { message?: string } }; message?: string }
      setBanner({ kind: 'error', text: anyErr?.response?.data?.message || anyErr?.message || '保存策略失败' })
    } finally {
      setSaving(false)
    }
  }

  const handleLoadSavedStrategy = async (id: number) => {
    try {
      const res = await getSavedStrategy(id)
      if (res.code === 200 && res.data) {
        const s = res.data
        setActiveTemplateKey('')
        setCurrentStrategyId(s.id)
        setStrategyName(s.name)
        setStrategyDesc(s.description || '')
        setCode(s.code)
        setSymbols(s.symbols.length > 0 ? s.symbols : ['510300'])
        setBenchmark(s.benchmark || '510300')
        syncParamsState(s.params || {})
        if (s.feeConfig) setFeeConfig(s.feeConfig)
        setPaperCandidate(Boolean(s.paperTradingEnabled))
        setValidation(null)
        setBanner({ kind: 'info', text: `已载入保存的策略「${s.name}」` })
        if (s.latestRunId) {
          const runRes = await getBacktestRun(s.latestRunId)
          if (runRes.code === 200 && runRes.data) {
            setCurrentRun(runRes.data)
          }
        }
      }
    } catch {
      setBanner({ kind: 'error', text: '读取已保存策略失败' })
    }
  }

  const handleDeleteSavedStrategy = async (id: number, name: string) => {
    if (!window.confirm(`确定删除策略「${name}」吗？历史回测快照仍会保留。`)) return
    try {
      const res = await deleteSavedStrategyApi(id)
      if (res.code === 200) {
        if (currentStrategyId === id) setCurrentStrategyId(null)
        setBanner({ kind: 'info', text: `已删除策略「${name}」` })
        await refreshSavedLists()
      }
    } catch {
      setBanner({ kind: 'error', text: '删除策略失败' })
    }
  }

  const handleReplayRun = async (runId: number, restoreCode: boolean) => {
    try {
      const res = await getBacktestRun(runId)
      if (res.code === 200 && res.data) {
        setCurrentRun(res.data)
        if (restoreCode && res.data.codeSnapshot) {
          setCode(res.data.codeSnapshot)
          setStrategyName(res.data.strategyName)
          setSymbols(res.data.symbols)
          setBenchmark(res.data.benchmark)
          syncParamsState(res.data.paramsSnapshot || {})
          setBanner({ kind: 'ok', text: `已恢复回测记录 #${runId} 的代码版本与参数快照` })
        } else {
          setBanner({ kind: 'info', text: `正在查看历史回测报告 #${runId}（${res.data.strategyName}）` })
        }
      }
    } catch {
      setBanner({ kind: 'error', text: '加载历史回测快照失败' })
    }
  }

  const handleAiGenerate = async () => {
    const promptText = aiPromptInput.trim()
    if (!promptText) {
      setBanner({ kind: 'warn', text: '请先输入你想研究的策略思路或改码需求' })
      return
    }
    setAiExplanation('')
    try {
      const gen = await runBackgroundTask<AiGenPayload>({
        key: STRATEGY_AI_GEN_TASK,
        title: '策略回测 · AI 生成/改写代码',
        route: '/strategy-lab',
        detail: promptText.length > 36 ? `${promptText.slice(0, 36)}…` : promptText,
        executor: async () => {
          const res = await generateStrategyWithAi(promptText, code, symbols)
          if (res.code === 200 && res.data) {
            return res.data
          }
          throw new Error(res.message || 'AI 生成策略代码失败')
        },
        summarize: d => (d.valid ? 'AI 策略代码已生成并通过安全沙箱校验' : 'AI 代码已生成（含校验提示）'),
        onSuccess: d => {
          const prev = getPageStateCache<StrategyLabDraft>(STRATEGY_LAB_DRAFT_CACHE)
          if (prev) {
            const meta = d.meta || {}
            setPageStateCache<StrategyLabDraft>(STRATEGY_LAB_DRAFT_CACHE, {
              ...prev,
              code: d.code,
              aiExplanation: d.explanation || '',
              strategyName: meta.name || prev.strategyName,
              strategyDesc: meta.description || prev.strategyDesc,
              symbols: Array.isArray(meta.symbols) && meta.symbols.length > 0 ? meta.symbols : prev.symbols,
              benchmark: meta.benchmark || prev.benchmark,
              paramsObj: meta.params && typeof meta.params === 'object' ? meta.params : prev.paramsObj,
            })
          }
        },
      })
      setCode(gen.code)
      setAiExplanation(gen.explanation || '')
      const meta = gen.meta || {}
      if (meta.name) setStrategyName(meta.name)
      if (meta.description) setStrategyDesc(meta.description)
      if (Array.isArray(meta.symbols) && meta.symbols.length > 0) setSymbols(meta.symbols)
      if (meta.benchmark) setBenchmark(meta.benchmark)
      if (meta.params && typeof meta.params === 'object') syncParamsState(meta.params)
      if (gen.valid) {
        setBanner({ kind: 'ok', text: 'AI 已生成策略代码并通过 AST 安全沙箱检查，可直接点击「运行沙箱回测」！' })
      } else {
        setBanner({
          kind: 'warn',
          text: `AI 代码已生成，但存在校验提示：${gen.validationWarning || '请核对代码'}`,
        })
      }
    } catch (err: unknown) {
      const anyErr = err as { response?: { data?: { message?: string } }; message?: string }
      setBanner({ kind: 'error', text: anyErr?.response?.data?.message || anyErr?.message || 'AI 生成请求超时或失败' })
    }
  }

  const addSymbol = (rawCode: string) => {
    const clean = rawCode.trim().toUpperCase()
    if (!/^(5|1)\d{5}$/.test(clean)) {
      setBanner({ kind: 'warn', text: `代码 ${clean} 不是 6 位沪深场内 ETF（沪市 51/56/58 开头，深市 159 开头）` })
      return
    }
    if (symbols.includes(clean)) {
      setEtfQuery('')
      setEtfCandidates([])
      return
    }
    if (symbols.length >= 15) {
      setBanner({ kind: 'warn', text: '单次组合回测最多添加 15 只 ETF' })
      return
    }
    setSymbols(prev => [...prev, clean])
    setEtfQuery('')
    setEtfCandidates([])
  }

  const removeSymbol = (target: string) => {
    setSymbols(prev => prev.filter(c => c !== target))
  }

  const handleImportPortfolioEtfs = async () => {
    if (demoReadOnly) return
    setImportingPortfolio(true)
    try {
      const res = await fetchPortfolioEtfs()
      if (res.code !== 200 || !Array.isArray(res.data)) {
        setBanner({ kind: 'error', text: res.message || '读取实盘持仓 ETF 失败' })
        return
      }
      if (res.data.length === 0) {
        setBanner({
          kind: 'warn',
          text: '当前「我的持仓」中尚未同步沪深场内 ETF（请先前往「我的持仓」导入同花顺/银河持仓）。',
        })
        return
      }
      const importedCodes = res.data.slice(0, 15).map(item => item.code)
      const nextNameMap: Record<string, string> = { ...portfolioNameMap }
      for (const item of res.data) {
        if (item.name) nextNameMap[item.code] = item.name
      }
      setPortfolioNameMap(nextNameMap)
      setSymbols(importedCodes)
      setBanner({
        kind: 'ok',
        text: `已一键导入您实盘持仓中的 ${importedCodes.length} 只 ETF 到回测池（按持仓占比排序），现在可直接点击「运行沙箱回测」检验过去 1~10 年的轮动或再平衡表现！`,
      })
    } catch (err: unknown) {
      const msg = err instanceof Error ? err.message : '请求失败'
      setBanner({ kind: 'error', text: `导入实盘持仓 ETF 失败：${msg}` })
    } finally {
      setImportingPortfolio(false)
    }
  }

  const handleTogglePaperNav = async (strategyId: number) => {
    if (openNavId === strategyId) {
      setOpenNavId(null)
      return
    }
    setOpenNavId(strategyId)
    setPaperNavLoadingId(strategyId)
    try {
      const res = await fetchPaperNavCurveApi(strategyId, 120)
      if (res.code === 200 && res.data) {
        setPaperNavById(prev => ({ ...prev, [strategyId]: res.data! }))
      }
    } catch {
      // 容错不打断页面
    } finally {
      setPaperNavLoadingId(null)
    }
  }

  const handleTogglePaperTrading = async (id: number, nextEnabled: boolean, name: string) => {
    setPaperBusyId(id)
    try {
      const res = await togglePaperTradingApi(id, nextEnabled)
      if (res.code === 200) {
        setBanner({
          kind: 'ok',
          text: nextEnabled
            ? `已开启「${name}」每日收盘模拟盘自动跟踪（交易日 15:25 自动核算信号，触发调仓自动推送）`
            : `已暂停「${name}」每日收盘模拟盘自动跟踪`,
        })
        if (currentStrategyId === id) {
          setPaperCandidate(nextEnabled)
        }
        await refreshSavedLists()
      } else {
        setBanner({ kind: 'error', text: res.message || '切换模拟盘状态失败' })
      }
    } catch (err: unknown) {
      const msg = err instanceof Error ? err.message : '请求异常'
      setBanner({ kind: 'error', text: `切换模拟盘状态失败：${msg}` })
    } finally {
      setPaperBusyId(null)
    }
  }

  const handleRunPaperNow = async (id: number, name: string, push: boolean) => {
    setPaperBusyId(id)
    try {
      const packed = await runBackgroundTask<{ id: number; name: string; state: PaperTradingStateView }>({
        key: STRATEGY_PAPER_RUN_TASK,
        title: `策略回测 · 模拟盘核算 (${name})`,
        route: '/strategy-lab',
        detail: push ? '核算最新交易日信号并同步推送通知' : '核算最新交易日模拟盘信号与样本外净值',
        meta: { strategyId: id },
        executor: async () => {
          const res = await runPaperTradingNowApi(id, push)
          if (res.code === 200 && res.data) {
            return { id, name, state: res.data }
          }
          throw new Error(res.message || '执行模拟盘核算失败')
        },
        summarize: ({ state: st }) =>
          st.errorMessage
            ? `运算失败：${st.errorMessage}`
            : `信号已核算（${st.lastSignalDate || '最新交易日'}）：${st.signalHeadline}`,
      })
      const st = packed.state
      setPaperResultOverride(prev => ({ ...prev, [id]: st }))
      setBanner({
        kind: st.errorMessage ? 'error' : 'ok',
        text: st.errorMessage
          ? `「${name}」模拟盘运算失败：${st.errorMessage}`
          : `「${name}」模拟盘信号已核算（${st.lastSignalDate || '最新交易日'}）：${st.signalHeadline}${st.pushed ? ` · 已推送至 ${st.pushedChannels} 个渠道` : ''}`,
      })
      await refreshSavedLists()
    } catch (err: unknown) {
      const anyErr = err as { response?: { data?: { message?: string } }; message?: string }
      setBanner({ kind: 'error', text: anyErr?.response?.data?.message || anyErr?.message || '模拟盘核算超时或失败' })
    } finally {
      setPaperBusyId(null)
    }
  }

  const handleQuickRange = (tag: '1y' | '3y' | '5y' | '10y') => {
    const years = tag === '1y' ? 1 : tag === '3y' ? 3 : tag === '5y' ? 5 : 10
    setActiveRangeTag(tag)
    setStartDate(yearsAgoIso(years))
    setEndDate(todayIso())
  }

  const handleCodeKeyDown = (e: React.KeyboardEvent<HTMLTextAreaElement>) => {
    if (e.key === 'Tab') {
      e.preventDefault()
      const el = e.currentTarget
      const start = el.selectionStart
      const end = el.selectionEnd
      const next = code.slice(0, start) + '    ' + code.slice(end)
      setCode(next)
      requestAnimationFrame(() => {
        el.selectionStart = start + 4
        el.selectionEnd = start + 4
      })
    }
  }

  const exportTradesCsv = () => {
    const trades = currentRun?.report?.trades
    if (!trades || trades.length === 0) return
    const header = ['序号', '成交日期', '信号日期', 'ETF代码', '简称', '方向', '成交价', '份额', '成交额(元)', '佣金(元)', '实现盈亏(元)', '实现盈亏(%)', '操作后该标的仓位(%)', '剩余现金(元)', '触发原因']
    const lines = [header.join(',')]
    for (const t of trades) {
      const row = [
        t.id,
        t.date,
        t.signalDate,
        t.code,
        `"${(t.name || '').replace(/"/g, '""')}"`,
        t.side === 'BUY' ? '买入' : '卖出',
        t.price,
        t.shares,
        t.amount,
        t.fee,
        t.realizedPnl ?? '',
        t.realizedPnlPct ?? '',
        t.positionWeightAfterPct,
        t.cashAfter,
        `"${(t.reason || '').replace(/"/g, '""')}"`,
      ]
      lines.push(row.join(','))
    }
    const blob = new Blob(['\uFEFF' + lines.join('\n')], { type: 'text/csv;charset=utf-8' })
    const url = URL.createObjectURL(blob)
    const a = document.createElement('a')
    a.href = url
    a.download = `回测交割单_${currentRun?.strategyName || 'ETF'}_${currentRun?.startDate}_${currentRun?.endDate}.csv`
    a.click()
    URL.revokeObjectURL(url)
  }

  const lineCount = useMemo(() => Math.max(1, code.split('\n').length), [code])
  const codeBytes = useMemo(() => new Blob([code]).size, [code])

  const report = currentRun?.report
  const metrics = currentRun?.metrics || report?.metrics
  const filteredTrades = useMemo(() => {
    const all = report?.trades || []
    if (tradeFilterSymbol === 'ALL') return all
    return all.filter(t => t.code === tradeFilterSymbol)
  }, [report?.trades, tradeFilterSymbol])

  if (loadingInit) {
    return (
      <div className="ui-page-skeleton" role="status" aria-label="策略回测实验室加载中">
        <div className="ui-page-skeleton-hero">
          <div className="ui-skeleton" style={{ width: '22%', height: 14 }} />
          <div className="ui-skeleton" style={{ width: '45%', height: 28 }} />
          <div className="ui-skeleton" style={{ width: '64%', height: 14 }} />
        </div>
        <div className="ui-page-skeleton-grid">
          <div className="ui-page-skeleton-card" />
          <div className="ui-page-skeleton-card" />
          <div className="ui-page-skeleton-card" />
        </div>
      </div>
    )
  }

  return (
    <div className="sl-page">
      {/* 顶部工作流 Hero */}
      <section className="sl-hero">
        <div className="sl-hero-main">
          <span className="sl-eyebrow">ETF 量化策略沙箱 · 前复权同源日线 · 防未来函数</span>
          <h2 className="sl-hero-title">策略回测实验室</h2>
          <p className="sl-hero-desc">
            支持一键复制规范交由任意 AI 编写 Python（<code>.py</code>）策略文件，拖拽或上传即可在无凭据安全沙箱中验证近 1~10 年净值、水下回撤与逐笔买卖点，为后续模拟盘跟踪与量化交易筛选可靠策略。
          </p>
        </div>

        <div className="sl-hero-actions">
          <input
            ref={fileInputRef}
            type="file"
            accept=".py,.txt"
            style={{ display: 'none' }}
            onChange={handleFileInputChange}
          />
          <button
            type="button"
            className="sl-btn"
            onClick={() => fileInputRef.current?.click()}
            title="选择本地 .py 策略文件载入编辑器"
          >
            上传 .py 策略
          </button>
          <button
            type="button"
            className="sl-btn sl-btn-accent"
            onClick={handleCopyPromptSpec}
            title="复制标准 SDK 提示词，发给 Claude / ChatGPT / Cursor / DeepSeek 即可一次写出兼容代码"
          >
            复制 AI 写策略规范
          </button>
          <button
            type="button"
            className="sl-btn"
            onClick={() => setShowPromptModal(true)}
          >
            查看 SDK 文档
          </button>
          {canExecute && (
            <button
              type="button"
              className="sl-btn"
              onClick={() => setShowAiDrawer(v => !v)}
            >
              {showAiDrawer ? '收起内置 AI 助手' : '内置 AI 生成 / 改码'}
            </button>
          )}
          <button
            type="button"
            className="sl-btn"
            onClick={handleDownloadPy}
            disabled={!code.trim()}
          >
            下载 .py
          </button>
        </div>
      </section>

      <TaskStatusBanner tasks={[backtestTask, aiGenTask, paperRunTask]} showSuccess={true} showError={false} />

      {demoReadOnly && (
        <div className="sl-banner sl-banner-warn">
          <span>
            当前为<b>公开演示只读模式</b>：你可自由浏览 4 套内置 ETF 实战策略源码、复制 AI 编写规范及交互查看预置演示报告；上传并运行自定义 Python 策略代码需使用管理员账号登录。
          </span>
        </div>
      )}

      {banner && (
        <div className={`sl-banner sl-banner-${banner.kind}`} role="status">
          <span>{banner.text}</span>
          <button
            type="button"
            className="sl-symbol-remove"
            onClick={() => setBanner(null)}
            aria-label="关闭提示"
          >
            ×
          </button>
        </div>
      )}

      {/* 内置 DeepSeek 辅助生成/改码抽屉 */}
      {showAiDrawer && canExecute && (
        <section className="sl-ai-drawer">
          <div className="sl-card-head">
            <span className="sl-card-title">内置 DeepSeek 策略代码生成与改写</span>
            {!aiAvailable && (
              <span className="sl-badge sl-badge-err">
                后端未配置 DEEPSEEK_API_KEY（推荐使用上方「复制 AI 写策略规范」在外部 AI 生成后上传）
              </span>
            )}
          </div>
          <div className="sl-range-pills">
            {AI_IDEA_PRESETS.map((idea, i) => (
              <button
                key={i}
                type="button"
                className="sl-mini-pill"
                onClick={() => setAiPromptInput(idea)}
              >
                灵感示例 {i + 1}
              </button>
            ))}
          </div>
          <textarea
            className="sl-input"
            rows={3}
            placeholder="用自然语言描述你想验证的 ETF 交易规则（或如何修改当前编辑器里的代码）..."
            value={aiPromptInput}
            onChange={e => setAiPromptInput(e.target.value)}
          />
          <div className="sl-shelf-row" style={{ justifyContent: 'space-between' }}>
            <span className="sl-field-hint">
              生成后将自动填入下方编辑器并执行 AST 安全白名单校验（AI 仅辅助生成代码，回测指标全部由确定性引擎核算）。
            </span>
            <button
              type="button"
              className="sl-btn sl-btn-accent"
              disabled={aiGenerating || !aiAvailable}
              onClick={handleAiGenerate}
            >
              {aiGenerating ? '正在生成策略代码...' : '生成并填入编辑器'}
            </button>
          </div>
          {aiExplanation && (
            <div className="sl-banner sl-banner-info">
              <span>{aiExplanation}</span>
            </div>
          )}
        </section>
      )}

      {/* 内置模板与已存策略架 */}
      <section className="sl-shelf">
        <div className="sl-shelf-row">
          <span className="sl-shelf-label">内置实战模板</span>
          {templates.map(tpl => (
            <button
              key={tpl.key}
              type="button"
              className={`sl-tpl-chip ${activeTemplateKey === tpl.key ? 'is-active' : ''}`}
              onClick={() => applyTemplate(tpl)}
              title={tpl.description}
            >
              <span className="sl-tpl-tag">{tpl.category}</span>
              <span>{tpl.name}</span>
            </button>
          ))}
        </div>

        {canExecute && savedStrategies.length > 0 && (
          <div className="sl-shelf-row">
            <span className="sl-shelf-label">我保存的策略</span>
            {savedStrategies.map(s => (
              <div
                key={s.id}
                className={`sl-tpl-chip ${currentStrategyId === s.id ? 'is-active' : ''}`}
              >
                <span
                  role="button"
                  tabIndex={0}
                  onClick={() => void handleLoadSavedStrategy(s.id)}
                  onKeyDown={e => {
                    if (e.key === 'Enter') void handleLoadSavedStrategy(s.id)
                  }}
                >
                  {s.name}
                  {s.latestMetrics?.cagrPct != null && (
                    <span className="sl-tpl-tag" style={{ marginLeft: 6 }}>
                      年化 {fmtPct(s.latestMetrics.cagrPct)} / 回撤 -{fmtNum(s.latestMetrics.maxDrawdownPct)}%
                    </span>
                  )}
                </span>
                <button
                  type="button"
                  className="sl-symbol-remove"
                  title="删除该策略"
                  onClick={e => {
                    e.stopPropagation()
                    void handleDeleteSavedStrategy(s.id, s.name)
                  }}
                >
                  ×
                </button>
              </div>
            ))}
          </div>
        )}
      </section>

      {/* 二期模拟盘每日收盘跟踪与调仓信号面板 */}
      {canExecute && savedStrategies.length > 0 && (
        <section className="sl-paper-panel">
          <div className="sl-card-head">
            <div className="sl-card-title">
              <span>模拟盘每日收盘自动跟踪（二期）</span>
              <span className="sl-badge sl-badge-ok">
                已开启 {savedStrategies.filter(s => s.paperTradingEnabled).length} / {savedStrategies.length}
              </span>
            </div>
            <span className="sl-field-hint">
              交易日 15:25 按最新前复权收盘价自动核算；若出现待执行调仓信号或仓位切换，自动通过已绑定的推送渠道提醒
            </span>
          </div>
          <div className="sl-paper-grid">
            {savedStrategies.map(s => {
              const pState = paperResultOverride[s.id] || s.paperState || null
              const busy =
                paperBusyId === s.id ||
                (paperRunTask?.status === 'running' && paperRunTask.meta?.strategyId === s.id)
              return (
                <div
                  key={s.id}
                  className={`sl-paper-card ${s.paperTradingEnabled ? 'is-enabled' : ''}`}
                >
                  <div className="sl-paper-head">
                    <span
                      className="sl-paper-name"
                      role="button"
                      tabIndex={0}
                      onClick={() => void handleLoadSavedStrategy(s.id)}
                      onKeyDown={e => {
                        if (e.key === 'Enter') void handleLoadSavedStrategy(s.id)
                      }}
                    >
                      {s.name}
                    </span>
                    <span className={`sl-badge ${s.paperTradingEnabled ? 'sl-badge-ok' : ''}`}>
                      {s.paperTradingEnabled ? '模拟盘运行中' : '未开启跟踪'}
                    </span>
                  </div>

                  <div className="sl-field-hint">
                    标的池：{s.symbols.slice(0, 6).join(', ')}
                    {s.symbols.length > 6 ? ` 等 ${s.symbols.length} 只` : ''}
                    {pState?.lastSignalDate || s.lastSignalDate
                      ? ` · 最近核算日 ${pState?.lastSignalDate || s.lastSignalDate}`
                      : ' · 尚未执行收盘核算'}
                  </div>

                  {pState && (
                    <>
                      <div className={`sl-paper-headline ${pState.hasActionSignal ? 'is-alert' : ''}`}>
                        {pState.signalHeadline}
                      </div>
                      {Array.isArray(pState.targetPositions) && pState.targetPositions.length > 0 && (
                        <div className="sl-paper-pos-row">
                          {pState.targetPositions.slice(0, 5).map(pos => (
                            <span key={pos.code} className="sl-paper-pos-chip">
                              {pos.code} {pos.name} · {pos.weightPct.toFixed(1)}%
                            </span>
                          ))}
                        </div>
                      )}
                      {Object.keys(realPortfolioWeightByCode).length > 0 && (() => {
                        const targetMap = new Map<string, { name: string; weightPct: number }>()
                        for (const pos of pState.targetPositions || []) {
                          targetMap.set(pos.code, { name: pos.name, weightPct: pos.weightPct })
                        }
                        const poolCodes = Array.from(
                          new Set([
                            ...Array.from(targetMap.keys()),
                            ...s.symbols.filter(c => realPortfolioWeightByCode[c] != null),
                          ]),
                        )
                        const diffs = poolCodes
                          .map(c => {
                            const tgt = targetMap.get(c)?.weightPct ?? 0
                            const real = realPortfolioWeightByCode[c]?.weightPct ?? 0
                            const name = targetMap.get(c)?.name || realPortfolioWeightByCode[c]?.name || etfNameMap.get(c) || c
                            return { code: c, name, tgt, real, delta: tgt - real }
                          })
                          .filter(d => d.tgt > 0 || d.real > 0)
                          .sort((a, b) => Math.abs(b.delta) - Math.abs(a.delta))
                          .slice(0, 4)
                        if (diffs.length === 0) return null
                        return (
                          <div className="sl-paper-diff-box tabular-nums">
                            <div className="sl-paper-diff-head">
                              <span>策略目标 vs 我的实盘占比偏差</span>
                              <Link to="/portfolio" className="sl-field-hint" style={{ textDecoration: 'underline' }}>
                                去实盘沙盘推演 →
                              </Link>
                            </div>
                            {diffs.map(d => (
                              <div key={d.code} className="sl-paper-diff-row">
                                <span>
                                  {d.code} {d.name}：目标 {d.tgt.toFixed(1)}% vs 实盘 {d.real.toFixed(1)}%
                                </span>
                                <span
                                  className={`sl-paper-diff-gap ${
                                    Math.abs(d.delta) < 3 ? 'is-aligned' : d.delta > 0 ? 'is-under' : 'is-over'
                                  }`}
                                >
                                  {Math.abs(d.delta) < 3
                                    ? '基本对齐'
                                    : d.delta > 0
                                      ? `低配 ${d.delta.toFixed(1)}%`
                                      : `超配 ${Math.abs(d.delta).toFixed(1)}%`}
                                </span>
                              </div>
                            ))}
                          </div>
                        )
                      })()}
                      {Array.isArray(pState.recentSignals) && pState.recentSignals.length > 0 && (
                        <div className="sl-field-hint">
                          最新信号：
                          {pState.recentSignals
                            .slice(0, 2)
                            .map(sig => `${sig.action} ${sig.code} (${sig.targetInfo})`)
                            .join('；')}
                        </div>
                      )}
                    </>
                  )}

                  <div className="sl-paper-actions">
                    <button
                      type="button"
                      className={`sl-mini-pill ${s.paperTradingEnabled ? 'is-active' : ''}`}
                      disabled={busy}
                      onClick={() => void handleTogglePaperTrading(s.id, !s.paperTradingEnabled, s.name)}
                    >
                      {s.paperTradingEnabled ? '暂停每日跟踪' : '开启每日跟踪'}
                    </button>
                    <button
                      type="button"
                      className="sl-mini-pill"
                      disabled={busy}
                      onClick={() => void handleRunPaperNow(s.id, s.name, false)}
                    >
                      {busy ? '核算中...' : '立即算今日信号'}
                    </button>
                    <button
                      type="button"
                      className="sl-mini-pill"
                      disabled={busy}
                      onClick={() => void handleRunPaperNow(s.id, s.name, true)}
                      title="立即按最新收盘价运行一次并将结果推送到您的微信/飞书/邮箱渠道"
                    >
                      核算并推送
                    </button>
                    <button
                      type="button"
                      className={`sl-mini-pill ${openNavId === s.id ? 'is-active' : ''}`}
                      onClick={() => void handleTogglePaperNav(s.id)}
                      title="查看该策略开启模拟盘以来每日样本外实盘跟踪净值曲线与超额收益"
                    >
                      {openNavId === s.id ? '收起样本外净值' : '样本外净值曲线'}
                    </button>
                  </div>

                  {openNavId === s.id && (
                    <div className="sl-paper-nav-panel">
                      {paperNavLoadingId === s.id ? (
                        <div className="sl-field-hint">正在加载样本外每日跟踪净值账本…</div>
                      ) : paperNavById[s.id] && paperNavById[s.id].trackedDays > 0 ? (
                        <>
                          <div className="sl-paper-nav-head tabular-nums">
                            <span>已跟踪 {paperNavById[s.id].trackedDays} 个交易日</span>
                            <span>
                              策略累计{' '}
                              <b className={paperNavById[s.id].latestReturnPct >= 0 ? 'sl-up' : 'sl-down'}>
                                {paperNavById[s.id].latestReturnPct >= 0 ? '+' : ''}
                                {paperNavById[s.id].latestReturnPct.toFixed(2)}%
                              </b>
                            </span>
                            <span>
                              基准({paperNavById[s.id].benchmarkCode}){' '}
                              {paperNavById[s.id].latestBenchmarkReturnPct >= 0 ? '+' : ''}
                              {paperNavById[s.id].latestBenchmarkReturnPct.toFixed(2)}%
                            </span>
                            <span>
                              样本外超额{' '}
                              <b className={paperNavById[s.id].latestExcessReturnPct >= 0 ? 'sl-up' : 'sl-down'}>
                                {paperNavById[s.id].latestExcessReturnPct >= 0 ? '+' : ''}
                                {paperNavById[s.id].latestExcessReturnPct.toFixed(2)}%
                              </b>
                            </span>
                          </div>
                          {paperNavById[s.id].points.length >= 2 ? (
                            <EChart
                              height={180}
                              theme={theme}
                              buildOption={(colors: ChartColors) => {
                                const pts = paperNavById[s.id].points
                                return {
                                  tooltip: { trigger: 'axis' as const },
                                  legend: {
                                    data: ['样本外模拟盘(%)', `基准 ${paperNavById[s.id].benchmarkCode}(%)`],
                                    bottom: 0,
                                    textStyle: { color: colors.muted, fontSize: 11 },
                                  },
                                  grid: { left: 42, right: 16, top: 14, bottom: 30 },
                                  xAxis: {
                                    type: 'category' as const,
                                    data: pts.map(p => p.tradeDate.slice(5)),
                                    axisLabel: { color: colors.muted, fontSize: 10 },
                                  },
                                  yAxis: {
                                    type: 'value' as const,
                                    axisLabel: { formatter: '{value}%', color: colors.muted, fontSize: 10 },
                                    splitLine: { lineStyle: { color: colors.border, opacity: 0.4 } },
                                  },
                                  series: [
                                    {
                                      name: '样本外模拟盘(%)',
                                      type: 'line' as const,
                                      smooth: true,
                                      data: pts.map(p => p.cumReturnPct),
                                      lineStyle: { width: 2.2, color: colors.up },
                                      itemStyle: { color: colors.up },
                                    },
                                    {
                                      name: `基准 ${paperNavById[s.id].benchmarkCode}(%)`,
                                      type: 'line' as const,
                                      smooth: true,
                                      data: pts.map(p => p.benchmarkReturnPct),
                                      lineStyle: { width: 1.6, type: 'dashed' as const, color: colors.muted },
                                      itemStyle: { color: colors.muted },
                                    },
                                  ],
                                }
                              }}
                            />
                          ) : (
                            <div className="sl-field-hint">
                              已记录第 1 天基准快照（{paperNavById[s.id].points[0].tradeDate}），累计 2 个交易日后自动绘制样本外净值折线图。
                            </div>
                          )}
                        </>
                      ) : (
                        <div className="sl-field-hint">
                          暂无样本外跟踪记录，点击「立即算今日信号」或等待交易日 15:25 自动收盘核算后开始累计样本外净值。
                        </div>
                      )}
                    </div>
                  )}
                </div>
              )
            })}
          </div>
        </section>
      )}

      {/* 双栏核心工作区：左代码编辑器 + 右回测参数台 */}
      <div className="sl-workbench">
        {/* 左栏：Python 策略代码 */}
        <section className="sl-card">
          <div className="sl-card-head">
            <div className="sl-card-title">
              <span>Python 策略源码</span>
              <span className="sl-badge">{lineCount} 行 · {(codeBytes / 1024).toFixed(1)} KB / 64 KB</span>
              {validation && (
                <span className={`sl-badge ${validation.valid ? 'sl-badge-ok' : 'sl-badge-err'}`}>
                  {validation.valid
                    ? 'AST 安全校验通过'
                    : `校验拦截${validation.line ? ` (第 ${validation.line} 行)` : ''}`}
                </span>
              )}
            </div>

            <div className="sl-shelf-row">
              {canExecute && (
                <>
                  <button
                    type="button"
                    className="sl-btn"
                    disabled={validating || !code.trim()}
                    onClick={() => void handleValidateAndExtract(code, true)}
                  >
                    {validating ? '校验中...' : '校验代码 & 提取参数'}
                  </button>
                  <button
                    type="button"
                    className="sl-btn"
                    disabled={saving || !code.trim()}
                    onClick={() => void handleSaveStrategy(false)}
                  >
                    {saving ? '保存中...' : currentStrategyId ? '更新保存' : '保存策略'}
                  </button>
                  {currentStrategyId && (
                    <button
                      type="button"
                      className="sl-btn"
                      disabled={saving || !code.trim()}
                      onClick={() => void handleSaveStrategy(true)}
                    >
                      另存为新策略
                    </button>
                  )}
                </>
              )}
            </div>
          </div>

          <div className="sl-grid-2">
            <div className="sl-field">
              <label className="sl-field-label">策略名称</label>
              <input
                className="sl-input"
                value={strategyName}
                onChange={e => setStrategyName(e.target.value)}
                placeholder="例如：宽基与黄金动量轮动 v2"
                disabled={demoReadOnly}
              />
            </div>
            <div className="sl-field">
              <label className="sl-field-label">策略备注说明（可选）</label>
              <input
                className="sl-input"
                value={strategyDesc}
                onChange={e => setStrategyDesc(e.target.value)}
                placeholder="记录核心思路、适用环境或参数版本"
                disabled={demoReadOnly}
              />
            </div>
          </div>

          <div
            className={`sl-editor-wrap ${isDraggingFile ? 'is-dragging' : ''}`}
            onDragOver={e => {
              e.preventDefault()
              setIsDraggingFile(true)
            }}
            onDragLeave={() => setIsDraggingFile(false)}
            onDrop={handleDropFile}
          >
            <div ref={gutterRef} className="sl-line-gutter" aria-hidden="true">
              {Array.from({ length: lineCount }, (_, idx) => {
                const ln = idx + 1
                const isErrLine = validation && !validation.valid && validation.line === ln
                return (
                  <div key={ln} className={isErrLine ? 'sl-gutter-err' : undefined}>
                    {ln}
                  </div>
                )
              })}
            </div>
            <textarea
              className="sl-code-textarea"
              value={code}
              onChange={e => {
                setCode(e.target.value)
                if (validation) setValidation(null)
              }}
              onKeyDown={handleCodeKeyDown}
              onScroll={e => {
                if (gutterRef.current) {
                  gutterRef.current.scrollTop = e.currentTarget.scrollTop
                }
              }}
              spellCheck={false}
              aria-label="Python 策略代码编辑器"
              placeholder="在此粘贴 Python 策略代码，或直接将 .py 文件拖拽到此处..."
            />
            {isDraggingFile && (
              <div className="sl-drop-mask">松开鼠标即可载入 .py 策略文件并自动解析参数</div>
            )}
          </div>

          <div className="sl-shelf-row" style={{ justifyContent: 'space-between' }}>
            <span className="sl-field-hint">
              提示：支持直接将 <code>.py</code> 文件拖入上方编辑框；按 <code>Tab</code> 插入 4 空格缩进。沙箱仅开放 <code>math / statistics / datetime / collections / numpy</code> 纯计算库。
            </span>
            {canExecute && (
              <label className="sl-checkbox-row" title="勾选保存后，系统将在每个中国 A 股交易日 15:25 自动按最新收盘价核算调仓信号，并在触发换仓时推送到您的推送渠道">
                <input
                  type="checkbox"
                  checked={paperCandidate}
                  onChange={e => setPaperCandidate(e.target.checked)}
                />
                <span>开启每日收盘模拟盘自动跟踪（15:25 自动算信号，调仓即推送）</span>
              </label>
            )}
          </div>
        </section>

        {/* 右栏：标的池、时间区间、撮合成本与动态参数 */}
        <section className="sl-card">
          <div className="sl-card-head">
            <span className="sl-card-title">回测标的与真实撮合配置</span>
            <span className="sl-badge">ETF 免印花税</span>
          </div>

          {/* 1. ETF 标的池 */}
          <div className="sl-field">
            <div className="sl-field-label">
              <span>回测 ETF 标的池（{symbols.length}/15）</span>
              <div className="sl-range-pills">
                {!demoReadOnly && (
                  <button
                    type="button"
                    className="sl-btn-portfolio"
                    disabled={importingPortfolio}
                    onClick={() => void handleImportPortfolioEtfs()}
                    title="直接读取您在「我的持仓」中持有的沪深场内 ETF，一键载入回测池检验历史回撤与再平衡效果"
                  >
                    {importingPortfolio ? '读取持仓中...' : '一键导入我的实盘持仓 ETF'}
                  </button>
                )}
                <span className="sl-field-hint">ctx.symbols</span>
              </div>
            </div>
            <div className="sl-symbol-tags">
              {symbols.map(sym => (
                <span key={sym} className="sl-symbol-tag">
                  <span>{sym}</span>
                  {etfNameMap.get(sym) && (
                    <span className="sl-field-hint">{etfNameMap.get(sym)}</span>
                  )}
                  {!demoReadOnly && (
                    <button
                      type="button"
                      className="sl-symbol-remove"
                      onClick={() => removeSymbol(sym)}
                      aria-label={`移除 ${sym}`}
                    >
                      ×
                    </button>
                  )}
                </span>
              ))}
            </div>

            {!demoReadOnly && (
              <div className="sl-grid-2" style={{ marginTop: 4 }}>
                <select
                  className="sl-select"
                  value=""
                  onChange={e => {
                    if (e.target.value) addSymbol(e.target.value)
                  }}
                >
                  <option value="">+ 从精选核心 ETF 池选择...</option>
                  {recommendedEtfs.map(opt => (
                    <option key={opt.code} value={opt.code}>
                      {opt.code} · {opt.name}{opt.hasValuation ? ' (含PE分位)' : ''}
                    </option>
                  ))}
                </select>

                <div className="sl-search-box">
                  <input
                    className="sl-input"
                    value={etfQuery}
                    onChange={e => setEtfQuery(e.target.value)}
                    onKeyDown={e => {
                      if (e.key === 'Enter') {
                        e.preventDefault()
                        if (etfCandidates.length > 0) {
                          addSymbol(etfCandidates[0].code)
                        } else if (/^\d{6}$/.test(etfQuery.trim())) {
                          addSymbol(etfQuery.trim())
                        }
                      }
                    }}
                    placeholder="搜代码/名称/拼音加任意ETF..."
                  />
                  {(etfCandidates.length > 0 || searchingEtf) && (
                    <div className="sl-search-dropdown">
                      {searchingEtf && <div className="sl-field-hint" style={{ padding: 8 }}>正在搜索...</div>}
                      {etfCandidates.map(cand => (
                        <button
                          key={cand.code}
                          type="button"
                          className="sl-search-item"
                          onClick={() => addSymbol(cand.code)}
                        >
                          <span>
                            <b>{cand.code}</b> · {cand.name || 'ETF'}
                          </span>
                          <span className="sl-field-hint">{cand.market || ''}</span>
                        </button>
                      ))}
                    </div>
                  )}
                </div>
              </div>
            )}
          </div>

          {/* 2. 对比基准与初始资金 */}
          <div className="sl-grid-2">
            <div className="sl-field">
              <label className="sl-field-label">对比基准 ETF</label>
              <select
                className="sl-select"
                value={benchmark}
                onChange={e => setBenchmark(e.target.value)}
                disabled={demoReadOnly}
              >
                <option value="510300">510300 · 沪深300ETF</option>
                <option value="513100">513100 · 纳指ETF</option>
                <option value="159915">159915 · 创业板ETF</option>
                <option value="512890">512890 · 红利低波ETF</option>
                <option value="518880">518880 · 黄金ETF</option>
                {symbols
                  .filter(s => !['510300', '513100', '159915', '512890', '518880'].includes(s))
                  .map(s => (
                    <option key={s} value={s}>
                      {s} · {etfNameMap.get(s) || '池内标的'}
                    </option>
                  ))}
              </select>
            </div>
            <div className="sl-field">
              <label className="sl-field-label">初始资金（元）</label>
              <input
                type="number"
                className="sl-input"
                min={1000}
                step={10000}
                value={initialCapital}
                onChange={e => setInitialCapital(Number(e.target.value) || 100000)}
                disabled={demoReadOnly}
              />
            </div>
          </div>

          {/* 3. 回测时间区间 */}
          <div className="sl-field">
            <div className="sl-field-label">
              <span>回测时间区间</span>
              <div className="sl-range-pills">
                {(['1y', '3y', '5y', '10y'] as const).map(tag => (
                  <button
                    key={tag}
                    type="button"
                    className={`sl-mini-pill ${activeRangeTag === tag ? 'is-active' : ''}`}
                    onClick={() => handleQuickRange(tag)}
                    disabled={demoReadOnly}
                  >
                    {tag === '1y' ? '近1年' : tag === '3y' ? '近3年' : tag === '5y' ? '近5年' : '近10年'}
                  </button>
                ))}
              </div>
            </div>
            <div className="sl-grid-2">
              <input
                type="date"
                className="sl-input"
                value={startDate}
                onChange={e => {
                  setStartDate(e.target.value)
                  setActiveRangeTag('custom')
                }}
                disabled={demoReadOnly}
              />
              <input
                type="date"
                className="sl-input"
                value={endDate}
                onChange={e => {
                  setEndDate(e.target.value)
                  setActiveRangeTag('custom')
                }}
                disabled={demoReadOnly}
              />
            </div>
          </div>

          {/* 4. 撮合价格与费率细节 */}
          <div className="sl-field">
            <label className="sl-field-label">信号成交模式</label>
            <select
              className="sl-select"
              value={executionMode}
              onChange={e => setExecutionMode(e.target.value as 'NEXT_OPEN' | 'SAME_CLOSE')}
              disabled={demoReadOnly}
            >
              <option value="NEXT_OPEN">T日收盘算信号 → T+1开盘价成交（推荐 · 严格防收盘偷价）</option>
              <option value="SAME_CLOSE">T日尾盘近似收盘价成交（模拟 14:50 尾盘盯盘挂单）</option>
            </select>
          </div>

          <div className="sl-grid-3">
            <div className="sl-field">
              <label className="sl-field-label">双边佣金 (%)</label>
              <input
                type="number"
                className="sl-input"
                step={0.005}
                min={0}
                value={Number((feeConfig.commissionRate * 100).toFixed(4))}
                onChange={e =>
                  setFeeConfig(prev => ({
                    ...prev,
                    commissionRate: Math.max(0, Number(e.target.value) || 0) / 100,
                  }))
                }
                disabled={demoReadOnly}
              />
            </div>
            <div className="sl-field">
              <label className="sl-field-label">单边滑点 (%)</label>
              <input
                type="number"
                className="sl-input"
                step={0.01}
                min={0}
                value={Number((feeConfig.slippageRate * 100).toFixed(4))}
                onChange={e =>
                  setFeeConfig(prev => ({
                    ...prev,
                    slippageRate: Math.max(0, Number(e.target.value) || 0) / 100,
                  }))
                }
                disabled={demoReadOnly}
              />
            </div>
            <div className="sl-field">
              <label className="sl-field-label">最低佣金 (元)</label>
              <select
                className="sl-select"
                value={feeConfig.minCommission}
                onChange={e =>
                  setFeeConfig(prev => ({ ...prev, minCommission: Number(e.target.value) }))
                }
                disabled={demoReadOnly}
              >
                <option value={0}>0 元（ETF 免五）</option>
                <option value={5}>5 元（普通标准）</option>
                <option value={1}>1 元（低门槛）</option>
              </select>
            </div>
          </div>

          <label className="sl-checkbox-row">
            <input
              type="checkbox"
              checked={feeConfig.tPlusOne}
              onChange={e => setFeeConfig(prev => ({ ...prev, tPlusOne: e.target.checked }))}
              disabled={demoReadOnly}
            />
            <span>启用 T+1 卖出限制（A股 ETF 默认开启；纯跨境/黄金 ETF 组合可取消勾选模拟 T+0）</span>
          </label>

          {/* 5. 策略 ctx.params 参数快捷调优台 */}
          <div className="sl-field">
            <div className="sl-field-label">
              <span>策略可调参数（ctx.params）</span>
              <button
                type="button"
                className="sl-mini-pill"
                onClick={() => {
                  if (!jsonParamMode) {
                    setParamsJsonText(JSON.stringify(paramsObj, null, 2))
                  } else {
                    try {
                      const p = JSON.parse(paramsJsonText || '{}')
                      if (p && typeof p === 'object' && !Array.isArray(p)) setParamsObj(p)
                    } catch {
                      // 保留原文本提示用户修正
                    }
                  }
                  setJsonParamMode(v => !v)
                }}
              >
                {jsonParamMode ? '切换表单视图' : 'JSON 编辑'}
              </button>
            </div>

            {jsonParamMode ? (
              <textarea
                className="sl-input"
                rows={4}
                style={{ fontFamily: 'Consolas, monospace', fontSize: 12.5 }}
                value={paramsJsonText}
                onChange={e => setParamsJsonText(e.target.value)}
                disabled={demoReadOnly}
              />
            ) : Object.keys(paramsObj).length > 0 ? (
              <div className="sl-params-grid">
                {Object.entries(paramsObj).map(([k, val]) => (
                  <div key={k} className="sl-field">
                    <label className="sl-field-hint">{k}</label>
                    {typeof val === 'boolean' ? (
                      <select
                        className="sl-select"
                        value={val ? 'true' : 'false'}
                        onChange={e => {
                          const next = { ...paramsObj, [k]: e.target.value === 'true' }
                          syncParamsState(next)
                        }}
                        disabled={demoReadOnly}
                      >
                        <option value="true">true</option>
                        <option value="false">false</option>
                      </select>
                    ) : (
                      <input
                        type={typeof val === 'number' ? 'number' : 'text'}
                        step={typeof val === 'number' && !Number.isInteger(val) ? 0.05 : 1}
                        className="sl-input"
                        value={String(val ?? '')}
                        onChange={e => {
                          const raw = e.target.value
                          const parsed =
                            typeof val === 'number'
                              ? raw === ''
                                ? 0
                                : Number(raw)
                              : raw
                          const next = { ...paramsObj, [k]: parsed }
                          syncParamsState(next)
                        }}
                        disabled={demoReadOnly}
                      />
                    )}
                  </div>
                ))}
              </div>
            ) : (
              <div className="sl-field-hint">
                当前策略未在 <code>STRATEGY_META[&quot;params&quot;]</code> 声明参数，可点「JSON 编辑」手动传入自定义参数。
              </div>
            )}
          </div>

          <button
            type="button"
            className="sl-btn-run"
            disabled={running || demoReadOnly || !code.trim()}
            onClick={() => void handleRunBacktest()}
          >
            {running ? '正在准备前复权历史数据并执行沙箱回测...' : '运行沙箱回测'}
          </button>
        </section>
      </div>

      {/* 回测报告与可视化复盘区 */}
      <div ref={resultAnchorRef} />
      {currentRun && metrics && report && (
        <section className="sl-card">
          <div className="sl-card-head">
            <div className="sl-card-title">
              <span>回测绩效复盘：{report.strategyName}</span>
              <span className="sl-badge">
                {report.startDate} ~ {report.endDate}（{metrics.tradingDays} 个交易日）
              </span>
              <span className="sl-badge">
                {report.executionMode === 'NEXT_OPEN' ? '次日开盘价撮合' : '当日收盘价撮合'}
              </span>
            </div>
            <span className="sl-field-hint">
              沙箱耗时 {currentRun.durationMs} ms · 标的：{report.symbols.join(', ')}
            </span>
          </div>

          {canExecute && currentRun.id > 0 && <Robustness key={currentRun.id} run={currentRun} locked={running}/>}
          {/* 数据覆盖透明提示 */}
          {currentRun.dataNotes && currentRun.dataNotes.length > 0 && (
            <div className="sl-banner sl-banner-info">
              <div>
                {currentRun.dataNotes.map((note, idx) => (
                  <div key={idx}>• {note}</div>
                ))}
              </div>
            </div>
          )}

          {/* 8 宫格核心绩效指标卡 */}
          <div className="sl-metrics-grid">
            <div className="sl-metric-tile">
              <span className="sl-metric-label">累计收益率</span>
              <span
                className={`sl-metric-val ${
                  metrics.totalReturnPct > 0 ? 'is-up' : metrics.totalReturnPct < 0 ? 'is-down' : ''
                }`}
              >
                {fmtPct(metrics.totalReturnPct)}
              </span>
              <span className="sl-metric-sub">
                较基准超额 {fmtPct(metrics.excessReturnPct)} · 等权长持 {fmtPct(metrics.equalWeightReturnPct)}
              </span>
            </div>

            <div className="sl-metric-tile">
              <span className="sl-metric-label">年化收益率 (CAGR)</span>
              <span
                className={`sl-metric-val ${
                  (metrics.cagrPct ?? 0) > 0 ? 'is-up' : (metrics.cagrPct ?? 0) < 0 ? 'is-down' : ''
                }`}
              >
                {fmtPct(metrics.cagrPct)}
              </span>
              <span className="sl-metric-sub">
                基准年化 {fmtPct(metrics.benchmarkCagrPct)} · 等权年化 {fmtPct(metrics.equalWeightCagrPct)}
              </span>
            </div>

            <div className="sl-metric-tile">
              <span className="sl-metric-label">最大回撤</span>
              <span className="sl-metric-val is-down">
                -{fmtNum(metrics.maxDrawdownPct)}%
              </span>
              <span className="sl-metric-sub">
                最长水下未创新高 {metrics.maxDrawdownDurationDays} 交易日
                {metrics.maxDrawdownPeakDate ? ` (${metrics.maxDrawdownPeakDate} 起)` : ''}
              </span>
            </div>

            <div className="sl-metric-tile">
              <span className="sl-metric-label">卡玛比率 (年化/最大回撤)</span>
              <span className="sl-metric-val">{fmtNum(metrics.calmarRatio)}</span>
              <span className="sl-metric-sub">
                年化波动率 {metrics.volatilityPct != null ? `${metrics.volatilityPct.toFixed(2)}%` : '—'}
              </span>
            </div>

            <div className="sl-metric-tile">
              <span className="sl-metric-label">夏普比率 (Sharpe)</span>
              <span className="sl-metric-val">{fmtNum(metrics.sharpeRatio)}</span>
              <span className="sl-metric-sub">
                索提诺比率 (Sortino) {fmtNum(metrics.sortinoRatio)} · 无风险 2%
              </span>
            </div>

            <div className="sl-metric-tile">
              <span className="sl-metric-label">卖出回合胜率</span>
              <span className="sl-metric-val">
                {metrics.winRatePct != null ? `${metrics.winRatePct.toFixed(1)}%` : '无闭合卖出'}
              </span>
              <span className="sl-metric-sub">
                盈亏比 {fmtNum(metrics.profitLossRatio)} · 闭合 {metrics.closedRoundCount} 笔
              </span>
            </div>

            <div className="sl-metric-tile">
              <span className="sl-metric-label">交易次数与换手</span>
              <span className="sl-metric-val">{metrics.tradeCount} 笔</span>
              <span className="sl-metric-sub">
                买 {metrics.buyCount} / 卖 {metrics.sellCount} · 换手 {fmtNum(metrics.turnoverPct, 1)}% · 均仓 {fmtNum(metrics.avgPositionPct, 1)}%
              </span>
            </div>

            <div className="sl-metric-tile">
              <span className="sl-metric-label">期末总资产</span>
              <span className="sl-metric-val">{fmtMoney(metrics.finalValue)}</span>
              <span className="sl-metric-sub">
                初始 {fmtMoney(metrics.initialCapital)} · 累计佣金 {fmtMoney(metrics.totalFee)}
              </span>
            </div>
          </div>

          {/* 图表视图切换 */}
          <div className="sl-tabs">
            <button
              type="button"
              className={`sl-tab ${chartTab === 'equity' ? 'is-active' : ''}`}
              onClick={() => setChartTab('equity')}
            >
              三维净值与水下回撤
            </button>
            <button
              type="button"
              className={`sl-tab ${chartTab === 'trades_on_price' ? 'is-active' : ''}`}
              onClick={() => setChartTab('trades_on_price')}
            >
              ETF 价格线与 B/S 买卖点复盘
            </button>
            <button
              type="button"
              className={`sl-tab ${chartTab === 'yearly' ? 'is-active' : ''}`}
              onClick={() => setChartTab('yearly')}
            >
              分年度牛熊收益对照
            </button>
          </div>

          {chartTab === 'equity' && (
            <EquityDrawdownChart
              curve={report.equityCurve}
              benchmarkLabel={`${report.benchmark} ${report.benchmarkName || ''}`.trim()}
            />
          )}

          {chartTab === 'trades_on_price' && (
            <div style={{ display: 'flex', flexDirection: 'column', gap: 10 }}>
              <div className="sl-shelf-row">
                <span className="sl-field-hint">选择要查看买卖点的池内 ETF：</span>
                {report.symbols.map(sym => {
                  const symTradeCnt = report.trades.filter(t => t.code === sym).length
                  return (
                    <button
                      key={sym}
                      type="button"
                      className={`sl-mini-pill ${selectedChartSymbol === sym ? 'is-active' : ''}`}
                      onClick={() => setSelectedChartSymbol(sym)}
                    >
                      {sym} {report.symbolSeries?.[sym]?.name || ''}（{symTradeCnt} 笔）
                    </button>
                  )
                })}
                {selectedChartSymbol && (
                  <Link
                    to={`/code-lookup?code=${selectedChartSymbol}`}
                    className="sl-mini-pill"
                    style={{ marginLeft: 'auto' }}
                  >
                    前往 {selectedChartSymbol} 六维深度诊断 →
                  </Link>
                )}
              </div>
              {report.symbolSeries?.[selectedChartSymbol] ? (
                <SymbolTradeChart
                  series={report.symbolSeries[selectedChartSymbol]}
                  trades={report.trades.filter(t => t.code === selectedChartSymbol)}
                />
              ) : (
                <div className="sl-field-hint">该标的暂无区间价格序列</div>
              )}
            </div>
          )}

          {chartTab === 'yearly' && (
            <div style={{ display: 'flex', flexDirection: 'column', gap: 14 }}>
              <YearlyReturnChart
                rows={report.yearlyReturns}
                benchmarkLabel={report.benchmark}
              />
              <div className="sl-table-wrap">
                <table className="sl-table">
                  <thead>
                    <tr>
                      <th>年份</th>
                      <th>策略收益率</th>
                      <th>池内等权长持</th>
                      <th>基准 ({report.benchmark})</th>
                      <th>较基准超额</th>
                      <th>当年最大回撤</th>
                      <th>当年成交笔数</th>
                    </tr>
                  </thead>
                  <tbody>
                    {report.yearlyReturns.map(yr => (
                      <tr key={yr.year}>
                        <td><b>{yr.year}</b></td>
                        <td className={yr.strategyReturnPct >= 0 ? 'sl-side-buy' : 'sl-side-sell'}>
                          {fmtPct(yr.strategyReturnPct)}
                        </td>
                        <td>{fmtPct(yr.equalWeightReturnPct)}</td>
                        <td>{fmtPct(yr.benchmarkReturnPct)}</td>
                        <td className={yr.excessReturnPct >= 0 ? 'sl-side-buy' : 'sl-side-sell'}>
                          {fmtPct(yr.excessReturnPct)}
                        </td>
                        <td>-{fmtNum(yr.maxDrawdownPct)}%</td>
                        <td>{yr.tradeCount}</td>
                      </tr>
                    ))}
                  </tbody>
                </table>
              </div>
            </div>
          )}

          {/* 底部明细与历史对比区 */}
          <div className="sl-tabs" style={{ marginTop: 8 }}>
            <button
              type="button"
              className={`sl-tab ${detailTab === 'trades' ? 'is-active' : ''}`}
              onClick={() => setDetailTab('trades')}
            >
              逐笔交割单（{report.trades.length}）
            </button>
            <button
              type="button"
              className={`sl-tab ${detailTab === 'positions' ? 'is-active' : ''}`}
              onClick={() => setDetailTab('positions')}
            >
              期末持仓与最新待执行信号
            </button>
            <button
              type="button"
              className={`sl-tab ${detailTab === 'logs' ? 'is-active' : ''}`}
              onClick={() => setDetailTab('logs')}
            >
              沙箱运行日志（{report.logs?.length || 0}）
            </button>
            {canExecute && (
              <button
                type="button"
                className={`sl-tab ${detailTab === 'history' ? 'is-active' : ''}`}
                onClick={() => setDetailTab('history')}
              >
                历次改码回测对比（{runHistory.length}）
              </button>
            )}
          </div>

          {detailTab === 'trades' && (
            <div style={{ display: 'flex', flexDirection: 'column', gap: 10 }}>
              <div className="sl-shelf-row" style={{ justifyContent: 'space-between' }}>
                <div className="sl-range-pills">
                  <button
                    type="button"
                    className={`sl-mini-pill ${tradeFilterSymbol === 'ALL' ? 'is-active' : ''}`}
                    onClick={() => setTradeFilterSymbol('ALL')}
                  >
                    全部标的 ({report.trades.length})
                  </button>
                  {report.symbols.map(s => (
                    <button
                      key={s}
                      type="button"
                      className={`sl-mini-pill ${tradeFilterSymbol === s ? 'is-active' : ''}`}
                      onClick={() => setTradeFilterSymbol(s)}
                    >
                      {s} ({report.trades.filter(t => t.code === s).length})
                    </button>
                  ))}
                </div>
                {report.trades.length > 0 && (
                  <button type="button" className="sl-btn" onClick={exportTradesCsv}>
                    导出交割单 CSV
                  </button>
                )}
              </div>

              <div className="sl-table-wrap" style={{ maxHeight: 420, overflowY: 'auto' }}>
                <table className="sl-table">
                  <thead>
                    <tr>
                      <th>#</th>
                      <th>成交日 (信号日)</th>
                      <th>标的</th>
                      <th>方向</th>
                      <th>成交价</th>
                      <th>份额</th>
                      <th>成交额</th>
                      <th>佣金</th>
                      <th>该笔实现盈亏</th>
                      <th>后仓位</th>
                      <th>触发原因 (reason)</th>
                    </tr>
                  </thead>
                  <tbody>
                    {filteredTrades.length === 0 ? (
                      <tr>
                        <td colSpan={11} style={{ textAlign: 'center', padding: 24 }}>
                          当前回测区间内未触发任何成交
                        </td>
                      </tr>
                    ) : (
                      filteredTrades.map(t => (
                        <tr key={t.id}>
                          <td>{t.id}</td>
                          <td>
                            {t.date}
                            {t.signalDate && t.signalDate !== t.date && (
                              <span className="sl-field-hint"> ({t.signalDate})</span>
                            )}
                          </td>
                          <td>
                            <b>{t.code}</b> {t.name}
                          </td>
                          <td className={t.side === 'BUY' ? 'sl-side-buy' : 'sl-side-sell'}>
                            {t.side === 'BUY' ? '买入' : '卖出'}
                          </td>
                          <td>{t.price.toFixed(4)}</td>
                          <td>{t.shares.toLocaleString('zh-CN')}</td>
                          <td>{fmtMoney(t.amount)}</td>
                          <td>¥{t.fee.toFixed(2)}</td>
                          <td
                            className={
                              t.realizedPnl == null
                                ? ''
                                : t.realizedPnl >= 0
                                  ? 'sl-side-buy'
                                  : 'sl-side-sell'
                            }
                          >
                            {t.realizedPnl == null
                              ? '—'
                              : `${t.realizedPnl >= 0 ? '+' : ''}${fmtMoney(t.realizedPnl)} (${fmtPct(t.realizedPnlPct)})`}
                          </td>
                          <td>{t.positionWeightAfterPct.toFixed(1)}%</td>
                          <td>{t.reason}</td>
                        </tr>
                      ))
                    )}
                  </tbody>
                </table>
              </div>
            </div>
          )}

          {detailTab === 'positions' && (
            <div style={{ display: 'flex', flexDirection: 'column', gap: 14 }}>
              <div className="sl-table-wrap">
                <table className="sl-table">
                  <thead>
                    <tr>
                      <th>期末持仓 ETF</th>
                      <th>持有份额</th>
                      <th>可卖份额</th>
                      <th>移动平均成本</th>
                      <th>期末市值</th>
                      <th>占总资产权重</th>
                      <th>浮动盈亏</th>
                    </tr>
                  </thead>
                  <tbody>
                    {!report.finalPositions || report.finalPositions.length === 0 ? (
                      <tr>
                        <td colSpan={7} style={{ textAlign: 'center', padding: 20 }}>
                          回测期末为空仓持币状态（现金 {fmtMoney(metrics.finalValue)}）
                        </td>
                      </tr>
                    ) : (
                      report.finalPositions.map(pos => (
                        <tr key={pos.code}>
                          <td>
                            <b>{pos.code}</b> {pos.name}
                          </td>
                          <td>{pos.shares.toLocaleString('zh-CN')}</td>
                          <td>{pos.sellable_shares.toLocaleString('zh-CN')}</td>
                          <td>{pos.avg_cost.toFixed(4)}</td>
                          <td>{fmtMoney(pos.market_value)}</td>
                          <td>{(pos.weight * 100).toFixed(2)}%</td>
                          <td className={pos.unrealized_pnl >= 0 ? 'sl-side-buy' : 'sl-side-sell'}>
                            {pos.unrealized_pnl >= 0 ? '+' : ''}
                            {fmtMoney(pos.unrealized_pnl)} ({fmtPct(pos.unrealized_pnl_pct * 100)})
                          </td>
                        </tr>
                      ))
                    )}
                  </tbody>
                </table>
              </div>

              {report.pendingSignals && report.pendingSignals.length > 0 && (
                <div className="sl-banner sl-banner-ok">
                  <div>
                    <b>期末最新交易日（{report.endDate}）收盘产出的待执行调仓信号（供次一交易日开盘参考）：</b>
                    {report.pendingSignals.map((sig, i) => (
                      <div key={i} style={{ marginTop: 4 }}>
                        • {sig.code} {sig.name}：{sig.kind} → 目标值 {sig.value}（原因：{sig.reason || '策略信号'}）
                      </div>
                    ))}
                  </div>
                </div>
              )}
            </div>
          )}

          {detailTab === 'logs' && (
            <div className="sl-log-box">
              {report.logs && report.logs.length > 0
                ? report.logs.join('\n')
                : '本次回测策略未调用 ctx.log() / print() 输出额外调试日志，且无停牌或涨跌停拦截事件。'}
            </div>
          )}

          {detailTab === 'history' && canExecute && (
            <div className="sl-table-wrap">
              <table className="sl-table">
                <thead>
                  <tr>
                    <th>记录 #</th>
                    <th>时间</th>
                    <th>策略名称</th>
                    <th>标的池</th>
                    <th>区间</th>
                    <th>累计收益</th>
                    <th>年化 CAGR</th>
                    <th>最大回撤</th>
                    <th>夏普</th>
                    <th>操作</th>
                  </tr>
                </thead>
                <tbody>
                  {runHistory.length === 0 ? (
                    <tr>
                      <td colSpan={10} style={{ textAlign: 'center', padding: 20 }}>
                        暂无历史回测快照
                      </td>
                    </tr>
                  ) : (
                    runHistory.map(r => (
                      <tr key={r.id}>
                        <td>#{r.id}</td>
                        <td>{r.createdAt}</td>
                        <td><b>{r.strategyName}</b></td>
                        <td>{r.symbols.join(', ')}</td>
                        <td>{r.startDate} ~ {r.endDate}</td>
                        {r.status === 'FAILED' ? (
                          <td colSpan={4} className="sl-side-sell">
                            运行失败：{r.errorMessage || '校验或执行异常'}
                          </td>
                        ) : (
                          <>
                            <td className={(r.metrics?.totalReturnPct ?? 0) >= 0 ? 'sl-side-buy' : 'sl-side-sell'}>
                              {fmtPct(r.metrics?.totalReturnPct)}
                            </td>
                            <td>{fmtPct(r.metrics?.cagrPct)}</td>
                            <td className="sl-side-sell">-{fmtNum(r.metrics?.maxDrawdownPct)}%</td>
                            <td>{fmtNum(r.metrics?.sharpeRatio)}</td>
                          </>
                        )}
                        <td>
                          <div className="sl-range-pills">
                            {r.status === 'SUCCESS' && (
                              <button
                                type="button"
                                className="sl-mini-pill"
                                onClick={() => void handleReplayRun(r.id, false)}
                              >
                                查看报告
                              </button>
                            )}
                            <button
                              type="button"
                              className="sl-mini-pill"
                              onClick={() => void handleReplayRun(r.id, true)}
                            >
                              恢复该版代码
                            </button>
                          </div>
                        </td>
                      </tr>
                    ))
                  )}
                </tbody>
              </table>
            </div>
          )}
        </section>
      )}

      {/* 合规免责声明 */}
      <footer className="sl-disclaimer">
        风险提示与免责声明：本模块回测结果基于历史公开前复权行情、同源指数估值序列及设定佣金/滑点/T+1 规则进行确定性历史仿真，不包含场内实时盘口流动性冲击与极端折溢价损耗。历史回测业绩不预示未来实际表现，亦不构成任何投资建议或收益承诺；在将策略投入模拟盘或量化交易前，请充分评估极端市场回撤与策略过拟合风险。
      </footer>

      {/* AI 策略编写规范与 SDK 文档弹窗 */}
      {showPromptModal && (
        <div
          className="sl-modal-backdrop"
          onClick={() => setShowPromptModal(false)}
          role="dialog"
          aria-modal="true"
          aria-label="BriefMind Python 策略编写规范"
        >
          <div className="sl-modal" onClick={e => e.stopPropagation()}>
            <div className="sl-card-head">
              <span className="sl-card-title">外部 AI 策略编写规范 Prompt & SDK 说明书</span>
              <div className="sl-shelf-row">
                <button
                  type="button"
                  className="sl-btn sl-btn-accent"
                  onClick={() => void handleCopyPromptSpec()}
                >
                  一键复制全文
                </button>
                <button
                  type="button"
                  className="sl-btn"
                  onClick={() => setShowPromptModal(false)}
                >
                  关闭
                </button>
              </div>
            </div>
            <p className="sl-field-hint">
              使用方法：复制下方完整规范发给 Claude / ChatGPT / Cursor / DeepSeek，告诉它你想研究的 ETF 策略逻辑，将它输出的 <code>.py</code> 代码上传或粘贴回本页即可一次跑通。
            </p>
            <pre className="sl-log-box" style={{ maxHeight: 460 }}>
              {aiPromptSpec}
            </pre>
          </div>
        </div>
      )}
    </div>
  )
}
