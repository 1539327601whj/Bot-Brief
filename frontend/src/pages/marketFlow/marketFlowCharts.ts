import type { EChartsOption } from 'echarts'
import type { ChartColors } from '../../components/EChart'
import type { MarketFlowPoint } from '../../api/marketFlow'

export type OverlayIndexKey = 'sh' | 'hs300' | 'csi1000'
export type BarColorMode = 'index' | 'breadth'
export type SecondaryChartMode = 'leverage' | 'broadEtf' | 'styleCrowding' | 'volumeBj'

const INDEX_META: Record<OverlayIndexKey, { label: string }> = {
  sh: { label: '上证指数' },
  hs300: { label: '沪深300' },
  csi1000: { label: '中证1000' },
}

function toYi(v: number | null | undefined, digits = 2): number | null {
  if (v == null || Number.isNaN(v)) return null
  return Number((v / 1e8).toFixed(digits))
}

function rollingAvg(values: Array<number | null>, window: number, minValid = 3): Array<number | null> {
  return values.map((_, idx) => {
    const start = Math.max(0, idx - window + 1)
    let sum = 0
    let cnt = 0
    for (let i = start; i <= idx; i++) {
      const v = values[i]
      if (v != null && !Number.isNaN(v)) {
        sum += v
        cnt++
      }
    }
    return cnt >= Math.min(minValid, window) ? Number((sum / cnt).toFixed(2)) : null
  })
}

function rollingSum(values: Array<number | null>, window: number): Array<number | null> {
  return values.map((_, idx) => {
    const start = Math.max(0, idx - window + 1)
    let sum = 0
    let cnt = 0
    for (let i = start; i <= idx; i++) {
      const v = values[i]
      if (v != null && !Number.isNaN(v)) {
        sum += v
        cnt++
      }
    }
    return cnt > 0 ? Number(sum.toFixed(2)) : null
  })
}

/**
 * 主图：沪深两市每日成交额 × 20日均量 × 可切换宽基指数 + 同步联动市场宽度副图（上涨家数占比 %）。
 * 超过 500 交易日自动启用 ECharts large 模式保证 4,000+ 日历史流畅渲染。
 */
export function buildPrimaryTurnoverBreadthOption(
  series: MarketFlowPoint[],
  c: ChartColors,
  overlayIndex: OverlayIndexKey,
  colorMode: BarColorMode,
): EChartsOption {
  const dates = series.map((p) => p.tradeDate)
  const isLarge = series.length > 500
  const hasBreadth = series.some((p) => p.upRatioPct != null)
  const indexLabel = INDEX_META[overlayIndex].label

  const indexValues = series.map((p) => {
    if (overlayIndex === 'hs300') return p.hs300Close
    if (overlayIndex === 'csi1000') return p.csi1000Close
    return p.shClose
  })

  // 计算所选指数的当日涨跌方向用于柱体着色
  const amtData = series.map((p, idx) => {
    const val = toYi(p.totalAmount, 2)
    let color = c.accent
    if (colorMode === 'breadth' && p.upRatioPct != null) {
      color = p.upRatioPct >= 50 ? c.up : c.down
    } else if (overlayIndex === 'sh') {
      color = p.shPctChange == null ? c.accent : p.shPctChange >= 0 ? c.up : c.down
    } else {
      const cur = indexValues[idx]
      const prev = idx > 0 ? indexValues[idx - 1] : null
      if (cur != null && prev != null) {
        color = cur >= prev ? c.up : c.down
      } else if (p.shPctChange != null) {
        color = p.shPctChange >= 0 ? c.up : c.down
      }
    }
    return { value: val, itemStyle: { color } }
  })

  const ma20Data = series.map((p) => toYi(p.totalAmountMa20, 2))
  const upRatioData = series.map((p) => p.upRatioPct)
  const upRatioMa5 = rollingAvg(upRatioData, 5, 2)

  if (!hasBreadth) {
    return {
      animation: !isLarge,
      tooltip: { trigger: 'axis' },
      legend: {
        data: ['两市成交额(亿)', '20日均量(亿)', indexLabel],
        textStyle: { color: c.muted },
        top: 0,
      },
      grid: { left: 62, right: 64, top: 36, bottom: 56 },
      dataZoom: [
        { type: 'inside', start: 0, end: 100 },
        { type: 'slider', height: 18, bottom: 8 },
      ],
      xAxis: {
        type: 'category',
        data: dates,
        axisLabel: { color: c.muted },
        axisLine: { lineStyle: { color: c.border } },
      },
      yAxis: [
        {
          type: 'value',
          name: '成交额(亿)',
          nameTextStyle: { color: c.muted },
          axisLabel: { color: c.muted },
          splitLine: { lineStyle: { color: c.border } },
        },
        {
          type: 'value',
          name: indexLabel,
          scale: true,
          nameTextStyle: { color: c.muted },
          axisLabel: { color: c.muted },
          splitLine: { show: false },
        },
      ],
      series: [
        {
          name: '两市成交额(亿)',
          type: 'bar',
          data: amtData,
          barMaxWidth: isLarge ? 6 : 14,
          large: isLarge,
          largeThreshold: 500,
        },
        {
          name: '20日均量(亿)',
          type: 'line',
          data: ma20Data,
          showSymbol: false,
          lineStyle: { color: c.warning, width: 2, type: 'dashed' },
          itemStyle: { color: c.warning },
        },
        {
          name: indexLabel,
          type: 'line',
          yAxisIndex: 1,
          data: indexValues,
          showSymbol: false,
          connectNulls: true,
          lineStyle: { color: c.accent, width: 2 },
          itemStyle: { color: c.accent },
        },
      ],
    }
  }

  return {
    animation: !isLarge,
    tooltip: { trigger: 'axis', axisPointer: { type: 'cross' } },
    axisPointer: { link: [{ xAxisIndex: 'all' }] },
    legend: {
      data: ['两市成交额(亿)', '20日均量(亿)', indexLabel, '上涨家数占比(%)', '5日均宽度(%)'],
      textStyle: { color: c.muted },
      top: 0,
    },
    grid: [
      { left: 62, right: 64, top: 36, height: '53%' },
      { left: 62, right: 64, top: '69%', height: '18%' },
    ],
    dataZoom: [
      { type: 'inside', xAxisIndex: [0, 1], start: 0, end: 100 },
      { type: 'slider', xAxisIndex: [0, 1], height: 18, bottom: 6 },
    ],
    xAxis: [
      {
        type: 'category',
        gridIndex: 0,
        data: dates,
        axisLabel: { show: false },
        axisTick: { show: false },
        axisLine: { lineStyle: { color: c.border } },
      },
      {
        type: 'category',
        gridIndex: 1,
        data: dates,
        axisLabel: { color: c.muted },
        axisLine: { lineStyle: { color: c.border } },
      },
    ],
    yAxis: [
      {
        type: 'value',
        gridIndex: 0,
        name: '成交额(亿)',
        nameTextStyle: { color: c.muted },
        axisLabel: { color: c.muted },
        splitLine: { lineStyle: { color: c.border } },
      },
      {
        type: 'value',
        gridIndex: 0,
        name: indexLabel,
        scale: true,
        nameTextStyle: { color: c.muted },
        axisLabel: { color: c.muted },
        splitLine: { show: false },
      },
      {
        type: 'value',
        gridIndex: 1,
        name: '上涨占比%',
        min: 0,
        max: 100,
        interval: 50,
        nameTextStyle: { color: c.muted, fontSize: 11 },
        axisLabel: { color: c.muted, formatter: '{value}%' },
        splitLine: { lineStyle: { color: c.border } },
      },
    ],
    series: [
      {
        name: '两市成交额(亿)',
        type: 'bar',
        xAxisIndex: 0,
        yAxisIndex: 0,
        data: amtData,
        barMaxWidth: isLarge ? 6 : 14,
        large: isLarge,
        largeThreshold: 500,
      },
      {
        name: '20日均量(亿)',
        type: 'line',
        xAxisIndex: 0,
        yAxisIndex: 0,
        data: ma20Data,
        showSymbol: false,
        lineStyle: { color: c.warning, width: 2, type: 'dashed' },
        itemStyle: { color: c.warning },
      },
      {
        name: indexLabel,
        type: 'line',
        xAxisIndex: 0,
        yAxisIndex: 1,
        data: indexValues,
        showSymbol: false,
        connectNulls: true,
        lineStyle: { color: c.accent, width: 2 },
        itemStyle: { color: c.accent },
      },
      {
        name: '上涨家数占比(%)',
        type: 'bar',
        xAxisIndex: 1,
        yAxisIndex: 2,
        barMaxWidth: isLarge ? 5 : 10,
        large: isLarge,
        largeThreshold: 500,
        data: upRatioData.map((v) => ({
          value: v,
          itemStyle: {
            color: v == null ? c.muted : v >= 50 ? c.up : c.down,
            opacity: 0.72,
          },
        })),
        markLine: {
          silent: true,
          symbol: 'none',
          label: { color: c.muted, fontSize: 10, position: 'insideEndTop' },
          lineStyle: { type: 'dashed', width: 1, color: c.subtle },
          data: [
            { yAxis: 80, name: '高潮 80%' },
            { yAxis: 50, lineStyle: { opacity: 0.4 } },
            { yAxis: 20, name: '冰点 20%' },
          ],
        },
      },
      {
        name: '5日均宽度(%)',
        type: 'line',
        xAxisIndex: 1,
        yAxisIndex: 2,
        data: upRatioMa5,
        showSymbol: false,
        connectNulls: true,
        lineStyle: { color: c.teal, width: 1.8 },
        itemStyle: { color: c.teal },
      },
    ],
  }
}

/** 副图视角 A：量能 × 融资交易占比（融资发生额 / 两市总成交额 %） */
export function buildMarginRatioOption(series: MarketFlowPoint[], c: ChartColors): EChartsOption {
  const valid = series.filter((p) => p.marginBuyRatioPct != null || p.totalAmount != null)
  const isLarge = valid.length > 500
  const dates = valid.map((p) => p.tradeDate)
  const ratioData = valid.map((p) => p.marginBuyRatioPct)
  const ratioMa10 = rollingAvg(ratioData, 10, 3)
  const amtData = valid.map((p) => toYi(p.totalAmount, 1))

  return {
    animation: !isLarge,
    tooltip: { trigger: 'axis' },
    legend: {
      data: ['融资交易占比(%)', '10日均占比(%)', '两市成交额(亿)'],
      textStyle: { color: c.muted },
      top: 0,
    },
    grid: { left: 58, right: 62, top: 36, bottom: 52 },
    dataZoom: [
      { type: 'inside', start: 0, end: 100 },
      { type: 'slider', height: 18, bottom: 6 },
    ],
    xAxis: {
      type: 'category',
      data: dates,
      axisLabel: { color: c.muted },
      axisLine: { lineStyle: { color: c.border } },
    },
    yAxis: [
      {
        type: 'value',
        name: '融资占比(%)',
        scale: true,
        nameTextStyle: { color: c.muted },
        axisLabel: { color: c.muted, formatter: '{value}%' },
        splitLine: { lineStyle: { color: c.border } },
      },
      {
        type: 'value',
        name: '成交额(亿)',
        nameTextStyle: { color: c.muted },
        axisLabel: { color: c.muted },
        splitLine: { show: false },
      },
    ],
    series: [
      {
        name: '两市成交额(亿)',
        type: 'bar',
        yAxisIndex: 1,
        barMaxWidth: isLarge ? 5 : 12,
        large: isLarge,
        largeThreshold: 500,
        data: amtData,
        itemStyle: { color: c.accentSoft },
      },
      {
        name: '融资交易占比(%)',
        type: 'line',
        data: ratioData,
        showSymbol: false,
        connectNulls: true,
        lineStyle: { color: c.up, width: 1.8 },
        itemStyle: { color: c.up },
        markLine: {
          silent: true,
          symbol: 'none',
          label: { color: c.muted, fontSize: 10, position: 'insideEndTop' },
          lineStyle: { type: 'dashed', width: 1 },
          data: [
            { yAxis: 11, name: '偏热 11%', lineStyle: { color: c.up } },
            { yAxis: 7, name: '降温 7%', lineStyle: { color: c.teal } },
          ],
        },
      },
      {
        name: '10日均占比(%)',
        type: 'line',
        data: ratioMa10,
        showSymbol: false,
        connectNulls: true,
        lineStyle: { color: c.warning, width: 2, type: 'dashed' },
        itemStyle: { color: c.warning },
      },
    ],
  }
}

/** 副图视角 B：量能 × 核心宽基 ETF 汇总每日估算净申赎（识别机构/护盘逆势吸筹或逢高派发背离） */
export function buildBroadEtfDivergenceOption(series: MarketFlowPoint[], c: ChartColors): EChartsOption {
  // 从有宽基 ETF 数据的第一天起切齐展示，避免长历史前半段大面积空白
  const firstIdx = series.findIndex((p) => p.broadEtfNetFlow != null)
  const slice = firstIdx >= 0 ? series.slice(firstIdx) : []
  const isLarge = slice.length > 500
  const dates = slice.map((p) => p.tradeDate)
  const dailyYi = slice.map((p) => toYi(p.broadEtfNetFlow, 2))
  const sum5dYi = rollingSum(dailyYi, 5)
  const amtYi = slice.map((p) => toYi(p.totalAmount, 1))

  return {
    animation: !isLarge,
    tooltip: { trigger: 'axis' },
    legend: {
      data: ['宽基ETF单日净申赎(亿)', '宽基ETF 5日累计(亿)', '两市成交额(亿)'],
      textStyle: { color: c.muted },
      top: 0,
    },
    grid: { left: 60, right: 62, top: 36, bottom: 52 },
    dataZoom: [
      { type: 'inside', start: 0, end: 100 },
      { type: 'slider', height: 18, bottom: 6 },
    ],
    xAxis: {
      type: 'category',
      data: dates,
      axisLabel: { color: c.muted },
      axisLine: { lineStyle: { color: c.border } },
    },
    yAxis: [
      {
        type: 'value',
        name: '净申赎(亿)',
        nameTextStyle: { color: c.muted },
        axisLabel: { color: c.muted },
        splitLine: { lineStyle: { color: c.border } },
      },
      {
        type: 'value',
        name: '成交额(亿)',
        nameTextStyle: { color: c.muted },
        axisLabel: { color: c.muted },
        splitLine: { show: false },
      },
    ],
    series: [
      {
        name: '宽基ETF单日净申赎(亿)',
        type: 'bar',
        barMaxWidth: isLarge ? 6 : 14,
        large: isLarge,
        largeThreshold: 500,
        data: dailyYi.map((v) => ({
          value: v,
          itemStyle: { color: (v ?? 0) >= 0 ? c.up : c.down },
        })),
      },
      {
        name: '宽基ETF 5日累计(亿)',
        type: 'line',
        data: sum5dYi,
        showSymbol: false,
        connectNulls: true,
        lineStyle: { color: c.warning, width: 2 },
        itemStyle: { color: c.warning },
      },
      {
        name: '两市成交额(亿)',
        type: 'line',
        yAxisIndex: 1,
        data: amtYi,
        showSymbol: false,
        connectNulls: true,
        lineStyle: { color: c.accent, width: 1.6, type: 'dashed' },
        itemStyle: { color: c.accent },
      },
    ],
  }
}

/** 副图视角 C：量能 × 大小盘风格比值（沪深300/中证1000）× Top5 热门行业成交集中度 */
export function buildStyleCrowdingOption(series: MarketFlowPoint[], c: ChartColors): EChartsOption {
  const isLarge = series.length > 500
  const dates = series.map((p) => p.tradeDate)
  const styleData = series.map((p) => p.styleRatio)
  const top5Data = series.map((p) => p.top5IndustrySharePct)
  const amtData = series.map((p) => toYi(p.totalAmount, 1))
  const hasTop5 = top5Data.some((v) => v != null)

  return {
    animation: !isLarge,
    tooltip: { trigger: 'axis' },
    legend: {
      data: hasTop5
        ? ['沪深300/中证1000(基期=100)', 'Top5行业成交占比(%)', '两市成交额(亿)']
        : ['沪深300/中证1000(基期=100)', '两市成交额(亿)'],
      textStyle: { color: c.muted },
      top: 0,
    },
    grid: { left: 60, right: 64, top: 36, bottom: 52 },
    dataZoom: [
      { type: 'inside', start: 0, end: 100 },
      { type: 'slider', height: 18, bottom: 6 },
    ],
    xAxis: {
      type: 'category',
      data: dates,
      axisLabel: { color: c.muted },
      axisLine: { lineStyle: { color: c.border } },
    },
    yAxis: [
      {
        type: 'value',
        name: '大小盘比值',
        scale: true,
        nameTextStyle: { color: c.muted },
        axisLabel: { color: c.muted },
        splitLine: { lineStyle: { color: c.border } },
      },
      {
        type: 'value',
        name: hasTop5 ? 'Top5占比(%)' : '成交额(亿)',
        scale: hasTop5,
        nameTextStyle: { color: c.muted },
        axisLabel: { color: c.muted, formatter: hasTop5 ? '{value}%' : '{value}' },
        splitLine: { show: false },
      },
      ...(hasTop5
        ? [
            {
              type: 'value' as const,
              show: false,
            },
          ]
        : []),
    ],
    series: [
      {
        name: '两市成交额(亿)',
        type: 'bar',
        yAxisIndex: hasTop5 ? 2 : 1,
        barMaxWidth: isLarge ? 5 : 12,
        large: isLarge,
        largeThreshold: 500,
        data: amtData,
        itemStyle: { color: c.accentSoft },
      },
      {
        name: '沪深300/中证1000(基期=100)',
        type: 'line',
        yAxisIndex: 0,
        data: styleData,
        showSymbol: false,
        connectNulls: true,
        lineStyle: { color: c.accent, width: 2 },
        itemStyle: { color: c.accent },
        markLine: {
          silent: true,
          symbol: 'none',
          label: { color: c.muted, fontSize: 10, position: 'insideEndTop' },
          lineStyle: { type: 'dashed', width: 1, color: c.subtle },
          data: [{ yAxis: 100, name: '均衡 100（>100大盘强）' }],
        },
      },
      ...(hasTop5
        ? [
            {
              name: 'Top5行业成交占比(%)',
              type: 'line' as const,
              yAxisIndex: 1,
              data: top5Data,
              showSymbol: false,
              connectNulls: true,
              lineStyle: { color: c.warning, width: 2 },
              itemStyle: { color: c.warning },
            },
          ]
        : []),
    ],
  }
}

/** 副图视角 D（保留兼容）：沪深两市成交量（亿手）× 北证50成交额（亿元） */
export function buildVolumeBjOption(series: MarketFlowPoint[], c: ChartColors): EChartsOption {
  const isLarge = series.length > 500
  return {
    animation: !isLarge,
    tooltip: { trigger: 'axis' },
    legend: {
      data: ['两市成交量(亿手)', '北证50成交额(亿)'],
      textStyle: { color: c.muted },
      top: 0,
    },
    grid: { left: 58, right: 58, top: 34, bottom: 50 },
    dataZoom: [
      { type: 'inside', start: 0, end: 100 },
      { type: 'slider', height: 18, bottom: 6 },
    ],
    xAxis: {
      type: 'category',
      data: series.map((p) => p.tradeDate),
      axisLabel: { color: c.muted },
    },
    yAxis: [
      {
        type: 'value',
        name: '亿手',
        nameTextStyle: { color: c.muted },
        axisLabel: { color: c.muted },
        splitLine: { lineStyle: { color: c.border } },
      },
      {
        type: 'value',
        name: '北证50(亿)',
        nameTextStyle: { color: c.muted },
        axisLabel: { color: c.muted },
        splitLine: { show: false },
      },
    ],
    series: [
      {
        name: '两市成交量(亿手)',
        type: 'bar',
        data: series.map((p) => toYi(p.totalVolume, 2)),
        itemStyle: { color: c.teal },
        barMaxWidth: isLarge ? 5 : 12,
        large: isLarge,
        largeThreshold: 500,
      },
      {
        name: '北证50成交额(亿)',
        type: 'line',
        yAxisIndex: 1,
        showSymbol: false,
        connectNulls: true,
        data: series.map((p) => toYi(p.bjAmount, 2)),
        lineStyle: { color: c.warning, width: 2 },
        itemStyle: { color: c.warning },
      },
    ],
  }
}
