import { useEffect, useRef, useState } from 'react'
import { useLocation, useNavigate } from 'react-router-dom'
import {
  clearFinishedBackgroundTasks,
  dismissBackgroundTask,
  dismissBackgroundTaskToast,
  formatTaskDuration,
  markTaskSeen,
  useBackgroundTasks,
  useElapsedSeconds,
  type BackgroundTaskRecord,
} from '../utils/backgroundTasks'
import './BackgroundTaskDock.css'

function RunningElapsed({ startedAt }: { startedAt: number }) {
  const secs = useElapsedSeconds(startedAt, true)
  return <>{secs.toFixed(0)}s</>
}

function TaskPopoverRow({
  task,
  onVisit,
}: {
  task: BackgroundTaskRecord
  onVisit: (task: BackgroundTaskRecord) => void
}) {
  const secs = useElapsedSeconds(task.startedAt, task.status === 'running')
  const badgeText =
    task.status === 'running'
      ? `运行中 ${secs.toFixed(0)}s`
      : task.status === 'success'
        ? '已完成'
        : '执行异常'

  return (
    <div
      className={`bgt-item ${
        task.status === 'running'
          ? 'is-running'
          : task.status === 'error'
            ? 'is-error'
            : !task.seen
              ? 'is-unseen'
              : ''
      }`}
    >
      <div className="bgt-item-top">
        <div className="bgt-item-left">
          {task.status === 'running' ? (
            <span className="bgt-spinner" aria-hidden="true" />
          ) : (
            <span className={`bgt-dot is-${task.status}`} aria-hidden="true" />
          )}
          <span className="bgt-item-name" title={task.title}>
            {task.title}
          </span>
        </div>
        <span className={`bgt-item-badge is-${task.status}`}>{badgeText}</span>
      </div>

      <div className="bgt-item-desc">
        {task.status === 'running'
          ? task.detail
            ? `${task.detail} · 切页不中断，完成后自动保留结果`
            : '正在后台运行，切换其他页面不会中断'
          : task.status === 'success'
            ? task.resultSummary || '已完成，点击前往查看结果'
            : task.errorMessage || '执行未成功，请切回原页面查看原因'}
      </div>

      <div className="bgt-item-foot">
        <span className="bgt-item-meta">
          {task.status === 'running'
            ? `已耗时 ${secs.toFixed(1)} 秒`
            : `耗时 ${formatTaskDuration(task.durationMs)}`}
        </span>
        <div className="bgt-item-actions">
          <button
            type="button"
            className="bgt-link-btn"
            onClick={() => onVisit(task)}
          >
            {task.status === 'running' ? '切回进度 →' : '查看结果 →'}
          </button>
          {task.status !== 'running' && (
            <button
              type="button"
              className="bgt-dismiss-btn"
              title="移除此记录"
              aria-label={`移除${task.title}`}
              onClick={() => dismissBackgroundTask(task.key)}
            >
              ×
            </button>
          )}
        </div>
      </div>
    </div>
  )
}

export function BackgroundTaskHeaderPill() {
  const tasks = useBackgroundTasks()
  const navigate = useNavigate()
  const location = useLocation()
  const [open, setOpen] = useState(false)
  const wrapRef = useRef<HTMLDivElement>(null)

  const runningTasks = tasks.filter(t => t.status === 'running')
  const unseenDone = tasks.filter(t => t.status !== 'running' && !t.seen)
  const unseenErrors = unseenDone.filter(t => t.status === 'error')
  const finishedCount = tasks.length - runningTasks.length

  useEffect(() => {
    if (!open) return
    const onDocClick = (e: MouseEvent) => {
      if (wrapRef.current && !wrapRef.current.contains(e.target as Node)) {
        setOpen(false)
      }
    }
    const onKey = (e: KeyboardEvent) => {
      if (e.key === 'Escape') setOpen(false)
    }
    document.addEventListener('mousedown', onDocClick)
    document.addEventListener('keydown', onKey)
    return () => {
      document.removeEventListener('mousedown', onDocClick)
      document.removeEventListener('keydown', onKey)
    }
  }, [open])

  if (tasks.length === 0) return null

  const pillClass =
    runningTasks.length > 0
      ? 'is-running'
      : unseenErrors.length > 0
        ? 'is-unseen-err'
        : unseenDone.length > 0
          ? 'is-unseen-ok'
          : ''

  const handleVisit = (task: BackgroundTaskRecord) => {
    markTaskSeen(task.key)
    setOpen(false)
    if (location.pathname !== task.route) {
      navigate(task.route)
    }
  }

  const newestRunning = runningTasks[0]

  return (
    <div className="bgt-header-wrap" ref={wrapRef}>
      <button
        type="button"
        className={`bgt-header-pill ${pillClass}`}
        onClick={() => setOpen(v => !v)}
        aria-expanded={open}
        title="查看全站后台运行与已完成任务（切页不中断）"
      >
        {runningTasks.length > 0 ? (
          <>
            <span className="bgt-spinner" aria-hidden="true" />
            <span>
              {runningTasks.length === 1
                ? `${runningTasks[0].title.split('·')[0].trim()}运行中`
                : `${runningTasks.length} 项后台运行中`}
            </span>
            {newestRunning && (
              <span className="bgt-header-pill-time">
                <RunningElapsed startedAt={newestRunning.startedAt} />
              </span>
            )}
          </>
        ) : unseenDone.length > 0 ? (
          <>
            <span className={`bgt-dot ${unseenErrors.length > 0 ? 'is-error' : 'is-success'}`} aria-hidden="true" />
            <span>
              {unseenErrors.length > 0
                ? `${unseenErrors.length} 项任务异常`
                : `${unseenDone.length} 项已完成 · 查看`}
            </span>
          </>
        ) : (
          <>
            <span className="bgt-dot is-success" aria-hidden="true" />
            <span>后台任务 ({tasks.length})</span>
          </>
        )}
      </button>

      {open && (
        <div className="bgt-popover" role="dialog" aria-label="后台任务中心">
          <div className="bgt-popover-head">
            <div className="bgt-popover-title">
              <strong>后台任务中心</strong>
              <span>切页不会中断运行中的任务，完成后可直接切回看结果</span>
            </div>
            {finishedCount > 0 && (
              <button
                type="button"
                className="bgt-clear-btn"
                onClick={clearFinishedBackgroundTasks}
              >
                清空已完成
              </button>
            )}
          </div>
          <div className="bgt-popover-list">
            {tasks.map(task => (
              <TaskPopoverRow key={task.key} task={task} onVisit={handleVisit} />
            ))}
          </div>
        </div>
      )}
    </div>
  )
}

function ToastCard({ task }: { task: BackgroundTaskRecord }) {
  const navigate = useNavigate()

  useEffect(() => {
    const timer = window.setTimeout(() => {
      dismissBackgroundTaskToast(task.key)
    }, 12_000)
    return () => window.clearTimeout(timer)
  }, [task.key, task.runId])

  const isErr = task.status === 'error'
  const handleGo = () => {
    markTaskSeen(task.key)
    navigate(task.route)
  }

  return (
    <div className={`bgt-toast ${isErr ? 'is-error' : ''}`} role="status" aria-live="polite">
      <div className="bgt-toast-head">
        <div className="bgt-toast-title">
          <span className={`bgt-dot ${isErr ? 'is-error' : 'is-success'}`} aria-hidden="true" />
          <span>{task.title}{isErr ? ' 未完成' : ' 已完成'}</span>
        </div>
        <button
          type="button"
          className="bgt-dismiss-btn"
          aria-label="关闭提醒"
          onClick={() => dismissBackgroundTaskToast(task.key)}
        >
          ×
        </button>
      </div>
      <div className="bgt-toast-body">
        {isErr
          ? task.errorMessage || '请求失败，可切回原页面查看详情'
          : task.resultSummary || '后台已运行完毕，结果已就绪'}
      </div>
      <div className="bgt-toast-actions">
        <span className="bgt-item-meta">用时 {formatTaskDuration(task.durationMs)}</span>
        <button type="button" className="bgt-link-btn" onClick={handleGo}>
          立即查看 →
        </button>
      </div>
    </div>
  )
}

export function BackgroundTaskToasts() {
  const tasks = useBackgroundTasks()
  const pendingToasts = tasks.filter(t => t.toastPending && t.status !== 'running').slice(0, 3)

  if (pendingToasts.length === 0) return null

  return (
    <div className="bgt-toast-stack" aria-label="后台任务完成提醒">
      {pendingToasts.map(task => (
        <ToastCard key={`${task.key}-${task.runId}`} task={task} />
      ))}
    </div>
  )
}
