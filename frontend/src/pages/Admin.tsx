import { useEffect, useState } from 'react'
import api from '../utils/api'
import dayjs from '../utils/dayjs'
import { useAuth } from '../context/AuthContext'
import DemoNotice from '../components/DemoNotice'
import { demoInviteCodes } from '../demo/fixtures'
import './Admin.css'

interface InviteCode {
  id: number
  code: string
  createdBy?: number
  usedBy: number | null
  usedAt: string | null
  expiresAt: string | null
  createdAt: string
}

interface SourceCooldownItem {
  provider: string
  cooling: boolean
  remainingSeconds: number
  lastError: string | null
}

interface WarehouseHealth {
  checkedAt: string
  warehouseReady: boolean
  poolTotal: number
  poolEtfFiveYearReady: number
  domesticIndexTotal: number
  domesticIndexWithConstituents: number
  domesticIndexEarningsReady: number
  catalogStockCount: number
  catalogEtfCount: number
  stocksWithLongPrices: number
  stocksWithPeHistory: number
  stocksWithFinancials: number
  latestSnapshotTradeDate: string | null
  latestEtfPriceDate: string | null
  syncJobsByStatus: Record<string, number>
  sourceCooldowns: SourceCooldownItem[]
  newsStoredCount?: number
  newsLastCrawledAt?: string | null
  aiRefineUsedToday?: number
  aiRefineDailyLimit?: number
  paperStrategiesEnabled?: number
  paperLastSignalDate?: string | null
}

export default function Admin() {
  const { user } = useAuth()
  const isDemo = user?.accountType === 'DEMO'
  const [codes, setCodes] = useState<InviteCode[]>([])
  const [loading, setLoading] = useState(true)
  const [count, setCount] = useState(3)
  const [generating, setGenerating] = useState(false)
  const [msg, setMsg] = useState('')
  const [whHealth, setWhHealth] = useState<WarehouseHealth | null>(null)
  const [whLoading, setWhLoading] = useState(false)
  const [whError, setWhError] = useState('')

  const loadWarehouseHealth = () => {
    if (isDemo) {
      setWhHealth(null)
      return
    }
    setWhLoading(true)
    setWhError('')
    api.get('/admin/warehouse-health')
      .then(res => {
        if (res.data?.code === 200) {
          setWhHealth(res.data.data || null)
        } else {
          setWhError(res.data?.message || '读取数据仓状态失败')
        }
      })
      .catch(err => {
        if (err?.response?.status !== 401) {
          setWhError(err?.response?.data?.message || '读取数据仓状态失败')
        }
      })
      .finally(() => setWhLoading(false))
  }

  const load = () => {
    if (isDemo) {
      setCodes(demoInviteCodes)
      setLoading(false)
      return
    }
    setLoading(true)
    api.get('/admin/invite-codes')
      .then(res => {
        if (res.data?.code === 200) {
          setCodes(res.data?.data || [])
        } else {
          setMsg('❌ 加载失败：' + (res.data?.message || ''))
        }
      })
      .catch(err => {
        if (err?.response?.status !== 401) setMsg('❌ 加载失败：' + (err?.response?.data?.message || ''))
      })
      .finally(() => setLoading(false))
  }

  useEffect(() => {
    load()
    loadWarehouseHealth()
  }, [isDemo])

  const generate = async () => {
    if (isDemo) return
    setGenerating(true)
    setMsg('')
    try {
      const res = await api.post(`/admin/invite-codes?count=${count}`)
      if (res.data?.code !== 200) {
        setMsg('❌ 生成失败：' + (res.data?.message || '请稍后重试'))
        return
      }
      const newCodes: InviteCode[] = res.data?.data || []
      setMsg(`✅ 已生成 ${newCodes.length} 个邀请码：${newCodes.map(c => c.code).join(' / ')}`)
      load()
    } catch (e: any) {
      setMsg('❌ 生成失败：' + (e?.response?.data?.message || e?.message || ''))
    } finally {
      setGenerating(false)
    }
  }

  const copy = async (code: string) => {
    if (isDemo) return
    try {
      if (navigator.clipboard && window.isSecureContext) {
        await navigator.clipboard.writeText(code)
      } else {
        const textarea = document.createElement('textarea')
        textarea.value = code
        textarea.style.position = 'fixed'
        textarea.style.left = '-9999px'
        document.body.appendChild(textarea)
        textarea.focus()
        textarea.select()
        document.execCommand('copy')
        document.body.removeChild(textarea)
      }
      setMsg(`📋 已复制邀请码 ${code}`)
    } catch {
      setMsg(`❌ 自动复制失败，请手动复制：${code}`)
    }
  }

  return (
    <div className="admin-page">
      {isDemo && <DemoNotice />}
      <div className="page-header">
        <h2>🛠 管理员面板 · 数据仓与邀请码</h2>
        <p className="page-desc">{isDemo ? '以下为脱敏假邀请码，仅展示管理员界面；公开 Demo 不可注册或查看真实数据仓指标。' : '查看本地行情数据仓覆盖率与限流冷却状态（零外呼纯读库），并管理注册邀请码。'}</p>
      </div>

      {!isDemo && (
        <section className="admin-wh-card">
          <div className="admin-wh-head">
            <div>
              <h3>数据仓健康度与限流状态</h3>
              <span className="admin-wh-sub">
                {whHealth ? `统计于 ${whHealth.checkedAt} · 全市场快照 ${whHealth.latestSnapshotTradeDate || '暂无'} · ETF 日线 ${whHealth.latestEtfPriceDate || '暂无'}` : '100% 零外呼直读 MySQL 覆盖率与冷却表'}
              </span>
            </div>
            <button className="btn-ghost" onClick={loadWarehouseHealth} disabled={whLoading}>
              {whLoading ? '刷新中...' : '刷新状态'}
            </button>
          </div>
          {whError && <p className="admin-wh-err">{whError}</p>}
          {whHealth && (
            <>
              <div className="admin-wh-grid">
                <div className="admin-wh-metric">
                  <span>指数池 5 年长日线</span>
                  <strong>{whHealth.poolEtfFiveYearReady} / {whHealth.poolTotal}</strong>
                </div>
                <div className="admin-wh-metric">
                  <span>国内指数成分权重</span>
                  <strong>{whHealth.domesticIndexWithConstituents} / {whHealth.domesticIndexTotal}</strong>
                </div>
                <div className="admin-wh-metric">
                  <span>成分股财报达标指数</span>
                  <strong>{whHealth.domesticIndexEarningsReady} / {whHealth.domesticIndexTotal}</strong>
                </div>
                <div className="admin-wh-metric">
                  <span>入仓个股（长日线 / PE / 财报）</span>
                  <strong>{whHealth.stocksWithLongPrices} / {whHealth.stocksWithPeHistory} / {whHealth.stocksWithFinancials}</strong>
                </div>
                <div className="admin-wh-metric">
                  <span>标的目录（A 股 / ETF）</span>
                  <strong>{whHealth.catalogStockCount} / {whHealth.catalogEtfCount}</strong>
                </div>
                <div className="admin-wh-metric">
                  <span>同步队列（待跑 / 失败 / 已完）</span>
                  <strong>{whHealth.syncJobsByStatus?.PENDING ?? 0} / {whHealth.syncJobsByStatus?.FAILED ?? 0} / {whHealth.syncJobsByStatus?.DONE ?? 0}</strong>
                </div>
                <div className="admin-wh-metric">
                  <span>实时资讯库 / 最近抓取</span>
                  <strong>{whHealth.newsStoredCount ?? 0} 条 · {whHealth.newsLastCrawledAt ? whHealth.newsLastCrawledAt.slice(11, 16) : '待抓取'}</strong>
                </div>
                <div className="admin-wh-metric">
                  <span>DeepSeek 今日 L1 精标配额</span>
                  <strong>{whHealth.aiRefineUsedToday ?? 0} / {whHealth.aiRefineDailyLimit ?? 40}</strong>
                </div>
                <div className="admin-wh-metric">
                  <span>模拟盘开启策略 / 最近信号日</span>
                  <strong>{whHealth.paperStrategiesEnabled ?? 0} 个 · {whHealth.paperLastSignalDate || '尚未核算'}</strong>
                </div>
              </div>
              {whHealth.sourceCooldowns.length > 0 && (
                <div className="admin-wh-sources">
                  {whHealth.sourceCooldowns.map(s => (
                    <span
                      key={s.provider}
                      className={`admin-wh-pill ${s.cooling ? 'cooling' : 'ok'}`}
                      title={s.lastError || ''}
                    >
                      {s.provider}：{s.cooling ? `冷却剩 ${Math.ceil(s.remainingSeconds / 60)} 分钟` : '正常'}
                    </span>
                  ))}
                </div>
              )}
            </>
          )}
        </section>
      )}

      <div className="admin-toolbar">
        <label>
          <span>生成数量</span>
          <input
            type="number"
            min={1}
            max={100}
            value={count}
            disabled={isDemo}
            onChange={e => setCount(Math.max(1, Math.min(100, Number(e.target.value) || 1)))}
          />
        </label>
        <button className="btn-primary" onClick={generate} disabled={isDemo || generating}>
          {generating ? '生成中...' : '+ 生成邀请码'}
        </button>
        {msg && <span className="admin-msg">{msg}</span>}
      </div>

      {loading ? (
        <div className="loading">加载中...</div>
      ) : codes.length === 0 ? (
        <div className="empty-state">
          <div className="empty-icon">🎟️</div>
          <p>还没有生成过邀请码</p>
        </div>
      ) : (
        <div className="code-list">
          <div className="code-head">
            <div>邀请码</div>
            <div>状态</div>
            <div>创建时间</div>
            <div>使用时间</div>
            <div></div>
          </div>
          {codes.map(c => (
            <div key={c.id} className={`code-row ${c.usedAt ? 'used' : ''}`}>
              <div className="code-value">{c.code}</div>
              <div>
                {c.usedAt
                  ? <span className="badge used">{isDemo ? '已使用' : `已使用（user #${c.usedBy}）`}</span>
                  : <span className="badge unused">未使用</span>}
              </div>
              <div className="mono">{dayjs(c.createdAt).format('YYYY-MM-DD HH:mm')}</div>
              <div className="mono">{c.usedAt ? dayjs(c.usedAt).format('YYYY-MM-DD HH:mm') : '—'}</div>
              <div>
                {!c.usedAt && (
                  <button className="btn-ghost" disabled={isDemo} onClick={() => copy(c.code)}>复制</button>
                )}
              </div>
            </div>
          ))}
        </div>
      )}
    </div>
  )
}
