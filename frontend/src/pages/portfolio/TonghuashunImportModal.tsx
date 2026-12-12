import { useEffect, useRef, useState, type ChangeEvent, type ClipboardEvent } from 'react'
import {
  confirmPortfolioImport,
  downloadSampleCsv,
  previewTonghuashunFile,
  previewTonghuashunScreenshot,
  previewTonghuashunText,
  type AssetGroupMeta,
  type ImportConfirmRow,
  type ImportPreviewResponse,
  type ScreenshotOcrCapabilityView,
} from '../../api/portfolio'

interface EditableRow {
  uid: number
  selected: boolean
  rawCode: string
  name: string
  assetGroup: string
  shares: string
  availableShares: string
  avgCost: string
  brokerMarketValue: number | null
  status: 'READY' | 'WARNING' | 'ERROR'
  message: string
  nameResolvedByDict: boolean
}

interface Props {
  open: boolean
  assetGroups: AssetGroupMeta[]
  ocrCapability: ScreenshotOcrCapabilityView
  onClose: () => void
  onImported: (summary: string) => void
}

type TabKey = 'file' | 'screenshot' | 'text'

export default function TonghuashunImportModal({
  open,
  assetGroups,
  ocrCapability,
  onClose,
  onImported,
}: Props) {
  const [tab, setTab] = useState<TabKey>('file')
  const [rawText, setRawText] = useState('')
  const [loading, setLoading] = useState(false)
  const [submitting, setSubmitting] = useState(false)
  const [error, setError] = useState('')
  const [preview, setPreview] = useState<ImportPreviewResponse | null>(null)
  const [rows, setRows] = useState<EditableRow[]>([])
  const [syncMode, setSyncMode] = useState<'REPLACE' | 'MERGE'>('REPLACE')
  const [updateCash, setUpdateCash] = useState(true)
  const [cashText, setCashText] = useState('')

  const fileInputRef = useRef<HTMLInputElement>(null)
  const imgInputRef = useRef<HTMLInputElement>(null)

  useEffect(() => {
    if (!open) return
    const onKey = (e: KeyboardEvent) => {
      if (e.key === 'Escape') onClose()
    }
    window.addEventListener('keydown', onKey)
    return () => window.removeEventListener('keydown', onKey)
  }, [open, onClose])

  if (!open) return null

  function applyPreview(res: ImportPreviewResponse) {
    setPreview(res)
    setError('')
    const mapped: EditableRow[] = res.rows.map((r, idx) => ({
      uid: idx + 1,
      selected: r.status !== 'ERROR',
      rawCode: r.rawCode ?? '',
      name: r.name ?? '',
      assetGroup: r.assetGroup || 'stock_core',
      shares: r.shares != null ? String(r.shares) : '',
      availableShares: r.availableShares != null ? String(r.availableShares) : '',
      avgCost: r.avgCost != null ? String(r.avgCost) : '',
      brokerMarketValue: r.brokerMarketValue,
      status: r.status,
      message: r.message,
      nameResolvedByDict: r.nameResolvedByDict,
    }))
    setRows(mapped)
    if (res.detectedCashBalance != null) {
      setCashText(String(res.detectedCashBalance))
      setUpdateCash(true)
    } else {
      setCashText('')
      setUpdateCash(false)
    }
  }

  async function handleFileSelect(event: ChangeEvent<HTMLInputElement>) {
    const file = event.target.files?.[0]
    event.target.value = ''
    if (!file) return
    setLoading(true)
    setError('')
    try {
      const res = await previewTonghuashunFile(file)
      applyPreview(res)
    } catch (err) {
      setError(err instanceof Error ? err.message : '解析文件失败')
    } finally {
      setLoading(false)
    }
  }

  async function runScreenshotUpload(file: File) {
    setLoading(true)
    setError('')
    try {
      const res = await previewTonghuashunScreenshot(file)
      applyPreview(res)
    } catch (err) {
      setError(err instanceof Error ? err.message : '识别截图失败')
    } finally {
      setLoading(false)
    }
  }

  async function handleImageSelect(event: ChangeEvent<HTMLInputElement>) {
    const file = event.target.files?.[0]
    event.target.value = ''
    if (!file) return
    await runScreenshotUpload(file)
  }

  async function handleImagePaste(event: ClipboardEvent<HTMLDivElement>) {
    const items = event.clipboardData?.items
    if (!items) return
    for (let i = 0; i < items.length; i++) {
      const item = items[i]
      if (item.type.startsWith('image/')) {
        const blob = item.getAsFile()
        if (blob) {
          event.preventDefault()
          await runScreenshotUpload(blob)
          return
        }
      }
    }
  }

  async function handleParseText() {
    if (!rawText.trim()) {
      setError('请先粘贴持仓表格内容或手机截图提取的文字')
      return
    }
    setLoading(true)
    setError('')
    try {
      const res = await previewTonghuashunText(rawText, 'THS_TEXT')
      applyPreview(res)
    } catch (err) {
      setError(err instanceof Error ? err.message : '解析文本失败')
    } finally {
      setLoading(false)
    }
  }

  function updateRow(uid: number, patch: Partial<EditableRow>) {
    setRows(prev => prev.map(r => (r.uid === uid ? { ...r, ...patch } : r)))
  }

  function addBlankRow() {
    const nextUid = rows.reduce((m, r) => Math.max(m, r.uid), 0) + 1
    setRows(prev => [
      ...prev,
      {
        uid: nextUid,
        selected: true,
        rawCode: '',
        name: '',
        assetGroup: 'stock_core',
        shares: '100',
        availableShares: '',
        avgCost: '',
        brokerMarketValue: null,
        status: 'WARNING',
        message: '手动补充行',
        nameResolvedByDict: false,
      },
    ])
  }

  async function handleConfirm() {
    setError('')
    const chosen = rows.filter(r => r.selected)
    if (chosen.length === 0) {
      setError('请至少勾选一条有效持仓记录')
      return
    }
    const payloadRows: ImportConfirmRow[] = []
    for (const r of chosen) {
      const code = r.rawCode.trim().replace(/^(SH|SZ|BJ)/i, '')
      const shares = Number(r.shares)
      const avgCost = Number(r.avgCost)
      if (!/^[0135689]\d{5}$/.test(code)) {
        setError(`第 ${r.uid} 行证券代码「${r.rawCode || '空'}」不是有效的 6 位沪深/北交所代码`)
        return
      }
      if (!Number.isInteger(shares) || shares <= 0) {
        setError(`标的 ${code} 的持仓份额须为正整数`)
        return
      }
      if (!Number.isFinite(avgCost) || avgCost <= 0) {
        setError(`标的 ${code} 的成本价须为大于 0 的数字`)
        return
      }
      const avail = r.availableShares.trim() ? Number(r.availableShares) : null
      payloadRows.push({
        rawCode: code,
        name: r.name.trim() || code,
        assetGroup: r.assetGroup || 'stock_core',
        shares,
        availableShares: avail != null && Number.isInteger(avail) && avail >= 0 ? avail : null,
        avgCost,
        brokerMarketValue: r.brokerMarketValue,
      })
    }

    const parsedCash = cashText.trim() ? Number(cashText) : null
    if (updateCash && (parsedCash == null || !Number.isFinite(parsedCash) || parsedCash < 0)) {
      setError('请输入有效的非负可用资金余额，或取消勾选「同步更新可用现金」')
      return
    }

    setSubmitting(true)
    try {
      const res = await confirmPortfolioImport({
        source: preview?.source || 'THS_CSV',
        syncMode,
        updateCashBalance: updateCash && parsedCash != null,
        cashBalance: updateCash ? parsedCash : null,
        rows: payloadRows,
      })
      onImported(res.summary)
      onClose()
    } catch (err) {
      setError(err instanceof Error ? err.message : '导入失败')
    } finally {
      setSubmitting(false)
    }
  }

  return (
    <div className="pf-modal-backdrop" onClick={onClose}>
      <div className="pf-modal" onClick={e => e.stopPropagation()} role="dialog" aria-modal="true" aria-label="同花顺持仓导入">
        <div className="pf-modal-head">
          <h3 className="pf-modal-title">同花顺 / 银河证券持仓一键导入（0 元零风控）</h3>
          <button type="button" className="pf-btn pf-btn-sm" onClick={onClose}>
            关闭
          </button>
        </div>

        <div className="pf-tabs" role="tablist">
          <button
            type="button"
            className={`pf-tab ${tab === 'file' ? 'active' : ''}`}
            onClick={() => {
              setTab('file')
              setError('')
            }}
          >
            1. PC 导出文件上传（CSV / XLS / XLSX）
          </button>
          <button
            type="button"
            className={`pf-tab ${tab === 'screenshot' ? 'active' : ''}`}
            onClick={() => {
              setTab('screenshot')
              setError('')
            }}
          >
            2. 手机持仓截图上传（支持 Ctrl+V）
          </button>
          <button
            type="button"
            className={`pf-tab ${tab === 'text' ? 'active' : ''}`}
            onClick={() => {
              setTab('text')
              setError('')
            }}
          >
            3. 文本粘贴（手机提取文字 / 表格复制）
          </button>
        </div>

        {tab === 'file' && (
          <>
            <div className="pf-guide-box">
              <strong>同花顺 / 银河 PC 端 3 步导出：</strong>
              打开同花顺交易端（或银河海王星/双子星）→ 点击左侧<strong>「资金股份 / 持仓」</strong>→ 在持仓表格右键选择
              <strong>「输出 / 导出为 Excel / CSV / TXT」</strong>→ 拖入下方即可（自动兼容 GBK 编码、制表符伪 .xls 与标准 .xlsx，全程不碰密码）。
              <div style={{ marginTop: 8 }}>
                <button
                  type="button"
                  className="pf-btn pf-btn-sm"
                  onClick={() => {
                    downloadSampleCsv().catch(e => setError(e instanceof Error ? e.message : '下载模板失败'))
                  }}
                >
                  下载同花顺示例 CSV 模板
                </button>
              </div>
            </div>

            <div className="pf-dropzone" onClick={() => fileInputRef.current?.click()}>
              <input
                ref={fileInputRef}
                type="file"
                accept=".csv,.tsv,.txt,.xls,.xlsx"
                style={{ display: 'none' }}
                onChange={handleFileSelect}
              />
              <strong style={{ fontSize: 14 }}>
                {loading ? '正在解析同花顺文件...' : '点击选择同花顺导出的 .csv / .xls / .xlsx / .txt 文件'}
              </strong>
              <span className="pf-card-sub">最大 5MB · 自动忽略清仓(数量为 0)行并尝试提取可用现金余额</span>
            </div>
          </>
        )}

        {tab === 'screenshot' && (
          <>
            <div className="pf-guide-box">
              <div>
                <strong>当前截图识别引擎状态：</strong>
                {ocrCapability.activeMode === 'VISION_API'
                  ? '视觉大模型直连识图已就绪'
                  : ocrCapability.activeMode === 'LOCAL_OCR'
                    ? '本机免费 RapidOCR 已就绪（0 元）'
                    : '建议使用 0 元手机提取文字粘贴，或按提示开启本地 OCR'}
              </div>
              <div style={{ marginTop: 4 }}>{ocrCapability.tip}</div>
              {ocrCapability.activeMode === 'TEXT_PASTE_ONLY' && (
                <div style={{ marginTop: 8 }}>
                  <button
                    type="button"
                    className="pf-btn pf-btn-sm pf-btn-primary"
                    onClick={() => {
                      setTab('text')
                      setError('')
                    }}
                  >
                    切到「文本粘贴」（0 元直接识别手机截图提取的文字）→
                  </button>
                </div>
              )}
            </div>

            <div
              className="pf-dropzone"
              onClick={() => imgInputRef.current?.click()}
              onPaste={handleImagePaste}
              tabIndex={0}
            >
              <input
                ref={imgInputRef}
                type="file"
                accept="image/png,image/jpeg,image/webp"
                style={{ display: 'none' }}
                onChange={handleImageSelect}
              />
              <strong style={{ fontSize: 14 }}>
                {loading ? '正在识别持仓截图...' : '点击上传手机同花顺持仓截图，或点击此处后按 Ctrl+V 直接粘贴截图'}
              </strong>
              <span className="pf-card-sub">支持 PNG / JPG / WebP，最大 8MB · 识别后先进入下方表格核对再入库</span>
            </div>
          </>
        )}

        {tab === 'text' && (
          <>
            <div className="pf-guide-box">
              <strong>0 元手机同步最快姿势：</strong>
              手机截屏同花顺「持仓」页 → 用<strong>微信/手机相册「提取文字」</strong>全选复制 → 直接粘贴到下方点击解析。
              即使手机持仓页<strong>只显示股票/ETF 名称（没有 6 位代码）</strong>，系统也会自动从本地 5000+ 标的库按名称反查补全代码！
            </div>

            <textarea
              className="pf-textarea"
              value={rawText}
              onChange={e => setRawText(e.target.value)}
              placeholder={
                '示例 1（PC 表格复制）:\n证券代码\t证券名称\t股票余额\t成本价\n510300\t沪深300ETF\t10000\t3.850\n\n示例 2（手机同花顺截图提取文字）:\n沪深300ETF\n45200.00\n+3210.50\n+7.64%\n10000\n10000\n4.199\n4.520'
              }
            />
            <div style={{ display: 'flex', justifyContent: 'flex-end', gap: 8 }}>
              <button type="button" className="pf-btn pf-btn-primary" disabled={loading} onClick={handleParseText}>
                {loading ? '正在智能解析...' : '解析并进入核对预览'}
              </button>
            </div>
          </>
        )}

        {error && <div className="pf-banner pf-banner-err">{error}</div>}

        {preview && (
          <div style={{ display: 'flex', flexDirection: 'column', gap: 12 }}>
            <div className="pf-banner pf-banner-info">
              <span>
                识别格式：<strong>{preview.detectedFormat}</strong> · 共解析 <strong>{rows.length}</strong> 条（就绪{' '}
                {preview.readyCount} / 需核对 {preview.warningCount} / 缺失 {preview.errorCount}）
              </span>
              <button type="button" className="pf-btn pf-btn-sm" onClick={addBlankRow}>
                + 手动补一行
              </button>
            </div>

            {preview.notices.length > 0 && (
              <ul className="pf-checklist">
                {preview.notices.map((n, i) => (
                  <li key={i}>{n}</li>
                ))}
              </ul>
            )}

            <div className="pf-table-wrap">
              <table className="pf-table">
                <thead>
                  <tr>
                    <th>导入</th>
                    <th>6 位代码</th>
                    <th>证券简称</th>
                    <th>资产分类</th>
                    <th>持股/份额</th>
                    <th>成本价(元)</th>
                    <th>识别状态与提示</th>
                  </tr>
                </thead>
                <tbody>
                  {rows.map(r => (
                    <tr key={r.uid}>
                      <td>
                        <input
                          type="checkbox"
                          checked={r.selected}
                          onChange={e => updateRow(r.uid, { selected: e.target.checked })}
                        />
                      </td>
                      <td style={{ minWidth: 96 }}>
                        <input
                          className="pf-input pf-input-sm"
                          value={r.rawCode}
                          placeholder="6位代码"
                          onChange={e => updateRow(r.uid, { rawCode: e.target.value })}
                        />
                      </td>
                      <td style={{ minWidth: 126 }}>
                        <input
                          className="pf-input pf-input-sm"
                          value={r.name}
                          placeholder="简称"
                          onChange={e => updateRow(r.uid, { name: e.target.value })}
                        />
                      </td>
                      <td style={{ minWidth: 112 }}>
                        <select
                          className="pf-select pf-input-sm"
                          value={r.assetGroup}
                          onChange={e => updateRow(r.uid, { assetGroup: e.target.value })}
                        >
                          {assetGroups.map(g => (
                            <option key={g.key} value={g.key}>
                              {g.label}
                            </option>
                          ))}
                        </select>
                      </td>
                      <td style={{ minWidth: 98 }}>
                        <input
                          className="pf-input pf-input-sm"
                          type="number"
                          min={1}
                          step={1}
                          value={r.shares}
                          onChange={e => updateRow(r.uid, { shares: e.target.value })}
                        />
                      </td>
                      <td style={{ minWidth: 98 }}>
                        <input
                          className="pf-input pf-input-sm"
                          type="number"
                          min={0.0001}
                          step={0.001}
                          value={r.avgCost}
                          onChange={e => updateRow(r.uid, { avgCost: e.target.value })}
                        />
                      </td>
                      <td>
                        <span
                          className={`pf-tag ${
                            r.status === 'READY'
                              ? 'pf-tag-low'
                              : r.status === 'WARNING'
                                ? 'pf-tag-warn'
                                : 'pf-tag-high'
                          }`}
                        >
                          {r.status === 'READY' ? '就绪' : r.status === 'WARNING' ? '请核对' : '需补全'}
                        </span>
                        <div className="pf-diag-hint" style={{ marginTop: 3 }}>
                          {r.message}
                        </div>
                      </td>
                    </tr>
                  ))}
                </tbody>
              </table>
            </div>

            <div className="pf-modal-foot">
              <div style={{ display: 'flex', flexWrap: 'wrap', gap: 16, alignItems: 'center' }}>
                <label className="pf-check-row">
                  <input
                    type="radio"
                    name="syncMode"
                    checked={syncMode === 'REPLACE'}
                    onChange={() => setSyncMode('REPLACE')}
                  />
                  <span>全量覆盖（对齐同花顺最新持仓，推荐）</span>
                </label>
                <label className="pf-check-row">
                  <input
                    type="radio"
                    name="syncMode"
                    checked={syncMode === 'MERGE'}
                    onChange={() => setSyncMode('MERGE')}
                  />
                  <span>增量合并（保留原有其他持仓）</span>
                </label>
                <label className="pf-check-row">
                  <input
                    type="checkbox"
                    checked={updateCash}
                    onChange={e => setUpdateCash(e.target.checked)}
                  />
                  <span>同步更新可用现金</span>
                  {updateCash && (
                    <input
                      className="pf-input pf-input-sm"
                      style={{ width: 110 }}
                      type="number"
                      min={0}
                      step={0.01}
                      placeholder="可用现金"
                      value={cashText}
                      onChange={e => setCashText(e.target.value)}
                    />
                  )}
                </label>
              </div>

              <div style={{ display: 'flex', gap: 8 }}>
                <button type="button" className="pf-btn" onClick={onClose}>
                  取消
                </button>
                <button
                  type="button"
                  className="pf-btn pf-btn-primary"
                  disabled={submitting || rows.filter(r => r.selected).length === 0}
                  onClick={handleConfirm}
                >
                  {submitting
                    ? '正在写入云端...'
                    : `确认导入 ${rows.filter(r => r.selected).length} 只持仓`}
                </button>
              </div>
            </div>
          </div>
        )}
      </div>
    </div>
  )
}
