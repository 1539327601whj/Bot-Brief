/**
 * 仅放行 http: / https: 协议的外部链接，阻断 javascript: / data: / vbscript: 等 XSS 向量。
 */
export function safeHttpUrl(raw?: string | null): string | null {
  if (!raw) return null
  const trimmed = raw.trim()
  if (!trimmed) return null
  try {
    const parsed = new URL(trimmed)
    if (parsed.protocol === 'http:' || parsed.protocol === 'https:') {
      return parsed.href
    }
    return null
  } catch {
    return null
  }
}
