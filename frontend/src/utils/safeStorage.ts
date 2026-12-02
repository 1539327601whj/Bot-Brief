/**
 * 容错 localStorage 封装：防止隐私模式、存储配额满或损坏 JSON 导致整站白屏崩溃。
 */
export function safeGetItem(key: string): string | null {
  try {
    return window.localStorage.getItem(key)
  } catch {
    return null
  }
}

export function safeSetItem(key: string, value: string): boolean {
  try {
    window.localStorage.setItem(key, value)
    return true
  } catch {
    return false
  }
}

export function safeRemoveItem(key: string): void {
  try {
    window.localStorage.removeItem(key)
  } catch {
    // 隐私模式或禁用存储时忽略
  }
}

export function safeGetJson<T>(key: string): T | null {
  const raw = safeGetItem(key)
  if (!raw) return null
  try {
    return JSON.parse(raw) as T
  } catch {
    safeRemoveItem(key)
    return null
  }
}
