import type { EChartsOption } from 'echarts'
import type { ChartColors } from '../../components/EChart'
import type { MarketFlowPoint, VolumeQualityDay } from '../../api/marketFlow'

export type OverlayIndexKey = 'sh' | 'hs300' | 'csi1000'
export type BarColorMode = 'index' | 'breadth'
export type SecondaryChartMode = 'leverage' | 'broadEtf' | 'styleCrowding' | 'volumeBj'

/**
 * Canvas 图层分层约定：
 * - STATIC_LAYER_ZLEVEL (0)：网格、坐标轴、全部柱状图与折线（仅在数据变化或缩放时绘制）。
 * - INTERACTIVE_LAYER_ZLEVEL (1)：十字准星 axisPointer、图例与滑块 dataZoom（鼠标移动仅重绘此轻量层）。
 *
 * 严禁对 500~3000 根日线柱图开启 ECharts `large: true`：
 * ECharts BarView 的 LargePath 会将上千根柱子通过 `ctx.rect` 塞入同一条 Canvas Path 再一次 `ctx.fill()`，
 * 在 Chromium Skia 非零环绕光栅化下触发超线性悬崖（1250 根单帧 500ms+），且会强制丢失逐柱红绿涨跌色。
 * 采用普通矩形绘制 + 静/动图层分离 + `silent: true` + `emphasis: { disabled: true }`，
 * 可在 750~4000 日区间保持 2~3ms/帧（底层柱图 0 重绘）并完整保留红涨绿跌着色。
 */
export const STATIC_LAYER_ZLEVEL = 0
export const INTERACTIVE_LAYER_ZLEVEL = 1
export const DENSE_SERIES_THRESHOLD = 260

const INDEX_META: Record<OverlayIndexKey, { label: string }> = {
  sh: { label: '上证指数' },
  hs300: { label: '沪深300' },
  csi1000: { label: '中证1000' },
}

const INTERACTIVE_AXIS_POINTER = {
  zlevel: INTERACTIVE_LAYER_ZLEVEL,
  triggerEmphasis: false,
}

const STATIC_SERIES_PERF = {
  zlevel: STATIC_LAYER_ZLEVEL,
  silent: true,
  emphasis: { disabled: true },
} as const

function toYi(v: number | null | undefined, digits = 2): number | null {
  if (v == null || Number.isNaN(v)) return null
  return Number((v / 1e8).toFixed(digits))
}

function toWanYi(v: number | null | undefined, digits = 4): number | null {
  if (v == null || Number.isNaN(v)) return null
  return Number((v / 1e12).toFixed(digits))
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
 * 通过静/动双层 Canvas 隔离 + 关闭 `large: true` 保证 3 年 / 5 年 / 全部历史丝滑交互且保留红绿柱色。
 */
export function buildPrimaryTurnoverBreadthOption(
  series: MarketFlowPoint[],
  c: ChartColors,
  overlayIndex: OverlayIndexKey,
  colorMode: BarColorMode,
): EChartsOption {
  const dates = series.map((p) => p.tradeDate)
  const isDense = series.length > DENSE_SERIES_THRESHOLD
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
      animation: !isDense,
      tooltip: { trigger: 'axis', transitionDuration: 0 },
      axisPointer: { ...INTERACTIVE_AXIS_POINTER },
      legend: {
        data: ['两市成交额(亿)', '20日均量(亿)', indexLabel],
        textStyle: { color: c.muted },
        top: 0,
        zlevel: INTERACTIVE_LAYER_ZLEVEL,
      },
      grid: { left: 62, right: 64, top: 36, bottom: 56, zlevel: STATIC_LAYER_ZLEVEL },
      dataZoom: [
        { type: 'inside', start: 0, end: 100 },
        { type: 'slider', height: 18, bottom: 8, zlevel: INTERACTIVE_LAYER_ZLEVEL },
      ],
      xAxis: {
        type: 'category',
        data: dates,
        zlevel: STATIC_LAYER_ZLEVEL,
        axisPointer: { ...INTERACTIVE_AXIS_POINTER },
        axisLabel: { color: c.muted },
        axisLine: { lineStyle: { color: c.border } },
      },
      yAxis: [
        {
          type: 'value',
          name: '成交额(亿)',
          zlevel: STATIC_LAYER_ZLEVEL,
          axisPointer: { zlevel: INTERACTIVE_LAYER_ZLEVEL },
          nameTextStyle: { color: c.muted },
          axisLabel: { color: c.muted },
          splitLine: { lineStyle: { color: c.border } },
        },
        {
          type: 'value',
          name: indexLabel,
          scale: true,
          zlevel: STATIC_LAYER_ZLEVEL,
          axisPointer: { zlevel: INTERACTIVE_LAYER_ZLEVEL },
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
          barMaxWidth: isDense ? 6 : 14,
          barCategoryGap: isDense ? '10%' : '20%',
          large: false,
          ...STATIC_SERIES_PERF,
        },
        {
          name: '20日均量(亿)',
          type: 'line',
          data: ma20Data,
          showSymbol: false,
          lineStyle: { color: c.warning, width: 2, type: 'dashed' },
          itemStyle: { color: c.warning },
          ...STATIC_SERIES_PERF,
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
          ...STATIC_SERIES_PERF,
        },
      ],
    }
  }

  return {
    animation: !isDense,
    tooltip: { trigger: 'axis', transitionDuration: 0, axisPointer: { type: 'cross' } },
    axisPointer: { link: [{ xAxisIndex: 'all' }], ...INTERACTIVE_AXIS_POINTER },
    legend: {
      data: ['两市成交额(亿)', '20日均量(亿)', indexLabel, '上涨家数占比(%)', '5日均宽度(%)'],
      textStyle: { color: c.muted },
      top: 0,
      zlevel: INTERACTIVE_LAYER_ZLEVEL,
    },
    grid: [
      { left: 62, right: 64, top: 36, height: '53%', zlevel: STATIC_LAYER_ZLEVEL },
      { left: 62, right: 64, top: '69%', height: '18%', zlevel: STATIC_LAYER_ZLEVEL },
    ],
    dataZoom: [
      { type: 'inside', xAxisIndex: [0, 1], start: 0, end: 100 },
      { type: 'slider', xAxisIndex: [0, 1], height: 18, bottom: 6, zlevel: INTERACTIVE_LAYER_ZLEVEL },
    ],
    xAxis: [
      {
        type: 'category',
        gridIndex: 0,
        data: dates,
        zlevel: STATIC_LAYER_ZLEVEL,
        axisPointer: { ...INTERACTIVE_AXIS_POINTER },
        axisLabel: { show: false },
        axisTick: { show: false },
        axisLine: { lineStyle: { color: c.border } },
      },
      {
        type: 'category',
        gridIndex: 1,
        data: dates,
        zlevel: STATIC_LAYER_ZLEVEL,
        axisPointer: { ...INTERACTIVE_AXIS_POINTER },
        axisLabel: { color: c.muted },
        axisLine: { lineStyle: { color: c.border } },
      },
    ],
    yAxis: [
      {
        type: 'value',
        gridIndex: 0,
        name: '成交额(亿)',
        zlevel: STATIC_LAYER_ZLEVEL,
        axisPointer: { zlevel: INTERACTIVE_LAYER_ZLEVEL },
        nameTextStyle: { color: c.muted },
        axisLabel: { color: c.muted },
        splitLine: { lineStyle: { color: c.border } },
      },
      {
        type: 'value',
        gridIndex: 0,
        name: indexLabel,
        scale: true,
        zlevel: STATIC_LAYER_ZLEVEL,
        axisPointer: { zlevel: INTERACTIVE_LAYER_ZLEVEL },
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
        zlevel: STATIC_LAYER_ZLEVEL,
        axisPointer: { zlevel: INTERACTIVE_LAYER_ZLEVEL },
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
        barMaxWidth: isDense ? 6 : 14,
        barCategoryGap: isDense ? '10%' : '20%',
        large: false,
        ...STATIC_SERIES_PERF,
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
        ...STATIC_SERIES_PERF,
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
        ...STATIC_SERIES_PERF,
      },
      {
        name: '上涨家数占比(%)',
        type: 'bar',
        xAxisIndex: 1,
        yAxisIndex: 2,
        barMaxWidth: isDense ? 5 : 10,
        barCategoryGap: isDense ? '10%' : '20%',
        large: false,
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
          animation: false,
          label: { color: c.muted, fontSize: 10, position: 'insideEndTop' },
          lineStyle: { type: 'dashed', width: 1, color: c.subtle },
          data: [
            { yAxis: 80, name: '高潮 80%' },
            { yAxis: 50, lineStyle: { opacity: 0.4 } },
            { yAxis: 20, name: '冰点 20%' },
          ],
        },
        ...STATIC_SERIES_PERF,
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
        ...STATIC_SERIES_PERF,
      },
    ],
  }
}

/** 副图视角 A：量能 × 融资交易占比（融资发生额 / 两市总成交额 %） */
export function buildMarginRatioOption(series: MarketFlowPoint[], c: ChartColors): EChartsOption {
  const valid = series.filter((p) => p.marginBuyRatioPct != null || p.totalAmount != null)
  const isDense = valid.length > DENSE_SERIES_THRESHOLD
  const dates = valid.map((p) => p.tradeDate)
  const ratioData = valid.map((p) => p.marginBuyRatioPct)
  const ratioMa10 = rollingAvg(ratioData, 10, 3)
  const amtData = valid.map((p) => toYi(p.totalAmount, 1))

  return {
    animation: !isDense,
    tooltip: { trigger: 'axis', transitionDuration: 0 },
    axisPointer: { ...INTERACTIVE_AXIS_POINTER },
    legend: {
      data: ['融资交易占比(%)', '10日均占比(%)', '两市成交额(亿)'],
      textStyle: { color: c.muted },
      top: 0,
      zlevel: INTERACTIVE_LAYER_ZLEVEL,
    },
    grid: { left: 58, right: 62, top: 36, bottom: 52, zlevel: STATIC_LAYER_ZLEVEL },
    dataZoom: [
      { type: 'inside', start: 0, end: 100 },
      { type: 'slider', height: 18, bottom: 6, zlevel: INTERACTIVE_LAYER_ZLEVEL },
    ],
    xAxis: {
      type: 'category',
      data: dates,
      zlevel: STATIC_LAYER_ZLEVEL,
      axisPointer: { ...INTERACTIVE_AXIS_POINTER },
      axisLabel: { color: c.muted },
      axisLine: { lineStyle: { color: c.border } },
    },
    yAxis: [
      {
        type: 'value',
        name: '融资占比(%)',
        scale: true,
        zlevel: STATIC_LAYER_ZLEVEL,
        axisPointer: { zlevel: INTERACTIVE_LAYER_ZLEVEL },
        nameTextStyle: { color: c.muted },
        axisLabel: { color: c.muted, formatter: '{value}%' },
        splitLine: { lineStyle: { color: c.border } },
      },
      {
        type: 'value',
        name: '成交额(亿)',
        zlevel: STATIC_LAYER_ZLEVEL,
        axisPointer: { zlevel: INTERACTIVE_LAYER_ZLEVEL },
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
        barMaxWidth: isDense ? 5 : 12,
        barCategoryGap: isDense ? '10%' : '20%',
        large: false,
        data: amtData,
        itemStyle: { color: c.accentSoft },
        ...STATIC_SERIES_PERF,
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
          animation: false,
          label: { color: c.muted, fontSize: 10, position: 'insideEndTop' },
          lineStyle: { type: 'dashed', width: 1 },
          data: [
            { yAxis: 11, name: '偏热 11%', lineStyle: { color: c.up } },
            { yAxis: 7, name: '降温 7%', lineStyle: { color: c.teal } },
          ],
        },
        ...STATIC_SERIES_PERF,
      },
      {
        name: '10日均占比(%)',
        type: 'line',
        data: ratioMa10,
        showSymbol: false,
        connectNulls: true,
        lineStyle: { color: c.warning, width: 2, type: 'dashed' },
        itemStyle: { color: c.warning },
        ...STATIC_SERIES_PERF,
      },
    ],
  }
}

/** 副图视角 B：量能 × 核心宽基 ETF 汇总每日估算净申赎（识别机构/护盘逆势吸筹或逢高派发背离） */
export function buildBroadEtfDivergenceOption(series: MarketFlowPoint[], c: ChartColors): EChartsOption {
  // 从有宽基 ETF 数据的第一天起切齐展示，避免长历史前半段大面积空白
  const firstIdx = series.findIndex((p) => p.broadEtfNetFlow != null)
  const slice = firstIdx >= 0 ? series.slice(firstIdx) : []
  const isDense = slice.length > DENSE_SERIES_THRESHOLD
  const dates = slice.map((p) => p.tradeDate)
  const dailyYi = slice.map((p) => toYi(p.broadEtfNetFlow, 2))
  const sum5dYi = rollingSum(dailyYi, 5)
  const amtYi = slice.map((p) => toYi(p.totalAmount, 1))

  return {
    animation: !isDense,
    tooltip: { trigger: 'axis', transitionDuration: 0 },
    axisPointer: { ...INTERACTIVE_AXIS_POINTER },
    legend: {
      data: ['宽基ETF单日净申赎(亿)', '宽基ETF 5日累计(亿)', '两市成交额(亿)'],
      textStyle: { color: c.muted },
      top: 0,
      zlevel: INTERACTIVE_LAYER_ZLEVEL,
    },
    grid: { left: 60, right: 62, top: 36, bottom: 52, zlevel: STATIC_LAYER_ZLEVEL },
    dataZoom: [
      { type: 'inside', start: 0, end: 100 },
      { type: 'slider', height: 18, bottom: 6, zlevel: INTERACTIVE_LAYER_ZLEVEL },
    ],
    xAxis: {
      type: 'category',
      data: dates,
      zlevel: STATIC_LAYER_ZLEVEL,
      axisPointer: { ...INTERACTIVE_AXIS_POINTER },
      axisLabel: { color: c.muted },
      axisLine: { lineStyle: { color: c.border } },
    },
    yAxis: [
      {
        type: 'value',
        name: '净申赎(亿)',
        zlevel: STATIC_LAYER_ZLEVEL,
        axisPointer: { zlevel: INTERACTIVE_LAYER_ZLEVEL },
        nameTextStyle: { color: c.muted },
        axisLabel: { color: c.muted },
        splitLine: { lineStyle: { color: c.border } },
      },
      {
        type: 'value',
        name: '成交额(亿)',
        zlevel: STATIC_LAYER_ZLEVEL,
        axisPointer: { zlevel: INTERACTIVE_LAYER_ZLEVEL },
        nameTextStyle: { color: c.muted },
        axisLabel: { color: c.muted },
        splitLine: { show: false },
      },
    ],
    series: [
      {
        name: '宽基ETF单日净申赎(亿)',
        type: 'bar',
        barMaxWidth: isDense ? 6 : 14,
        barCategoryGap: isDense ? '10%' : '20%',
        large: false,
        data: dailyYi.map((v) => ({
          value: v,
          itemStyle: { color: (v ?? 0) >= 0 ? c.up : c.down },
        })),
        ...STATIC_SERIES_PERF,
      },
      {
        name: '宽基ETF 5日累计(亿)',
        type: 'line',
        data: sum5dYi,
        showSymbol: false,
        connectNulls: true,
        lineStyle: { color: c.warning, width: 2 },
        itemStyle: { color: c.warning },
        ...STATIC_SERIES_PERF,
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
        ...STATIC_SERIES_PERF,
      },
    ],
  }
}

/** 副图视角 C：量能 × 大小盘风格比值（沪深300/中证1000）× Top5 热门行业成交集中度 */
export function buildStyleCrowdingOption(series: MarketFlowPoint[], c: ChartColors): EChartsOption {
  const isDense = series.length > DENSE_SERIES_THRESHOLD
  const dates = series.map((p) => p.tradeDate)
  const styleData = series.map((p) => p.styleRatio)
  const top5Data = series.map((p) => p.top5IndustrySharePct)
  const amtData = series.map((p) => toYi(p.totalAmount, 1))
  const hasTop5 = top5Data.some((v) => v != null)

  return {
    animation: !isDense,
    tooltip: { trigger: 'axis', transitionDuration: 0 },
    axisPointer: { ...INTERACTIVE_AXIS_POINTER },
    legend: {
      data: hasTop5
        ? ['沪深300/中证1000(基期=100)', 'Top5行业成交占比(%)', '两市成交额(亿)']
        : ['沪深300/中证1000(基期=100)', '两市成交额(亿)'],
      textStyle: { color: c.muted },
      top: 0,
      zlevel: INTERACTIVE_LAYER_ZLEVEL,
    },
    grid: { left: 60, right: 64, top: 36, bottom: 52, zlevel: STATIC_LAYER_ZLEVEL },
    dataZoom: [
      { type: 'inside', start: 0, end: 100 },
      { type: 'slider', height: 18, bottom: 6, zlevel: INTERACTIVE_LAYER_ZLEVEL },
    ],
    xAxis: {
      type: 'category',
      data: dates,
      zlevel: STATIC_LAYER_ZLEVEL,
      axisPointer: { ...INTERACTIVE_AXIS_POINTER },
      axisLabel: { color: c.muted },
      axisLine: { lineStyle: { color: c.border } },
    },
    yAxis: [
      {
        type: 'value',
        name: '大小盘比值',
        scale: true,
        zlevel: STATIC_LAYER_ZLEVEL,
        axisPointer: { zlevel: INTERACTIVE_LAYER_ZLEVEL },
        nameTextStyle: { color: c.muted },
        axisLabel: { color: c.muted },
        splitLine: { lineStyle: { color: c.border } },
      },
      {
        type: 'value',
        name: hasTop5 ? 'Top5占比(%)' : '成交额(亿)',
        scale: hasTop5,
        zlevel: STATIC_LAYER_ZLEVEL,
        axisPointer: { zlevel: INTERACTIVE_LAYER_ZLEVEL },
        nameTextStyle: { color: c.muted },
        axisLabel: { color: c.muted, formatter: hasTop5 ? '{value}%' : '{value}' },
        splitLine: { show: false },
      },
      ...(hasTop5
        ? [
            {
              type: 'value' as const,
              show: false,
              zlevel: STATIC_LAYER_ZLEVEL,
            },
          ]
        : []),
    ],
    series: [
      {
        name: '两市成交额(亿)',
        type: 'bar',
        yAxisIndex: hasTop5 ? 2 : 1,
        barMaxWidth: isDense ? 5 : 12,
        barCategoryGap: isDense ? '10%' : '20%',
        large: false,
        data: amtData,
        itemStyle: { color: c.accentSoft },
        ...STATIC_SERIES_PERF,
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
          animation: false,
          label: { color: c.muted, fontSize: 10, position: 'insideEndTop' },
          lineStyle: { type: 'dashed', width: 1, color: c.subtle },
          data: [{ yAxis: 100, name: '均衡 100（>100大盘强）' }],
        },
        ...STATIC_SERIES_PERF,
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
              ...STATIC_SERIES_PERF,
            },
          ]
        : []),
    ],
  }
}

/** 副图视角 D（保留兼容）：沪深两市成交量（亿手）× 北证50成交额（亿元） */
export function buildVolumeBjOption(series: MarketFlowPoint[], c: ChartColors): EChartsOption {
  const isDense = series.length > DENSE_SERIES_THRESHOLD
  return {
    animation: !isDense,
    tooltip: { trigger: 'axis', transitionDuration: 0 },
    axisPointer: { ...INTERACTIVE_AXIS_POINTER },
    legend: {
      data: ['两市成交量(亿手)', '北证50成交额(亿)'],
      textStyle: { color: c.muted },
      top: 0,
      zlevel: INTERACTIVE_LAYER_ZLEVEL,
    },
    grid: { left: 58, right: 58, top: 34, bottom: 50, zlevel: STATIC_LAYER_ZLEVEL },
    dataZoom: [
      { type: 'inside', start: 0, end: 100 },
      { type: 'slider', height: 18, bottom: 6, zlevel: INTERACTIVE_LAYER_ZLEVEL },
    ],
    xAxis: {
      type: 'category',
      data: series.map((p) => p.tradeDate),
      zlevel: STATIC_LAYER_ZLEVEL,
      axisPointer: { ...INTERACTIVE_AXIS_POINTER },
      axisLabel: { color: c.muted },
    },
    yAxis: [
      {
        type: 'value',
        name: '亿手',
        zlevel: STATIC_LAYER_ZLEVEL,
        axisPointer: { zlevel: INTERACTIVE_LAYER_ZLEVEL },
        nameTextStyle: { color: c.muted },
        axisLabel: { color: c.muted },
        splitLine: { lineStyle: { color: c.border } },
      },
      {
        type: 'value',
        name: '北证50(亿)',
        zlevel: STATIC_LAYER_ZLEVEL,
        axisPointer: { zlevel: INTERACTIVE_LAYER_ZLEVEL },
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
        barMaxWidth: isDense ? 5 : 12,
        barCategoryGap: isDense ? '10%' : '20%',
        large: false,
        ...STATIC_SERIES_PERF,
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
        ...STATIC_SERIES_PERF,
      },
    ],
  }
}

/** Tab 4：沪深两融余额（万亿元）与当日融资净流入（亿元） */
export function buildMarginLeverageOption(series: MarketFlowPoint[], c: ChartColors): EChartsOption {
  const valid = series.filter((p) => p.marginBalance != null || p.marginNetBuy != null)
  const isDense = valid.length > DENSE_SERIES_THRESHOLD
  return {
    animation: !isDense,
    tooltip: { trigger: 'axis', transitionDuration: 0 },
    axisPointer: { ...INTERACTIVE_AXIS_POINTER },
    legend: {
      data: ['当日融资净流入(亿)', '两融余额(万亿)'],
      textStyle: { color: c.muted },
      top: 0,
      zlevel: INTERACTIVE_LAYER_ZLEVEL,
    },
    grid: { left: 60, right: 64, top: 36, bottom: 52, zlevel: STATIC_LAYER_ZLEVEL },
    dataZoom: [
      { type: 'inside', start: 0, end: 100 },
      { type: 'slider', height: 18, bottom: 6, zlevel: INTERACTIVE_LAYER_ZLEVEL },
    ],
    xAxis: {
      type: 'category',
      data: valid.map((p) => p.tradeDate),
      zlevel: STATIC_LAYER_ZLEVEL,
      axisPointer: { ...INTERACTIVE_AXIS_POINTER },
      axisLabel: { color: c.muted },
    },
    yAxis: [
      {
        type: 'value',
        name: '净流入(亿)',
        zlevel: STATIC_LAYER_ZLEVEL,
        axisPointer: { zlevel: INTERACTIVE_LAYER_ZLEVEL },
        nameTextStyle: { color: c.muted },
        axisLabel: { color: c.muted },
        splitLine: { lineStyle: { color: c.border } },
      },
      {
        type: 'value',
        name: '余额(万亿)',
        scale: true,
        zlevel: STATIC_LAYER_ZLEVEL,
        axisPointer: { zlevel: INTERACTIVE_LAYER_ZLEVEL },
        nameTextStyle: { color: c.muted },
        axisLabel: { color: c.muted },
        splitLine: { show: false },
      },
    ],
    series: [
      {
        name: '当日融资净流入(亿)',
        type: 'bar',
        barMaxWidth: isDense ? 6 : 14,
        barCategoryGap: isDense ? '10%' : '20%',
        large: false,
        data: valid.map((p) => ({
          value: toYi(p.marginNetBuy, 2),
          itemStyle: { color: (p.marginNetBuy ?? 0) >= 0 ? c.up : c.down },
        })),
        ...STATIC_SERIES_PERF,
      },
      {
        name: '两融余额(万亿)',
        type: 'line',
        yAxisIndex: 1,
        showSymbol: false,
        data: valid.map((p) => toWanYi(p.marginBalance, 4)),
        lineStyle: { color: c.accent, width: 2 },
        itemStyle: { color: c.accent },
        ...STATIC_SERIES_PERF,
      },
    ],
  }
}

/** Tab 4：港股通南向资金每日净流入（亿港元） */
export function buildSouthboundFlowOption(series: MarketFlowPoint[], c: ChartColors): EChartsOption {
  const valid = series.filter((p) => p.southboundNetInflow != null)
  const isDense = valid.length > DENSE_SERIES_THRESHOLD
  return {
    animation: !isDense,
    tooltip: { trigger: 'axis', transitionDuration: 0 },
    axisPointer: { ...INTERACTIVE_AXIS_POINTER },
    legend: {
      data: ['南向合计(亿港元)', '沪市港股通', '深市港股通'],
      textStyle: { color: c.muted },
      top: 0,
      zlevel: INTERACTIVE_LAYER_ZLEVEL,
    },
    grid: { left: 60, right: 32, top: 36, bottom: 52, zlevel: STATIC_LAYER_ZLEVEL },
    dataZoom: [
      { type: 'inside', start: 0, end: 100 },
      { type: 'slider', height: 18, bottom: 6, zlevel: INTERACTIVE_LAYER_ZLEVEL },
    ],
    xAxis: {
      type: 'category',
      data: valid.map((p) => p.tradeDate),
      zlevel: STATIC_LAYER_ZLEVEL,
      axisPointer: { ...INTERACTIVE_AXIS_POINTER },
      axisLabel: { color: c.muted },
    },
    yAxis: {
      type: 'value',
      name: '亿港元',
      zlevel: STATIC_LAYER_ZLEVEL,
      axisPointer: { zlevel: INTERACTIVE_LAYER_ZLEVEL },
      nameTextStyle: { color: c.muted },
      axisLabel: { color: c.muted },
      splitLine: { lineStyle: { color: c.border } },
    },
    series: [
      {
        name: '南向合计(亿港元)',
        type: 'bar',
        barMaxWidth: isDense ? 6 : 14,
        barCategoryGap: isDense ? '10%' : '20%',
        large: false,
        data: valid.map((p) => ({
          value: toYi(p.southboundNetInflow, 2),
          itemStyle: { color: (p.southboundNetInflow ?? 0) >= 0 ? c.up : c.down },
        })),
        ...STATIC_SERIES_PERF,
      },
      {
        name: '沪市港股通',
        type: 'line',
        showSymbol: false,
        data: valid.map((p) => toYi(p.southboundShNet, 2)),
        lineStyle: { color: c.accent, width: 1.5 },
        itemStyle: { color: c.accent },
        ...STATIC_SERIES_PERF,
      },
      {
        name: '深市港股通',
        type: 'line',
        showSymbol: false,
        data: valid.map((p) => toYi(p.southboundSzNet, 2)),
        lineStyle: { color: c.teal, width: 1.5 },
        itemStyle: { color: c.teal },
        ...STATIC_SERIES_PERF,
      },
    ],
  }
}

/**
 * 量能成色双轨演变图：对比「宽基护盘观察池净申赎」与「市场内生资金（行业主题 ETF + 融资净买入）」的逐日与 5 日累计走势，
 * 直观区分“宽基独托”与“市场内生真资金接棒”。严格沿用静/动分层与 large: false 保障长区间 60fps。
 */
export function buildVolumeQualityDualTrackOption(
  series: VolumeQualityDay[],
  c: ChartColors,
): EChartsOption {
  const firstIdx = series.findIndex(
    (d) => d.broadEtfNetFlow != null || d.sectorEtfNetFlow != null || d.marginNetBuy != null,
  )
  const slice = firstIdx >= 0 ? series.slice(firstIdx) : []
  const isDense = slice.length > DENSE_SERIES_THRESHOLD
  const dates = slice.map((d) => d.tradeDate)
  const broadDaily = slice.map((d) => toYi(d.broadEtfNetFlow, 2))
  const organicDaily = slice.map((d) => toYi(d.organicNetFlow, 2))
  const broad5d = rollingSum(broadDaily, 5)
  const organic5d = rollingSum(organicDaily, 5)

  return {
    animation: !isDense,
    tooltip: { trigger: 'axis', transitionDuration: 0 },
    axisPointer: { ...INTERACTIVE_AXIS_POINTER },
    legend: {
      data: ['宽基护盘池单日(亿)', '市场内生·行业+融资单日(亿)', '宽基5日累计(亿)', '内生5日累计(亿)'],
      textStyle: { color: c.muted },
      top: 0,
      zlevel: INTERACTIVE_LAYER_ZLEVEL,
    },
    grid: { left: 60, right: 62, top: 38, bottom: 52, zlevel: STATIC_LAYER_ZLEVEL },
    dataZoom: [
      { type: 'inside', start: Math.max(0, slice.length > 90 ? Math.round(((slice.length - 90) / slice.length) * 100) : 0), end: 100 },
      { type: 'slider', height: 18, bottom: 6, zlevel: INTERACTIVE_LAYER_ZLEVEL },
    ],
    xAxis: {
      type: 'category',
      data: dates,
      zlevel: STATIC_LAYER_ZLEVEL,
      axisPointer: { ...INTERACTIVE_AXIS_POINTER },
      axisLabel: { color: c.muted },
      axisLine: { lineStyle: { color: c.border } },
    },
    yAxis: [
      {
        type: 'value',
        name: '单日(亿)',
        zlevel: STATIC_LAYER_ZLEVEL,
        axisPointer: { zlevel: INTERACTIVE_LAYER_ZLEVEL },
        nameTextStyle: { color: c.muted },
        axisLabel: { color: c.muted },
        splitLine: { lineStyle: { color: c.border } },
      },
      {
        type: 'value',
        name: '5日累计(亿)',
        zlevel: STATIC_LAYER_ZLEVEL,
        axisPointer: { zlevel: INTERACTIVE_LAYER_ZLEVEL },
        nameTextStyle: { color: c.muted },
        axisLabel: { color: c.muted },
        splitLine: { show: false },
      },
    ],
    series: [
      {
        name: '宽基护盘池单日(亿)',
        type: 'bar',
        barMaxWidth: isDense ? 5 : 11,
        barGap: '15%',
        large: false,
        itemStyle: { color: c.warning },
        data: broadDaily.map((v) => ({
          value: v,
          itemStyle: { color: v != null && v >= 0 ? c.warning : c.subtle, opacity: 0.85 },
        })),
        ...STATIC_SERIES_PERF,
      },
      {
        name: '市场内生·行业+融资单日(亿)',
        type: 'bar',
        barMaxWidth: isDense ? 5 : 11,
        large: false,
        itemStyle: { color: c.up },
        data: organicDaily.map((v) => ({
          value: v,
          itemStyle: { color: v != null && v >= 0 ? c.up : c.down, opacity: 0.88 },
        })),
        ...STATIC_SERIES_PERF,
      },
      {
        name: '宽基5日累计(亿)',
        type: 'line',
        yAxisIndex: 1,
        showSymbol: false,
        connectNulls: true,
        data: broad5d,
        lineStyle: { color: c.warning, width: 2, type: 'dashed' },
        itemStyle: { color: c.warning },
        ...STATIC_SERIES_PERF,
      },
      {
        name: '内生5日累计(亿)',
        type: 'line',
        yAxisIndex: 1,
        showSymbol: false,
        connectNulls: true,
        data: organic5d,
        lineStyle: { color: c.accent, width: 2.2 },
        itemStyle: { color: c.accent },
        ...STATIC_SERIES_PERF,
      },
    ],
  }
}
