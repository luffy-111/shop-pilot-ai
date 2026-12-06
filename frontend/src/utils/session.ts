const SESSION_KEY = 'shoppilot.merchant.session'

export function readSessionToken(): string | null {
  try {
    const token = sessionStorage.getItem(SESSION_KEY)
    return token && isBearerToken(token) ? token : null
  } catch {
    return null
  }
}

export function writeSessionToken(token: string | null) {
  try {
    if (token) sessionStorage.setItem(SESSION_KEY, token)
    else sessionStorage.removeItem(SESSION_KEY)
  } catch {
    // 浏览器禁用存储时，当前页面仍可使用内存会话。
  }
}

export function isBearerToken(value: unknown): value is string {
  return typeof value === 'string' && /^[A-Za-z0-9_-]{43}$/.test(value)
}
