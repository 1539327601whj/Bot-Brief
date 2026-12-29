import type React from 'react'
import { useState, useRef, useEffect } from 'react'
import { useNavigate } from 'react-router-dom'
import api, { isSessionChangedError } from '../utils/api'
import { useAuth } from '../context/AuthContext'
import { getReportEditionInfo } from '../utils/reportEdition'
import MarketMarkdown from '../components/MarketMarkdown'
import DemoNotice from '../components/DemoNotice'
import TaskStatusBanner from '../components/TaskStatusBanner'
import {
  deletePageStateCache,
  dismissBackgroundTask,
  getPageStateCache,
  runBackgroundTask,
  setPageStateCache,
  useBackgroundTask,
} from '../utils/backgroundTasks'
import {
  EditionSvgIcon,
  IconAlertTriangle,
  IconArrowRight,
  IconCheck,
  IconCopy,
  IconReports,
  IconSend,
  IconSparkles,
  IconTrash,
  IconUser,
} from '../components/Icons'
import './Chat.css'

interface Message {
  role: 'user' | 'assistant'
  content: string
  sources?: SourceItem[]
}

interface SourceItem {
  id?: number | null
  title: string
  edition: string
  createdAt: string
  lookupCode?: string | null
}

const SUGGESTION_CARDS = [
  {
    category: '大模型动态',
    prompt: '最近有哪些 AI 大模型更新？',
  },
  {
    category: 'ETF 消息面',
    prompt: '今天大盘主线与人工智能ETF、半导体ETF消息面怎么看？',
  },
  {
    category: '开源生态',
    prompt: '有哪些新的开源 AI 项目？',
  },
  {
    category: '数仓对比核验',
    prompt: '对比沪深300ETF(510300)与半导体ETF(512480)的估值分位和近三年年化',
  },
]

const CHAT_ASK_TASK = 'chat:ask'
const CHAT_MESSAGES_CACHE = 'chat:messages'

export default function Chat() {
  const { user } = useAuth()
  const isDemo = user?.accountType === 'DEMO'
  const navigate = useNavigate()
  const chatTask = useBackgroundTask<Message>(CHAT_ASK_TASK)
  const [messages, setMessages] = useState<Message[]>(() => getPageStateCache<Message[]>(CHAT_MESSAGES_CACHE) ?? [])
  const [input, setInput] = useState('')
  const [error, setError] = useState('')
  const [copiedIndex, setCopiedIndex] = useState<number | null>(null)
  const messagesEndRef = useRef<HTMLDivElement>(null)
  const inputRef = useRef<HTMLTextAreaElement>(null)

  const loading = chatTask?.status === 'running'
  const effectiveError = error || (chatTask?.status === 'error' ? (chatTask.errorMessage || '请求失败') : '')

  // 切回页面或后台回答到达时，与全局会话缓存保持同步
  useEffect(() => {
    const cached = getPageStateCache<Message[]>(CHAT_MESSAGES_CACHE)
    if (cached) setMessages(cached)
  }, [chatTask?.status, chatTask?.runId])

  const scrollToBottom = () => {
    messagesEndRef.current?.scrollIntoView({ behavior: 'smooth' })
  }

  useEffect(() => {
    scrollToBottom()
  }, [messages, loading])

  const handleSubmit = async (question?: string) => {
    const q = question || input.trim()
    if (isDemo || !q || loading) return

    const userMessage: Message = { role: 'user', content: q }
    const baseMessages = getPageStateCache<Message[]>(CHAT_MESSAGES_CACHE) ?? messages
    const history = baseMessages.slice(-6).map(item => ({ role: item.role, content: item.content }))
    const nextMessages = [...baseMessages, userMessage]
    setPageStateCache(CHAT_MESSAGES_CACHE, nextMessages)
    setMessages(nextMessages)
    setInput('')
    setError('')

    try {
      await runBackgroundTask<Message>({
        key: CHAT_ASK_TASK,
        title: 'AI 对话 · 生成投研回答',
        route: '/chat',
        detail: q.length > 36 ? `${q.slice(0, 36)}…` : q,
        executor: async () => {
          const res = await api.post('/chat', { question: q, history }, { timeout: 90000 })
          const result = res.data
          if (result.code === 200 && result.data) {
            if (result.data.degraded) {
              throw new Error(result.data.errorMessage || result.data.answer || 'AI 回答暂时不可用，请稍后重试')
            }
            const answer = typeof result.data.answer === 'string' ? result.data.answer.trim() : ''
            if (!answer) {
              throw new Error('AI 暂未返回有效回答，请稍后重试')
            }
            return {
              role: 'assistant',
              content: answer,
              sources: result.data.sources || [],
            }
          }
          throw new Error(result.message || '请求失败')
        },
        summarize: () => `已完成回答：「${q.length > 22 ? `${q.slice(0, 22)}…` : q}」`,
        onSuccess: (assistantMessage) => {
          const latest = getPageStateCache<Message[]>(CHAT_MESSAGES_CACHE) ?? nextMessages
          setPageStateCache(CHAT_MESSAGES_CACHE, [...latest, assistantMessage])
        },
      })
    } catch (e: unknown) {
      if (isSessionChangedError(e)) return
      const err = e as { response?: { data?: { message?: string } }; message?: string }
      setError(err?.response?.data?.message || err?.message || '网络错误，请检查后端服务是否启动')
    } finally {
      inputRef.current?.focus()
    }
  }

  const handleKeyDown = (e: React.KeyboardEvent) => {
    if (isDemo || e.nativeEvent.isComposing) return
    if (e.key === 'Enter' && !e.shiftKey) {
      e.preventDefault()
      handleSubmit()
    }
  }

  const handleClear = () => {
    if (loading) return
    deletePageStateCache(CHAT_MESSAGES_CACHE)
    dismissBackgroundTask(CHAT_ASK_TASK)
    setMessages([])
    setError('')
    setCopiedIndex(null)
    inputRef.current?.focus()
  }

  const handleCopy = async (text: string, idx: number) => {
    try {
      await navigator.clipboard.writeText(text)
      setCopiedIndex(idx)
      window.setTimeout(() => {
        setCopiedIndex(prev => (prev === idx ? null : prev))
      }, 1800)
    } catch {
      // 忽略剪贴板权限异常
    }
  }

  const formatEditionLabel = (edition: string) => {
    if (edition === 'portfolio') return '实盘持仓'
    if (edition === 'code_lookup') return '数仓事实'
    if (edition === 'w00_06' || edition === 'w06_12') return '早间主题'
    if (edition === 'w12_18' || edition === 'w18_24') return '晚间主题'
    const info = getReportEditionInfo(edition)
    return info.shortLabel
  }

  const userInitial = (user?.displayName || user?.email || '').charAt(0).toUpperCase()

  return (
    <div className="chat-shell">
      {isDemo && <DemoNotice />}

      <div className="chat-container">
        <header className="chat-header">
          <div className="chat-header-left">
            <div className="chat-brand-orb">
              <IconSparkles size={18} />
            </div>
            <div>
              <div className="chat-title-row">
                <h2>AI 简报与投研助手</h2>
                <span className="chat-status-pill">
                  <span className="chat-status-dot" />
                  <span>归档知识库已就绪</span>
                </span>
              </div>
              <p className="chat-subtitle">先检索匹配的科技日报、个人订阅与市场观察归档，再基于证据生成回答</p>
            </div>
          </div>

          {messages.length > 0 && (
            <button
              type="button"
              className="chat-clear-btn"
              onClick={handleClear}
              disabled={loading}
              title="清空当前会话并重新开始"
            >
              <IconTrash size={14} />
              <span>新对话</span>
            </button>
          )}
        </header>

        <div className="chat-messages">
          <TaskStatusBanner tasks={[chatTask]} showSuccess={false} showError={false} />
          {messages.length === 0 && !loading && (
            <div className="chat-welcome">
              <div className="chat-welcome-emblem">
                <IconSparkles size={26} />
              </div>
              <h3>有什么想从近期简报与行情中核实的？</h3>
              <p>选择下方高频问题一键发起检索，或直接输入关键词并连续追问上下文。</p>

              <div className="chat-suggestion-grid">
                {SUGGESTION_CARDS.map((card, i) => (
                  <button
                    key={i}
                    type="button"
                    className="chat-suggestion-card"
                    disabled={isDemo}
                    onClick={() => handleSubmit(card.prompt)}
                  >
                    <span className="chat-suggestion-cat">{card.category}</span>
                    <div className="chat-suggestion-main">
                      <span>{card.prompt}</span>
                      <IconArrowRight size={14} />
                    </div>
                  </button>
                ))}
              </div>
            </div>
          )}

          {messages.map((msg, index) => (
            <div key={index} className={`message ${msg.role}`}>
              <div className="message-avatar">
                {msg.role === 'user'
                  ? (userInitial || <IconUser size={16} />)
                  : <IconSparkles size={16} />}
              </div>

              <div className="message-content">
                <div className="message-role-label">
                  {msg.role === 'user' ? (user?.displayName || '我') : 'BriefMind AI'}
                </div>

                <div className="message-bubble">
                  {msg.role === 'assistant' ? (
                    <MarketMarkdown>{msg.content}</MarketMarkdown>
                  ) : (
                    msg.content.split('\n').map((line, i) => (
                      <p key={i}>{line || <br />}</p>
                    ))
                  )}
                </div>

                {msg.role === 'assistant' && (
                  <div className="message-actions">
                    <button
                      type="button"
                      className={`msg-action-btn ${copiedIndex === index ? 'is-copied' : ''}`}
                      onClick={() => handleCopy(msg.content, index)}
                    >
                      {copiedIndex === index ? <IconCheck size={13} /> : <IconCopy size={13} />}
                      <span>{copiedIndex === index ? '已复制' : '复制回答'}</span>
                    </button>
                  </div>
                )}

                {msg.sources && msg.sources.length > 0 && (
                  <div className="sources">
                    <div className="sources-title">
                      <IconReports size={13} />
                      <span>引用简报出处 ({msg.sources.length})</span>
                    </div>
                    <div className="sources-list">
                      {msg.sources.map((source, i) => {
                        const clickable = Boolean(source.lookupCode || source.id)
                        const openSource = () => {
                          if (source.lookupCode === 'PORTFOLIO') {
                            navigate('/portfolio')
                          } else if (source.lookupCode === 'NEWS_RADAR') {
                            navigate('/news-radar')
                          } else if (source.lookupCode) {
                            navigate(`/code-lookup?code=${encodeURIComponent(source.lookupCode)}`)
                          } else if (source.id) {
                            navigate(`/report/${source.id}`)
                          }
                        }
                        return (
                          <div
                            key={i}
                            className={`source-item${clickable ? '' : ' is-static'}`}
                            onClick={openSource}
                            role={clickable ? 'link' : undefined}
                            tabIndex={clickable ? 0 : undefined}
                            onKeyDown={e => {
                              if (clickable && (e.key === 'Enter' || e.key === ' ')) {
                                e.preventDefault()
                                openSource()
                              }
                            }}
                          >
                            <span className="source-icon">
                              <EditionSvgIcon edition={source.edition} size={14} />
                            </span>
                            <span className="source-tag">{formatEditionLabel(source.edition)}</span>
                            <span className="source-title">{source.title}</span>
                            {clickable && (
                              <span className="source-arrow" aria-hidden="true">
                                <IconArrowRight size={13} />
                              </span>
                            )}
                          </div>
                        )
                      })}
                    </div>
                  </div>
                )}
              </div>
            </div>
          ))}

          {loading && (
            <div className="message assistant">
              <div className="message-avatar"><IconSparkles size={16} /></div>
              <div className="message-content">
                <div className="message-role-label">BriefMind AI · 正在检索归档并整理回答...</div>
                <div className="typing" aria-label="正在生成回答">
                  <span />
                  <span />
                  <span />
                </div>
              </div>
            </div>
          )}

          {effectiveError && (
            <div className="error-message" role="alert">
              <IconAlertTriangle size={15} />
              <span>{effectiveError}</span>
            </div>
          )}

          <div ref={messagesEndRef} />
        </div>

        <div className="chat-input-area">
          <div className="composer-box">
            <textarea
              ref={inputRef}
              className="chat-input"
              placeholder={isDemo ? '公开 Demo 只读模式下暂不支持发送提问' : '输入你想了解的科技动态、ETF 估值或订阅简报内容...'}
              value={input}
              onChange={e => setInput(e.target.value)}
              onKeyDown={handleKeyDown}
              rows={2}
              disabled={isDemo || loading}
            />
            <div className="composer-toolbar">
              <div className="input-hint">
                {isDemo ? (
                  '公开 Demo 中 AI 对话不可提交'
                ) : (
                  <>
                    按 <kbd>Enter</kbd> 发送，<kbd>Shift + Enter</kbd> 换行 · 自动保留最近 6 轮上下文追问
                  </>
                )}
              </div>
              <button
                type="button"
                className="send-btn"
                onClick={() => handleSubmit()}
                disabled={isDemo || !input.trim() || loading}
              >
                {loading ? (
                  <span className="loading-spinner" />
                ) : (
                  <>
                    <span>发送</span>
                    <IconSend size={14} />
                  </>
                )}
              </button>
            </div>
          </div>
        </div>
      </div>
    </div>
  )
}
