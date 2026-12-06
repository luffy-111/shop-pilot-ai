import { ApiError, apiRequest } from './client'
import type { Page, PageQuery } from '../types/commerce'
import type { KnowledgeDocument, KnowledgeFilters } from '../types/knowledge'

const path = '/v1/knowledge/documents'
const writeTimeout = 150_000
const documentPath = (id: string) => `${path}/${encodeURIComponent(id)}` as const
const isId = (value: unknown): value is string => typeof value === 'string' && /^[1-9]\d{0,18}$/.test(value)
const isAttempt = (value: number) => Number.isInteger(value) && value > 0 && value <= 4294967295
const protocolError = () => new ApiError('protocol', '服务返回的文档信息不完整，请刷新后再试。')

function valid(document: KnowledgeDocument) {
  return document && isId(document.id) && typeof document.original_filename === 'string'
    && (document.file_type === 'PDF' || document.file_type === 'MARKDOWN')
    && typeof document.file_size === 'string' && /^\d+$/.test(document.file_size)
    && ['PROCESSING', 'READY', 'FAILED'].includes(document.index_status) && isAttempt(document.index_attempt)
    && (document.chunk_count === null || (Number.isSafeInteger(document.chunk_count) && document.chunk_count >= 0))
    && Number.isFinite(Date.parse(document.created_at)) && Number.isFinite(Date.parse(document.updated_at))
}

async function checked(request: Promise<KnowledgeDocument>, id?: string) {
  const document = await request
  if (!valid(document) || (id && document.id !== id)) throw protocolError()
  return document
}

export const knowledgeApi = {
  async list(query: PageQuery & KnowledgeFilters, signal: AbortSignal) {
    const params = new URLSearchParams({ page: String(query.page), page_size: String(query.page_size) })
    if (query.keyword) params.set('keyword', query.keyword)
    if (query.index_status) params.set('index_status', query.index_status)
    const result = await apiRequest<Page<KnowledgeDocument>>(`${path}?${params}`, { signal })
    if (!Array.isArray(result?.items) || typeof result.total !== 'string' || !/^\d+$/.test(result.total)
      || !result.items.every(valid)) throw protocolError()
    return result
  },
  detail: (id: string, signal: AbortSignal) =>
    checked(apiRequest<KnowledgeDocument>(documentPath(id), { signal }), id),
  upload(file: File, signal: AbortSignal) {
    const body = new FormData()
    body.append('file', file)
    return checked(apiRequest<KnowledgeDocument>(path, { method: 'POST', body, signal, timeoutMs: writeTimeout }))
  },
  reindex: (id: string, attempt: number, signal: AbortSignal) =>
    checked(apiRequest<KnowledgeDocument>(`${documentPath(id)}/reindex`, {
      method: 'POST', body: { expected_index_attempt: attempt }, signal, timeoutMs: writeTimeout,
    }), id),
}

export function savedFailureId(error: unknown) {
  if (!(error instanceof ApiError)) return null
  const data = error.http?.data as { document_id?: unknown; index_status?: unknown; index_attempt?: unknown } | null
  return data?.index_status === 'FAILED' && isId(data.document_id)
    && typeof data.index_attempt === 'number' && isAttempt(data.index_attempt) ? data.document_id : null
}
