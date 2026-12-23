import { useMemo } from 'react'
import type { GlobalBenchmarkCard } from '../api/marketPulse'
import MarketKlineTerminal, { type KlineSidebarItem } from './MarketKlineTerminal'

interface Props {
  open: boolean
  symbol: string | null
  benchmarks: GlobalBenchmarkCard[]
  isAdmin: boolean
  onSelectSymbol: (symbol: string) => void
  onClose: () => void
}

/**
 * 全球与跨市场 12 项风向 K 线看盘弹窗（复用全站统一交易终端 MarketKlineTerminal）。
 */
export default function GlobalBenchmarkKlineModal({
  open,
  symbol,
  benchmarks,
  isAdmin,
  onSelectSymbol,
  onClose,
}: Props) {
  const items = useMemo<KlineSidebarItem[]>(
    () =>
      benchmarks.map(b => ({
        code: b.symbol,
        name: b.name,
        subtitle: `${b.symbol} · ${b.regionTag}`,
        assetType: 'GLOBAL',
        price: b.price,
        pctChange: b.pctChange,
        priceScale: b.symbol === 'fx_susdcnh' ? 4 : 2,
      })),
    [benchmarks],
  )

  return (
    <MarketKlineTerminal
      mode="modal"
      open={open}
      activeCode={symbol}
      items={items}
      sidebarTitle="全球跨市场"
      sidebarPlaceholder="搜索指标 / 代码 / 类别"
      enableRemoteSearch={true}
      showGlobalSync={true}
      isAdmin={isAdmin}
      onSelectCode={code => onSelectSymbol(code)}
      onClose={onClose}
    />
  )
}
