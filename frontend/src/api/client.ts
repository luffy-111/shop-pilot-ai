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
    public readonly http?: { status: number; data?: unknown },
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
  timeoutMs?: number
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

async function request(path: `/${string}`, options: RequestOptions, accept: string, signal?: AbortSignal) {
  const token = options.anonymous ? null : readToken()
  if (!options.anonymous && !token) {
    throw new ApiError('unauthorized', '请先登录。')
  }
  const headers = new Headers({ Accept: accept })
  if (token) headers.set('Authorization', `Bearer ${token}`)
  const multipart = options.body instanceof FormData
  if (options.body !== undefined && !multipart) headers.set('Content-Type', 'application/json')

  try {
    const response = await fetch(API_BASE + path, {
      method: options.method ?? 'GET',
      headers,
      body: multipart ? options.body as FormData : JSON.stringify(options.body),
      signal,
      cache: 'no-store',
      redirect: 'error',
    })
    return { response, token }
  } catch (error) {
    if (options.signal?.aborted) throw error
    throw new ApiError('network', '暂时无法连接服务，请检查网络后重试。')
  }
}

async function readEnvelope(response: Response, token: string | null): Promise<Envelope> {
  const envelope = parseEnvelope(await response.json().catch(() => null))
  const http = { status: response.status, data: envelope?.data }
  if (response.status === 401 || envelope?.code === 'AUTH_REQUIRED') {
    if (token) onUnauthorized(token)
    throw new ApiError('unauthorized', token ? '登录已失效，请重新登录。' : envelope?.message || '用户名或密码错误。',
      envelope?.code, envelope?.requestId, http)
  }
  if (response.status === 403 || envelope?.code === 'MERCHANT_SCOPE_REQUIRED') {
    throw new ApiError('forbidden', envelope?.message || '当前账号无权访问此内容。',
      envelope?.code, envelope?.requestId, http)
  }
  if (!envelope) {
    throw new ApiError('protocol', '服务返回了无法读取的响应，请稍后重试。', undefined, undefined, http)
  }
  if (!response.ok || envelope.code !== 'OK') {
    throw new ApiError('business', envelope.message || '操作未完成，请稍后重试。', envelope.code, envelope.requestId, http)
  }
  return envelope
}

export async function apiRequest<T>(path: `/${string}`, options: RequestOptions = {}): Promise<T> {
  const timeout = AbortSignal.timeout(options.timeoutMs ?? 12_000)
  const signal = options.signal ? AbortSignal.any([timeout, options.signal]) : timeout
  const { response, token } = await request(path, options, 'application/json', signal)
  return (await readEnvelope(response, token)).data as T
}

export async function apiEventStream(path: `/${string}`, body: unknown, signal: AbortSignal) {
  // 对话受服务端执行截止时间约束，不使用短 JSON 请求的 12 秒超时截断长流。
  const { response, token } = await request(path, { method: 'POST', body, signal }, 'text/event-stream', signal)
  const contentType = response.headers.get('Content-Type')?.split(';', 1)[0]?.trim().toLowerCase()
  if (!response.ok || contentType !== 'text/event-stream') {
    await readEnvelope(response, token)
    throw new ApiError('protocol', '服务未返回对话流。')
  }
  if (!response.body) throw new ApiError('protocol', '对话流没有可读内容。')
  return response.body
}
