import { useCallback, useEffect, useMemo, useRef, useState } from 'react'
import { Link } from 'react-router-dom'
import ReactMarkdown from 'react-markdown'
import type { EtfResearchView } from './codeLookup/types'
import {
  CardQuickActions,
  CompareDockStrip,
  HistoryReviewTrigger,
  ScreenerRadarPanel,
} from './stockPick/ScreenerInsightsPanel'
import { useAuth } from '../context/AuthContext'
import { IconAlertTriangle, IconLock, IconStockPick } from '../components/Icons'
import TaskStatusBanner from '../components/TaskStatusBanner'
import api from '../utils/api'
import {
  deletePageStateCache,
  dismissBackgroundTask,
  getPageStateCache,
  runBackgroundTask,
  setPageStateCache,
  useBackgroundTask,
} from '../utils/backgroundTasks'
import './MarketWatch.css'
import './StockPick.css'

const STOCK_PICK_SCAN_TASK = 'stock-pick:scan'
const STOCK_PICK_AI_COMPARE_TASK = 'stock-pick:ai-compare'
const STOCK_PICK_FORM_CACHE = 'stock-pick:form'
const STOCK_PICK_REPLAY_CACHE = 'stock-pick:replay'

/** 后端 record 的字段名与这里一一对应，改一处要同时改两边。 */
interface StockRow {
  code: string
  name: string | null
  industry: string | null
  industryUnknown?: boolean
  price: number | null
  pctChange: number | null
  amount: number | null
  turnoverRate: number | null
  totalMarketCap: number | null
  floatMarketCap: number | null
  pb: number | null
  peTtm: number | null
  roe: number | null
  revenueGrowth: number | null
  profitGrowth: number | null
  grossMargin: number | null
  debtRatio: number | null
  dividendYield: number | null
  change60d: number | null
  ytdChange: number | null
}

interface DimensionScore {
  key: string
  label: string
  weight: number
  score: number
}

interface PricePosition {
  pricePercentile: number | null
  drawdownFromHigh: number | null
  maxDrawdownInYear: number | null
  annualizedVolatility: number | null
  vsMa20: number | null
  vsMa60: number | null
  vsMa250: number | null
  /** 近 3 / 5 年年化（%）。样本不足时为空，不拿短样本冒充长期收益。 */
  threeYearCagr: number | null
  fiveYearCagr: number | null
  /** 近 3 年峰谷最大回撤（%）及之后是否回到回撤前高点。 */
  maxDrawdownThreeYear: number | null
  threeYearDrawdownRecovered: boolean | null
  barCount: number
  lastTradeDate: string | null
  degradations: string[]
  available: boolean
}

interface StockProspectDimension {
  key: string
  label: string
  weight: number
  score: number | null
  coverage: number | null
  note: string
}

interface StockProspect {
  verdict: 'STRONG_PROSPECT' | 'SOLID_VALUE' | 'NEED_VERIFY' | 'WATCH_RISK' | string
  verdictLabel: string
  score: number | null
  coverage: number
  longTermTag: 'UP' | 'MIXED' | 'FLAT_OR_DOWN' | 'INSUFFICIENT' | string
  longTermLabel: string
  sunsetRisk: boolean
  peg: number | null
  pegBasis: string | null
  pePercentile: number | null
  valuationPeTtm: number | null
  peHistoryCount: number | null
  peWindowFrom: string | null
  peAsOf: string | null
  revenueCagr3y: number | null
  profitCagr3y: number | null
  ocfToNetProfit: number | null
  goodwillRatio: number | null
  receivableRatio: number | null
  currentRatio: number | null
  latestReportDate: string | null
  warehouseFinancialHit: boolean
  warehouseValuationHit: boolean
  dimensions: StockProspectDimension[]
  highlights: string[]
  warnings: string[]
}

interface Selected {
  row: StockRow
  bucket: 'STEADY' | 'GROWTH'
  score: number
  dimensions: DimensionScore[]
  factorPercentiles: Record<string, number> | null
  reasons: string[]
  risks: string[]
  degradations: string[]
  position: PricePosition | null
  prospect?: StockProspect | null
}

interface EtfAssessmentDimension {
  key: string
  label: string
  weight: number
  score: number | null
  coverage: number | null
  notApplicable: boolean
  note: string
}

interface EtfAssessment {
  role: 'GROWTH_SWING' | 'CORE_BROAD' | 'DIVIDEND_HOLD' | 'OVERSEAS_CORE' | 'SECTOR_OTHER' | string
  roleLabel: string
  stage: 'LOW_PICK' | 'WATCH_MID' | 'HIGH_TRIM' | 'CAUTION_SUNSET' | 'INSUFFICIENT' | string
  stageLabel: string
  score: number | null
  coverage: number
  dimensions: EtfAssessmentDimension[]
  highlights: string[]
  risks: string[]
  strategyTip: string
  overseasPremiumNote: string | null
  sunsetFlag: boolean
}

/**
 * 一张指数卡。**单位是指数**，ETF 只是取价格位置与规模的手段。
 *
 * 每条可空数值都配了一个状态串，后端保证 `xStatus != null ⟺ 对应数值 == null`，
 * 于是渲染时不需要任何「猜」：值为 null 就直接印状态串。前端**不再**有 `|| '—'` 这种兜底。
 */
interface IndexFundItem {
  etfResearch?: EtfResearchView | null
  indexCode: string
  indexName: string
  category: string
  etfCode: string | null
  etfName: string | null
  tracking: string
  price: number | null
  pctChange: number | null
  amountYi: number | null
  scaleYi: number | null
  pricePercentile: number | null
  drawdownFromHigh: number | null
  maxDrawdownInYear: number | null
  annualizedVolatility: number | null
  vsMa250: number | null
  peTtm: number | null
  pePercentile: number | null
  priceStatus: string | null
  pctChangeStatus: string | null
  amountStatus: string | null
  scaleStatus: string | null
  positionStatus: string | null
  peStatus: string | null
  percentileStatus: string | null
  quoteSource: string | null
  positionSource: string | null
  valuationSource: string | null
  percentileMethod: string | null
  valuationTradeDate: string | null
  barCount: number | null
  lastTradeDate: string | null
  notes: string[]
  /**
   * 本次条件下的判定，取值见后端 `ScreeningRules.IndexQualification`。
   *
   * 四个取值里 `no_conditions`（用户一条指数条件都没填）**不渲染徽章**：
   * 那种情况下每张卡都挂一个「未设条件」只是噪音，整段用一句标题说明更清楚。
   */
  qualification: 'qualified' | 'blocked' | 'unconfirmed' | 'no_conditions'
  /** 被哪条挡下 / 哪条判不了。`blocked`、`unconfirmed` 时非空。 */
  qualificationReasons: string[]
  threeYearCagr?: number | null
  fiveYearCagr?: number | null
  maxDrawdownThreeYear?: number | null
  threeYearDrawdownRecovered?: boolean | null
  assessment?: EtfAssessment | null
}

/** 回显当时生效的条件（解析默认值之后）。后端一直有这一块，前端此前漏声明了。 */
interface ScreenerParamsView {
  mode: string
  bucket: string
  perBucket: number
  peMax: number | null
  pePercentileMax: number | null
  marketCapMinYi: number | null
  pbMax: number | null
  dividendYieldMin: number | null
  roeMin: number | null
  debtRatioMax: number | null
  excludedIndustries: string[]
  revenueGrowthMin: number | null
  profitGrowthMin: number | null
  excludeLongTermWeak?: boolean | null
}

/**
 * 筛选历史一行。
 *
 * 字段与后端 `ScreenerHistoryDTO.Item` 一一对应：**只有摘要列，没有整页快照**——
 * 快照几十 KB，列表页读它纯属浪费。要点开某一条时才去取详情。
 */
interface HistoryRef {
  code: string
  name: string | null
  qualified: boolean
}

interface HistoryItem {
  id: number
  scannedAt: string
  scannedByEmail: string | null
  mode: string
  bucket: string
  perBucket: number
  scanned: number
  afterVetoes: number
  steadyPool: number
  growthPool: number
  shortlistFetched: number
  indexCount: number
  qualifiedIndexCount: number
  indices: HistoryRef[]
  steadyStocks: HistoryRef[]
  growthStocks: HistoryRef[]
  appliedParams: ScreenerParamsView | null
}

interface HistoryPage {
  records: HistoryItem[]
  total: number
  pages: number
  current: number
  size: number
}

interface AiCompareBrief {
  code: string
  name: string
  industry: string
  bucketLabel: string
  valuationTag: string
  growthTag: string
  qualityTag: string
  recentNewsCount: number
  recentNewsHeadline: string
  redFlags: string[]
}

interface AiCompareResponse {
  scopeLabel: string
  candidateCount: number
  aiGenerated: boolean
  newsMatchedCount: number
  briefs: AiCompareBrief[]
  markdown: string
  generatedAt: string
  disclaimer: string
}

/** 类别顺序。**顺序在这里写死**，不按数据里出现的先后——那会随池子内容变来变去。 */
const CATEGORY_ORDER = ['broad', 'strategy', 'sector', 'theme', 'overseas', 'other']

const ROLE_TABS = [
  { key: 'ALL', label: '全部策略' },
  { key: 'GROWTH_SWING', label: '科技与创业板 · 波段' },
  { key: 'CORE_BROAD', label: '核心宽基 · 攒底仓' },
  { key: 'DIVIDEND_HOLD', label: '红利与价值 · 长持' },
  { key: 'OVERSEAS_CORE', label: '海外优质 · 纳指标普' },
  { key: 'SECTOR_OTHER', label: '传统与周期' },
] as const

const STAGE_TABS = [
  { key: 'LOW_PICK', label: '低估与前景精选' },
  { key: 'HIGH_TRIM', label: '高位止盈观察' },
  { key: 'WATCH_MID', label: '中性 · 定投跟踪' },
  { key: 'CAUTION_SUNSET', label: '夕阳 / 风险警示' },
] as const

function stageBadgeClass(stage: string): string {
  switch (stage) {
    case 'LOW_PICK':
      return 'stage-low'
    case 'HIGH_TRIM':
      return 'stage-high'
    case 'CAUTION_SUNSET':
      return 'stage-caution'
    case 'WATCH_MID':
      return 'stage-mid'
    default:
      return 'stage-muted'
  }
}

function verdictBadgeClass(verdict: string): string {
  switch (verdict) {
    case 'STRONG_PROSPECT':
      return 'stage-low'
    case 'SOLID_VALUE':
      return 'stage-mid'
    case 'WATCH_RISK':
      return 'stage-caution'
    default:
      return 'stage-muted'
  }
}

function longTermBadgeClass(tag: string): string {
  switch (tag) {
    case 'UP':
      return 'stage-low'
    case 'MIXED':
      return 'stage-high'
    case 'FLAT_OR_DOWN':
      return 'stage-caution'
    default:
      return 'stage-muted'
  }
}

function sortStocks(items: Selected[], sortBy: 'score' | 'prospect'): Selected[] {
  if (sortBy === 'score') return items
  return [...items].sort((a, b) => {
    const sa = a.prospect?.score ?? -1
    const sb = b.prospect?.score ?? -1
    if (sb !== sa) return sb - sa
    if (b.score !== a.score) return b.score - a.score
    return a.row.code.localeCompare(b.row.code)
  })
}

function compareByAssessmentScore(a: IndexFundItem, b: IndexFundItem) {
  const sa = a.assessment?.score ?? -1
  const sb = b.assessment?.score ?? -1
  if (sb !== sa) return sb - sa
  const pa = a.pePercentile ?? 999
  const pb = b.pePercentile ?? 999
  if (pa !== pb) return pa - pb
  return a.indexCode.localeCompare(b.indexCode)
}

const CATEGORY_LABEL: Record<string, string> = {
  broad: '宽基',
  strategy: '红利与策略',
  sector: '行业',
  theme: '主题',
  overseas: '海外',
  other: '其它',
}

const categoryLabel = (c: string) => CATEGORY_LABEL[c] ?? c

/** 每个类别首次渲染多少张。展开是纯本地 state，不进 URL、不发请求。 */
const DEFAULT_PER_CATEGORY = 12

interface VetoCount {
  rule: string
  label: string
  count: number
}

interface Summary {
  scanned: number
  afterVetoes: number
  steadyPool: number
  growthPool: number
  shortlistFetched: number
  vetoCounts: VetoCount[]
  degradations: string[]
  notes: string[]
}

interface ScanResult {
  dataTime: string
  priceAsOf: string
  appliedParams: ScreenerParamsView | null
  summary: Summary
  indexFunds: IndexFundItem[]
  steadyStocks: Selected[]
  growthStocks: Selected[]
  disclaimer: string
}

interface Form {
  mode: string
  bucket: string
  perBucket: string
  peMax: string
  /** PE 分位上限 %。**只作用于指数基金**：个股在东财口径下没有自身的 PE 历史分位。 */
  pePercentileMax: string
  marketCapMinYi: string
  pbMax: string
  dividendYieldMin: string
  roeMin: string
  debtRatioMax: string
  excludedIndustries: string[]
  revenueGrowthMin: string
  profitGrowthMin: string
  excludeLongTermWeak: boolean
}

const DEFAULT_FORM: Form = {
  mode: 'index_first',
  bucket: 'both',
  perBucket: '5',
  peMax: '',
  pePercentileMax: '',
  marketCapMinYi: '',
  pbMax: '',
  dividendYieldMin: '',
  roeMin: '',
  debtRatioMax: '',
  excludedIndustries: [],
  revenueGrowthMin: '',
  profitGrowthMin: '',
  excludeLongTermWeak: true,
}

/** 人工核实清单：这些事项没有数据源，只能由人去看公告。 */
const MANUAL_CHECKS = [
  '公告里是否有大额商誉、减值计提',
  '大股东质押比例、近期减持与限售解禁安排',
  '是否有诉讼、处罚、问询函，审计意见是否为非标',
  '关联交易与资金占用情况',
  '实控人是否稳定，是否存在借壳或重组历史',
]

function num(v: number | null | undefined, digits = 2) {
  if (v === null || v === undefined) return '—'
  return Number(v).toFixed(digits)
}

function signed(v: number | null | undefined, digits = 2) {
  if (v === null || v === undefined) return '—'
  const n = Number(v)
  return `${n > 0 ? '+' : ''}${n.toFixed(digits)}%`
}

function yi(v: number | null | undefined) {
  if (v === null || v === undefined) return '—'
  return `${Number(v).toFixed(2)} 亿`
}

/**
 * 本次判定的排序权重：**合格在前，其次判不了，最后是被条件挡下的**。
 *
 * 不合格的那些**不隐藏**（隐藏就回到了「池子里只有这几个」的错觉）——放在后面，
 * 并挂着被谁挡下的原因。判不了的排在被挡下之前：它既不是坏消息也不是好消息。
 */
const QUAL_RANK: Record<IndexFundItem['qualification'], number> = {
  qualified: 0,
  unconfirmed: 1,
  blocked: 2,
  no_conditions: 0, // 一条条件都没填时没有判定，不该因此被排到后面
}

/**
 * 同一估值来源内部的排序：判定 → 分位升序 → 规模降序 → 指数代码升序。
 *
 * 缺值的排在最后，**不当成最小或最大**：没有分位不等于分位为 0，
 * 把它排到最前面会让人读成「最便宜的那几个，只是没数而已」。
 * 末位的 `indexCode` 只是为了同样两条数据每次渲染顺序一致——顺序会跳的榜单没法核对。
 */
function compareIndexFund(a: IndexFundItem, b: IndexFundItem) {
  const ra = QUAL_RANK[a.qualification] ?? 0
  const rb = QUAL_RANK[b.qualification] ?? 0
  if (ra !== rb) return ra - rb
  if (a.pePercentile !== b.pePercentile) {
    if (a.pePercentile === null) return 1
    if (b.pePercentile === null) return -1
    return a.pePercentile - b.pePercentile
  }
  if (a.scaleYi !== b.scaleYi) {
    if (a.scaleYi === null) return 1
    if (b.scaleYi === null) return -1
    return b.scaleYi - a.scaleYi
  }
  return a.indexCode.localeCompare(b.indexCode)
}

/**
 * 按估值来源分子组，各组内部排序。
 *
 * 组顺序按来源名固定（否则每次渲染顺序都可能变，没法核对）。**「未接入估值来源」那一组排最后**：
 * 它没有分位可比，摆在最前面会被读成「这批指数里最靠前的几个」，而它恰恰是信息最少的一组。
 */
function subgroupsOf(items: IndexFundItem[]) {
  const sources = [...new Set(items.map(f => f.valuationSource))]
    .sort((a, b) => {
      if (a === b) return 0
      if (a === null) return 1      // 没接来源的排最后
      if (b === null) return -1
      return a.localeCompare(b)
    })
  return sources.map(source => ({
    source,
    items: items.filter(f => f.valuationSource === source).sort(compareIndexFund),
  }))
}

/** 本次判定的统计。页面上「共 N 个指数」必须拆成入选/挡下/未确认，否则扩容看不出来。 */
function qualCounts(items: IndexFundItem[]) {
  const by = (q: IndexFundItem['qualification']) => items.filter(f => f.qualification === q).length
  const counts = {
    total: items.length,
    qualified: by('qualified'),
    blocked: by('blocked'),
    unconfirmed: by('unconfirmed'),
    noConditions: by('no_conditions'),
  }
  // 一条指数条件都没填时后端不做判定，四类计数里只会有 noConditions —— 页面上要说这件事
  return { ...counts, judged: counts.qualified + counts.blocked + counts.unconfirmed > 0 }
}

/** 空字符串 = 用户没填 = 走后端默认，不能当成 0 发过去。 */
function buildPayload(form: Form) {
  const payload: Record<string, unknown> = {
    mode: form.mode,
    bucket: form.bucket,
    perBucket: Number(form.perBucket),
    excludeLongTermWeak: form.excludeLongTermWeak,
  }
  const putNumber = (key: string, raw: string) => {
    if (raw.trim() === '') return
    const n = Number(raw)
    if (Number.isFinite(n)) payload[key] = n
  }
  putNumber('peMax', form.peMax)
  putNumber('pePercentileMax', form.pePercentileMax)
  putNumber('marketCapMinYi', form.marketCapMinYi)
  putNumber('pbMax', form.pbMax)
  putNumber('dividendYieldMin', form.dividendYieldMin)
  putNumber('roeMin', form.roeMin)
  putNumber('debtRatioMax', form.debtRatioMax)
  putNumber('revenueGrowthMin', form.revenueGrowthMin)
  putNumber('profitGrowthMin', form.profitGrowthMin)
  if (form.excludedIndustries.length > 0) payload.excludedIndustries = form.excludedIndustries
  return payload
}

/**
 * 回显「本次真正生效的条件」。
 *
 * 留空的三格要写出**它到底变成了什么**：`peMax` / `marketCapMinYi` / `pbMax` /
 * `debtRatioMax` 留空是「按档位默认」，而 `pePercentileMax` 留空是「不限」——
 * 指数没有档位。都写成「未填」等于把两个不同的含义糊成一件事。
 */
function paramRows(p: ScreenerParamsView): Array<[string, string]> {
  const rows: Array<[string, string]> = [
    ['类别', p.mode === 'index_only' ? '只看指数基金' : p.mode === 'stock_only' ? '只看个股' : '指数基金优先'],
    ['档位', p.bucket === 'steady' ? '只看稳健低估' : p.bucket === 'growth' ? '只看低估成长' : '两档都出'],
    ['每档只数', String(p.perBucket)],
    ['PE(TTM) 上限', p.peMax === null
      ? '按档位默认（稳健 30 / 成长 45）；指数不限'
      : num(p.peMax)],
    ['PE 分位上限', p.pePercentileMax === null ? '不限' : `${num(p.pePercentileMax)}%（只作用于指数）`],
    ['市值下限', p.marketCapMinYi === null
      ? '按档位默认（稳健 200 亿 / 成长 50 亿）；指数不限'
      : `${num(p.marketCapMinYi)} 亿`],
  ]
  if (p.pbMax !== null) rows.push(['PB 上限', num(p.pbMax)])
  if (p.dividendYieldMin !== null) rows.push(['股息率下限', `${num(p.dividendYieldMin)}%`])
  if (p.roeMin !== null) rows.push(['ROE 下限', `${num(p.roeMin)}%`])
  if (p.debtRatioMax !== null) rows.push(['资产负债率上限', `${num(p.debtRatioMax)}%`])
  else rows.push(['资产负债率上限', '按档位默认（稳健 65% / 成长 75%）'])
  if (p.revenueGrowthMin !== null) rows.push(['营收同比下限', `${num(p.revenueGrowthMin)}%`])
  if (p.profitGrowthMin !== null) rows.push(['净利同比下限', `${num(p.profitGrowthMin)}%`])
  rows.push(['排除长期走弱 / 夕阳标的', p.excludeLongTermWeak ? '已开启' : '未开启'])
  rows.push(['排除行业', p.excludedIndustries.length > 0 ? p.excludedIndustries.join('、') : '不排除'])
  return rows
}

/**
 * 条件面板 ← 当时的生效条件。
 *
 * 数字回填成字符串，null 回填成空串（空串 = 没填 = 走后端默认）。
 * **不要**把 null 写成 '0'：那会变成「PE 上限 0」，一个永远筛不出东西的条件。
 */
function formFromParams(p: ScreenerParamsView): Form {
  const s = (v: number | null | undefined) => (v === null || v === undefined ? '' : String(v))
  return {
    mode: p.mode,
    bucket: p.bucket,
    perBucket: String(p.perBucket),
    peMax: s(p.peMax),
    pePercentileMax: s(p.pePercentileMax),
    marketCapMinYi: s(p.marketCapMinYi),
    pbMax: s(p.pbMax),
    dividendYieldMin: s(p.dividendYieldMin),
    roeMin: s(p.roeMin),
    debtRatioMax: s(p.debtRatioMax),
    excludedIndustries: p.excludedIndustries ?? [],
    revenueGrowthMin: s(p.revenueGrowthMin),
    profitGrowthMin: s(p.profitGrowthMin),
    excludeLongTermWeak: Boolean(p.excludeLongTermWeak),
  }
}

const MODE_LABEL: Record<string, string> = {
  index_first: '指数基金优先',
  index_only: '只看指数基金',
  stock_only: '只看个股',
}
const BUCKET_LABEL: Record<string, string> = {
  both: '两档都出',
  steady: '只看稳健低估',
  growth: '只看低估成长',
}

/** 一行入选标的：`名称(代码)`，超过 `limit` 个就用「等」收尾，不换行堆成一片。 */
function refLine(refs: HistoryRef[], limit = 8): string {
  if (refs.length === 0) return '无'
  const shown = refs.slice(0, limit).map(r => `${r.name || r.code}(${r.code})`)
  return refs.length > limit ? `${shown.join('、')} 等 ${refs.length} 个` : shown.join('、')
}

function FactorBars({ item }: { item: Selected }) {
  return (
    <div className="stockpick-factors">
      {item.dimensions.map(d => (
        <div key={d.key} className="stockpick-factor">
          <span className="stockpick-factor-label">{d.label}</span>
          <span className="stockpick-factor-track">
            <span className="stockpick-factor-fill" style={{ width: `${Math.max(0, Math.min(100, d.score))}%` }} />
          </span>
          <span className="stockpick-factor-value">
            {num(d.score, 1)} <em>·权重 {(d.weight * 100).toFixed(0)}%</em>
          </span>
        </div>
      ))}
    </div>
  )
}

/**
 * 一个小标题 + 列表。`tone` 决定标题的颜色：`reason` 绿（通过类）、`risk` 黄（风险/降级）、
 * `info` 蓝（「判不了」这类既非通过也非失败的信息，用绿色会被读成入选理由）。
 */
function List({ title, items, tone }: { title: string; items: string[]; tone: 'reason' | 'risk' | 'info' }) {
  if (items.length === 0) return null
  return (
    <div className={`stockpick-list stockpick-list-${tone}`}>
      <h5>{title}</h5>
      <ul>
        {items.map((t, i) => <li key={`${i}-${t}`}>{t}</li>)}
      </ul>
    </div>
  )
}

function StockCandidate({ item, rank }: { item: Selected; rank: number }) {
  const r = item.row
  const pos = item.position
  const p = item.prospect ?? null
  const risky = item.risks.length > 0

  return (
    <article className={`stockpick-card ${p ? `stockpick-stock-card ${verdictBadgeClass(p.verdict)}` : ''}`}>
      <header className="stockpick-card-head">
        <div>
          <h4>
            <span className="stockpick-rank">{rank}</span>
            {r.name || '—'}
            <span className="stockpick-code">{r.code}</span>
          </h4>
          <div className="stockpick-meta">
            <span>{r.industry || '行业不可确认'}</span>
            <span className={`stockpick-badge risk-${item.bucket === 'STEADY' ? 'low' : 'mid'}`}>
              风险等级 {item.bucket === 'STEADY' ? '中低' : '中'}
            </span>
            {p && (
              <span className={`stockpick-badge ${verdictBadgeClass(p.verdict)}`}>
                {p.verdictLabel}
              </span>
            )}
            {p && (
              <span className={`stockpick-badge ${longTermBadgeClass(p.longTermTag)}`}>
                {p.longTermLabel}
              </span>
            )}
            <span className="stockpick-score">池内分 {num(item.score, 1)}</span>
            {p && p.score !== null && (
              <span className="stockpick-score">
                前景分 {num(p.score, 1)} <em>· 覆盖 {(p.coverage * 100).toFixed(0)}%</em>
              </span>
            )}
          </div>
        </div>
      </header>

      <div className="stockpick-numbers">
        <div><label>最新价</label><span>{num(r.price)}</span></div>
        <div><label>当日</label><span>{signed(r.pctChange)}</span></div>
        <div><label>PE(TTM)</label><span>{num(r.peTtm)}</span></div>
        <div>
          <label>{p?.pegBasis ? `PEG（${p.pegBasis}）` : 'PEG'}</label>
          <span>{p?.peg == null ? '未确认' : num(p.peg, 2)}</span>
        </div>
        <div><label>市净率</label><span>{num(r.pb)}</span></div>
        <div><label>股息率</label><span>{r.dividendYield === null ? '—' : `${num(r.dividendYield)}%`}</span></div>
        <div><label>ROE(加权)</label><span>{r.roe === null ? '—' : `${num(r.roe)}%`}</span></div>
        <div><label>资产负债率</label><span>{r.debtRatio === null ? '—' : `${num(r.debtRatio)}%`}</span></div>
        <div><label>毛利率</label><span>{r.grossMargin === null ? '—' : `${num(r.grossMargin)}%`}</span></div>
        <div><label>营收同比</label><span>{signed(r.revenueGrowth)}</span></div>
        <div><label>净利同比</label><span>{signed(r.profitGrowth)}</span></div>
        <div>
          <label>总市值</label>
          <span>{r.totalMarketCap === null && r.floatMarketCap === null ? '—' : yi((r.totalMarketCap ?? r.floatMarketCap ?? 0) / 1e8)}</span>
        </div>
        <div><label>成交额</label><span>{r.amount === null ? '—' : yi(r.amount / 1e8)}</span></div>
      </div>

      {p && (
        <div className="stockpick-prospect-box">
          <h5>多期财报质量与本地同源估值核对（零外呼读仓库）</h5>
          <div className="stockpick-numbers">
            <div className={p.warehouseValuationHit ? '' : 'stockpick-cell-wide'}>
              <label>自身 PE 历史分位（同源）</label>
              <span className={p.warehouseValuationHit ? '' : 'stockpick-muted-val'}>
                {p.pePercentile != null
                  ? `${num(p.pePercentile, 1)}%（${p.peHistoryCount ?? '—'} 日 · 自 ${p.peWindowFrom ?? '—'}）`
                  : '本地仓库待同步（点底部去代码查询可实时拉取）'}
              </span>
            </div>
            <div>
              <label>营收 3 年 CAGR</label>
              <span className={p.revenueCagr3y == null ? 'stockpick-muted-val' : ''}>
                {p.revenueCagr3y == null ? (p.warehouseFinancialHit ? '年报不足 3 年' : '仓库待同步') : signed(p.revenueCagr3y)}
              </span>
            </div>
            <div>
              <label>净利 3 年 CAGR</label>
              <span className={p.profitCagr3y == null ? 'stockpick-muted-val' : ''}>
                {p.profitCagr3y == null ? (p.warehouseFinancialHit ? '年报不足或亏损' : '仓库待同步') : signed(p.profitCagr3y)}
              </span>
            </div>
            <div>
              <label>经营现金流 / 净利</label>
              <span className={p.ocfToNetProfit == null ? 'stockpick-muted-val' : ''}>
                {p.ocfToNetProfit == null ? (p.warehouseFinancialHit ? '未披露或净利≤0' : '仓库待同步') : `${num(p.ocfToNetProfit, 2)}x`}
              </span>
            </div>
            <div>
              <label>商誉占净资产</label>
              <span className={p.goodwillRatio == null ? 'stockpick-muted-val' : ''}>
                {p.goodwillRatio == null ? (p.warehouseFinancialHit ? '未披露' : '仓库待同步') : `${num(p.goodwillRatio, 1)}%`}
              </span>
            </div>
            <div>
              <label>应收占营收</label>
              <span className={p.receivableRatio == null ? 'stockpick-muted-val' : ''}>
                {p.receivableRatio == null ? (p.warehouseFinancialHit ? '未披露' : '仓库待同步') : `${num(p.receivableRatio, 1)}%`}
              </span>
            </div>
            <div>
              <label>流动比率</label>
              <span className={p.currentRatio == null ? 'stockpick-muted-val' : ''}>
                {p.currentRatio == null ? (p.warehouseFinancialHit ? '未披露' : '仓库待同步') : `${num(p.currentRatio, 2)}x`}
              </span>
            </div>
            <div>
              <label>仓库最新财报期</label>
              <span className={p.latestReportDate == null ? 'stockpick-muted-val' : ''}>
                {p.latestReportDate ?? '仓库待同步'}
              </span>
            </div>
          </div>

          <div className="stockpick-factors">
            {p.dimensions.map(d => (
              <div key={d.key} className="stockpick-factor" title={d.note}>
                <span className="stockpick-factor-label">{d.label}</span>
                <span className="stockpick-factor-track">
                  <span
                    className={`stockpick-factor-fill ${d.score === null ? 'na' : ''}`}
                    style={{ width: d.score === null ? '0%' : `${Math.max(0, Math.min(100, d.score))}%` }}
                  />
                </span>
                <span className="stockpick-factor-value">
                  {d.score === null ? '待补齐' : num(d.score, 1)}
                  <em> · 权重 {d.weight}%</em>
                </span>
              </div>
            ))}
          </div>

          {p.highlights.length > 0 && <List title="前景与质量亮点" items={p.highlights} tone="reason" />}
          {p.warnings.length > 0 && <List title="前景与财报风险提示" items={p.warnings} tone="risk" />}
        </div>
      )}

      <div className="stockpick-position">
        <h5>价格位置（前复权，非估值口径）</h5>
        {pos && pos.available ? (
          <div className="stockpick-numbers">
            <div><label>一年价格分位</label><span>{pos.pricePercentile === null ? '—' : `${num(pos.pricePercentile, 1)}%`}</span></div>
            <div><label>距一年最高点</label><span>{pos.drawdownFromHigh === null ? '—' : `-${num(pos.drawdownFromHigh, 1)}%`}</span></div>
            <div><label>一年最大回撤</label><span>{pos.maxDrawdownInYear === null ? '—' : `${num(pos.maxDrawdownInYear, 1)}%`}</span></div>
            <div><label>年化波动</label><span>{pos.annualizedVolatility === null ? '—' : `${num(pos.annualizedVolatility, 1)}%`}</span></div>
            <div><label>对 MA20</label><span>{signed(pos.vsMa20)}</span></div>
            <div><label>对 MA250</label><span>{pos.vsMa250 === null ? '未确认' : signed(pos.vsMa250)}</span></div>
            <div><label>近 3 年年化</label><span>{pos.threeYearCagr === null ? '样本不足' : signed(pos.threeYearCagr)}</span></div>
            <div><label>近 5 年年化</label><span>{pos.fiveYearCagr === null ? '样本不足' : signed(pos.fiveYearCagr)}</span></div>
            <div><label>近 3 年最大回撤</label><span>{pos.maxDrawdownThreeYear === null ? '样本不足' : `${num(pos.maxDrawdownThreeYear, 1)}%`}</span></div>
            <div>
              <label>回撤是否修复</label>
              <span>
                {pos.maxDrawdownThreeYear === null
                  ? '样本不足'
                  : pos.threeYearDrawdownRecovered === null
                    ? '未确认'
                    : pos.threeYearDrawdownRecovered ? '已回到高点' : '尚未回到高点'}
              </span>
            </div>
            <div><label>日线截止</label><span>{pos.lastTradeDate || '—'}</span></div>
          </div>
        ) : (
          <p className="stockpick-gap">未取到日线，价格位置维未计入本次得分。</p>
        )}
        <p className="stockpick-note">
          {p?.warehouseValuationHit
            ? `已命中本地仓库同源 PE 历史（eastmoney-valueanalysis，最新 PE ${num(p.valuationPeTtm)}，截止 ${p.peAsOf ?? '—'}），不与行情快照 f115 混用。`
            : '该股尚未写入本地仓库 PE 历史；筛选页不逐只外呼东财估值历史，点下方「去代码查询」可按需实时拉取完整 PE 分位与六维诊断。'}
        </p>
      </div>

      <FactorBars item={item} />

      <List title="入选理由（全部来自上方数字）" items={item.reasons} tone="reason" />
      {risky && <List title="风险清单" items={item.risks} tone="risk" />}
      {item.degradations.length > 0 && <List title="数据降级" items={item.degradations} tone="risk" />}

      <div className="stockpick-card-foot">
        <Link className="stockpick-detail-link" to={`/code-lookup?code=${encodeURIComponent(r.code)}`}>
          去代码查询查看六维深度诊断、完整历史分位与参考区间 →
        </Link>
        <CardQuickActions code={r.code} name={r.name} assetType="STOCK" />
      </div>
    </article>
  )
}

/**
 * 指数卡里的一格。
 *
 * **有值渲染值，无值渲染那一格自己的原因串**——指数卡里不再出现破折号。
 * 后端保证 `status` 在 `value` 为 null 时非空；万一没有，也得把「没有原因」这件事
 * 印出来，而不是留一格空白：空白的读法太多了，读者会以为是我们没取到、或者以为那是 0。
 *
 * 缺值的格子跨两列：原因串是一句话，而一列的宽度只有 104px，硬挤会变成竖着一列字。
 */
function Cell({ label, value, status, format }: {
  label: string
  value: number | null
  status: string | null
  format: (v: number) => string
}) {
  if (value === null || value === undefined) {
    return (
      <div className="stockpick-cell-wide">
        <label>{label}</label>
        <span className="stockpick-missing">{status || '未确认（后端未给出原因，请反馈）'}</span>
      </div>
    )
  }
  return (
    <div>
      <label>{label}</label>
      <span>{format(value)}</span>
    </div>
  )
}

/**
 * 判定 → 徽章。〔`no_conditions` 返回 null：一条指数条件都没填时不做判定，
 * 每张卡挂个「未设条件」只是噪音，整段用一句标题说明就够了。〕
 */
function qualBadge(q: IndexFundItem['qualification']): { text: string; cls: string } | null {
  switch (q) {
    case 'qualified':
      return { text: '本次入选', cls: 'qual-ok' }
    case 'blocked':
      return { text: '被条件挡下', cls: 'qual-blocked' }
    case 'unconfirmed':
      return { text: '数据不足 · 未确认', cls: 'qual-pending' }
    default:
      return null
  }
}

function EtfPickCard({ item, rank }: { item: IndexFundItem; rank: number }) {
  const a = item.assessment
  if (!a) return null
  const recoveredText = item.maxDrawdownThreeYear == null
    ? '样本不足'
    : item.threeYearDrawdownRecovered === null || item.threeYearDrawdownRecovered === undefined
      ? '未确认'
      : item.threeYearDrawdownRecovered ? '已修复' : '未回到高点'

  return (
    <article className={`stockpick-card stockpick-etf-pick-card ${stageBadgeClass(a.stage)}`}>
      <header className="stockpick-card-head">
        <div>
          <h4>
            <span className="stockpick-rank">{rank}</span>
            {item.indexName}
            {item.etfCode && <span className="stockpick-code">{item.etfCode}</span>}
          </h4>
          <div className="stockpick-meta">
            <span className="stockpick-badge stockpick-role-badge">{a.roleLabel}</span>
            <span className={`stockpick-badge ${stageBadgeClass(a.stage)}`}>{a.stageLabel}</span>
            {a.score !== null && (
              <span className="stockpick-score">
                评估分 {num(a.score, 1)} <em>· 覆盖 {(a.coverage * 100).toFixed(0)}%</em>
              </span>
            )}
            {item.etfName && <span>{item.etfName}</span>}
          </div>
        </div>
      </header>

      <div className="stockpick-numbers">
        <div>
          <label>PE 分位（{item.valuationSource ?? '无源'}）</label>
          <span>{item.pePercentile === null ? '未确认' : `${num(item.pePercentile, 1)}%`}</span>
        </div>
        <div><label>PE(TTM)</label><span>{item.peTtm === null ? '未确认' : num(item.peTtm)}</span></div>
        <div><label>一年价格分位</label><span>{item.pricePercentile === null ? '未确认' : `${num(item.pricePercentile, 1)}%`}</span></div>
        <div><label>近 3 年年化</label><span>{item.threeYearCagr == null ? '样本不足' : signed(item.threeYearCagr)}</span></div>
        <div><label>近 5 年年化</label><span>{item.fiveYearCagr == null ? '样本不足' : signed(item.fiveYearCagr)}</span></div>
        <div>
          <label>3 年最大回撤</label>
          <span>{item.maxDrawdownThreeYear == null ? '样本不足' : `${num(item.maxDrawdownThreeYear, 1)}% · ${recoveredText}`}</span>
        </div>
        <div><label>基金规模</label><span>{item.scaleYi === null ? '未确认' : yi(item.scaleYi)}</span></div>
        <div><label>当日成交额</label><span>{item.amountYi === null ? '未确认' : yi(item.amountYi)}</span></div>
      </div>

      <div className="stockpick-factors">
        {a.dimensions.map(d => (
          <div key={d.key} className="stockpick-factor">
            <span className="stockpick-factor-label">{d.label}</span>
            <span className="stockpick-factor-track">
              <span
                className={`stockpick-factor-fill ${d.notApplicable ? 'na' : ''}`}
                style={{ width: d.score === null ? '0%' : `${Math.max(0, Math.min(100, d.score))}%` }}
              />
            </span>
            <span className="stockpick-factor-value">
              {d.notApplicable ? '海外不适用' : d.score === null ? '待补齐' : num(d.score, 1)}
              <em> · 权重 {d.weight}%</em>
            </span>
          </div>
        ))}
      </div>

      <div className="stockpick-strategy-tip">
        <b>节奏参考</b>
        <span>{a.strategyTip}</span>
      </div>

      {a.overseasPremiumNote && (
        <div className="stockpick-overseas-tip">
          <b>场内溢价提示</b>
          <span>{a.overseasPremiumNote}</span>
        </div>
      )}

      {a.highlights.length > 0 && <List title="核心依据（可核验数字）" items={a.highlights} tone="reason" />}
      {a.risks.length > 0 && <List title="风险与缺口" items={a.risks} tone="risk" />}

      {item.etfCode && (
        <div className="stockpick-card-foot">
          <Link className="stockpick-detail-link" to={`/code-lookup?code=${encodeURIComponent(item.etfCode)}`}>
            去代码查询查看走势、参考区间与组合仓位 →
          </Link>
          <CardQuickActions code={item.etfCode} name={item.etfName || item.indexName} assetType="ETF" />
        </div>
      )}
    </article>
  )
}

function IndexFundCard({ item }: { item: IndexFundItem }) {
  const pct = (v: number) => `${num(v, 1)}%`
  const negativePct = (v: number) => `-${num(v, 1)}%`
  const qual = qualBadge(item.qualification)
  const assess = item.assessment

  return (
    <article className="stockpick-card stockpick-index-card">
      <header className="stockpick-card-head">
        <div>
          <h4>
            {item.indexName}
            <span className="stockpick-code">{item.indexCode}</span>
          </h4>
          <div className="stockpick-meta">
            <span className="stockpick-badge stockpick-cat">{categoryLabel(item.category)}</span>
            {assess && <span className="stockpick-badge stockpick-role-badge">{assess.roleLabel}</span>}
            {assess && (
              <span className={`stockpick-badge ${stageBadgeClass(assess.stage)}`}>{assess.stageLabel}</span>
            )}
            {qual && <span className={`stockpick-badge ${qual.cls}`}>{qual.text}</span>}
            {item.etfCode ? (
              <span>
                {item.etfName}<span className="stockpick-code">{item.etfCode}</span>
                {' · 跟踪 '}{item.tracking}
              </span>
            ) : (
              <span>池中暂无对应的可交易 ETF，本卡只有指数本身的估值</span>
            )}
          </div>
        </div>
      </header>

      <div className="stockpick-numbers">
        <Cell label="最新价" value={item.price} status={item.priceStatus} format={v => num(v, 3)} />
        <Cell label="当日" value={item.pctChange} status={item.pctChangeStatus} format={signed} />
        <Cell label="成交额" value={item.amountYi} status={item.amountStatus} format={yi} />
        <Cell label="规模" value={item.scaleYi} status={item.scaleStatus} format={yi} />
        <Cell label="一年价格分位" value={item.pricePercentile} status={item.positionStatus} format={pct} />
        <Cell label="距一年最高点" value={item.drawdownFromHigh} status={item.positionStatus} format={negativePct} />
        <Cell label="一年最大回撤" value={item.maxDrawdownInYear} status={item.positionStatus} format={pct} />
        <Cell label="年化波动" value={item.annualizedVolatility} status={item.positionStatus} format={pct} />
        <Cell label="对 MA250" value={item.vsMa250} status={item.positionStatus} format={signed} />
        <Cell label="PE(TTM)" value={item.peTtm} status={item.peStatus} format={v => num(v)} />
        <Cell label="PE 分位" value={item.pePercentile} status={item.percentileStatus} format={pct} />
        <div>
          <label>近 3 年年化</label>
          <span>{item.threeYearCagr == null ? '样本不足' : signed(item.threeYearCagr)}</span>
        </div>
        <div>
          <label>近 5 年年化</label>
          <span>{item.fiveYearCagr == null ? '样本不足' : signed(item.fiveYearCagr)}</span>
        </div>
        <div>
          <label>3 年最大回撤</label>
          <span>
            {item.maxDrawdownThreeYear == null
              ? '样本不足'
              : `${num(item.maxDrawdownThreeYear, 1)}%${item.threeYearDrawdownRecovered === true ? '（已修复）' : item.threeYearDrawdownRecovered === false ? '（未修复）' : ''}`}
          </span>
        </div>
      </div>

      {assess?.overseasPremiumNote && (
        <div className="stockpick-overseas-tip">
          <b>场内溢价提示</b>
          <span>{assess.overseasPremiumNote}</span>
        </div>
      )}

      {item.etfResearch && (
        <div className="stockpick-provenance">
          <div>
            <label>低位与盈利</label>
            <span>{item.etfResearch.candidate ? '低位且盈利有支撑'
              : item.etfResearch.earnings.state === 'UNCONFIRMED'
                ? item.etfResearch.earnings.note
                : item.etfResearch.earnings.state === 'SUPPORTED'
                  && item.etfResearch.earnings.growth != null
                  && item.etfResearch.earnings.growth.revenueCagr < 0
                  && item.etfResearch.earnings.growth.profitCagr < 0
                  ? '近期盈利有支撑，三年营收和利润均收缩'
                  : item.etfResearch.earnings.state === 'SUPPORTED'
                  ? '盈利有支撑，低位条件未确认或未达到'
                  : '样本盈利表现分化或走弱'}</span>
          </div>
          {item.etfResearch.earnings.profitYoy !== null && (
            <div>
              <label>成分股净利同比</label>
              <span>{signed(item.etfResearch.earnings.profitYoy)} · 权重覆盖 {num(item.etfResearch.earnings.sampleWeight, 1)}%</span>
            </div>
          )}
          {item.etfCode && <Link to={`/code-lookup?code=${encodeURIComponent(item.etfCode)}`}>查看 ETF 详情</Link>}
        </div>
      )}

      {/*
        「这条曲线有多旧」是读者该自己判断的事实，所以把日期和来源都摆出来。
        不去猜「几天算旧」：交易日历在只看指数时拿不到，猜出来的阈值会在春节误报。
      */}
      <div className="stockpick-provenance">
        <div>
          <label>价格</label>
          <span>{item.quoteSource ?? '三个行情源都没取到'}</span>
        </div>
        <div>
          <label>价格位置</label>
          <span>
            {item.positionSource ?? '未取到日线'}
            {item.lastTradeDate && ` · 日线截止 ${item.lastTradeDate}`}
            {item.barCount !== null && ` · ${item.barCount} 根`}
          </span>
        </div>
        <div>
          <label>估值口径</label>
          <span>
            每个指数只用一个来源：
            {item.valuationSource ?? '未接入'}
            {item.percentileMethod && ` · ${item.percentileMethod}`}
            {item.valuationTradeDate ? ` · 数据日 ${item.valuationTradeDate}` : ''}
          </span>
        </div>
      </div>

      {/*
        被挡下 / 判不了的原因**必须贴在卡上**：只把徽章换个颜色，读者仍然不知道
        是「PE 太高」还是「PE 分位太高」，于是会以为这条判定是随机的。
      */}
      {item.qualification === 'blocked' && (
        <List title="被这些条件挡下" items={item.qualificationReasons} tone="risk" />
      )}
      {item.qualification === 'unconfirmed' && (
        <List title="数据不足，这几条没判成" items={item.qualificationReasons} tone="info" />
      )}

      <List title="说明与缺口" items={item.notes} tone="risk" />
      {item.etfCode && (
        <div className="stockpick-card-foot">
          <Link className="stockpick-detail-link" to={`/code-lookup?code=${encodeURIComponent(item.etfCode)}`}>
            去代码查询 →
          </Link>
          <CardQuickActions code={item.etfCode} name={item.etfName || item.indexName} assetType="ETF" />
        </div>
      )}
    </article>
  )
}

export default function StockPick() {
  const { user } = useAuth()
  // 能看 ≠ 能跑。Demo 进得来这个页面，但点不动「开始筛选」。
  const canSee = user?.accountType === 'DEMO' || user?.role === 'ADMIN'
  const isAdmin = user?.role === 'ADMIN'

  const scanTask = useBackgroundTask<ScanResult>(STOCK_PICK_SCAN_TASK)
  const aiCompareTask = useBackgroundTask<AiCompareResponse>(STOCK_PICK_AI_COMPARE_TASK)

  const [form, setFormState] = useState<Form>(() => getPageStateCache<Form>(STOCK_PICK_FORM_CACHE) ?? DEFAULT_FORM)
  const setForm = useCallback((updater: Form | ((prev: Form) => Form)) => {
    setFormState(prev => {
      const next = typeof updater === 'function' ? updater(prev) : updater
      setPageStateCache(STOCK_PICK_FORM_CACHE, next)
      return next
    })
  }, [])
  const [advanced, setAdvanced] = useState(false)
  const [replayedState, setReplayedState] = useState<{ id: number; result: ScanResult } | null>(
    () => getPageStateCache<{ id: number; result: ScanResult }>(STOCK_PICK_REPLAY_CACHE) ?? null,
  )
  // 指数那一块的两个纯前端状态：筛选与展开。都不进 URL、不发请求——
  // 服务端返回的是一次扫描的完整口径，客户端切片是即时的，少改一处协议。
  const [categoryFilter, setCategoryFilter] = useState('all')
  const [earningsOnly, setEarningsOnly] = useState(false)
  const [roleFilter, setRoleFilter] = useState<string>('ALL')
  const [stageFilter, setStageFilter] = useState<string>('LOW_PICK')
  const [stockSort, setStockSort] = useState<'score' | 'prospect'>('prospect')
  const [expandedCategories, setExpandedCategories] = useState<string[]>([])

  // 筛选历史：后端每次成功筛选落一行，这里只读。
  const [history, setHistory] = useState<HistoryPage | null>(null)
  const [historyLoading, setHistoryLoading] = useState(false)
  const [historyError, setHistoryError] = useState('')
  const [historyPage, setHistoryPage] = useState(1)
  // 跑完一次筛选要让列表重取一次，否则刚跑完的那条要刷新页面才看得见
  const [historyKey, setHistoryKey] = useState(0)
  const lastSyncedScanRunId = useRef<number>(scanTask?.status === 'success' ? scanTask.runId : 0)
  const replaySeq = useRef(0)

  const loading = scanTask?.status === 'running'
  const result = replayedState?.result ?? (scanTask?.status === 'success' ? (scanTask.data ?? null) : null)
  const replayedId = replayedState?.id ?? null
  const elapsed = replayedState ? null : (scanTask?.status === 'success' ? scanTask.durationMs : null)
  const rateLimited = !replayedState && scanTask?.status === 'error' && scanTask.errorCode === 'rate_limited'
    ? (scanTask.errorMessage || '行情源正在限流，请稍后再试')
    : null
  const error = !replayedState && scanTask?.status === 'error' && scanTask.errorCode !== 'rate_limited'
    ? (scanTask.errorMessage || '筛选请求失败，请稍后重试')
    : null

  // DeepSeek 前 8 只候选横向排雷对比状态（ADR-029，托管于全局后台任务）
  const aiCompareLoading = aiCompareTask?.status === 'running'
  const aiCompareData = aiCompareTask?.status === 'success' ? (aiCompareTask.data ?? null) : null
  const aiCompareError = aiCompareTask?.status === 'error' ? (aiCompareTask.errorMessage || '生成横向排雷对比失败') : null

  const resetResultFilters = useCallback(() => {
    setCategoryFilter('all')
    setEarningsOnly(false)
    dismissBackgroundTask(STOCK_PICK_AI_COMPARE_TASK)
  }, [])

  // 当后台筛选任务完成时自动同步历史列表，不丢弃正在查看的历史回放以外的新结果
  useEffect(() => {
    if (scanTask?.status === 'success' && scanTask.runId !== lastSyncedScanRunId.current) {
      lastSyncedScanRunId.current = scanTask.runId
      setReplayedState(null)
      deletePageStateCache(STOCK_PICK_REPLAY_CACHE)
      resetResultFilters()
      setHistoryPage(1)
      setHistoryKey(k => k + 1)
    }
  }, [scanTask?.status, scanTask?.runId, resetResultFilters])

  const runAiCompare = useCallback(
    async (scopeLabel: string, list: Selected[]) => {
      const top = list.slice(0, 8)
      if (top.length === 0) return
      const candidates = top.map(s => ({
        code: s.row.code,
        name: s.row.name,
        industry: s.row.industry,
        bucket: s.bucket,
        price: s.row.price,
        peTtm: s.row.peTtm,
        pb: s.row.pb,
        pePercentile: s.prospect?.pePercentile ?? null,
        pricePercentile: s.position?.pricePercentile ?? null,
        roe: s.row.roe,
        revenueGrowth: s.row.revenueGrowth,
        profitGrowth: s.row.profitGrowth,
        debtRatio: s.row.debtRatio,
        dividendYield: s.row.dividendYield,
        prospectScore: s.prospect?.score ?? null,
        prospectLabel: s.prospect?.verdictLabel ?? null,
        revenueCagr3y: s.prospect?.revenueCagr3y ?? null,
        profitCagr3y: s.prospect?.profitCagr3y ?? null,
        ocfToNetProfit: s.prospect?.ocfToNetProfit ?? null,
        goodwillRatio: s.prospect?.goodwillRatio ?? null,
        receivableRatio: s.prospect?.receivableRatio ?? null,
        highlights: s.prospect?.highlights ?? s.reasons ?? [],
        warnings: [...(s.prospect?.warnings ?? []), ...(s.risks ?? [])].slice(0, 4),
      }))
      try {
        await runBackgroundTask<AiCompareResponse>({
          key: STOCK_PICK_AI_COMPARE_TASK,
          title: '低估精选 · AI 横向排雷对比',
          route: '/stock-pick',
          detail: `${scopeLabel}（共 ${candidates.length} 只候选）`,
          executor: async () => {
            const res = await api.post('/stock-screener/ai-compare', { scopeLabel, candidates }, { timeout: 90000 })
            if (res.data?.code === 200 && res.data.data) {
              return res.data.data as AiCompareResponse
            }
            throw new Error(res.data?.message || '生成横向排雷对比失败')
          },
          summarize: data => `已完成 ${data.candidateCount} 只候选横向排雷对比（${data.aiGenerated ? 'DeepSeek 深度版' : '规则摘要版'}）`,
        })
      } catch {
        // 错误已记录到全局任务状态，由页面统一展示
      }
    },
    [],
  )

  const run = useCallback(async (payload: Record<string, unknown>) => {
    // 双保险：按钮已经置灰了，但这里再挡一次。真正生效的那道在服务端
    // （见 StockScreenerController）——只靠前端置灰，拿着 token 直接调接口照样能跑。
    if (!isAdmin) return
    replaySeq.current += 1
    setReplayedState(null)
    deletePageStateCache(STOCK_PICK_REPLAY_CACHE)
    dismissBackgroundTask(STOCK_PICK_AI_COMPARE_TASK)
    const modeText = MODE_LABEL[String(payload.mode ?? 'index_first')] ?? '指数基金优先'
    const bucketText = BUCKET_LABEL[String(payload.bucket ?? 'both')] ?? '两档都出'
    try {
      await runBackgroundTask<ScanResult>({
        key: STOCK_PICK_SCAN_TASK,
        title: payload.rotate ? '低估精选 · 换一批筛选' : '低估精选 · 实时筛选',
        route: '/stock-pick',
        detail: `${modeText} · ${bucketText} · 每档 ${payload.perBucket ?? 5} 只`,
        executor: async () => {
          // 低估精选在冷启动/补齐个股日线与财报时可能超过默认 60s，超时与 Nginx 120s 网关对齐
          const res = await api.post('/stock-screener/scan', payload, { timeout: 120_000 })
          if (res.data?.code === 200 && res.data.data) {
            return res.data.data as ScanResult
          }
          if (res.data?.code === 429) {
            throw Object.assign(new Error(res.data?.message || '行情源正在限流，请稍后再试'), { code: 'rate_limited' })
          }
          throw new Error(res.data?.message || '筛选未返回结果')
        },
        summarize: data => `指数 ${data.indexFunds.length} 只 · 稳健 ${data.steadyStocks.length} 只 · 成长 ${data.growthStocks.length} 只`,
        classifyError: (e: unknown) => {
          const err = e as {
            code?: string
            message?: string
            response?: { status?: number; data?: { code?: number; message?: string } }
          }
          if (err.code === 'rate_limited' || err.response?.status === 429 || err.response?.data?.code === 429) {
            return { message: err.response?.data?.message || err.message || '行情源正在限流，请稍后再试', code: 'rate_limited' }
          }
          if (err.response?.data?.message) {
            return { message: err.response.data.message }
          }
          if (err.code === 'ECONNABORTED' || err.message?.toLowerCase().includes('timeout')) {
            return {
              message: '筛选请求超时（超过 120 秒）：外部行情源响应偏慢或正在限流，可稍后重试，或先展开下方「本地估值观察」查看零外呼数据。',
              code: 'timeout',
            }
          }
          if (err.response?.status === 502 || err.response?.status === 504) {
            return { message: `后端网关响应超时或服务正在重启（HTTP ${err.response.status}），请稍候 10 秒后重试。` }
          }
          if (err.response?.status === 401) {
            return { message: '登录状态已失效，请重新登录后再试。' }
          }
          if (!err.response && err.message && err.message !== 'Network Error') {
            return { message: err.message }
          }
          if (!err.response) {
            return { message: '网络连接中断或后端服务暂不可达，请检查服务运行状态后重试。' }
          }
          return { message: `筛选请求失败（HTTP ${err.response.status}），请稍后重试。` }
        },
        onSuccess: () => {
          deletePageStateCache(STOCK_PICK_REPLAY_CACHE)
        },
      })
    } catch {
      // 错误已记录到全局任务状态，切回页面也会原样展示
    }
  }, [isAdmin])

  /**
   * 拉历史列表。
   *
   * 与「进页面自动跑一次筛选」**不是一回事**：这条只读自己库里的台账，不碰任何行情源，
   * 所以每次进页面拉一次是安全的（不会消耗东财那边的配额）。
   * Demo 也进得来这个页面，看历史与看页面同权限；能不能跑由服务端决定。
   */
  useEffect(() => {
    if (!canSee) return
    const controller = new AbortController()

    setHistoryLoading(true)
    setHistoryError('')
    api.get(`/stock-screener/history?page=${historyPage}&size=10`, { signal: controller.signal })
      .then(res => {
        if (controller.signal.aborted) return
        if (res.data?.code !== 200 || !res.data.data) {
          setHistory(null)
          setHistoryError(res.data?.message || '筛选历史加载失败，请稍后重试')
          return
        }
        const d = res.data.data
        setHistory({
          records: d.records ?? [],
          total: d.total ?? 0,
          pages: d.pages ?? 0,
          current: d.current ?? historyPage,
          size: d.size ?? 10,
        })
      })
      .catch(err => {
        if (controller.signal.aborted) return
        setHistory(null)
        setHistoryError(err?.response?.data?.message || '筛选历史加载失败，请稍后重试')
      })
      .finally(() => {
        if (!controller.signal.aborted) setHistoryLoading(false)
      })

    return () => controller.abort()
  }, [canSee, historyPage, historyKey])

  /**
   * 回放某一次筛选：取那条的整页快照，连带把条件面板也填回当时那一套。
   *
   * **只读历史，不重新算**：重算会打一次行情源，而且结果可能因为行情变了而与当时不同——
   * 那就不再是「那一次」了。快照里存的就是当初的返回体。
   */
  const replay = useCallback(async (id: number) => {
    const seq = ++replaySeq.current
    setHistoryError('')
    try {
      const res = await api.get(`/stock-screener/history/${id}`)
      if (seq !== replaySeq.current) return
      if (res.data?.code !== 200 || !res.data.data?.result) {
        setHistoryError(res.data?.message || '这次历史回放失败')
        return
      }
      const snapshot = res.data.data.result as ScanResult
      // 条件在两处都有（列表项一份、整页快照一份），**只认一个来源**：
      // 面板渲染的是快照里的那一份，条件面板就也用同一份，否则万一两者哪天不一致，
      // 页面会一边显示 A 一边显示 B，而看不出谁是对的。列表项那份只作兜底。
      const applied = (snapshot?.appliedParams
        ?? res.data.data.item?.appliedParams ?? null) as ScreenerParamsView | null
      const nextReplay = { id, result: snapshot }
      setReplayedState(nextReplay)
      setPageStateCache(STOCK_PICK_REPLAY_CACHE, nextReplay)
      resetResultFilters()
      if (applied) setForm(formFromParams(applied))
      window.scrollTo({ top: 0, behavior: 'smooth' })
    } catch (e: unknown) {
      if (seq !== replaySeq.current) return
      const err = e as { response?: { data?: { message?: string } } }
      setHistoryError(err.response?.data?.message || '这次历史回放失败')
    }
  }, [resetResultFilters, setForm])

  // 这里刻意**没有**「进页面自动跑一次」。东财按 IP 计时限流，自动跑等于每进出一次
  // 这个页面就消耗一次配额——反复进出本身就是撞上限流的主要来源。
  // 现在只有点「开始筛选」和限流块里的「再试一次」会真的发请求；
  // 「重置为默认条件」只重置表单，不发请求。
  //
  // 别再把这个 effect 加回来：真要「进来就有内容」，该做的是把上次结果留在前端复用，
  // 而不是每次重新打一遍行情源。

  /** 排除行业的选择项来自上一次结果——比让人凭空输入行业名有用。 */
  const industryOptions = useMemo(() => {
    if (!result) return []
    const set = new Set<string>()
    ;[...result.steadyStocks, ...result.growthStocks].forEach(s => set.add(s.row.industry || '行业不可确认'))
    return [...set].sort()
  }, [result])

  /**
   * 指数按「类别 → 估值来源」组织好。
   *
   * **排序只在同一估值来源的子组内部做。** 跨口径排一个总榜是在比较不可比的数
   * （实测中证500 两个源差 22%、科创50 差 75%），而榜单一出来，读者一定会横向读它。
   * 章程 §5 明令禁止；这里用数据结构而不是注释来保证。
   */
  const indexGroups = useMemo(() => {
    const allFunds = result?.indexFunds ?? []
    const candidates = allFunds.filter(f => f.etfResearch?.candidate)
    const funds = earningsOnly ? candidates : allFunds
    const present = funds.map(f => f.category)
    // 认不出的类别原样列在最后，不吞掉——吞掉就是「有条目悄悄不见了」
    const order = [
      ...CATEGORY_ORDER.filter(c => present.includes(c)),
      ...[...new Set(present)].filter(c => !CATEGORY_ORDER.includes(c)),
    ]
    return {
      all: order.map(category => {
        const items = funds.filter(f => f.category === category)
        const subgroups = subgroupsOf(items)
        return {
          category,
          total: items.length,
          subgroups,
          counts: qualCounts(items),
          // 子组优先拉平：这样「本类前 12 张」不会把某个口径整个切掉，
          // 而每一组内部仍是排好序的。
          items: subgroups.flatMap(sg => sg.items),
        }
      }),
      etfBacked: funds.filter(f => f.etfCode !== null).length,
      counts: qualCounts(funds),
      candidateCount: candidates.length,
    }
  }, [result, earningsOnly])

  const etfBackedCount = indexGroups.etfBacked
  const indexCounts = indexGroups.counts

  const etfStrategy = useMemo(() => {
    const assessed = (result?.indexFunds ?? []).filter(f => f.assessment != null)
    const byRole = roleFilter === 'ALL'
      ? assessed
      : assessed.filter(f => f.assessment?.role === roleFilter)
    const stageCounts: Record<string, number> = {
      LOW_PICK: 0,
      HIGH_TRIM: 0,
      WATCH_MID: 0,
      CAUTION_SUNSET: 0,
      INSUFFICIENT: 0,
    }
    for (const f of byRole) {
      const k = f.assessment?.stage ?? 'INSUFFICIENT'
      stageCounts[k] = (stageCounts[k] ?? 0) + 1
    }
    const roleCounts: Record<string, number> = { ALL: assessed.length }
    for (const f of assessed) {
      const r = f.assessment?.role ?? 'SECTOR_OTHER'
      roleCounts[r] = (roleCounts[r] ?? 0) + 1
    }
    const visible = byRole
      .filter(f => f.assessment?.stage === stageFilter)
      .sort(compareByAssessmentScore)
    return { total: assessed.length, stageCounts, roleCounts, visible }
  }, [result, roleFilter, stageFilter])

  const patch = (part: Partial<Form>) => setForm(f => ({ ...f, ...part }))

  const toggleIndustry = (name: string) => {
    setForm(f => ({
      ...f,
      excludedIndustries: f.excludedIndustries.includes(name)
        ? f.excludedIndustries.filter(x => x !== name)
        : [...f.excludedIndustries, name],
    }))
  }

  if (!canSee) {
    return (
      <div className="market-watch-page stockpick-page">
        <header className="market-watch-hero">
          <div>
            <div className="market-watch-kicker">Stock Screening</div>
            <h2>低估精选</h2>
            <p>低估精选仅管理员和 Demo 可见。普通用户只看自己订阅的简报。</p>
          </div>
        </header>
      </div>
    )
  }

  const gotAny = result
    ? result.indexFunds.length + result.steadyStocks.length + result.growthStocks.length > 0
    : false

  return (
    <div className="market-watch-page stockpick-page">
      <header className="market-watch-hero">
        <div>
          <div className="market-watch-kicker">Stock Screening</div>
          <h2>低估精选</h2>
          <p>
            按事先写死的规则排掉明显不合格的标的，再把剩下的按「便宜程度 + 质量 + 位置」排序。
            结果是<b>待核实的观察清单</b>，不预测涨跌，不构成投资建议或买卖依据。
          </p>
          <p className="stockpick-rule-note">
            规则全文见 <code>automation/agents/stock_screening_rules.md</code>；「跌得多」不构成入选理由。
          </p>
        </div>
        <div className="market-watch-risk-badge">
          <IconAlertTriangle size={14} />
          <span>风险提示优先</span>
        </div>
      </header>

      <CompareDockStrip />

      <section className="stockpick-panel">
        <div className="stockpick-panel-head">
          <h3>实时筛选条件</h3>
          <span>留空项自动按对应档位默认值执行，点击下方「开始筛选」按需拉取最新行情与估值</span>
        </div>
        <div className="stockpick-panel-row">
          <label>
            <span>类别</span>
            <select value={form.mode} onChange={e => patch({ mode: e.target.value })}>
              <option value="index_first">指数基金优先（推荐）</option>
              <option value="index_only">只看指数基金</option>
              <option value="stock_only">只看个股</option>
            </select>
          </label>
          <label>
            <span>档位</span>
            <select value={form.bucket} onChange={e => patch({ bucket: e.target.value })}>
              <option value="both">两档都出</option>
              <option value="steady">只看稳健低估</option>
              <option value="growth">只看低估成长</option>
            </select>
          </label>
          <label>
            <span>每档只数</span>
            <select value={form.perBucket} onChange={e => patch({ perBucket: e.target.value })}>
              <option value="1">1</option>
              <option value="2">2</option>
              <option value="3">3</option>
              <option value="5">5</option>
            </select>
          </label>
          <label>
            <span>PE(TTM) 上限</span>
            <input value={form.peMax} onChange={e => patch({ peMax: e.target.value })}
              placeholder="留空按档位默认 · 指数同用" inputMode="decimal" />
          </label>
          <label>
            <span>PE 分位上限 %</span>
            <input value={form.pePercentileMax} onChange={e => patch({ pePercentileMax: e.target.value })}
              placeholder="留空不限 · 只作用于指数" inputMode="decimal" />
          </label>
          <label>
            <span>市值下限（亿）</span>
            <input value={form.marketCapMinYi} onChange={e => patch({ marketCapMinYi: e.target.value })}
              placeholder="留空按档位默认 · 指数按基金规模判" inputMode="decimal" />
          </label>
        </div>

        <div className="stockpick-panel-toggles">
          <label className="stockpick-toggle-check">
            <input
              type="checkbox"
              checked={form.excludeLongTermWeak}
              onChange={e => patch({ excludeLongTermWeak: e.target.checked })}
            />
            <span>
              <b>排除长期走弱 / 夕阳标的</b>
              <em>（过滤近 3/5 年股价长期下行、深回撤未修复或年报 3 年营收净利双降的个股）</em>
            </span>
          </label>
          <button type="button" className="stockpick-advanced-toggle" onClick={() => setAdvanced(v => !v)}>
            {advanced ? '收起高级条件' : '展开高级条件'}
          </button>
        </div>

        {advanced && (
          <div className="stockpick-panel-row stockpick-panel-advanced">
            <label>
              <span>PB 上限</span>
              <input value={form.pbMax} onChange={e => patch({ pbMax: e.target.value })} inputMode="decimal" />
            </label>
            <label>
              <span>股息率下限 %</span>
              <input value={form.dividendYieldMin} onChange={e => patch({ dividendYieldMin: e.target.value })} inputMode="decimal" />
            </label>
            <label>
              <span>ROE 下限 %</span>
              <input value={form.roeMin} onChange={e => patch({ roeMin: e.target.value })} inputMode="decimal" />
            </label>
            <label>
              <span>资产负债率上限 %</span>
              <input value={form.debtRatioMax} onChange={e => patch({ debtRatioMax: e.target.value })} inputMode="decimal" />
            </label>
            <label>
              <span>营收同比下限 %</span>
              <input value={form.revenueGrowthMin} onChange={e => patch({ revenueGrowthMin: e.target.value })} inputMode="decimal" />
            </label>
            <label>
              <span>净利同比下限 %</span>
              <input value={form.profitGrowthMin} onChange={e => patch({ profitGrowthMin: e.target.value })} inputMode="decimal" />
            </label>
            <div className="stockpick-industry-picker">
              <span>排除行业</span>
              {industryOptions.length === 0 ? (
                <em>先跑一次筛选，这里会列出候选中出现的行业</em>
              ) : (
                <div className="stockpick-chips">
                  {industryOptions.map(name => (
                    <button
                      key={name}
                      type="button"
                      className={`stockpick-chip ${form.excludedIndustries.includes(name) ? 'on' : ''}`}
                      onClick={() => toggleIndustry(name)}
                    >
                      {name}
                    </button>
                  ))}
                </div>
              )}
            </div>
          </div>
        )}

        <div className="stockpick-actions">
          <button type="button" className="stockpick-run" disabled={loading || !isAdmin}
            title={isAdmin ? undefined : '筛选需管理员账号'}
            onClick={() => run(buildPayload(form))}>
            {loading ? '筛选中…' : '开始筛选'}
          </button>
          <button type="button" className="stockpick-reset" disabled={loading || !isAdmin}
            title={isAdmin ? '排除最近 3 次历史里推荐过的个股，再算一批' : '筛选需管理员账号'}
            onClick={() => run({ ...buildPayload(form), rotate: true })}>
            换一批
          </button>
          <button type="button" className="stockpick-reset" disabled={loading}
            onClick={() => setForm(DEFAULT_FORM)}>
            重置为默认条件
          </button>
          <span className="stockpick-timing">
            {loading && '正在后台抓行情与日线（切换其他页面不会中断，回来可直接看结果）。'}
            {!loading && result && elapsed !== null && `用时 ${(elapsed / 1000).toFixed(1)} 秒 · 数据时间 ${result.dataTime}`}
          </span>
        </div>
      </section>

      <TaskStatusBanner tasks={[scanTask, aiCompareTask]} showSuccess={!replayedState} showError={false} />

      {rateLimited && (
        <section className="stockpick-throttled">
          <h3>行情源正在限流，暂时停止自动筛选</h3>
          <p>{rateLimited}</p>
          <p className="stockpick-note">
            这不是网络故障，也不用改任何设置：东财按 IP 计时封一阵。
            重试越频繁封得越久，所以这里不会自动重试。等上面说的时间过去，点下面的按钮即可。
          </p>
          <div className="stockpick-actions">
            <button type="button" className="stockpick-run" disabled={loading || !isAdmin}
              title={isAdmin ? undefined : '筛选需管理员账号'}
              onClick={() => run(buildPayload(form))}>
              {loading ? '正在重试…' : '再试一次'}
            </button>
          </div>
        </section>
      )}

      {error && (
        <section className="stockpick-error">
          <h3>本次筛选没有拿到数据</h3>
          <p>{error}</p>
          <p className="stockpick-note">
            这里显示错误而不是空列表，是因为「取数失败」和「今天确实没有合格候选」是两件事。
          </p>
        </section>
      )}

      {!isAdmin && !loading && !result && !error && !rateLimited && (
        <section className="stockpick-forbidden">
          <span className="stockpick-idle-icon"><IconLock size={18} /></span>
          <div>
            <h3>当前账号只能查看</h3>
            <p>
              筛选条件可以照常调整，但发起筛选需要管理员账号：
              一次筛选要向东财发几十次请求，出口 IP 会被按 IP 限流，所以触发口只留一个。
            </p>
          </div>
        </section>
      )}

      {isAdmin && !loading && !result && !error && !rateLimited && (
        <section className="stockpick-idle">
          <span className="stockpick-idle-icon"><IconStockPick size={18} /></span>
          <div>
            <h3>还没开始筛选</h3>
            <p>
              条件已经填好默认值，点上面的「开始筛选」再跑。
              进页面不会自动跑——行情源按 IP 限流，进一次跑一次只会让限流来得更快。
            </p>
          </div>
        </section>
      )}

      <ScreenerRadarPanel
        excludedIndustries={form.excludedIndustries}
        onExcludeIndustries={next => patch({ excludedIndustries: next })}
      />

      {result && (
        <>
          {!gotAny && !error && (
            <section className="market-watch-empty stockpick-empty">
              本次条件下没有合格候选。见下方口径摘要里每一条规则拦下了多少只。
            </section>
          )}

          {/*
            条件回显放在最前面：这一轮修的就是「条件像没生效」。填了值却看不到结果变化的
            时候，第一件要能确认的事是「服务端收到的到底是哪一套」——包括那些留空的格子
            实际变成了什么（按档位默认 / 不限）。
          */}
          {result.appliedParams && (
            <section className="market-watch-section">
              <div className="market-watch-section-header">
                <h3>本次生效条件</h3>
                <span>留空的格子在这里写出它实际变成了什么</span>
              </div>
              <div className="stockpick-numbers stockpick-summary-numbers stockpick-params-numbers">
                {paramRows(result.appliedParams).map(([label, value]) => (
                  <div key={label}><label>{label}</label><span>{value}</span></div>
                ))}
              </div>
            </section>
          )}

          {etfStrategy.total > 0 && (
            <section className="market-watch-section stockpick-strategy-section">
              <div className="market-watch-section-header">
                <h3>ETF 策略精选观察</h3>
                <span>
                  低估精选 {etfStrategy.stageCounts.LOW_PICK} · 高位止盈观察 {etfStrategy.stageCounts.HIGH_TRIM}
                  {' · '}中性定投跟踪 {etfStrategy.stageCounts.WATCH_MID} · 风险警示 {etfStrategy.stageCounts.CAUTION_SUNSET}
                </span>
              </div>
              <p className="stockpick-note stockpick-strategy-intro">
                按「估值低位 + 长期趋势防夕阳 + 成分股盈利成长 + 规模流动性」四维绝对锚点独立评估，
                已纳入纳指 100 / 标普 500 / 恒生科技等海外指数（海外不适用 A 股财报口径，由估值、长期趋势与流动性评估，并提示 QDII 场内溢价）。
                各卡继续标注估值来源，跨指数原始 PE 仍不可横向比大小。
              </p>

              <div className="stockpick-cat-chips">
                {ROLE_TABS.map(tab => (
                  <button
                    key={tab.key}
                    type="button"
                    className={`stockpick-filter-chip ${roleFilter === tab.key ? 'on' : ''}`}
                    onClick={() => setRoleFilter(tab.key)}
                  >
                    {tab.label}（{etfStrategy.roleCounts[tab.key] ?? 0}）
                  </button>
                ))}
              </div>

              <div className="stockpick-stage-tabs">
                {STAGE_TABS.map(tab => (
                  <button
                    key={tab.key}
                    type="button"
                    className={`stockpick-stage-tab ${stageBadgeClass(tab.key)} ${stageFilter === tab.key ? 'on' : ''}`}
                    onClick={() => setStageFilter(tab.key)}
                  >
                    {tab.label}（{etfStrategy.stageCounts[tab.key] ?? 0}）
                  </button>
                ))}
              </div>

              {etfStrategy.visible.length > 0 ? (
                <div className="stockpick-grid">
                  {etfStrategy.visible.map((item, idx) => (
                    <EtfPickCard key={item.indexCode} item={item} rank={idx + 1} />
                  ))}
                </div>
              ) : (
                <p className="stockpick-note">
                  当前策略与阶段下暂无命中标的（宁可少给，不凑数）。可切换上方「中性 · 定投跟踪」或「高位止盈观察」查看该类指数当前位置。
                </p>
              )}
            </section>
          )}

          {result.indexFunds.length > 0 && (
            <section className="market-watch-section">
              <div className="market-watch-section-header">
                <h3>指数基金全量池（按类别与估值来源分组）</h3>
                {/*
                  计数按判定拆开，**不再只报总数**：只报「共 N 个」时，扩池或改条件
                  在标题上看不出任何变化，而这正是上次让人以为「条件没用」的地方。
                */}
                <span>
                  {indexCounts.judged ? (
                    <>
                      共 {indexCounts.total} 个指数 · 本次入选 {indexCounts.qualified} ·
                      被条件挡下 {indexCounts.blocked} · 数据不足未确认 {indexCounts.unconfirmed}
                      {' · '}{etfBackedCount} 只有对应 ETF
                    </>
                  ) : (
                    <>
                      共 {indexCounts.total} 个指数 · {etfBackedCount} 只有对应 ETF
                      · 每个指数只用一个估值来源
                    </>
                  )}
                </span>
              </div>
              {!indexCounts.judged && (
                <p className="stockpick-note">
                  上面「PE(TTM) 上限 / PE 分位上限 / 市值下限」三格都没填，
                  所以这次没有对指数做任何入选判定，下面按分位从低到高列出。
                  填了任一条，卡片上就会标出谁入选、谁被挡下、为什么。
                </p>
              )}
              <p className="stockpick-caliber-warning">
                ⚠ 不同来源的 PE 分位口径不同，不可横向比较——下面按来源分了子组，
                排序只在子组内部进行。
              </p>

              {/*
                刻意**不复用** .stockpick-chip：那个类的 .on 是「已排除」的意思，带删除线。
                复用会让「选中宽基」看起来像「把宽基排除了」。
              */}
              <div className="stockpick-cat-chips">
                <button
                  type="button"
                  aria-pressed={earningsOnly}
                  className={`stockpick-filter-chip ${earningsOnly ? 'on' : ''}`}
                  onClick={() => {
                    setEarningsOnly(value => !value)
                    setCategoryFilter('all')
                  }}
                >
                  低位且盈利有支撑（{indexGroups.candidateCount}）
                </button>
                <button
                  type="button"
                  className={`stockpick-filter-chip ${categoryFilter === 'all' ? 'on' : ''}`}
                  onClick={() => setCategoryFilter('all')}
                >
                  全部类别（{indexCounts.total}）
                </button>
                {indexGroups.all.map(g => (
                  <button
                    key={g.category}
                    type="button"
                    className={`stockpick-filter-chip ${categoryFilter === g.category ? 'on' : ''}`}
                    onClick={() => setCategoryFilter(g.category)}
                  >
                    {categoryLabel(g.category)}（{g.total}）
                  </button>
                ))}
              </div>
              {earningsOnly && indexGroups.candidateCount === 0 && (
                <p className="stockpick-note">本次没有证据齐全且同时符合低位和盈利条件的 ETF。</p>
              )}

              {(categoryFilter === 'all' ? indexGroups.all : indexGroups.all.filter(
                g => g.category === categoryFilter,
              )).map(g => {
                const shown = expandedCategories.includes(g.category)
                  ? g.items
                  : g.items.slice(0, DEFAULT_PER_CATEGORY)
                return (
                  <div className="stockpick-cat-block" key={g.category}>
                    <h4 className="stockpick-cat-title">
                      {categoryLabel(g.category)}
                      <span className="stockpick-code">
                        {g.total} 个指数
                        {g.counts.judged && `（入选 ${g.counts.qualified}）`}
                      </span>
                    </h4>
                    {g.subgroups.map(sg => {
                      const visible = shown.filter(f => f.valuationSource === sg.source)
                      // 计数按整组算，不按本页显示的那几张：标题说「12 个，显示前 8 个」，
                      // 那么「入选几个」也该是这 12 个里的数。
                      // 另外因为排序把合格的放在最前，被截断时先露出来的正是入选的那几支。
                      const counts = qualCounts(sg.items)
                      return (
                        <div className="stockpick-source-group" key={sg.source ?? 'none'}>
                          {/*
                            子组标题**任何时候都渲染**，哪怕这一组的卡片被上限全切掉了。
                            标题上写着这个口径有几个指数——一个口径整个消失比一张长列表难发现得多，
                            而它消失的后果正是「跨口径比较」：读者会以为榜上就这些。
                          */}
                          <h5 className="stockpick-source-title">
                            {sg.source ?? '未接入任何估值来源'}
                            <span className="stockpick-code">
                              口径 {sg.items[0]?.percentileMethod ?? '无'} ·{' '}
                              {visible.length === sg.items.length
                                ? `${sg.items.length} 个`
                                : `${sg.items.length} 个，本页显示前 ${visible.length} 个`}
                              {counts.judged && ` · 入选 ${counts.qualified}`}
                            </span>
                          </h5>
                          {visible.length > 0 && (
                            <div className="stockpick-grid">
                              {visible.map(f => <IndexFundCard key={f.indexCode} item={f} />)}
                            </div>
                          )}
                        </div>
                      )
                    })}
                    {g.items.length > DEFAULT_PER_CATEGORY && !expandedCategories.includes(g.category) && (
                      <button
                        type="button"
                        className="stockpick-expand"
                        onClick={() => setExpandedCategories(prev => [...prev, g.category])}
                      >
                        展开本类全部 {g.total} 个指数
                      </button>
                    )}
                  </div>
                )
              })}
            </section>
          )}

          {(result.steadyStocks.length > 0 || result.growthStocks.length > 0) && (
            <section className="market-watch-section stockpick-ai-compare-section">
              <div className="market-watch-section-header">
                <h3>✦ DeepSeek 前 8 只候选横向排雷对比</h3>
                <div className="stockpick-header-tools">
                  <span>零外呼融合多期财报（现金流/商誉/应收/3年CAGR）与近 7 日实时多源新闻</span>
                  <div className="stockpick-ai-compare-btns">
                    <button
                      type="button"
                      className="stockpick-ai-compare-btn"
                      disabled={aiCompareLoading}
                      onClick={() => {
                        const combined = [
                          ...sortStocks(result.steadyStocks, stockSort).slice(0, 4),
                          ...sortStocks(result.growthStocks, stockSort).slice(0, 4),
                        ]
                        const fallbackList = combined.length < 8
                          ? [
                              ...sortStocks(result.steadyStocks, stockSort),
                              ...sortStocks(result.growthStocks, stockSort),
                            ].slice(0, 8)
                          : combined
                        void runAiCompare('稳健 + 成长前 8 只候选', fallbackList)
                      }}
                    >
                      {aiCompareLoading ? '正在融合财报与近7日新闻排雷…' : '✦ 一键对比前 8 只候选'}
                    </button>
                    {result.steadyStocks.length > 0 && (
                      <button
                        type="button"
                        className="stockpick-filter-chip"
                        disabled={aiCompareLoading}
                        onClick={() => void runAiCompare('稳健低估前 8 只', sortStocks(result.steadyStocks, stockSort))}
                      >
                        仅比稳健档
                      </button>
                    )}
                    {result.growthStocks.length > 0 && (
                      <button
                        type="button"
                        className="stockpick-filter-chip"
                        disabled={aiCompareLoading}
                        onClick={() => void runAiCompare('低估成长前 8 只', sortStocks(result.growthStocks, stockSort))}
                      >
                        仅比成长档
                      </button>
                    )}
                    {aiCompareData && (
                      <button
                        type="button"
                        className="stockpick-filter-chip"
                        onClick={() => dismissBackgroundTask(STOCK_PICK_AI_COMPARE_TASK)}
                      >
                        收起
                      </button>
                    )}
                  </div>
                </div>
              </div>

              {aiCompareError && <p className="stockpick-history-error">{aiCompareError}</p>}

              {aiCompareData && (
                <div className="stockpick-ai-compare-body">
                  <div className="stockpick-ai-compare-meta">
                    <span className="stockpick-badge stockpick-role-badge">
                      {aiCompareData.aiGenerated ? '✦ DeepSeek 深度排雷' : '确定性规则排雷版'}
                    </span>
                    <span>范围：{aiCompareData.scopeLabel}（{aiCompareData.candidateCount} 只）</span>
                    <span>近 7 日多源新闻命中：{aiCompareData.newsMatchedCount} 条</span>
                    <span>生成于 {aiCompareData.generatedAt}</span>
                  </div>

                  {/* 横向结构化速览矩阵 */}
                  <div className="stockpick-table-scroll">
                    <table className="stockpick-radar-table">
                      <thead>
                        <tr>
                          <th>标的</th>
                          <th>档位 / 行业</th>
                          <th>估值位置</th>
                          <th>营收 / 净利同比</th>
                          <th>财务排雷状态</th>
                          <th>近 7 日实时快讯</th>
                        </tr>
                      </thead>
                      <tbody>
                        {aiCompareData.briefs.map(b => (
                          <tr key={b.code}>
                            <td>
                              <Link
                                to={`/code-lookup?code=${encodeURIComponent(b.code)}`}
                                className="stockpick-detail-link"
                              >
                                <b>{b.name}</b> ({b.code})
                              </Link>
                            </td>
                            <td>{b.bucketLabel} · {b.industry}</td>
                            <td>{b.valuationTag}</td>
                            <td>{b.growthTag}</td>
                            <td>
                              <span className={`stockpick-badge ${b.redFlags.length > 0 ? 'stage-caution' : 'stage-low'}`}>
                                {b.qualityTag}
                              </span>
                              {b.redFlags.length > 0 && (
                                <div className="stockpick-ai-flags-sub">{b.redFlags.join('；')}</div>
                              )}
                            </td>
                            <td>
                              <Link
                                to={`/news-radar?target=${encodeURIComponent(b.code)}`}
                                className="stockpick-ai-news-link"
                                title="前往实时资讯查看该股全部关联快讯"
                              >
                                {b.recentNewsCount > 0 ? `(${b.recentNewsCount}条) ` : ''}
                                {b.recentNewsHeadline}
                              </Link>
                            </td>
                          </tr>
                        ))}
                      </tbody>
                    </table>
                  </div>

                  {/* DeepSeek Markdown 深度研判 */}
                  <div className="stockpick-ai-markdown">
                    <ReactMarkdown>{aiCompareData.markdown}</ReactMarkdown>
                  </div>
                  <p className="stockpick-note">{aiCompareData.disclaimer}</p>
                </div>
              )}
            </section>
          )}

          {result.steadyStocks.length > 0 && (
            <section className="market-watch-section">
              <div className="market-watch-section-header">
                <h3>稳健低估</h3>
                <div className="stockpick-header-tools">
                  <span>上市 ≥3 年 · 市值 ≥200 亿 · 负债率 ≤65% · PE(TTM) ≤30</span>
                  <div className="stockpick-sort-group" role="group" aria-label="稳健低估排序方式">
                    <button
                      type="button"
                      className={`stockpick-filter-chip ${stockSort === 'prospect' ? 'on' : ''}`}
                      onClick={() => setStockSort('prospect')}
                    >
                      按前景评估分
                    </button>
                    <button
                      type="button"
                      className={`stockpick-filter-chip ${stockSort === 'score' ? 'on' : ''}`}
                      onClick={() => setStockSort('score')}
                    >
                      按池内综合分
                    </button>
                  </div>
                </div>
              </div>
              <div className="stockpick-grid">
                {sortStocks(result.steadyStocks, stockSort).map((s, i) => (
                  <StockCandidate key={s.row.code} item={s} rank={i + 1} />
                ))}
              </div>
            </section>
          )}

          {result.growthStocks.length > 0 && (
            <section className="market-watch-section">
              <div className="market-watch-section-header">
                <h3>低估成长</h3>
                <div className="stockpick-header-tools">
                  <span>上市 ≥2 年 · 市值 ≥50 亿 · 营收与净利同比为正 · PE(TTM) ≤45</span>
                  <div className="stockpick-sort-group" role="group" aria-label="低估成长排序方式">
                    <button
                      type="button"
                      className={`stockpick-filter-chip ${stockSort === 'prospect' ? 'on' : ''}`}
                      onClick={() => setStockSort('prospect')}
                    >
                      按前景评估分
                    </button>
                    <button
                      type="button"
                      className={`stockpick-filter-chip ${stockSort === 'score' ? 'on' : ''}`}
                      onClick={() => setStockSort('score')}
                    >
                      按池内综合分
                    </button>
                  </div>
                </div>
              </div>
              <div className="stockpick-grid">
                {sortStocks(result.growthStocks, stockSort).map((s, i) => (
                  <StockCandidate key={s.row.code} item={s} rank={i + 1} />
                ))}
              </div>
            </section>
          )}

          <section className="market-watch-section">
            <div className="market-watch-section-header">
              <h3>本次口径摘要</h3>
              <span>剔除数之和 + 进入打分数 = 扫描总数，可自行核对</span>
            </div>
            <div className="stockpick-numbers stockpick-summary-numbers">
              <div><label>扫描总数</label><span>{result.summary.scanned}</span></div>
              <div><label>通过排雷</label><span>{result.summary.afterVetoes}</span></div>
              <div><label>稳健档池子</label><span>{result.summary.steadyPool}</span></div>
              <div><label>成长档池子</label><span>{result.summary.growthPool}</span></div>
              <div><label>抓取日线</label><span>{result.summary.shortlistFetched}</span></div>
              <div><label>价格位置截止</label><span>{result.priceAsOf}</span></div>
            </div>

            {result.summary.vetoCounts.length > 0 && (
              <div className="stockpick-veto-grid">
                {result.summary.vetoCounts.map(v => (
                  <div key={v.rule} className="stockpick-veto">
                    <b>{v.rule}</b>
                    <span>{v.label}</span>
                    <em>{v.count} 只</em>
                  </div>
                ))}
              </div>
            )}

            <List title="口径说明" items={result.summary.notes} tone="reason" />
            <List title="数据降级与缺口" items={result.summary.degradations} tone="risk" />
          </section>

          <section className="market-watch-section">
            <div className="market-watch-section-header">
              <h3>需要你人工核实的</h3>
              <span>这些没有数据源，本页不做判断</span>
            </div>
            <ul className="stockpick-manual">
              {MANUAL_CHECKS.map(t => <li key={t}>{t}</li>)}
            </ul>
            <p className="stockpick-disclaimer">{result.disclaimer}</p>
          </section>
        </>
      )}

      {/*
        历史放在最后：它是「回头看」，不该把当前结果挤下去。
        每次成功筛选后端都会落一行（含具体时间与完整快照），这里只读不写。
      */}
      <section className="market-watch-section stockpick-history">
        <div className="market-watch-section-header">
          <h3>筛选历史</h3>
          <span>
            {history ? `最近 ${history.total} 次 · 每次成功筛选留一行，保留最新的一份` : '每次成功筛选都会记下时间与当时的结果'}
          </span>
        </div>

        {historyLoading && history === null && (
          <p className="stockpick-note">正在读取筛选历史…</p>
        )}

        {historyError && (
          <p className="stockpick-history-error">{historyError}</p>
        )}

        {history && history.records.length === 0 && !historyError && (
          <p className="stockpick-note">
            还没有历史记录。跑一次筛选之后，这里会出现那一行（含点击时刻）。
          </p>
        )}

        {history && history.records.length > 0 && (
          <>
            <ul className="stockpick-history-list">
              {history.records.map(h => (
                <li key={h.id} className={replayedId === h.id ? 'on' : ''}>
                  <div className="stockpick-history-head">
                    <b>{h.scannedAt}</b>
                    <span className="stockpick-history-operator">
                      {h.scannedByEmail || '触发人未记录'}
                    </span>
                    {replayedId === h.id && <span className="stockpick-badge qual-pending">正在看这一次</span>}
                  </div>
                  <div className="stockpick-history-line">
                    {MODE_LABEL[h.mode] ?? h.mode} · {BUCKET_LABEL[h.bucket] ?? h.bucket} · 每档 {h.perBucket} 只
                  </div>
                  <div className="stockpick-history-line">
                    扫描 {h.scanned} · 通过排雷 {h.afterVetoes} ·
                    指数入选 {h.qualifiedIndexCount}/{h.indexCount} ·
                    稳健池 {h.steadyPool} · 成长池 {h.growthPool}
                  </div>
                  <div className="stockpick-history-line">
                    <em>指数</em> {refLine(h.indices)}
                  </div>
                  {h.steadyStocks.length > 0 && (
                    <div className="stockpick-history-line">
                      <em>稳健</em> {refLine(h.steadyStocks)}
                    </div>
                  )}
                  {h.growthStocks.length > 0 && (
                    <div className="stockpick-history-line">
                      <em>成长</em> {refLine(h.growthStocks)}
                    </div>
                  )}
                  <div className="stockpick-history-actions">
                    <button type="button" className="stockpick-history-replay"
                      onClick={() => replay(h.id)}>
                      恢复这次结果
                    </button>
                    <HistoryReviewTrigger historyId={h.id} />
                  </div>
                </li>
              ))}
            </ul>

            {history.pages > 1 && (
              <div className="stockpick-history-pager">
                <button type="button" disabled={historyPage <= 1}
                  onClick={() => setHistoryPage(p => Math.max(1, p - 1))}>
                  上一页
                </button>
                <span>第 {history.current} / {history.pages} 页</span>
                <button type="button" disabled={historyPage >= history.pages}
                  onClick={() => setHistoryPage(p => p + 1)}>
                  下一页
                </button>
              </div>
            )}

            {/*
              回放出来的那一页是**当时**的行情：卡片上的数据时间不会变成现在。
              不说这句，用户会以为「恢复」等于「重算」。
            */}
            {replayedId !== null && (
              <p className="stockpick-note">
                上面的结果是把那一次的快照原样放回来（含当时的行情与条件），
                没有重新请求行情源，也不是重算——要看现在的数就点「开始筛选」。
              </p>
            )}
          </>
        )}
      </section>
    </div>
  )
}
