import {
  dismissBackgroundTask,
  formatTaskDuration,
  useElapsedSeconds,
  type BackgroundTaskRecord,
} from '../utils/backgroundTasks'
import './BackgroundTaskDock.css'

function SingleBanner({
  task,
  showSuccess,
  showError,
}: {
  task: BackgroundTaskRecord
  showSuccess: boolean
  showError: boolean
}) {
  const secs = useElapsedSeconds(task.startedAt, task.status === 'running')

  if (task.status === 'success' && !showSuccess) return null
  if (task.status === 'error' && !showError) return null

  return (
    <div className={`bgt-page-banner is-${task.status}`} role="status" aria-live="polite">
      <div className="bgt-page-banner-main">
        {task.status === 'running' ? (
          <span className="bgt-spinner" aria-hidden="true" />
        ) : (
          <span className={`bgt-dot is-${task.status}`} aria-hidden="true" />
        )}
        <div className="bgt-page-banner-text">
          <div className="bgt-page-banner-title">
            <span>
              {task.status === 'running'
                ? `正在后台执行「${task.title}」`
                : task.status === 'success'
                  ? `「${task.title}」已跑完，结果已就绪`
                  : `「${task.title}」执行未完成`}
            </span>
            {task.status === 'running' && (
              <span className="bgt-page-banner-elapsed">已运行 {secs.toFixed(1)} 秒</span>
            )}
            {task.status !== 'running' && task.durationMs != null && (
              <span className="bgt-item-meta">用时 {formatTaskDuration(task.durationMs)}</span>
            )}
          </div>
          <div className="bgt-page-banner-sub">
            {task.status === 'running'
              ? `${task.detail ? `${task.detail} · ` : ''}切换其他页面不会中断任务，随时切回来都可查看进度或直接查看结果。`
              : task.status === 'success'
                ? task.resultSummary || '结果已自动加载到下方。'
                : task.errorMessage || '可核对提示后重试。'}
          </div>
        </div>
      </div>

      {task.status !== 'running' && (
        <button
          type="button"
          className="bgt-dismiss-btn"
          onClick={() => dismissBackgroundTask(task.key)}
          title="关闭本条状态提示"
          aria-label="关闭本条状态提示"
        >
          ×
        </button>
      )}
    </div>
  )
}

export default function TaskStatusBanner({
  tasks,
  showSuccess = true,
  showError = false,
}: {
  tasks: Array<BackgroundTaskRecord | undefined>
  showSuccess?: boolean
  showError?: boolean
}) {
  const visible = tasks.filter((t): t is BackgroundTaskRecord => {
    if (!t) return false
    if (t.status === 'running') return true
    if (t.status === 'success') return showSuccess
    if (t.status === 'error') return showError
    return false
  })

  if (visible.length === 0) return null

  return (
    <div className="bgt-page-banner-stack">
      {visible.map(task => (
        <SingleBanner
          key={`${task.key}-${task.runId}`}
          task={task}
          showSuccess={showSuccess}
          showError={showError}
        />
      ))}
    </div>
  )
}
