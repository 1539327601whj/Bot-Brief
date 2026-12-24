import { useCallback, useEffect, useMemo, useRef, useState } from 'react'
import { useSearchParams } from 'react-router-dom'
import MarketKlineTerminal, { type KlineSidebarItem } from '../../components/MarketKlineTerminal'
import { useAuth } from '../../context/AuthContext'
import {
  fetchMarketQuotesBoard,
  searchMarketQuotes,
  type MarketQuotesBoardView,
  type QuoteAssetType,
  type QuoteListItem,
  type QuoteSearchHit,
} from '../../api/marketQuotes'
import { fetchPortfolioOverview, type HoldingView } from '../../api/portfolio'
import { formatPrice, formatSignedPct } from '../../utils/globalKlineTransform'
import './MarketQuotesPage.css'

type QuoteTabKey = 'holdings' | 'etfs' | 'indices' | 'stocks' | 'global'
type ViewMode = 'kline' | 'table'
type EtfSortKey = 'mcap' | 'amount' | 'pct'

const ETF_SECTOR_ORDER = [
  '核心宽基',
  '科技与AI',
  '新能源与制造',
  '医药医疗',
  '大消费与农业',
  '周期与基建',
  '金融与红利',
  '海外与商品债',
] as const

function formatCapYi(v: number | null | undefined): string {
  if (v === null || v === undefined || !Number.isFinite(v) || v <= 0) return ''
  return v >= 100 ? `${Math.round(v)}亿` : `${v.toFixed(1)}亿`
}

function formatAmtYi(v: number | null | undefined): string {
  if (v === null || v === undefined || !Number.isFinite(v) || v <= 0) return ''
  return v >= 10 ? `${v.toFixed(1)}亿` : `${v.toFixed(2)}亿`
}

function toSidebarItem(q: QuoteListItem, sortMode: EtfSortKey = 'mcap'): KlineSidebarItem {
  let subtitle = `${q.code} · ${q.groupTag}`
  let tooltip = `${q.name}（${q.code}）· ${q.groupTag}`
  if (q.assetType === 'ETF') {
    const cap = formatCapYi(q.marketCapYi)
    const amt = formatAmtYi(q.amountYi)
    if (sortMode === 'amount' && amt) {
      subtitle = `${q.code} · 额${amt}`
    } else if (cap) {
      subtitle = `${q.code} · ${cap}`
    } else if (amt) {
      subtitle = `${q.code} · 额${amt}`
    }
    tooltip = `${q.name}（${q.code}）· ${q.groupTag} · 市值 ${cap || '--'} · 成交额 ${amt || '--'}`
  }
  return {
    code: q.code,
    name: q.name,
    subtitle,
    tooltip,
    assetType: q.assetType,
    price: q.price,
    pctChange: q.pctChange,
    priceScale: q.priceScale,
  }
}

function holdingToSidebarItem(h: HoldingView): KlineSidebarItem {
  const pnlText =
    h.pnlPct !== null && h.pnlPct !== undefined
      ? `浮盈 ${h.pnlPct > 0 ? '+' : ''}${h.pnlPct.toFixed(1)}%`
      : h.assetGroupLabel
  return {
    code: h.rawCode,
    name: h.name,
    subtitle: `${h.rawCode} · ${pnlText}`,
    assetType: h.assetType === 'ETF' ? 'ETF' : 'STOCK',
    price: h.livePrice,
    pctChange: h.pctChange,
    priceScale: h.assetType === 'ETF' ? 3 : 2,
    costPrice: h.avgCost,
    badge: '持',
  }
}

function assetBadgeLabel(t?: QuoteAssetType): string {
  if (t === 'ETF') return 'ETF'
  if (t === 'STOCK') return '个股'
  if (t === 'INDEX') return '指数'
  if (t === 'GLOBAL') return '全球'
  return '标的'
}

function pctClass(v: number | null | undefined): string {
  if (v === null || v === undefined || !Number.isFinite(v) || v === 0) return ''
  return v > 0 ? 'is-up' : 'is-down'
}

export default function MarketQuotesPage() {
  const { user } = useAuth()
  const isAdmin = user?.role === 'ADMIN'
  const [searchParams, setSearchParams] = useSearchParams()
  const initialCodeParam = searchParams.get('code')?.trim() || ''

  const [board, setBoard] = useState<MarketQuotesBoardView | null>(null)
  const [holdings, setHoldings] = useState<HoldingView[]>([])
  const [loading, setLoading] = useState(true)
  const [refreshing, setRefreshing] = useState(false)
  const [error, setError] = useState('')

  const [activeTab, setActiveTab] = useState<QuoteTabKey>('etfs')
  const [etfSector, setEtfSector] = useState<string>('全部')
  const [etfSort, setEtfSort] = useState<EtfSortKey>('mcap')
  const [viewMode, setViewMode] = useState<ViewMode>('kline')
  const [activeCode, setActiveCode] = useState<string | null>(initialCodeParam || null)
  const [pinnedItems, setPinnedItems] = useState<KlineSidebarItem[]>([])

  // 顶部股票/ETF代码与名称搜索框
  const [lookupInput, setLookupInput] = useState('')
  const [lookupHits, setLookupHits] = useState<QuoteSearchHit[]>([])
  const [lookupOpen, setLookupOpen] = useState(false)
  const [searching, setSearching] = useState(false)
  const initializedRef = useRef(false)

  const loadAll = useCallback(async (isRefresh = false) => {
    if (isRefresh) setRefreshing(true)
    else setLoading(true)
    setError('')
    try {
      const [boardRes, pfRes] = await Promise.allSettled([
        fetchMarketQuotesBoard(),
        fetchPortfolioOverview(),
      ])
      let loadedBoard: MarketQuotesBoardView | null = null
      let loadedHoldings: HoldingView[] = []
      if (boardRes.status === 'fulfilled') {
        loadedBoard = boardRes.value
        setBoard(loadedBoard)
      } else {
        setError(boardRes.reason instanceof Error ? boardRes.reason.message : '加载市场行情失败')
      }
      if (pfRes.status === 'fulfilled' && Array.isArray(pfRes.value?.holdings)) {
        loadedHoldings = pfRes.value.holdings.filter(h => h.shares > 0)
        setHoldings(loadedHoldings)
      }

      if (!initializedRef.current) {
        initializedRef.current = true
        if (initialCodeParam) {
          setActiveCode(initialCodeParam)
        } else if (loadedBoard && loadedBoard.etfs.length > 0) {
          setActiveTab('etfs')
          setActiveCode(loadedBoard.etfs[0].code)
        } else if (loadedHoldings.length > 0) {
          setActiveTab('holdings')
          setActiveCode(loadedHoldings[0].rawCode)
        }
      }
    } finally {
      setLoading(false)
      setRefreshing(false)
    }
  }, [initialCodeParam])

  useEffect(() => {
    void loadAll(false)
  }, [loadAll])

  // 交易日盘中自动每 45 秒静默刷新左侧实时榜单报价（仅页面可见时触发）
  useEffect(() => {
    const timer = window.setInterval(() => {
      if (typeof document !== 'undefined' && document.visibilityState !== 'visible') return
      const now = new Date()
      const bj = new Date(now.getTime() + (now.getTimezoneOffset() + 480) * 60_000)
      const day = bj.getDay()
      if (day === 0 || day === 6) return
      const mins = bj.getHours() * 60 + bj.getMinutes()
      const inSession =
        (mins >= 9 * 60 + 20 && mins <= 11 * 60 + 35) || (mins >= 13 * 60 && mins <= 15 * 60 + 6)
      if (!inSession) return
      void fetchMarketQuotesBoard()
        .then(fresh => setBoard(fresh))
        .catch(() => {})
    }, 45_000)
    return () => window.clearInterval(timer)
  }, [])

  // 顶部搜索联想（支持股票号、ETF 代码、名称与拼音）
  useEffect(() => {
    const q = lookupInput.trim()
    if (!q) {
      setLookupHits([])
      setSearching(false)
      return
    }
    let cancelled = false
    const timer = window.setTimeout(async () => {
      setSearching(true)
      try {
        const list = await searchMarketQuotes(q, 12)
        if (!cancelled) {
          setLookupHits(list)
          setLookupOpen(true)
        }
      } catch {
        if (!cancelled) setLookupHits([])
      } finally {
        if (!cancelled) setSearching(false)
      }
    }, 200)
    return () => {
      cancelled = true
      window.clearTimeout(timer)
    }
  }, [lookupInput])

  const holdingSidebarItems = useMemo<KlineSidebarItem[]>(
    () => holdings.map(holdingToSidebarItem),
    [holdings],
  )
  const etfSectorCounts = useMemo(() => {
    const counts = new Map<string, number>()
    for (const q of board?.etfs ?? []) {
      counts.set(q.groupTag, (counts.get(q.groupTag) ?? 0) + 1)
    }
    const ordered: { key: string; label: string; count: number }[] = [
      { key: '全部', label: '全部行业', count: board?.etfs.length ?? 0 },
    ]
    for (const sec of ETF_SECTOR_ORDER) {
      const c = counts.get(sec) ?? 0
      if (c > 0) ordered.push({ key: sec, label: sec, count: c })
    }
    for (const [sec, c] of counts.entries()) {
      if (!ETF_SECTOR_ORDER.includes(sec as (typeof ETF_SECTOR_ORDER)[number])) {
        ordered.push({ key: sec, label: sec, count: c })
      }
    }
    return ordered
  }, [board?.etfs])

  const filteredSortedEtfs = useMemo<QuoteListItem[]>(() => {
    const raw = board?.etfs ?? []
    const scoped = etfSector === '全部' ? raw : raw.filter(q => q.groupTag === etfSector)
    const copy = [...scoped]
    copy.sort((a, b) => {
      if (etfSort === 'amount') {
        const diff = (b.amountYi ?? -1) - (a.amountYi ?? -1)
        if (diff !== 0) return diff
        return (b.marketCapYi ?? -1) - (a.marketCapYi ?? -1)
      }
      if (etfSort === 'pct') {
        const diff = (b.pctChange ?? -999) - (a.pctChange ?? -999)
        if (diff !== 0) return diff
        return (b.amountYi ?? -1) - (a.amountYi ?? -1)
      }
      const capDiff = (b.marketCapYi ?? -1) - (a.marketCapYi ?? -1)
      if (capDiff !== 0) return capDiff
      return (b.amountYi ?? -1) - (a.amountYi ?? -1)
    })
    return copy
  }, [board?.etfs, etfSector, etfSort])

  const etfSidebarItems = useMemo<KlineSidebarItem[]>(
    () => filteredSortedEtfs.map(q => toSidebarItem(q, etfSort)),
    [filteredSortedEtfs, etfSort],
  )
  const indexSidebarItems = useMemo<KlineSidebarItem[]>(
    () => (board?.indices ?? []).map(q => toSidebarItem(q)),
    [board?.indices],
  )
  const stockSidebarItems = useMemo<KlineSidebarItem[]>(
    () => (board?.stocks ?? []).map(q => toSidebarItem(q)),
    [board?.stocks],
  )
  const globalSidebarItems = useMemo<KlineSidebarItem[]>(
    () => (board?.global ?? []).map(q => toSidebarItem(q)),
    [board?.global],
  )

  const tabBaseItems = useMemo<KlineSidebarItem[]>(() => {
    switch (activeTab) {
      case 'holdings':
        return holdingSidebarItems
      case 'indices':
        return indexSidebarItems
      case 'stocks':
        return stockSidebarItems
      case 'global':
        return globalSidebarItems
      default:
        return etfSidebarItems
    }
  }, [activeTab, holdingSidebarItems, etfSidebarItems, indexSidebarItems, stockSidebarItems, globalSidebarItems])

  // 把用户通过股票号/搜索框查过的标的置顶合并进当前左侧列表，方便来回切换
  const currentSidebarItems = useMemo<KlineSidebarItem[]>(() => {
    if (pinnedItems.length === 0) return tabBaseItems
    const existing = new Set(tabBaseItems.map(i => i.code.toUpperCase()))
    const extra = pinnedItems.filter(p => !existing.has(p.code.toUpperCase()))
    return [...extra, ...tabBaseItems]
  }, [tabBaseItems, pinnedItems])

  const sidebarTitle = useMemo(() => {
    switch (activeTab) {
      case 'holdings':
        return '我的持仓'
      case 'indices':
        return '核心指数'
      case 'stocks':
        return '龙头个股'
      case 'global':
        return '全球跨市场'
      default:
        return etfSector === '全部' ? '全行业旗舰 ETF' : `ETF · ${etfSector}`
    }
  }, [activeTab, etfSector])

  const handleSelectEtfSector = (sector: string) => {
    setEtfSector(sector)
    const raw = board?.etfs ?? []
    const scoped = sector === '全部' ? raw : raw.filter(q => q.groupTag === sector)
    if (scoped.length > 0 && !scoped.some(i => i.code === activeCode)) {
      setActiveCode(scoped[0].code)
    }
  }

  const handleSelectTab = (tab: QuoteTabKey) => {
    setActiveTab(tab)
    const nextList =
      tab === 'holdings'
        ? holdingSidebarItems
        : tab === 'indices'
          ? indexSidebarItems
          : tab === 'stocks'
            ? stockSidebarItems
            : tab === 'global'
              ? globalSidebarItems
              : etfSidebarItems
    if (nextList.length > 0 && !nextList.some(i => i.code === activeCode)) {
      setActiveCode(nextList[0].code)
    }
  }

  const handleSelectCode = useCallback(
    (code: string, extraItem?: KlineSidebarItem) => {
      const normalized = code.trim()
      if (!normalized) return
      setActiveCode(normalized)
      if (extraItem) {
        const existsInBase = tabBaseItems.some(i => i.code.toUpperCase() === normalized.toUpperCase())
        if (!existsInBase) {
          setPinnedItems(prev => {
            const filtered = prev.filter(p => p.code.toUpperCase() !== normalized.toUpperCase())
            return [{ ...extraItem, badge: extraItem.badge || '查' }, ...filtered].slice(0, 12)
          })
        }
      }
      if (searchParams.get('code')) {
        setSearchParams({}, { replace: true })
      }
    },
    [tabBaseItems, searchParams, setSearchParams],
  )

  const handlePickLookup = (hit: QuoteSearchHit) => {
    const item: KlineSidebarItem = {
      code: hit.code,
      name: hit.name,
      subtitle: `${hit.code} · ${hit.tag}`,
      assetType: hit.assetType,
      priceScale: hit.assetType === 'ETF' ? 3 : hit.code === 'fx_susdcnh' ? 4 : 2,
      badge: assetBadgeLabel(hit.assetType),
    }
    setLookupInput('')
    setLookupHits([])
    setLookupOpen(false)
    setViewMode('kline')
    handleSelectCode(hit.code, item)
  }

  const handleLookupSubmit = (e: React.FormEvent) => {
    e.preventDefault()
    if (lookupHits.length > 0) {
      handlePickLookup(lookupHits[0])
      return
    }
    const raw = lookupInput.trim()
    if (!raw) return
    const upper = raw.toUpperCase()
    const isEtf = /^(5|1)\d{5}$/.test(upper)
    const isIndex = /^(SH000|SZ399|BJ899)\d{3}$/.test(upper)
    const assetType: QuoteAssetType = isIndex ? 'INDEX' : isEtf ? 'ETF' : 'STOCK'
    handlePickLookup({
      code: upper,
      name: upper,
      assetType,
      tag: isIndex ? '大盘指数' : isEtf ? '场内ETF' : 'A股个股',
      market: upper.startsWith('6') || upper.startsWith('5') || upper.startsWith('SH') ? 'SH' : 'SZ',
    })
  }

  const tabs: { key: QuoteTabKey; label: string; count: number }[] = [
    ...(holdings.length > 0 ? [{ key: 'holdings' as const, label: '我的持仓', count: holdings.length }] : []),
    { key: 'etfs', label: '全行业 ETF', count: board?.etfs.length ?? 0 },
    { key: 'indices', label: '核心指数', count: indexSidebarItems.length },
    { key: 'stocks', label: '龙头个股', count: stockSidebarItems.length },
    { key: 'global', label: '全球跨市场', count: globalSidebarItems.length },
  ]

  const showMarketCapCol = activeTab === 'etfs' || activeTab === 'stocks'

  const currentBoardRows = useMemo(() => {
    if (activeTab === 'holdings') {
      return holdings.map(h => ({
        code: h.rawCode,
        name: h.name,
        tag: h.assetGroupLabel,
        assetType: (h.assetType === 'ETF' ? 'ETF' : 'STOCK') as QuoteAssetType,
        price: h.livePrice,
        pctChange: h.pctChange,
        marketCapLabel: '--',
        extraLabel: h.pnlPct != null ? `浮盈 ${formatSignedPct(h.pnlPct)}` : '--',
        extraSub: `成本 ${formatPrice(h.avgCost, h.assetType === 'ETF' ? 3 : 2)}`,
        scale: h.assetType === 'ETF' ? 3 : 2,
      }))
    }
    const list =
      activeTab === 'indices'
        ? board?.indices ?? []
        : activeTab === 'stocks'
          ? board?.stocks ?? []
          : activeTab === 'global'
            ? board?.global ?? []
            : filteredSortedEtfs
    return list.map(q => ({
      code: q.code,
      name: q.name,
      tag: q.groupTag,
      assetType: q.assetType,
      price: q.price,
      pctChange: q.pctChange,
      marketCapLabel: formatCapYi(q.marketCapYi) || '--',
      extraLabel: q.amountYi != null ? `${q.amountYi.toFixed(2)}亿` : '--',
      extraSub: q.premiumRatePct != null ? `溢价 ${formatSignedPct(q.premiumRatePct)}` : q.quoteTime || '--',
      scale: q.priceScale,
    }))
  }, [activeTab, board, holdings, filteredSortedEtfs])

  return (
    <div className="mq-page">
      {/* 顶部控制条：多分组切换 + 全局股票号/ETF代码/名称实时查找 + 行情列表/K线看盘切换 */}
      <header className="mq-topbar">
        <div className="mq-tabs" role="tablist" aria-label="行情分类">
          {tabs.map(t => (
            <button
              key={t.key}
              type="button"
              role="tab"
              aria-selected={activeTab === t.key}
              className={`mq-tab-btn ${activeTab === t.key ? 'is-active' : ''}`}
              onClick={() => handleSelectTab(t.key)}
            >
              <span>{t.label}</span>
              <span className="mq-tab-count">{t.count}</span>
            </button>
          ))}
        </div>

        <div className="mq-right-tools">
          <div className="mq-search-wrap">
            <form onSubmit={handleLookupSubmit} className="mq-search-form">
              <input
                type="text"
                value={lookupInput}
                onChange={e => setLookupInput(e.target.value)}
                onFocus={() => {
                  if (lookupHits.length > 0) setLookupOpen(true)
                }}
                onBlur={() => window.setTimeout(() => setLookupOpen(false), 180)}
                placeholder="输入股票号 / ETF代码 / 名称（如 600519、510300、茅台）"
                className="mq-search-input"
                aria-label="通过股票代码或名称查找 K 线"
              />
              <button type="submit" className="mq-search-btn">
                查K线
              </button>
            </form>

            {lookupOpen && (searching || lookupHits.length > 0) && (
              <div className="mq-search-dropdown" role="listbox">
                {searching && lookupHits.length === 0 ? (
                  <div className="mq-search-empty">正在检索全市场股票与 ETF...</div>
                ) : (
                  lookupHits.map(hit => (
                    <button
                      key={`${hit.assetType}-${hit.code}`}
                      type="button"
                      className="mq-search-item"
                      onMouseDown={e => {
                        e.preventDefault()
                        handlePickLookup(hit)
                      }}
                    >
                      <span className="mq-hit-code">{hit.code}</span>
                      <span className="mq-hit-name">{hit.name}</span>
                      <span className="mq-hit-tag">
                        {assetBadgeLabel(hit.assetType)} · {hit.tag}
                      </span>
                    </button>
                  ))
                )}
              </div>
            )}
          </div>

          <div className="mq-view-switch" role="group" aria-label="视图切换">
            <button
              type="button"
              className={`mq-view-btn ${viewMode === 'table' ? 'is-active' : ''}`}
              onClick={() => setViewMode('table')}
            >
              行情列表
            </button>
            <button
              type="button"
              className={`mq-view-btn ${viewMode === 'kline' ? 'is-active' : ''}`}
              onClick={() => setViewMode('kline')}
            >
              K线看盘
            </button>
          </div>

          <button
            type="button"
            className="mq-refresh-btn"
            disabled={refreshing}
            onClick={() => void loadAll(true)}
            title={board?.updatedAt ? `最近刷新：${board.updatedAt}` : '刷新实时报价'}
          >
            {refreshing ? '刷新中...' : '刷新'}
          </button>
        </div>
      </header>

      {activeTab === 'etfs' && board && board.etfs.length > 0 && (
        <div className="mq-etf-filterbar" aria-label="ETF 行业板块筛选与排序">
          <div className="mq-sector-pills" role="group" aria-label="ETF 行业板块">
            {etfSectorCounts.map(sec => (
              <button
                key={sec.key}
                type="button"
                className={`mq-sector-btn ${etfSector === sec.key ? 'is-active' : ''}`}
                onClick={() => handleSelectEtfSector(sec.key)}
              >
                <span>{sec.label}</span>
                <span className="mq-sector-count">{sec.count}</span>
              </button>
            ))}
          </div>

          <div className="mq-sort-group" role="group" aria-label="ETF 排序方式">
            <span className="mq-sort-label">排序</span>
            {(
              [
                { key: 'mcap', label: '按市值' },
                { key: 'amount', label: '按成交额' },
                { key: 'pct', label: '按涨跌' },
              ] as const
            ).map(opt => (
              <button
                key={opt.key}
                type="button"
                className={`mq-sort-btn ${etfSort === opt.key ? 'is-active' : ''}`}
                onClick={() => setEtfSort(opt.key)}
              >
                {opt.label}
              </button>
            ))}
          </div>
        </div>
      )}

      {error && <div className="mq-error-banner">{error}</div>}

      {loading && !board ? (
        <div className="mq-loading-box">正在加载全市场行情列表与实时报价...</div>
      ) : viewMode === 'kline' ? (
        <div className="mq-terminal-host">
          <MarketKlineTerminal
            mode="embedded"
            activeCode={activeCode}
            items={currentSidebarItems}
            sidebarTitle={sidebarTitle}
            sidebarPlaceholder="过滤当前列表或输 6 位股票/ETF代码"
            enableRemoteSearch={true}
            showGlobalSync={activeTab === 'global'}
            isAdmin={isAdmin}
            onSelectCode={handleSelectCode}
          />
        </div>
      ) : (
        <section className="mq-table-card" aria-label="行情列表视图">
          <div className="mq-table-head">
            <strong>{sidebarTitle}</strong>
            <span>共 {currentBoardRows.length} 项 · 点击任意一行直接进入专业 K 线看盘</span>
          </div>
          <div className="mq-table-wrap">
            <table className="mq-table">
              <thead>
                <tr>
                  <th>代码</th>
                  <th>名称</th>
                  <th>分类 / 类型</th>
                  <th className="mq-num">最新价</th>
                  <th className="mq-num">今日涨跌</th>
                  {showMarketCapCol && <th className="mq-num">市值规模</th>}
                  <th className="mq-num">{activeTab === 'holdings' ? '累计浮盈' : '成交额'}</th>
                  <th className="mq-num">{activeTab === 'holdings' ? '成本价' : '溢价 / 时间'}</th>
                  <th className="mq-num">操作</th>
                </tr>
              </thead>
              <tbody>
                {currentBoardRows.map(row => (
                  <tr
                    key={row.code}
                    className={row.code === activeCode ? 'is-selected' : ''}
                    onClick={() => {
                      setActiveCode(row.code)
                      setViewMode('kline')
                    }}
                  >
                    <td className="mq-code">{row.code}</td>
                    <td className="mq-name">{row.name}</td>
                    <td>
                      <span className="mq-tag">{assetBadgeLabel(row.assetType)}</span>
                      <span className="mq-subtag">{row.tag}</span>
                    </td>
                    <td className={`mq-num mq-bold ${pctClass(row.pctChange)}`}>
                      {formatPrice(row.price, row.scale)}
                    </td>
                    <td className={`mq-num mq-bold ${pctClass(row.pctChange)}`}>
                      {formatSignedPct(row.pctChange)}
                    </td>
                    {showMarketCapCol && <td className="mq-num mq-bold">{row.marketCapLabel}</td>}
                    <td className="mq-num">{row.extraLabel}</td>
                    <td className="mq-num mq-muted">{row.extraSub}</td>
                    <td className="mq-num">
                      <button
                        type="button"
                        className="mq-row-btn"
                        onClick={e => {
                          e.stopPropagation()
                          setActiveCode(row.code)
                          setViewMode('kline')
                        }}
                      >
                        看K线
                      </button>
                    </td>
                  </tr>
                ))}
              </tbody>
            </table>
          </div>
        </section>
      )}
    </div>
  )
}
