import { cloneElement, isValidElement, useCallback, useState, useEffect, useMemo } from 'react'
import { Link, useNavigate, useSearchParams } from 'react-router-dom'
import { DatePicker, Input, ConfigProvider, Pagination } from 'antd'
import type { PaginationProps } from 'antd'
import type { Dayjs } from 'dayjs'
import zhCN from 'antd/locale/zh_CN'
import dayjs from '../utils/dayjs'
import api from '../utils/api'
import { getReportEditionInfo, reportSlotStamp } from '../utils/reportEdition'
import { useAuth } from '../context/AuthContext'
import { useTheme } from '../context/ThemeContext'
import { getAntdTheme } from '../theme/antdTheme'
import {
  EditionSvgIcon,
  IconAlertTriangle,
  IconArrowRight,
  IconBarChart,
  IconCalendar,
  IconChannels,
  IconClock,
  IconClose,
  IconContentGrowth,
  IconEveningMoon,
  IconReports,
  IconSparkles,
  IconSunrise,
} from '../components/Icons'
import './History.css'

const { RangePicker } = DatePicker
const PAGE_SIZE = 10

interface Report {
  id: number
  edition: string
  title: string
  summary: string
  createdAt: string
  displayTime?: string
  reportDate?: string
}

interface PageData {
  records: Report[]
  total: number
  pages: number
  current: number
  size: number
}

function editionToneClass(edition: string) {
  if (edition === 'morning') return 'tone-amber'
  if (edition === 'evening') return 'tone-violet'
  if (edition === 'personal') return 'tone-indigo'
  if (edition.startsWith('market_watch') || edition.startsWith('etf_')) return 'tone-teal'
  return 'tone-neutral'
}

function HistoryListSkeleton() {
  return (
    <div className="reports-list" role="status" aria-label="正在加载简报列表">
      {[0, 1, 2, 3].map(idx => (
        <div key={idx} className="history-skeleton-card">
          <div className="ui-skeleton" style={{ width: 46, height: 46, borderRadius: 13, flexShrink: 0 }} />
          <div className="history-skeleton-body">
            <div className="ui-skeleton" style={{ width: 140, height: 14 }} />
            <div className="ui-skeleton" style={{ width: '62%', height: 20 }} />
            <div className="ui-skeleton" style={{ width: '90%', height: 14 }} />
          </div>
        </div>
      ))}
    </div>
  )
}

export default function History() {
  const { user } = useAuth()
  const { theme } = useTheme()
  const isDemo = user?.accountType === 'DEMO'
  const isAdmin = user?.role === 'ADMIN'
  const canSeePublicDigest = isDemo || isAdmin
  const navigate = useNavigate()
  const [pageData, setPageData] = useState<PageData | null>(null)
  const [loading, setLoading] = useState(true)
  const [error, setError] = useState('')
  const [retryKey, setRetryKey] = useState(0)

  // 页码与筛选条件写进 URL：从简报详情返回时浏览器会带回原来的列表状态，
  // 不会总是回到第一页。
  const [searchParams, setSearchParams] = useSearchParams()
  const page = useMemo(() => {
    const parsed = Number.parseInt(searchParams.get('page') || '1', 10)
    return Number.isFinite(parsed) && parsed > 0 ? parsed : 1
  }, [searchParams])
  const edition = searchParams.get('edition') || ''
  const rangeStart = searchParams.get('startDate') || ''
  const rangeEnd = searchParams.get('endDate') || ''
  const debouncedKeyword = searchParams.get('keyword') || ''
  const range = useMemo<[Dayjs | null, Dayjs | null] | null>(() => {
    if (!rangeStart && !rangeEnd) return null
    return [rangeStart ? dayjs(rangeStart) : null, rangeEnd ? dayjs(rangeEnd) : null]
  }, [rangeStart, rangeEnd])
  const [keyword, setKeyword] = useState(debouncedKeyword)

  useEffect(() => {
    setKeyword(debouncedKeyword)
  }, [debouncedKeyword])

  const updateParams = useCallback((patch: Record<string, string | null>) => {
    const next = new URLSearchParams(searchParams)
    Object.entries(patch).forEach(([key, value]) => {
      if (value == null || value === '') next.delete(key)
      else next.set(key, value)
    })
    setSearchParams(next, { replace: true })
  }, [searchParams, setSearchParams])

  const setPage = (nextPage: number) => {
    updateParams({ page: nextPage > 1 ? String(nextPage) : null })
  }

  useEffect(() => {
    const t = setTimeout(() => {
      const next = keyword.trim()
      if (next !== debouncedKeyword) {
        updateParams({ keyword: next || null, page: null })
      }
    }, 300)
    return () => clearTimeout(t)
  }, [keyword, debouncedKeyword, updateParams])

  useEffect(() => {
    if (user && !canSeePublicDigest && edition.startsWith('market_watch')) {
      updateParams({ edition: null, page: null })
    }
  }, [user, canSeePublicDigest, edition, updateParams])

  const queryString = useMemo(() => {
    const p = new URLSearchParams({ page: String(page), size: String(PAGE_SIZE) })
    if (edition) p.set('edition', edition)
    if (range?.[0]) p.set('startDate', range[0].format('YYYY-MM-DD'))
    if (range?.[1]) p.set('endDate', range[1].format('YYYY-MM-DD'))
    if (debouncedKeyword) p.set('keyword', debouncedKeyword)
    return p.toString()
  }, [page, edition, range, debouncedKeyword])

  useEffect(() => {
    const controller = new AbortController()

    setLoading(true)
    setError('')
    api.get(`/reports?${queryString}`, { signal: controller.signal })
      .then(res => {
        if (controller.signal.aborted) return

        if (res.data?.code !== 200 || !res.data.data) {
          setPageData(null)
          setError(res.data?.message || '历史简报加载失败，请稍后重试')
          return
        }

        const data = res.data.data
        const nextPageData: PageData = {
          records: data.records ?? [],
          total: data.total ?? 0,
          pages: data.pages ?? 0,
          current: data.current ?? page,
          size: data.size ?? PAGE_SIZE,
        }

        if (nextPageData.total > 0 && nextPageData.records.length === 0 && page > nextPageData.pages) {
          setPage(Math.max(nextPageData.pages, 1))
          return
        }

        setPageData(nextPageData)
      })
      .catch(err => {
        if (controller.signal.aborted) return
        setPageData(null)
        setError(err?.response?.data?.message || '历史简报加载失败，请稍后重试')
      })
      .finally(() => {
        if (!controller.signal.aborted) setLoading(false)
      })

    return () => controller.abort()
  }, [queryString, retryKey])

  const reports = pageData?.records ?? []
  const total = pageData?.total ?? 0

  const hasFilter = edition !== '' || !!range?.[0] || !!range?.[1] || !!debouncedKeyword

  const changeEdition = (nextEdition: string) => {
    updateParams({ edition: nextEdition || null, page: null })
  }

  const changeRange = (nextRange: [Dayjs | null, Dayjs | null] | null) => {
    updateParams({
      startDate: nextRange?.[0]?.format('YYYY-MM-DD') ?? null,
      endDate: nextRange?.[1]?.format('YYYY-MM-DD') ?? null,
      page: null,
    })
  }

  const changeKeyword = (nextKeyword: string) => {
    setKeyword(nextKeyword)
  }

  const resetFilters = () => {
    setKeyword('')
    updateParams({ edition: null, startDate: null, endDate: null, keyword: null, page: null })
  }

  const renderReportCard = (report: Report) => {
    const editionInfo = getReportEditionInfo(report.edition, report.displayTime, report.title)
    const toneCls = editionToneClass(report.edition)
    return (
      <div
        key={report.id}
        className="report-card"
        onClick={() => navigate(`/report/${report.id}`)}
        role="link"
        tabIndex={0}
        onKeyDown={e => {
          if (e.key === 'Enter' || e.key === ' ') {
            e.preventDefault()
            navigate(`/report/${report.id}`)
          }
        }}
      >
        <div className={`report-icon ${toneCls}`}>
          <EditionSvgIcon edition={report.edition} size={21} />
        </div>
        <div className="report-content">
          <div className="report-meta">
            <span className={`report-category ${toneCls}`}>{editionInfo.label}</span>
            <span className="report-version">{editionInfo.version}</span>
          </div>
          <h3 className="report-title">{report.title}</h3>
          <p className="report-summary">{report.summary}</p>
          <div className="report-footer">
            <span className="report-date tabular-nums">
              <IconCalendar size={12} />
              <span>{reportSlotStamp(report, 'YYYY-MM-DD')}</span>
            </span>
            <span className="report-time tabular-nums">
              <IconClock size={12} />
              <span>{reportSlotStamp(report, 'HH:mm')}</span>
            </span>
          </div>
        </div>
        <div className="report-arrow" aria-hidden="true">
          <IconArrowRight size={17} />
        </div>
      </div>
    )
  }

  const renderPaginationItem: PaginationProps['itemRender'] = (_, type, originalElement) => {
    if ((type === 'prev' || type === 'next') && isValidElement(originalElement)) {
      return cloneElement(originalElement, {}, type === 'prev' ? '上一页' : '下一页')
    }
    return originalElement
  }

  return (
    <ConfigProvider
      locale={zhCN}
      theme={getAntdTheme(theme)}
    >
      <div className="history-page">
        <div className="history-header">
          <div className="header-info">
            <span className="history-kicker">ARCHIVE · 简报归档检索库</span>
            <h2>历史简报</h2>
            <p className="header-desc">
              {isDemo
                ? '浏览与筛选已生成的 AI 科技简报、大盘消息面与 ETF 行情归档'
                : isAdmin
                ? '未按版次筛选时上方展示全站公共日报，下方独立展示你的个人定制简报；支持日期区间与全文检索。'
                : '按版次、日期与关键词检索为你生成的历史关注简报'}
            </p>
          </div>
          <div className="header-stats">
            <div className="stat-badge">
              <span className="stat-number">{total}</span>
              <span className="stat-label">{hasFilter ? '匹配简报' : '归档总计'}</span>
            </div>
          </div>
        </div>

        <div className="history-toolbar">
          <div className="history-filter-group">
            <button
              type="button"
              className={`history-chip ${edition === '' ? 'active' : ''}`}
              onClick={() => changeEdition('')}
            >
              <span>全部版次</span>
            </button>
            {canSeePublicDigest && (
              <>
                <button
                  type="button"
                  className={`history-chip ${edition === 'morning' ? 'active' : ''}`}
                  onClick={() => changeEdition('morning')}
                >
                  <IconSunrise size={14} />
                  <span>AI 早报</span>
                </button>
                <button
                  type="button"
                  className={`history-chip ${edition === 'evening' ? 'active' : ''}`}
                  onClick={() => changeEdition('evening')}
                >
                  <IconEveningMoon size={14} />
                  <span>AI 晚报</span>
                </button>
              </>
            )}
            {!isDemo && (
              <button
                type="button"
                className={`history-chip ${edition === 'personal' ? 'active' : ''}`}
                onClick={() => changeEdition('personal')}
              >
                <IconSparkles size={14} />
                <span>我的简报</span>
              </button>
            )}
            {canSeePublicDigest && (
              <>
                <button
                  type="button"
                  className={`history-chip ${edition === 'market_watch_pulse' ? 'active' : ''}`}
                  onClick={() => changeEdition('market_watch_pulse')}
                >
                  <IconChannels size={14} />
                  <span>消息面日报</span>
                </button>
                <button
                  type="button"
                  className={`history-chip ${edition === 'market_watch_morning' ? 'active' : ''}`}
                  onClick={() => changeEdition('market_watch_morning')}
                >
                  <IconContentGrowth size={14} />
                  <span>市场观察·早间</span>
                </button>
                <button
                  type="button"
                  className={`history-chip ${edition === 'market_watch_evening' ? 'active' : ''}`}
                  onClick={() => changeEdition('market_watch_evening')}
                >
                  <IconBarChart size={14} />
                  <span>市场观察·晚间</span>
                </button>
              </>
            )}
          </div>

          <div className="history-toolbar-inputs">
            <RangePicker
              value={range as any}
              onChange={(v) => changeRange(v as [Dayjs | null, Dayjs | null] | null)}
              placeholder={['开始日期', '结束日期']}
              allowClear
              className="history-range"
            />

            <Input.Search
              value={keyword}
              onChange={(e) => changeKeyword(e.target.value)}
              placeholder="搜索简报标题或摘要关键词..."
              allowClear
              className="history-search"
            />

            {hasFilter && (
              <button type="button" className="history-reset" onClick={resetFilters}>
                <IconClose size={13} />
                <span>重置筛选</span>
              </button>
            )}
          </div>
        </div>

        {loading ? (
          <HistoryListSkeleton />
        ) : error ? (
          <div className="history-error">
            <span className="state-icon-box danger"><IconAlertTriangle size={22} /></span>
            <p>{error}</p>
            <button type="button" onClick={() => setRetryKey(value => value + 1)}>重新加载</button>
          </div>
        ) : reports.length === 0 ? (
          <div className="empty-state">
            <span className="state-icon-box"><IconReports size={24} /></span>
            <h3>{hasFilter ? '未找到匹配的简报记录' : '暂无历史归档简报'}</h3>
            <p>
              {hasFilter
                ? '可尝试放宽日期范围、切换版次或清空搜索关键词'
                : (isDemo ? '当前演示空间暂无历史简报' : isAdmin ? '暂无公共简报或个人简报入库' : '请先前往订阅管理勾选关注主题，到预定时刻后将自动生成归档')}
            </p>
            {hasFilter ? (
              <button type="button" className="history-empty-link" onClick={resetFilters}>清空筛选条件</button>
            ) : !isDemo ? (
              <Link to="/subscription" className="history-empty-link">去订阅管理勾选兴趣 →</Link>
            ) : null}
          </div>
        ) : (
          <>
            {isAdmin && !edition ? (
              <>
                <div className="history-group">
                  <div className="history-group-head">
                    <h3>公共日报</h3>
                    <span className="history-group-tag">全站可见</span>
                  </div>
                  <div className="reports-list">
                    {reports.filter(report => report.edition !== 'personal').map(renderReportCard)}
                  </div>
                  {reports.every(report => report.edition === 'personal') && (
                    <div className="empty-state compact"><p>当前分页下没有公共日报记录</p></div>
                  )}
                </div>
                <div className="history-group personal">
                  <div className="history-group-head">
                    <h3>我的个人简报</h3>
                    <span className="history-group-tag teal">仅自己可见</span>
                  </div>
                  <div className="reports-list">
                    {reports.filter(report => report.edition === 'personal').map(renderReportCard)}
                  </div>
                  {reports.every(report => report.edition !== 'personal') && (
                    <div className="empty-state compact"><p>当前分页下没有个人简报记录</p></div>
                  )}
                </div>
              </>
            ) : (
              <div className="reports-list">
                {reports.map(renderReportCard)}
              </div>
            )}
            <Pagination
              className="history-pagination"
              current={pageData?.current ?? page}
              pageSize={PAGE_SIZE}
              total={total}
              showSizeChanger={false}
              itemRender={renderPaginationItem}
              onChange={setPage}
            />
          </>
        )}
      </div>
    </ConfigProvider>
  )
}
