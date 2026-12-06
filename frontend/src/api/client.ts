type ErrorKind = 'unauthorized' | 'forbidden' | 'business' | 'network' | 'protocol'

interface Envelope {
  code: string
  message: string
  data: unknown
  requestId?: string
}

export class ApiError extends Error {
  constructor(
    public readonly kind: ErrorKind,
    message: string,
    public readonly code?: string,
    public readonly requestId?: string,
  ) {
    super(message)
    this.name = 'ApiError'
  }
}

const API_BASE = '/api'
let readToken: () => string | null = () => null
let onUnauthorized: (token: string) => void = () => undefined

export function bindApiSession(read: typeof readToken, invalidate: typeof onUnauthorized) {
  readToken = read
  onUnauthorized = invalidate
}

interface RequestOptions {
  method?: 'GET' | 'POST'
  body?: unknown
  anonymous?: boolean
  signal?: AbortSignal
}

function parseEnvelope(value: unknown): Envelope | null {
  if (typeof value !== 'object' || value === null) return null
  const fields = value as Partial<Envelope>
  if (typeof fields.code !== 'string' || typeof fields.message !== 'string' || !('data' in fields)) {
    return null
  }
  return { code: fields.code, message: fields.message, data: fields.data,
    requestId: typeof fields.requestId === 'string' ? fields.requestId : undefined }
}

export async function apiRequest<T>(path: `/${string}`, options: RequestOptions = {}): Promise<T> {
  const token = options.anonymous ? null : readToken()
  if (!options.anonymous && !token) {
    throw new ApiError('unauthorized', '请先登录。')
  }
  const headers = new Headers({ Accept: 'application/json' })
  if (token) headers.set('Authorization', `Bearer ${token}`)
  if (options.body !== undefined) headers.set('Content-Type', 'application/json')

  let response: Response
  try {
    const timeout = AbortSignal.timeout(12_000)
    response = await fetch(API_BASE + path, {
      method: options.method ?? 'GET',
      headers,
      body: options.body === undefined ? undefined : JSON.stringify(options.body),
      signal: options.signal ? AbortSignal.any([timeout, options.signal]) : timeout,
      cache: 'no-store',
      redirect: 'error',
    })
  } catch {
    throw new ApiError('network', '暂时无法连接服务，请检查网络后重试。')
  }

  const envelope = parseEnvelope(await response.json().catch(() => null))
  if (response.status === 401 || envelope?.code === 'AUTH_REQUIRED') {
    if (token) onUnauthorized(token)
    throw new ApiError('unauthorized', token ? '登录已失效，请重新登录。' : envelope?.message || '用户名或密码错误。',
      envelope?.code, envelope?.requestId)
  }
  if (response.status === 403 || envelope?.code === 'MERCHANT_SCOPE_REQUIRED') {
    throw new ApiError('forbidden', envelope?.message || '当前账号无权访问此内容。',
      envelope?.code, envelope?.requestId)
  }
  if (!envelope) {
    throw new ApiError('protocol', '服务返回了无法读取的响应，请稍后重试。')
  }
  if (!response.ok || envelope.code !== 'OK') {
    throw new ApiError('business', envelope.message || '操作未完成，请稍后重试。', envelope.code, envelope.requestId)
  }
  return envelope.data as T
}
