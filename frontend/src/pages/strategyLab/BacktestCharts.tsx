import { useCallback } from 'react'
import type { EChartsOption } from 'echarts'
import EChart, { type ChartColors } from '../../components/EChart'
import { useTheme } from '../../context/ThemeContext'
import type {
  BacktestTradeItem,
  EquityPoint,
  SymbolPriceSeries,
  YearlyReturnItem,
} from '../../api/strategyBacktest'

function escapeHtml(raw: string): string {
  return raw
    .replace(/&/g, '&amp;')
    .replace(/</g, '&lt;')
    .replace(/>/g, '&gt;')
    .replace(/"/g, '&quot;')
}

export function EquityDrawdownChart({
  curve,
  benchmarkLabel,
}: {
  curve: EquityPoint[]
  benchmarkLabel: string
}) {
  const { theme } = useTheme()

  const buildOption = useCallback(
    (c: ChartColors): EChartsOption => {
      const dates = curve.map(p => p.date)
      const stratNav = curve.map(p => Number(p.strategyNav.toFixed(4)))
      const ewNav = curve.map(p => Number(p.equalWeightNav.toFixed(4)))
      const benchNav = curve.map(p => Number(p.benchmarkNav.toFixed(4)))
      const underwater = curve.map(p => Number((-Math.abs(p.drawdownPct)).toFixed(2)))

      return {
        animation: false,
        legend: {
          top: 4,
          left: 8,
          textStyle: { color: c.muted, fontSize: 12 },
          data: ['策略净值', '池内等权长持', `基准 (${benchmarkLabel})`, '水下回撤 (%)'],
        },
        tooltip: {
          trigger: 'axis',
          axisPointer: { type: 'cross' },
          backgroundColor: c.surface,
          borderColor: c.border,
          textStyle: { color: c.text, fontSize: 12 },
          formatter: (params: unknown) => {
            const items = Array.isArray(params) ? params : []
            if (items.length === 0) return ''
            const idx = (items[0] as { dataIndex?: number }).dataIndex ?? 0
            const pt = curve[idx]
            if (!pt) return ''
            const sRet = ((pt.strategyNav - 1) * 100).toFixed(2)
            const bRet = ((pt.benchmarkNav - 1) * 100).toFixed(2)
            const eRet = ((pt.equalWeightNav - 1) * 100).toFixed(2)
            return [
              `<div style="font-weight:600;margin-bottom:4px">${escapeHtml(pt.date)}</div>`,
              `<div>策略净值：<b>${pt.strategyNav.toFixed(4)}</b>（${Number(sRet) >= 0 ? '+' : ''}${sRet}%）</div>`,
              `<div>池内等权长持：${pt.equalWeightNav.toFixed(4)}（${Number(eRet) >= 0 ? '+' : ''}${eRet}%）</div>`,
              `<div>基准 (${escapeHtml(benchmarkLabel)})：${pt.benchmarkNav.toFixed(4)}（${Number(bRet) >= 0 ? '+' : ''}${bRet}%）</div>`,
              `<div>总资产：¥${pt.totalValue.toLocaleString('zh-CN', { minimumFractionDigits: 2 })} · 仓位 ${pt.positionPct.toFixed(1)}%</div>`,
              `<div>当日水下回撤：<b>-${pt.drawdownPct.toFixed(2)}%</b></div>`,
            ].join('')
          },
        },
        grid: [
          { left: 54, right: 20, top: 40, height: '53%' },
          { left: 54, right: 20, top: '69%', height: '19%' },
        ],
        xAxis: [
          {
            type: 'category',
            gridIndex: 0,
            data: dates,
            axisLine: { lineStyle: { color: c.border } },
            axisLabel: { show: false },
            axisTick: { show: false },
          },
          {
            type: 'category',
            gridIndex: 1,
            data: dates,
            axisLine: { lineStyle: { color: c.border } },
            axisLabel: { color: c.muted, fontSize: 11 },
          },
        ],
        yAxis: [
          {
            type: 'value',
            gridIndex: 0,
            scale: true,
            axisLabel: {
              color: c.muted,
              fontSize: 11,
              formatter: (v: number) => v.toFixed(2),
            },
            splitLine: { lineStyle: { color: c.border, type: 'dashed' } },
          },
          {
            type: 'value',
            gridIndex: 1,
            max: 0,
            axisLabel: {
              color: c.muted,
              fontSize: 10,
              formatter: (v: number) => `${v}%`,
            },
            splitNumber: 2,
            splitLine: { lineStyle: { color: c.border, type: 'dashed' } },
          },
        ],
        dataZoom: [
          { type: 'inside', xAxisIndex: [0, 1] },
          {
            type: 'slider',
            xAxisIndex: [0, 1],
            bottom: 4,
            height: 20,
            borderColor: c.border,
            textStyle: { color: c.muted },
          },
        ],
        series: [
          {
            name: '策略净值',
            type: 'line',
            xAxisIndex: 0,
            yAxisIndex: 0,
            data: stratNav,
            showSymbol: false,
            lineStyle: { width: 2.4, color: c.teal },
            itemStyle: { color: c.teal },
          },
          {
            name: '池内等权长持',
            type: 'line',
            xAxisIndex: 0,
            yAxisIndex: 0,
            data: ewNav,
            showSymbol: false,
            lineStyle: { width: 1.6, color: c.warning },
            itemStyle: { color: c.warning },
          },
          {
            name: `基准 (${benchmarkLabel})`,
            type: 'line',
            xAxisIndex: 0,
            yAxisIndex: 0,
            data: benchNav,
            showSymbol: false,
            lineStyle: { width: 1.5, type: 'dashed', color: c.muted },
            itemStyle: { color: c.muted },
          },
          {
            name: '水下回撤 (%)',
            type: 'line',
            xAxisIndex: 1,
            yAxisIndex: 1,
            data: underwater,
            showSymbol: false,
            lineStyle: { width: 1.2, color: c.danger },
            itemStyle: { color: c.danger },
            areaStyle: { color: c.danger, opacity: 0.16 },
          },
        ],
      }
    },
    [curve, benchmarkLabel],
  )

  return (
    <EChart
      buildOption={buildOption}
      theme={theme}
      height={410}
      ariaLabel="策略三维净值与水下回撤联动图"
    />
  )
}

export function SymbolTradeChart({
  series,
  trades,
}: {
  series: SymbolPriceSeries
  trades: BacktestTradeItem[]
}) {
  const { theme } = useTheme()

  const buildOption = useCallback(
    (c: ChartColors): EChartsOption => {
      const dates = series.points.map(p => p.date)
      const closes = series.points.map(p => p.close)
      const dateSet = new Set(dates)

      const buyPoints = trades
        .filter(t => t.side === 'BUY' && dateSet.has(t.date))
        .map(t => ({
          value: [t.date, t.price],
          trade: t,
        }))

      const sellPoints = trades
        .filter(t => t.side === 'SELL' && dateSet.has(t.date))
        .map(t => ({
          value: [t.date, t.price],
          trade: t,
        }))

      return {
        animation: false,
        legend: {
          top: 4,
          left: 8,
          textStyle: { color: c.muted, fontSize: 12 },
          data: [`${series.code} ${series.name} (前复权)`, '买入成交 (B)', '卖出成交 (S)'],
        },
        tooltip: {
          trigger: 'item',
          backgroundColor: c.surface,
          borderColor: c.border,
          textStyle: { color: c.text, fontSize: 12 },
          formatter: (param: unknown) => {
            const p = param as { data?: { trade?: BacktestTradeItem }; name?: string; value?: unknown }
            const t = p?.data?.trade
            if (t) {
              const sideLabel = t.side === 'BUY' ? '买入成交' : '卖出成交'
              const pnlLine =
                t.realizedPnl != null
                  ? `<div>实现盈亏：<b>${t.realizedPnl >= 0 ? '+' : ''}¥${t.realizedPnl.toFixed(2)}</b>${
                      t.realizedPnlPct != null ? ` (${t.realizedPnlPct >= 0 ? '+' : ''}${t.realizedPnlPct.toFixed(2)}%)` : ''
                    }</div>`
                  : ''
              return [
                `<div style="font-weight:600;margin-bottom:4px">${escapeHtml(t.date)} · ${sideLabel}</div>`,
                `<div>标的：${escapeHtml(t.code)} ${escapeHtml(t.name)}</div>`,
                `<div>成交价：<b>${t.price.toFixed(4)}</b> · 份额：${t.shares.toLocaleString('zh-CN')} 份</div>`,
                `<div>成交额：¥${t.amount.toLocaleString('zh-CN', { minimumFractionDigits: 2 })} · 佣金：¥${t.fee.toFixed(2)}</div>`,
                pnlLine,
                `<div>操作后该标的仓位：${t.positionWeightAfterPct.toFixed(1)}%</div>`,
                `<div style="margin-top:4px;max-width:300px;white-space:normal">触发原因：${escapeHtml(t.reason)}</div>`,
              ].join('')
            }
            return `${escapeHtml(String(p?.name ?? ''))} 收盘价：<b>${String(p?.value ?? '')}</b>`
          },
        },
        grid: { left: 54, right: 20, top: 42, bottom: 52 },
        xAxis: {
          type: 'category',
          data: dates,
          axisLine: { lineStyle: { color: c.border } },
          axisLabel: { color: c.muted, fontSize: 11 },
        },
        yAxis: {
          type: 'value',
          scale: true,
          axisLabel: { color: c.muted, fontSize: 11 },
          splitLine: { lineStyle: { color: c.border, type: 'dashed' } },
        },
        dataZoom: [
          { type: 'inside' },
          {
            type: 'slider',
            bottom: 6,
            height: 20,
            borderColor: c.border,
            textStyle: { color: c.muted },
          },
        ],
        series: [
          {
            name: `${series.code} ${series.name} (前复权)`,
            type: 'line',
            data: closes,
            showSymbol: false,
            lineStyle: { width: 1.9, color: c.accent },
            itemStyle: { color: c.accent },
          },
          {
            name: '买入成交 (B)',
            type: 'scatter',
            symbol: 'triangle',
            symbolSize: 14,
            z: 5,
            itemStyle: { color: c.up },
            data: buyPoints,
          },
          {
            name: '卖出成交 (S)',
            type: 'scatter',
            symbol: 'triangle',
            symbolRotate: 180,
            symbolSize: 14,
            z: 5,
            itemStyle: { color: c.down },
            data: sellPoints,
          },
        ],
      }
    },
    [series, trades],
  )

  return (
    <EChart
      buildOption={buildOption}
      theme={theme}
      height={370}
      ariaLabel="ETF 前复权价格曲线与买卖点复盘图"
    />
  )
}

export function YearlyReturnChart({
  rows,
  benchmarkLabel,
}: {
  rows: YearlyReturnItem[]
  benchmarkLabel: string
}) {
  const { theme } = useTheme()

  const buildOption = useCallback(
    (c: ChartColors): EChartsOption => {
      const years = rows.map(r => `${r.year}`)
      return {
        animation: false,
        legend: {
          top: 4,
          left: 8,
          textStyle: { color: c.muted, fontSize: 12 },
          data: ['策略年度收益 (%)', '池内等权长持 (%)', `基准 ${benchmarkLabel} (%)`],
        },
        tooltip: {
          trigger: 'axis',
          axisPointer: { type: 'shadow' },
          backgroundColor: c.surface,
          borderColor: c.border,
          textStyle: { color: c.text, fontSize: 12 },
        },
        grid: { left: 54, right: 20, top: 42, bottom: 30 },
        xAxis: {
          type: 'category',
          data: years,
          axisLine: { lineStyle: { color: c.border } },
          axisLabel: { color: c.muted, fontSize: 12 },
        },
        yAxis: {
          type: 'value',
          axisLabel: {
            color: c.muted,
            fontSize: 11,
            formatter: (v: number) => `${v}%`,
          },
          splitLine: { lineStyle: { color: c.border, type: 'dashed' } },
        },
        series: [
          {
            name: '策略年度收益 (%)',
            type: 'bar',
            barMaxWidth: 26,
            data: rows.map(r => r.strategyReturnPct),
            itemStyle: { color: c.teal, borderRadius: [4, 4, 0, 0] },
          },
          {
            name: '池内等权长持 (%)',
            type: 'bar',
            barMaxWidth: 26,
            data: rows.map(r => r.equalWeightReturnPct),
            itemStyle: { color: c.warning, borderRadius: [4, 4, 0, 0] },
          },
          {
            name: `基准 ${benchmarkLabel} (%)`,
            type: 'bar',
            barMaxWidth: 26,
            data: rows.map(r => r.benchmarkReturnPct),
            itemStyle: { color: c.accent, borderRadius: [4, 4, 0, 0] },
          },
        ],
      }
    },
    [rows, benchmarkLabel],
  )

  return (
    <EChart
      buildOption={buildOption}
      theme={theme}
      height={320}
      ariaLabel="分年度策略与基准收益率对比图"
    />
  )
}
