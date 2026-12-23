import { useCallback, useEffect, useState } from 'react'
import { Link } from 'react-router-dom'
import type { EChartsOption } from 'echarts'
import EChart, { type ChartColors } from './EChart'
import { useTheme } from '../context/ThemeContext'
import {
  fetchGlobalBenchmarkKline,
  syncAllGlobalBenchmarks,
  type GlobalBenchmarkCard,
  type GlobalBenchmarkKlineView,
  type GlobalKlineRange,
} from '../api/marketPulse'

interface Props {
  open: boolean
  symbol: string | null
  benchmarks: GlobalBenchmarkCard[]
  isAdmin: boolean
  onSelectSymbol: (symbol: string) => void
  onClose: () => void
}

const RANGE_OPTIONS: { key: GlobalKlineRange; label: string }[] = [
  { key: '3m', label: '近 3 月' },
  { key: '1y', label: '近 1 年' },
  { key: '3y', label: '近 3 年' },
  { key: '5y', label: '近 5 年' },
  { key: 'all', label: '全部历史' },
]

function fmtNum(v: number | null | undefined, scale = 2): string {
  if (v === null || v === undefined || Number.isNaN(v)) return '--'
  return v.toFixed(scale)
}

function fmtSignedPct(v: number | null | undefined): string {
  if (v === null || v === undefined || Number.isNaN(v)) return '--'
  return `${v > 0 ? '+' : ''}${v.toFixed(2)}%`
}

function pctClass(v: number | null | undefined): string {
  if (v === null || v === undefined || v === 0) return ''
  return v > 0 ? 'is-up' : 'is-down'
}

function positionTone(key: string): string {
  if (key === 'LOW') return 'is-low'
  if (key === 'HIGH') return 'is-high'
  if (key === 'NEUTRAL') return 'is-mid'
  return ''
}

function trendTone(key: string): string {
  if (key === 'UP') return 'is-up'
  if (key === 'DOWN') return 'is-down'
  return 'is-mid'
}

export default function GlobalBenchmarkKlineModal({
  open,
  symbol,
  benchmarks,
  isAdmin,
  onSelectSymbol,
  onClose,
}: Props) {
  const { theme } = useTheme()
  const [range, setRange] = useState<GlobalKlineRange>('1y')
  const [loading, setLoading] = useState(false)
  const [syncing, setSyncing] = useState(false)
  const [syncNotice, setSyncNotice] = useState('')
  const [error, setError] = useState('')
  const [data, setData] = useState<GlobalBenchmarkKlineView | null>(null)

  const load = useCallback(async (sym: string, rng: GlobalKlineRange) => {
    setLoading(true)
    setError('')
    try {
      const res = await fetchGlobalBenchmarkKline(sym, rng)
      if (res.code === 200 && res.data) {
        setData(res.data)
      } else {
        setError(res.message || '加载跨市场日 K 失败')
      }
    } catch (e) {
      setError(e instanceof Error ? e.message : '加载跨市场日 K 失败')
    } finally {
      setLoading(false)
    }
  }, [])

  useEffect(() => {
    if (!open || !symbol) return
    void load(symbol, range)
  }, [open, symbol, range, load])

  useEffect(() => {
    if (!open) return
    const onKey = (e: KeyboardEvent) => {
      if (e.key === 'Escape') onClose()
    }
    window.addEventListener('keydown', onKey)
    return () => window.removeEventListener('keydown', onKey)
  }, [open, onClose])

  const handleSyncAll = async () => {
    if (!isAdmin || syncing) return
    setSyncing(true)
    setSyncNotice('')
    setError('')
    try {
      const res = await syncAllGlobalBenchmarks(true)
      if (res.code === 200 && res.data) {
        setSyncNotice(
          `已完成全量日 K 同步：成功 ${res.data.syncedSymbols}/${res.data.totalSymbols} 项，写入 ${res.data.totalUpsertedBars.toLocaleString('zh-CN')} 根日 K。`,
        )
        if (symbol) await load(symbol, range)
      } else {
        setError(res.message || '同步失败')
      }
    } catch (e) {
      setError(e instanceof Error ? e.message : '同步失败')
    } finally {
      setSyncing(false)
    }
  }

  const buildOption = useCallback(
    (colors: ChartColors): EChartsOption => {
      const bars = data?.bars ?? []
      const scale = data?.priceScale ?? 2
      const dates = bars.map(b => b.tradeDate)
      // ECharts candlestick 顺序：[open, close, low, high]
      const ohlc = bars.map(b => [b.open, b.close, b.low, b.high])
      const ma5 = bars.map(b => b.ma5)
      const ma20 = bars.map(b => b.ma20)
      const ma60 = bars.map(b => b.ma60)

      return {
        animation: false,
        grid: { left: 58, right: 20, top: 36, bottom: 56 },
        legend: {
          top: 4,
          left: 0,
          textStyle: { color: colors.muted, fontSize: 11.5 },
          itemWidth: 12,
          itemHeight: 8,
          data: ['日K', 'MA5', 'MA20', 'MA60'],
        },
        tooltip: {
          trigger: 'axis',
          axisPointer: { type: 'cross' },
          backgroundColor: colors.bg,
          borderColor: colors.border,
          textStyle: { color: colors.text, fontSize: 12 },
          formatter: params => {
            const list = Array.isArray(params) ? params : [params]
            const idx = list[0]?.dataIndex ?? -1
            const bar = idx >= 0 ? bars[idx] : null
            if (!bar) return ''
            const pctStr = fmtSignedPct(bar.pctChange)
            const lines = [
              `<div style="font-weight:700;margin-bottom:4px">${bar.tradeDate}（${pctStr}）</div>`,
              `开：${fmtNum(bar.open, scale)}　高：${fmtNum(bar.high, scale)}`,
              `低：${fmtNum(bar.low, scale)}　收：${fmtNum(bar.close, scale)}`,
              `MA5：${fmtNum(bar.ma5, scale)}　MA20：${fmtNum(bar.ma20, scale)}　MA60：${fmtNum(bar.ma60, scale)}`,
            ]
            return lines.join('<br/>')
          },
        },
        xAxis: {
          type: 'category',
          data: dates,
          boundaryGap: true,
          axisLine: { lineStyle: { color: colors.border } },
          axisLabel: { color: colors.muted, fontSize: 11 },
          min: 'dataMin',
          max: 'dataMax',
        },
        yAxis: {
          type: 'value',
          scale: true,
          axisLine: { show: false },
          axisLabel: {
            color: colors.muted,
            fontSize: 11,
            formatter: (v: number) => v.toFixed(scale === 4 ? 3 : 0),
          },
          splitLine: { lineStyle: { color: colors.border, type: 'dashed' } },
        },
        dataZoom: [
          { type: 'inside', start: 0, end: 100 },
          {
            type: 'slider',
            height: 22,
            bottom: 10,
            borderColor: colors.border,
            textStyle: { color: colors.muted, fontSize: 10 },
          },
        ],
        series: [
          {
            name: '日K',
            type: 'candlestick',
            data: ohlc,
            itemStyle: {
              color: colors.up,
              color0: colors.down,
              borderColor: colors.up,
              borderColor0: colors.down,
            },
          },
          {
            name: 'MA5',
            type: 'line',
            data: ma5,
            showSymbol: false,
            smooth: false,
            lineStyle: { width: 1.2, color: colors.warning },
          },
          {
            name: 'MA20',
            type: 'line',
            data: ma20,
            showSymbol: false,
            smooth: false,
            lineStyle: { width: 1.5, color: colors.accent },
          },
          {
            name: 'MA60',
            type: 'line',
            data: ma60,
            showSymbol: false,
            smooth: false,
            lineStyle: { width: 1.6, color: colors.teal },
          },
        ],
      }
    },
    [data],
  )

  if (!open || !symbol) return null

  const activeChip = benchmarks.find(b => b.symbol === symbol)
  const scale = data?.priceScale ?? (symbol === 'fx_susdcnh' ? 4 : 2)
  const diag = data?.diagnosis

  return (
    <div className="mp-kline-backdrop" onClick={onClose}>
      <div
        className="mp-kline-modal"
        onClick={e => e.stopPropagation()}
        role="dialog"
        aria-modal="true"
        aria-label="跨市场日K与位置趋势"
      >
        <div className="mp-kline-head">
          <div className="mp-kline-title-wrap">
            <span className="mp-kline-region">{data?.regionTag || activeChip?.regionTag || '跨市场'}</span>
            <h3 className="mp-kline-title">{data?.name || activeChip?.name || symbol}</h3>
            <span className="mp-kline-price">
              {fmtNum(data?.latestPrice ?? activeChip?.price, scale)}
            </span>
            <span className={`mp-kline-pct ${pctClass(data?.latestPctChange ?? activeChip?.pctChange)}`}>
              {fmtSignedPct(data?.latestPctChange ?? activeChip?.pctChange)}
            </span>
            {data && data.totalStoredBars > 0 && (
              <span className="mp-kline-span">
                已存 {data.firstTradeDate} ~ {data.latestDate}（共 {data.totalStoredBars.toLocaleString('zh-CN')} 根日K）
              </span>
            )}
          </div>
          <button type="button" className="mp-kline-close" onClick={onClose}>
            关闭
          </button>
        </div>

        {/* 12 项快捷切换条：点开弹窗后可连续扫完全部跨市场指标 */}
        {benchmarks.length > 0 && (
          <div className="mp-kline-switcher" role="tablist" aria-label="切换跨市场指标">
            {benchmarks.map(b => (
              <button
                key={b.symbol}
                type="button"
                className={`mp-kline-switch-btn ${b.symbol === symbol ? 'is-active' : ''}`}
                onClick={() => {
                  setSyncNotice('')
                  onSelectSymbol(b.symbol)
                }}
              >
                <span>{b.name}</span>
                <span className={pctClass(b.pctChange)}>{fmtSignedPct(b.pctChange)}</span>
              </button>
            ))}
          </div>
        )}

        {/* 周期切换 + 管理员全量回补按钮 */}
        <div className="mp-kline-toolbar">
          <div className="mp-kline-ranges">
            {RANGE_OPTIONS.map(opt => (
              <button
                key={opt.key}
                type="button"
                className={`mp-kline-range-btn ${range === opt.key ? 'is-active' : ''}`}
                onClick={() => setRange(opt.key)}
              >
                {opt.label}
              </button>
            ))}
          </div>
          {isAdmin && (
            <button
              type="button"
              className="mp-kline-sync-btn"
              disabled={syncing}
              onClick={handleSyncAll}
            >
              {syncing ? '正在拉取 12 项全历史日K...' : '同步全部 12 项全历史日K'}
            </button>
          )}
        </div>

        {syncNotice && <div className="mp-kline-notice is-ok">{syncNotice}</div>}
        {error && <div className="mp-kline-notice is-err">{error}</div>}

        {/* 四维位置与趋势诊断卡 */}
        {diag && (
          <div className="mp-kline-metrics">
            <div className="mp-kline-metric-card">
              <div className="mp-kline-metric-label">历史价格位置</div>
              <div className={`mp-kline-metric-main ${positionTone(diag.positionKey)}`}>
                {diag.positionLabel}
              </div>
              <div className="mp-kline-metric-sub">
                1年分位 {diag.percentile1Y != null ? `${diag.percentile1Y}%` : '--'} · 3年{' '}
                {diag.percentile3Y != null ? `${diag.percentile3Y}%` : '--'} · 5年{' '}
                {diag.percentile5Y != null ? `${diag.percentile5Y}%` : '--'} · 全历史{' '}
                {diag.percentileAll != null ? `${diag.percentileAll}%` : '--'}
              </div>
            </div>

            <div className="mp-kline-metric-card">
              <div className="mp-kline-metric-label">均线趋势结构</div>
              <div className={`mp-kline-metric-main ${trendTone(diag.trendKey)}`}>
                {diag.trendLabel}
              </div>
              <div className="mp-kline-metric-sub">
                MA5 {fmtNum(diag.ma5, scale)} · MA20 {fmtNum(diag.ma20, scale)} · MA60 {fmtNum(diag.ma60, scale)}
              </div>
            </div>

            <div className="mp-kline-metric-card">
              <div className="mp-kline-metric-label">近 1 年区间极值</div>
              <div className="mp-kline-metric-main">
                <span className={pctClass(diag.drawdownFrom1YHighPct)}>
                  距高点 {fmtSignedPct(diag.drawdownFrom1YHighPct)}
                </span>
              </div>
              <div className="mp-kline-metric-sub">
                高 {fmtNum(diag.high1Y, scale)} / 低 {fmtNum(diag.low1Y, scale)}（距低点{' '}
                {fmtSignedPct(diag.reboundFrom1YLowPct)}）
              </div>
            </div>

            <div className="mp-kline-metric-card">
              <div className="mp-kline-metric-label">近期节奏（累计）</div>
              <div className="mp-kline-metric-main mp-kline-rhythm-row">
                <span className={pctClass(diag.change5dPct)}>5日 {fmtSignedPct(diag.change5dPct)}</span>
                <span className={pctClass(diag.change20dPct)}>20日 {fmtSignedPct(diag.change20dPct)}</span>
              </div>
              <div className="mp-kline-metric-sub">
                近 60 交易日：{fmtSignedPct(diag.change60dPct)}
              </div>
            </div>
          </div>
        )}

        {/* ECharts 日 K 蜡烛图 */}
        <div className="mp-kline-chart-box">
          {loading ? (
            <div className="mp-kline-empty">正在读取本地历史日 K（首次缺失将自动按需回补）...</div>
          ) : data && data.bars.length > 0 ? (
            <EChart
              buildOption={buildOption}
              theme={theme}
              height={340}
              ariaLabel={`${data.name}日K线与均线图`}
            />
          ) : (
            <div className="mp-kline-empty">
              当前暂无该指标的历史日 K 数据，请点击上方「同步全部 12 项全历史日K」初始化入库。
            </div>
          )}
        </div>

        {/* 客观解读 + 反向风向提醒 + 关联 ETF 直达 */}
        {diag && (
          <div className="mp-kline-footer-info">
            <div className={`mp-kline-summary ${diag.inverseChinaRisk ? 'is-inverse' : ''}`}>
              <div>
                <strong>位置与趋势解读：</strong>
                {diag.summary}
              </div>
              <div className="mp-kline-dir-note">{diag.directionNote}</div>
            </div>

            {data && data.relatedEtfs.length > 0 && (
              <div className="mp-kline-related">
                <span className="mp-kline-related-label">关联核心 ETF（直达代码查询）：</span>
                <div className="mp-kline-related-list">
                  {data.relatedEtfs.map(etf => (
                    <Link
                      key={etf.code}
                      to={`/code-lookup?code=${etf.code}`}
                      className="mp-kline-etf-link"
                      onClick={onClose}
                    >
                      <strong>
                        {etf.name}（{etf.code}）
                      </strong>
                      <span>{etf.relationNote}</span>
                    </Link>
                  ))}
                </div>
              </div>
            )}

            <div className="mp-kline-disclaimer">{data?.disclaimer}</div>
          </div>
        )}
      </div>
    </div>
  )
}
