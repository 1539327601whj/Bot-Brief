import { useCallback, useEffect, useMemo, useRef, useState } from 'react'
import { Link } from 'react-router-dom'
import type { EChartsOption } from 'echarts'
import EChart, { type ChartColors } from './EChart'
import HistoryDatePicker from './HistoryDatePicker'
import { useTheme } from '../context/ThemeContext'
import {
  archiveSectorMoneyFlow,
  fetchSectorMoneyFlow,
  fetchSectorMoneyFlowHistory,
  type RelatedFlagshipEtf,
  type SectorFlowItem,
  type SectorFlowSnapshot,
  type SectorHistoryView,
  type SectorQuadrantCode,
} from '../api/sectorMoneyFlow'
import { normalizeSectorLeaderSymbol } from '../utils/marketWatchHelpers'
import './SectorMoneyFlowPanel.css'

type FilterKey = 'ALL' | 'GROWTH_MAINLINE' | 'HOLDINGS' | 'STREAK_TURN' | 'DIVERGE'

/** 与后端 SectorMoneyFlowRules.GROWTH_MAINLINE_SECTORS 严格对齐的结构性高成长主线行业集 */
const GROWTH_MAINLINE_SECTORS = new Set<string>([
  'new_dzqj',
  'new_dzxx',
  'new_yqyb',
  'new_cmyl',
  'new_swzz',
  'new_ylqx',
  'new_jxhy',
  'new_fzjx',
  'new_qczz',
  'new_fdsb',
  'new_dqhy',
  'new_fjzz',
  'new_cbzz',
])

export interface SectorLeaderTarget {
  code: string
  name: string
  pctChange: number | null
  market: 'SH' | 'SZ' | 'BJ' | null
}

interface Props {
  isAdmin: boolean
  holdingCodes: string[]
  /** 父组件点击实时抓取刷新或自动刷新时递增，联动刷新板块资金流 */
  refreshSignal: number
  /** 可选：来自大盘看板或持仓的 ETF 当日涨跌幅，用于零外呼计算代表股与关联 ETF 同步状态 */
  etfPctMap?: Record<string, number | null>
  onOpenKline: (
    etf: RelatedFlagshipEtf,
    siblings: RelatedFlagshipEtf[],
    sectorName: string,
    leader?: SectorLeaderTarget | null,
  ) => void
  onOpenLeaderKline?: (
    leader: SectorLeaderTarget,
    relatedEtfs: RelatedFlagshipEtf[],
    sectorName: string,
  ) => void
  onNotify?: (msg: string) => void
}

function persistenceCls(code?: string | null): string {
  switch (code) {
    case 'STRONG_SUSTAINED':
      return 'is-persist-strong'
    case 'ETF_ACCUMULATING':
      return 'is-persist-etf'
    case 'SECTOR_ONLY_PULSE':
      return 'is-persist-pulse'
    case 'SUSTAINED_OUTFLOW':
      return 'is-persist-outflow'
    default:
      return ''
  }
}

function computeLeaderEtfSync(
  leaderPct: number | null | undefined,
  relatedEtfs: RelatedFlagshipEtf[],
  etfPctMap?: Record<string, number | null>,
): { cls: string; label: string } | null {
  if (leaderPct == null || !etfPctMap || relatedEtfs.length === 0) return null
  const matched = relatedEtfs
    .map(e => etfPctMap[e.code])
    .filter((v): v is number => v != null && Number.isFinite(v))
  if (matched.length === 0) return null
  const avgEtfPct = matched.reduce((a, b) => a + b, 0) / matched.length
  if (leaderPct >= 1.5 && avgEtfPct >= 0.8) {
    return { cls: 'is-sync-strong', label: '股/ETF同步走强' }
  }
  if (leaderPct >= 2.0 && avgEtfPct <= 0.2) {
    return { cls: 'is-sync-diverge', label: '股强ETF未跟' }
  }
  if (leaderPct <= -1.5 && avgEtfPct <= -0.8) {
    return { cls: 'is-sync-weak', label: '股/ETF同步走弱' }
  }
  return null
}

function fmtSignedYi(val: number | null | undefined, digits = 2): string {
  if (val == null || Number.isNaN(val)) return '—'
  const sign = val > 0 ? '+' : ''
  return `${sign}${val.toFixed(digits)}亿`
}

function fmtSignedPct(val: number | null | undefined, digits = 2): string {
  if (val == null || Number.isNaN(val)) return '—'
  const sign = val > 0 ? '+' : ''
  return `${sign}${val.toFixed(digits)}%`
}

function trendCls(val: number | null | undefined): string {
  if (val == null || Number.isNaN(val) || val === 0) return 'is-flat'
  return val > 0 ? 'is-up' : 'is-down'
}

function quadrantCls(code: SectorQuadrantCode): string {
  switch (code) {
    case 'RESONANCE_UP':
      return 'is-resonance'
    case 'DIVERGE_DISTRIBUTE':
      return 'is-distribute'
    case 'DIP_ACCUMULATE':
      return 'is-accumulate'
    case 'PANIC_OUTFLOW':
      return 'is-panic'
    default:
      return 'is-neutral'
  }
}

function quadrantTooltip(code: SectorQuadrantCode): string {
  switch (code) {
    case 'RESONANCE_UP':
      return '板块上涨且资金同步净流入，短线做多共识较强'
    case 'DIVERGE_DISTRIBUTE':
      return '板块红盘上涨但主动资金净流出，谨防冲高回落或拉高派发'
    case 'DIP_ACCUMULATE':
      return '板块回调走弱但资金逆势净流入，存在逢低承接迹象'
    case 'PANIC_OUTFLOW':
      return '板块下跌且主动资金显著流出，短线抛压集中'
    default:
      return '板块涨跌与资金流向均处温和震荡区间'
  }
}

export default function SectorMoneyFlowPanel({
  isAdmin,
  holdingCodes,
  refreshSignal,
  etfPctMap,
  onOpenKline,
  onOpenLeaderKline,
  onNotify,
}: Props) {
  const { theme } = useTheme()
  const [snapshot, setSnapshot] = useState<SectorFlowSnapshot | null>(null)
  const [loading, setLoading] = useState<boolean>(true)
  const [refreshing, setRefreshing] = useState<boolean>(false)
  const [archiving, setArchiving] = useState<boolean>(false)
  const [errorMsg, setErrorMsg] = useState<string>('')

  const [selectedDate, setSelectedDate] = useState<string>('') // '' 表示今日实时
  const [filterKey, setFilterKey] = useState<FilterKey>('ALL')
  const [searchText, setSearchText] = useState<string>('')
  const [expandedAll, setExpandedAll] = useState<boolean>(false)

  const [selectedSector, setSelectedSector] = useState<SectorFlowItem | null>(null)
  const [historyDays, setHistoryDays] = useState<number>(30)
  const [historyView, setHistoryView] = useState<SectorHistoryView | null>(null)
  const [historyLoading, setHistoryLoading] = useState<boolean>(false)
  const [historyError, setHistoryError] = useState<string>('')

  const reqSeqRef = useRef(0)
  const histSeqRef = useRef(0)
  const prevRefreshSignalRef = useRef(refreshSignal)

  const holdingSet = useMemo(() => new Set(holdingCodes.map(c => c.trim())), [holdingCodes])

  const loadSnapshot = useCallback(
    async (dateStr: string, force: boolean) => {
      const seq = ++reqSeqRef.current
      if (force) setRefreshing(true)
      else setLoading(prev => prev || snapshot === null)
      setErrorMsg('')
      try {
        const res = await fetchSectorMoneyFlow(dateStr || undefined, force && !dateStr)
        if (seq !== reqSeqRef.current) return
        if (res.code === 200 && res.data) {
          setSnapshot(res.data)
        } else {
          setErrorMsg(res.message || '获取行业板块资金流向失败')
        }
      } catch (err: any) {
        if (seq !== reqSeqRef.current) return
        const msg = err?.response?.data?.message || err?.message || '网络请求异常'
        setErrorMsg(`拉取板块资金流向失败：${msg}`)
      } finally {
        if (seq === reqSeqRef.current) {
          setLoading(false)
          setRefreshing(false)
        }
      }
    },
    // eslint-disable-next-line react-hooks/exhaustive-deps
    [],
  )

  useEffect(() => {
    void loadSnapshot(selectedDate, false)
  }, [selectedDate, loadSnapshot])

  // 跟随顶部「实时抓取刷新」或盘中自动刷新同步更新（仅实时视图）
  useEffect(() => {
    if (refreshSignal === prevRefreshSignalRef.current) return
    prevRefreshSignalRef.current = refreshSignal
    if (!selectedDate) {
      void loadSnapshot('', isAdmin)
    }
  }, [refreshSignal, selectedDate, isAdmin, loadSnapshot])

  const loadHistory = useCallback(async (sectorCode: string, days: number) => {
    const seq = ++histSeqRef.current
    setHistoryLoading(true)
    setHistoryError('')
    try {
      const res = await fetchSectorMoneyFlowHistory(sectorCode, days)
      if (seq !== histSeqRef.current) return
      if (res.code === 200 && res.data) {
        setHistoryView(res.data)
      } else {
        setHistoryError(res.message || '加载板块历史资金流失败')
      }
    } catch (err: any) {
      if (seq !== histSeqRef.current) return
      setHistoryError(err?.response?.data?.message || err?.message || '历史趋势请求失败')
    } finally {
      if (seq === histSeqRef.current) {
        setHistoryLoading(false)
      }
    }
  }, [])

  useEffect(() => {
    if (!selectedSector) {
      setHistoryView(null)
      setHistoryError('')
      return
    }
    void loadHistory(selectedSector.sectorCode, historyDays)
  }, [selectedSector, historyDays, loadHistory])

  const handleManualArchive = async () => {
    if (!isAdmin || archiving) return
    setArchiving(true)
    setErrorMsg('')
    try {
      const res = await archiveSectorMoneyFlow()
      if (res.code === 200 && res.data) {
        onNotify?.(res.data.message || `已归档 ${res.data.tradeDate} 板块资金流向`)
        setSelectedDate('')
        await loadSnapshot('', false)
        if (selectedSector) {
          void loadHistory(selectedSector.sectorCode, historyDays)
        }
      } else {
        setErrorMsg(res.message || '收盘归档失败')
      }
    } catch (err: any) {
      setErrorMsg(err?.response?.data?.message || err?.message || '收盘归档请求失败')
    } finally {
      setArchiving(false)
    }
  }

  const isHoldingSector = useCallback(
    (item: SectorFlowItem) => item.relatedEtfs.some(e => holdingSet.has(e.code)),
    [holdingSet],
  )

  const counts = useMemo(() => {
    const all = snapshot?.allSectors ?? []
    let growth = 0
    let holdings = 0
    let streakTurn = 0
    let diverge = 0
    for (const s of all) {
      if (GROWTH_MAINLINE_SECTORS.has(s.sectorCode)) growth++
      if (isHoldingSector(s)) holdings++
      if (s.streakDays >= 2 || s.turnPositive) streakTurn++
      if (s.quadrantCode === 'DIVERGE_DISTRIBUTE' || s.quadrantCode === 'DIP_ACCUMULATE') diverge++
    }
    return { total: all.length, growth, holdings, streakTurn, diverge }
  }, [snapshot, isHoldingSector])

  const filteredList = useMemo(() => {
    const all = snapshot?.allSectors ?? []
    const kw = searchText.trim().toLowerCase()
    return all.filter(item => {
      if (filterKey === 'GROWTH_MAINLINE' && !GROWTH_MAINLINE_SECTORS.has(item.sectorCode)) return false
      if (filterKey === 'HOLDINGS' && !isHoldingSector(item)) return false
      if (filterKey === 'STREAK_TURN' && !(item.streakDays >= 2 || item.turnPositive)) return false
      if (
        filterKey === 'DIVERGE' &&
        item.quadrantCode !== 'DIVERGE_DISTRIBUTE' &&
        item.quadrantCode !== 'DIP_ACCUMULATE'
      ) {
        return false
      }
      if (kw) {
        const hitSector = item.sectorName.toLowerCase().includes(kw) || item.sectorCode.toLowerCase().includes(kw)
        const hitLeader = (item.leaderName ?? '').toLowerCase().includes(kw)
        const hitEtf = item.relatedEtfs.some(
          e => e.code.includes(kw) || e.name.toLowerCase().includes(kw),
        )
        if (!hitSector && !hitLeader && !hitEtf) return false
      }
      return true
    })
  }, [snapshot, filterKey, searchText, isHoldingSector])

  const maxAbsNetYi = useMemo(() => {
    const all = snapshot?.allSectors ?? []
    let m = 1
    for (const s of all) {
      const a = Math.abs(s.netYi ?? 0)
      if (a > m) m = a
    }
    return m
  }, [snapshot])

  const useDualBoard = filterKey === 'ALL' && !searchText.trim() && !expandedAll
  const inflowTop8 = useMemo(() => (snapshot?.inflowTop ?? []).slice(0, 8), [snapshot])
  const outflowTop8 = useMemo(() => (snapshot?.outflowTop ?? []).slice(0, 8), [snapshot])

  const buildHistoryChartOption = useCallback(
    (colors: ChartColors): EChartsOption => {
      const pts = historyView?.points ?? []
      const dates = pts.map(p => p.tradeDate.slice(5))
      const netData = pts.map(p => ({
        value: p.netYi ?? 0,
        itemStyle: {
          color: (p.netYi ?? 0) >= 0 ? colors.up : colors.down,
          borderRadius: (p.netYi ?? 0) >= 0 ? [4, 4, 0, 0] : [0, 0, 4, 4],
        },
      }))
      const pctData = pts.map(p => p.pctChange)

      return {
        animationDuration: 300,
        tooltip: {
          trigger: 'axis',
          axisPointer: { type: 'cross' },
          backgroundColor: colors.bg,
          borderColor: colors.border,
          textStyle: { color: colors.text, fontSize: 12 },
          formatter: (params: unknown) => {
            const arr = Array.isArray(params) ? params : []
            if (!arr.length) return ''
            const idx = (arr[0] as { dataIndex?: number }).dataIndex ?? 0
            const p = pts[idx]
            if (!p) return ''
            const netSign = (p.netYi ?? 0) > 0 ? '+' : ''
            const pctSign = (p.pctChange ?? 0) > 0 ? '+' : ''
            const ratioSign = (p.netRatioPct ?? 0) > 0 ? '+' : ''
            return [
              `<div style="font-weight:700;margin-bottom:4px">${p.tradeDate}</div>`,
              `<div>净流入：<strong style="color:${(p.netYi ?? 0) >= 0 ? colors.up : colors.down}">${p.netYi != null ? `${netSign}${p.netYi.toFixed(2)} 亿` : '—'}</strong></div>`,
              `<div>总流入 / 流出：${p.inflowYi != null ? `${p.inflowYi.toFixed(2)}亿` : '—'} / ${p.outflowYi != null ? `${p.outflowYi.toFixed(2)}亿` : '—'}</div>`,
              `<div>净流入占比：${p.netRatioPct != null ? `${ratioSign}${p.netRatioPct.toFixed(2)}%` : '—'}</div>`,
              `<div>板块涨跌幅：<strong style="color:${(p.pctChange ?? 0) >= 0 ? colors.up : colors.down}">${p.pctChange != null ? `${pctSign}${p.pctChange.toFixed(2)}%` : '—'}</strong></div>`,
              p.leaderName ? `<div>代表股：${p.leaderName}</div>` : '',
            ].join('')
          },
        },
        legend: {
          top: 2,
          right: 8,
          textStyle: { color: colors.muted, fontSize: 11 },
          data: ['净流入(亿)', '板块涨跌(%)'],
        },
        grid: {
          left: 52,
          right: 48,
          top: 34,
          bottom: 28,
        },
        xAxis: {
          type: 'category',
          data: dates,
          axisLine: { lineStyle: { color: colors.border } },
          axisLabel: { color: colors.muted, fontSize: 11 },
        },
        yAxis: [
          {
            type: 'value',
            name: '净流(亿)',
            nameTextStyle: { color: colors.muted, fontSize: 11, padding: [0, 0, 0, 6] },
            axisLabel: { color: colors.muted, fontSize: 11 },
            splitLine: { lineStyle: { color: colors.border, type: 'dashed' } },
          },
          {
            type: 'value',
            name: '涨跌(%)',
            nameTextStyle: { color: colors.muted, fontSize: 11, padding: [0, 6, 0, 0] },
            axisLabel: {
              color: colors.muted,
              fontSize: 11,
              formatter: (v: number) => `${v > 0 ? '+' : ''}${v}%`,
            },
            splitLine: { show: false },
          },
        ],
        series: [
          {
            name: '净流入(亿)',
            type: 'bar',
            barMaxWidth: 22,
            data: netData,
          },
          {
            name: '板块涨跌(%)',
            type: 'line',
            yAxisIndex: 1,
            smooth: true,
            symbol: 'circle',
            symbolSize: 5,
            lineStyle: { width: 2, color: colors.accent },
            itemStyle: { color: colors.accent },
            data: pctData,
          },
        ],
      }
    },
    [historyView],
  )

  const handleToggleSector = (item: SectorFlowItem) => {
    setSelectedSector(prev => (prev?.sectorCode === item.sectorCode ? null : item))
  }

  const buildLeaderTarget = useCallback((item: SectorFlowItem): SectorLeaderTarget | null => {
    if (!item.leaderName) return null
    const norm = normalizeSectorLeaderSymbol(item.leaderSymbol)
    if (!norm) return null
    return {
      code: norm.bareCode,
      name: item.leaderName,
      pctChange: item.leaderPctChange,
      market: norm.market,
    }
  }, [])

  const renderSectorRow = (item: SectorFlowItem, rank: number) => {
    const net = item.netYi ?? 0
    const widthPct = Math.min(100, Math.max(4, (Math.abs(net) / maxAbsNetYi) * 100))
    const held = isHoldingSector(item)
    const isSelected = selectedSector?.sectorCode === item.sectorCode
    const showQuadrant = item.quadrantCode !== 'NEUTRAL'
    const leaderTarget = buildLeaderTarget(item)

    return (
      <div
        key={item.sectorCode}
        className={`smf-row ${net >= 0 ? 'is-inflow' : 'is-outflow'} ${held ? 'is-held' : ''} ${
          isSelected ? 'is-selected' : ''
        }`}
        role="button"
        tabIndex={0}
        onClick={() => handleToggleSector(item)}
        onKeyDown={e => {
          if (e.key === 'Enter' || e.key === ' ') {
            e.preventDefault()
            handleToggleSector(item)
          }
        }}
        title="点击展开该行业近 20~30 个交易日资金流向历史趋势图"
      >
        <div className="smf-row-top">
          <div className="smf-row-name-wrap">
            <span className="smf-rank">{rank}</span>
            <span className="smf-sector-name">{item.sectorName}</span>
            {held && <span className="smf-tag smf-tag-hold">🎯 持仓</span>}
            {showQuadrant && (
              <span
                className={`smf-tag smf-tag-quad ${quadrantCls(item.quadrantCode)}`}
                title={quadrantTooltip(item.quadrantCode)}
              >
                {item.quadrantLabel}
              </span>
            )}
            {item.streakDays >= 2 && (
              <span className="smf-tag smf-tag-streak-up">连入{item.streakDays}日</span>
            )}
            {item.streakDays <= -2 && (
              <span className="smf-tag smf-tag-streak-down">连出{Math.abs(item.streakDays)}日</span>
            )}
            {item.turnPositive && <span className="smf-tag smf-tag-turn">拐点转正</span>}
            {item.persistenceCode && item.persistenceCode !== 'NEUTRAL' && item.persistenceLabel && (
              <span
                className={`smf-tag smf-tag-persist ${persistenceCls(item.persistenceCode)}`}
                title="综合行业 3/5/10 日资金流与关联旗舰 ETF 交易所官方份额近 5 日净申赎交叉判定"
              >
                {item.persistenceLabel}
              </span>
            )}
          </div>

          <div className="smf-row-nums">
            <strong className={`smf-net-val ${trendCls(item.netYi)}`}>{fmtSignedYi(item.netYi)}</strong>
            <span className={`smf-pct-val ${trendCls(item.pctChange)}`}>{fmtSignedPct(item.pctChange)}</span>
          </div>
        </div>

        <div className="smf-bar-row">
          <div className="smf-bar-track" aria-hidden="true">
            <div
              className={`smf-bar-fill ${net >= 0 ? 'is-up' : 'is-down'}`}
              style={{ width: `${widthPct.toFixed(1)}%` }}
            />
          </div>
          <span className="smf-ratio-text">
            占比 {fmtSignedPct(item.netRatioPct)}
            {item.net3dYi != null ? ` · 3日 ${fmtSignedYi(item.net3dYi, 1)}` : ''}
            {item.net5dYi != null ? ` · 5日 ${fmtSignedYi(item.net5dYi, 1)}` : ''}
            {item.net10dYi != null ? ` · 10日 ${fmtSignedYi(item.net10dYi, 1)}` : ''}
            {item.etfNetFlow5dYi != null
              ? ` · ETF5日净申 ${fmtSignedYi(item.etfNetFlow5dYi, 1)}${
                  item.etfFlowStreakDays != null && Math.abs(item.etfFlowStreakDays) >= 2
                    ? item.etfFlowStreakDays > 0
                      ? `(连申${item.etfFlowStreakDays}日)`
                      : `(连赎${Math.abs(item.etfFlowStreakDays)}日)`
                    : ''
                }`
              : ''}
          </span>
        </div>

        <div className="smf-row-bottom">
          <div className="smf-etf-pills">
            {item.relatedEtfs.map(etf => {
              const etfHeld = holdingSet.has(etf.code)
              const etf5dTip =
                etf.netFlow5dYi != null
                  ? `；交易所官方近5日份额净申赎 ${fmtSignedYi(etf.netFlow5dYi, 2)}${
                      etf.flowAsOfDate ? `（截至 ${etf.flowAsOfDate}）` : ''
                    }`
                  : ''
              return (
                <button
                  key={etf.code}
                  type="button"
                  className={`smf-etf-pill ${etfHeld ? 'is-held-etf' : ''}`}
                  onClick={e => {
                    e.stopPropagation()
                    onOpenKline(etf, item.relatedEtfs, item.sectorName, leaderTarget)
                  }}
                  title={`点击打开 ${etf.name}（${etf.code}）全历史 K 线与 1/3/5/10 年 PE 分位${etf5dTip}`}
                >
                  <span className="smf-etf-code">{etf.code}</span>
                  <span className="smf-etf-name">{etf.name}</span>
                  {etf.netFlow5dYi != null && Math.abs(etf.netFlow5dYi) >= 0.5 && (
                    <span className={`smf-etf-flow-mini ${trendCls(etf.netFlow5dYi)}`}>
                      {fmtSignedYi(etf.netFlow5dYi, 1)}
                    </span>
                  )}
                  {etfHeld && <span className="smf-etf-held-dot">持</span>}
                </button>
              )
            })}
          </div>

          <div className="smf-row-meta-right">
            {(() => {
              const syncTag = computeLeaderEtfSync(item.leaderPctChange, item.relatedEtfs, etfPctMap)
              return syncTag ? <span className={`smf-sync-pill ${syncTag.cls}`}>{syncTag.label}</span> : null
            })()}
            {leaderTarget && onOpenLeaderKline ? (
              <button
                type="button"
                className="smf-leader-btn"
                onClick={e => {
                  e.stopPropagation()
                  onOpenLeaderKline(leaderTarget, item.relatedEtfs, item.sectorName)
                }}
                title={`点击打开当日领涨代表股 ${leaderTarget.name}（${leaderTarget.code}）K 线，并与本行业旗舰 ETF 同组切换`}
              >
                <span className="smf-leader-tag">代表股</span>
                <span>{leaderTarget.name}</span>
                <em className={trendCls(leaderTarget.pctChange)}>{fmtSignedPct(leaderTarget.pctChange)}</em>
              </button>
            ) : item.leaderName ? (
              <span className="smf-leader" title="当日行业领涨/代表个股">
                代表：{item.leaderName}{' '}
                <em className={trendCls(item.leaderPctChange)}>{fmtSignedPct(item.leaderPctChange)}</em>
              </span>
            ) : null}
            <span className={`smf-trend-hint ${isSelected ? 'is-active' : ''}`}>
              {isSelected ? '收起趋势 ▴' : '历史趋势 ▾'}
            </span>
          </div>
        </div>
      </div>
    )
  }

  return (
    <section className="smf-panel" aria-label="实时板块资金流向与收盘历史账本">
      <header className="smf-head">
        <div className="smf-head-left">
          <div className="smf-title-line">
            <h3 className="smf-title">行业板块资金流向</h3>
            {snapshot && (
              <span
                className={`smf-mode-badge ${
                  snapshot.mode === 'LIVE' ? 'is-live' : 'is-history'
                }`}
              >
                {snapshot.mode === 'LIVE'
                  ? '● 实时'
                  : snapshot.mode === 'HISTORY'
                    ? '🗂 历史收盘'
                    : '🗂 归档兜底'}
              </span>
            )}
            {snapshot && (
              <span className="smf-stamp">
                {snapshot.tradeDate}
                {snapshot.capturedAt ? ` · 更新于 ${snapshot.capturedAt.slice(11, 16)}` : ''}
              </span>
            )}
            {snapshot && (
              <span
                className={`smf-archive-badge ${snapshot.archivedToday ? 'is-saved' : ''}`}
                title="每个交易日 15:05 自动固化当日 48 行业收盘资金流向入库，15:30 兜底补录"
              >
                {snapshot.archivedToday
                  ? `✓ 已归档（累计 ${snapshot.archivedDaysCount} 日）`
                  : `收盘 15:05 自动归档（已沉淀 ${snapshot.archivedDaysCount} 日）`}
              </span>
            )}
          </div>
          <p className="smf-sub">
            覆盖 A 股 48 个行业板块实时流入/流出金额、量价四象限背离识别、收盘历史账本与旗舰 ETF K 线/PE 分位直达。
          </p>
        </div>

        <div className="smf-head-controls">
          <HistoryDatePicker
            label="历史回看"
            value={selectedDate}
            onChange={setSelectedDate}
            availableDates={(snapshot?.historyDates ?? []).map(d => ({
              date: d,
              summary: '48 行业收盘资金流归档',
            }))}
            emptyLabel="今日实时"
            selectedSuffix="收盘归档"
            liveOptionLabel="今日实时"
            liveToday={true}
            liveTodaySummary="今日 48 行业实时资金流向（点击返回今天）"
            ariaLabel="选择板块资金流向历史回看日期"
          />

          {!selectedDate && (
            <button
              type="button"
              className="smf-btn smf-btn-ghost"
              disabled={refreshing || loading}
              onClick={() => void loadSnapshot('', isAdmin)}
              title={isAdmin ? '实时重新拉取新浪 48 行业最新资金流' : '刷新板块资金流快照'}
            >
              {refreshing ? '刷新中…' : '🔄 刷新'}
            </button>
          )}

          {isAdmin && (
            <button
              type="button"
              className="smf-btn smf-btn-primary"
              disabled={archiving || loading}
              onClick={() => void handleManualArchive()}
              title="立即抓取当前 48 行业资金流并写入收盘历史账本"
            >
              {archiving ? '归档中…' : '📥 立即归档'}
            </button>
          )}

          <Link
            to="/market-flow?tab=etf"
            className="smf-btn smf-btn-link"
            title="与交易所 T+1 ETF 份额净申赎（真实增量资金）交叉验证"
          >
            对照 ETF 净申赎 →
          </Link>
        </div>
      </header>

      {snapshot?.degradationNote && (
        <div className="smf-notice is-warn" role="status">
          ⚠️ {snapshot.degradationNote}
        </div>
      )}

      {errorMsg && (
        <div className="smf-notice is-error" role="alert">
          <span>{errorMsg}</span>
          <button
            type="button"
            className="smf-retry-btn"
            onClick={() => void loadSnapshot(selectedDate, false)}
          >
            重试
          </button>
        </div>
      )}

      {loading && !snapshot ? (
        <div className="smf-loading">正在加载 A 股 48 行业实时资金流向…</div>
      ) : snapshot ? (
        <>
          {/* 核心概览指标带 */}
          <div className="smf-kpi-grid">
            <div className="smf-kpi-card">
              <span className="smf-kpi-label">全行业流向分布</span>
              <div className="smf-kpi-val">
                <span className="is-up">{snapshot.totalInflowCount} 流入</span>
                <span className="smf-kpi-sep">/</span>
                <span className="is-down">{snapshot.totalOutflowCount} 流出</span>
              </div>
              <span className="smf-kpi-sub">
                48 行业净流合计{' '}
                <strong className={trendCls(snapshot.totalNetYi)}>
                  {fmtSignedYi(snapshot.totalNetYi)}
                </strong>
              </span>
            </div>

            <div
              className="smf-kpi-card is-clickable"
              role="button"
              tabIndex={0}
              onClick={() => snapshot.topInflowSector && handleToggleSector(snapshot.topInflowSector)}
              onKeyDown={e => {
                if ((e.key === 'Enter' || e.key === ' ') && snapshot.topInflowSector) {
                  e.preventDefault()
                  handleToggleSector(snapshot.topInflowSector)
                }
              }}
            >
              <span className="smf-kpi-label">净流入居首</span>
              <div className="smf-kpi-val">
                <span>{snapshot.topInflowSector?.sectorName ?? '—'}</span>
                <strong className="is-up">{fmtSignedYi(snapshot.topInflowSector?.netYi)}</strong>
              </div>
              <span className="smf-kpi-sub">
                涨跌{' '}
                <em className={trendCls(snapshot.topInflowSector?.pctChange)}>
                  {fmtSignedPct(snapshot.topInflowSector?.pctChange)}
                </em>
                {snapshot.topInflowSector?.leaderName
                  ? ` · 代表 ${snapshot.topInflowSector.leaderName}`
                  : ''}
              </span>
            </div>

            <div
              className="smf-kpi-card is-clickable"
              role="button"
              tabIndex={0}
              onClick={() => snapshot.topOutflowSector && handleToggleSector(snapshot.topOutflowSector)}
              onKeyDown={e => {
                if ((e.key === 'Enter' || e.key === ' ') && snapshot.topOutflowSector) {
                  e.preventDefault()
                  handleToggleSector(snapshot.topOutflowSector)
                }
              }}
            >
              <span className="smf-kpi-label">净流出居首</span>
              <div className="smf-kpi-val">
                <span>{snapshot.topOutflowSector?.sectorName ?? '—'}</span>
                <strong className="is-down">{fmtSignedYi(snapshot.topOutflowSector?.netYi)}</strong>
              </div>
              <span className="smf-kpi-sub">
                涨跌{' '}
                <em className={trendCls(snapshot.topOutflowSector?.pctChange)}>
                  {fmtSignedPct(snapshot.topOutflowSector?.pctChange)}
                </em>
                {snapshot.topOutflowSector?.leaderName
                  ? ` · 代表 ${snapshot.topOutflowSector.leaderName}`
                  : ''}
              </span>
            </div>

            <div className="smf-kpi-card">
              <span className="smf-kpi-label">持续抱团与资金拐点</span>
              <div className="smf-kpi-val">
                <span className="is-up">{snapshot.streakSectors.length} 连入</span>
                <span className="smf-kpi-sep">·</span>
                <span className="smf-turn-num">{snapshot.turnPositiveSectors.length} 拐点</span>
              </div>
              <span className="smf-kpi-sub">
                {snapshot.archivedDaysCount < 2
                  ? `已沉淀 ${snapshot.archivedDaysCount} 日，连续 2 个交易日起自动识别`
                  : snapshot.streakSectors.length > 0
                    ? `主线：${snapshot.streakSectors
                        .slice(0, 2)
                        .map(s => `${s.sectorName}(${s.streakDays}日)`)
                        .join('、')}`
                    : '当日暂无连续 2 日以上净流入行业'}
              </span>
            </div>
          </div>

          {/* 筛选条与行业快速检索 */}
          <div className="smf-toolbar">
            <div className="smf-filters" role="tablist" aria-label="板块资金流向筛选">
              <button
                type="button"
                role="tab"
                aria-selected={filterKey === 'ALL'}
                className={`smf-chip ${filterKey === 'ALL' ? 'is-active' : ''}`}
                onClick={() => setFilterKey('ALL')}
              >
                全部行业 ({counts.total})
              </button>

              <button
                type="button"
                role="tab"
                aria-selected={filterKey === 'GROWTH_MAINLINE'}
                className={`smf-chip ${filterKey === 'GROWTH_MAINLINE' ? 'is-active' : ''}`}
                onClick={() => setFilterKey('GROWTH_MAINLINE')}
                title="屏蔽地产、煤炭等传统周期行业，仅聚焦电子/AI/医药/高端制造/军工/新能源成长主线"
              >
                🚀 成长主线 ({counts.growth})
              </button>

              {holdingCodes.length > 0 && (
                <button
                  type="button"
                  role="tab"
                  aria-selected={filterKey === 'HOLDINGS'}
                  className={`smf-chip ${filterKey === 'HOLDINGS' ? 'is-active' : ''}`}
                  onClick={() => setFilterKey('HOLDINGS')}
                >
                  🎯 持仓相关 ({counts.holdings})
                </button>
              )}

              <button
                type="button"
                role="tab"
                aria-selected={filterKey === 'STREAK_TURN'}
                className={`smf-chip ${filterKey === 'STREAK_TURN' ? 'is-active' : ''}`}
                onClick={() => setFilterKey('STREAK_TURN')}
              >
                🔥 抱团与拐点 ({counts.streakTurn})
              </button>

              <button
                type="button"
                role="tab"
                aria-selected={filterKey === 'DIVERGE'}
                className={`smf-chip ${filterKey === 'DIVERGE' ? 'is-active' : ''}`}
                onClick={() => setFilterKey('DIVERGE')}
                title="筛选「拉高派发警示」与「逆势吸筹」两类量价背离板块"
              >
                ⚠️ 量价背离 ({counts.diverge})
              </button>
            </div>

            <div className="smf-toolbar-right">
              <input
                type="search"
                className="smf-search"
                value={searchText}
                onChange={e => setSearchText(e.target.value)}
                placeholder="搜行业 / 领涨股 / ETF代码…"
                aria-label="搜索行业板块或关联 ETF"
              />
              {filterKey === 'ALL' && !searchText.trim() && (
                <button
                  type="button"
                  className="smf-expand-btn"
                  onClick={() => setExpandedAll(v => !v)}
                >
                  {expandedAll ? '收起回 Top 8 对比 ▴' : `展开全部 ${counts.total} 行业 ▾`}
                </button>
              )}
            </div>
          </div>

          {/* 展开的单行业 20~30 日资金流历史趋势抽屉 */}
          {selectedSector && (
            <div className="smf-history-box" role="region" aria-label="行业历史资金流向趋势">
              <div className="smf-history-head">
                <div className="smf-history-title-group">
                  <h4 className="smf-history-title">
                    📈 {selectedSector.sectorName} · 历史资金流向与涨跌走势
                  </h4>
                  <div className="smf-history-stats">
                    <span>
                      5日累计：
                      <strong className={trendCls(historyView?.sum5dYi)}>
                        {fmtSignedYi(historyView?.sum5dYi)}
                      </strong>
                    </span>
                    <span>
                      10日累计：
                      <strong className={trendCls(historyView?.sum10dYi)}>
                        {fmtSignedYi(historyView?.sum10dYi)}
                      </strong>
                    </span>
                    <span>
                      20日累计：
                      <strong className={trendCls(historyView?.sum20dYi)}>
                        {fmtSignedYi(historyView?.sum20dYi)}
                      </strong>
                    </span>
                    <span>
                      连续状态：
                      <strong className={trendCls(historyView?.streakDays)}>
                        {historyView && historyView.streakDays > 0
                          ? `连入 ${historyView.streakDays} 日`
                          : historyView && historyView.streakDays < 0
                            ? `连出 ${Math.abs(historyView.streakDays)} 日`
                            : '震荡'}
                      </strong>
                    </span>
                  </div>
                </div>

                <div className="smf-history-actions">
                  <div className="smf-range-group">
                    {[20, 30, 60].map(d => (
                      <button
                        key={d}
                        type="button"
                        className={`smf-range-btn ${historyDays === d ? 'is-active' : ''}`}
                        onClick={() => setHistoryDays(d)}
                      >
                        {d}日
                      </button>
                    ))}
                  </div>
                  <button
                    type="button"
                    className="smf-close-btn"
                    onClick={() => setSelectedSector(null)}
                    aria-label="关闭历史趋势图"
                  >
                    ✕
                  </button>
                </div>
              </div>

              {(() => {
                const selectedLeader = buildLeaderTarget(selectedSector)
                if (selectedSector.relatedEtfs.length === 0 && !selectedLeader) return null
                return (
                  <div className="smf-history-etf-strip">
                    <span className="smf-history-etf-label">直达代表股与旗舰 ETF 看盘（支持同组切换）：</span>
                    <div className="smf-etf-pills">
                      {selectedLeader && onOpenLeaderKline && (
                        <button
                          type="button"
                          className="smf-etf-pill is-leader-stock"
                          onClick={() =>
                            onOpenLeaderKline(selectedLeader, selectedSector.relatedEtfs, selectedSector.sectorName)
                          }
                          title={`打开当日领涨代表股 ${selectedLeader.name}（${selectedLeader.code}）专业 K 线`}
                        >
                          <span className="smf-etf-held-dot">股</span>
                          <span className="smf-etf-code">{selectedLeader.code}</span>
                          <span className="smf-etf-name">{selectedLeader.name}</span>
                        </button>
                      )}
                      {selectedSector.relatedEtfs.map(etf => (
                        <button
                          key={etf.code}
                          type="button"
                          className={`smf-etf-pill ${holdingSet.has(etf.code) ? 'is-held-etf' : ''}`}
                          onClick={() =>
                            onOpenKline(etf, selectedSector.relatedEtfs, selectedSector.sectorName, selectedLeader)
                          }
                        >
                          <span className="smf-etf-code">{etf.code}</span>
                          <span className="smf-etf-name">{etf.name}</span>
                        </button>
                      ))}
                    </div>
                  </div>
                )
              })()}

              {historyLoading ? (
                <div className="smf-history-loading">正在加载 {selectedSector.sectorName} 历史资金流向…</div>
              ) : historyError ? (
                <div className="smf-notice is-error">{historyError}</div>
              ) : historyView && historyView.points.length > 0 ? (
                <>
                  {historyView.points.length < 3 && (
                    <div className="smf-history-tip">
                      💡 历史账本当前已记录 <strong>{historyView.points.length}</strong> 个交易日；后续每个交易日 15:05 收盘后将自动归档，数日后即可完整呈现多日连续资金流趋势。
                    </div>
                  )}
                  <EChart
                    theme={theme}
                    height={230}
                    buildOption={buildHistoryChartOption}
                    ariaLabel={`${selectedSector.sectorName}资金流向历史趋势图`}
                  />
                </>
              ) : (
                <div className="smf-history-loading">暂无该行业的历史记录</div>
              )}
            </div>
          )}

          {/* 主体列表：默认左右双栏 Top 8 对比；展开或筛选时切全量网格 */}
          {useDualBoard ? (
            <div className="smf-dual-grid">
              <div className="smf-col">
                <div className="smf-col-head is-inflow">
                  <span className="smf-col-title">🔥 资金净流入 Top {inflowTop8.length}</span>
                  <span className="smf-col-hint">按净流入金额降序 · 点击行看多日历史</span>
                </div>
                {inflowTop8.length === 0 ? (
                  <div className="smf-empty">当日暂无净流入行业板块</div>
                ) : (
                  <div className="smf-list">
                    {inflowTop8.map((item, idx) => renderSectorRow(item, idx + 1))}
                  </div>
                )}
              </div>

              <div className="smf-col">
                <div className="smf-col-head is-outflow">
                  <span className="smf-col-title">❄️ 资金净流出 Top {outflowTop8.length}</span>
                  <span className="smf-col-hint">按净流出金额降序 · 点击 ETF 直达 K 线</span>
                </div>
                {outflowTop8.length === 0 ? (
                  <div className="smf-empty">当日暂无净流出行业板块</div>
                ) : (
                  <div className="smf-list">
                    {outflowTop8.map((item, idx) => renderSectorRow(item, idx + 1))}
                  </div>
                )}
              </div>
            </div>
          ) : filteredList.length === 0 ? (
            <div className="smf-empty">
              {filterKey === 'STREAK_TURN' && snapshot.archivedDaysCount < 2
                ? '历史账本刚启动（当前已沉淀不足 2 个交易日），待累计 2 个交易日收盘归档后将自动识别「连续抱团」与「昨出今入拐点」。'
                : '当前筛选条件下暂无匹配的行业板块。'}
            </div>
          ) : (
            <div className="smf-all-grid">
              {filteredList.map((item, idx) => renderSectorRow(item, idx + 1))}
            </div>
          )}

          <footer className="smf-foot">
            <span className="smf-foot-note">ℹ️ {snapshot.methodologyNote}</span>
            <span className="smf-foot-source">数据源：{snapshot.sourceLabel}</span>
          </footer>
        </>
      ) : null}
    </section>
  )
}
