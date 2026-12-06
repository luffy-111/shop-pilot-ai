import type { IncomingMessage, ServerResponse } from 'node:http'
import type { KnowledgeDocument } from '../src/types/knowledge'

type Reply = (res: ServerResponse, status: number, code: string, message: string, data?: unknown) => void
const path = '/api/v1/knowledge/documents'
const maxBytes = 10 * 1024 * 1024
const time = '2026-12-05T03:20:00.000Z'

function sample(id: string, name: string): KnowledgeDocument {
  return { id, original_filename: name, file_type: name.toLowerCase().endsWith('.pdf') ? 'PDF' : 'MARKDOWN',
    file_size: '1536', index_status: 'READY', index_attempt: 1, chunk_count: 3, created_at: time,
    updated_at: time, index_started_at: time, index_deadline_at: '2026-12-05T03:22:00.000Z',
    index_finished_at: time, error_code: null, error_message: null }
}

async function read(req: IncomingMessage, limit: number) {
  const chunks: Buffer[] = []
  let size = 0
  for await (const chunk of req) {
    size += chunk.length
    if (size > limit) return null
    chunks.push(chunk)
  }
  return Buffer.concat(chunks)
}

export function mockKnowledge(reply: Reply) {
  const sessions = new Map<string, KnowledgeDocument[]>()
  function records(token: string) {
    if (!sessions.has(token)) sessions.set(token, [
      sample('710', '演示售后服务规则.pdf'),
      { ...sample('709', '演示门店标签.md'), index_status: 'FAILED', chunk_count: null,
        error_code: 'INDEX_FAILED', error_message: '文档索引失败' },
      ...Array.from({ length: 9 }, (_, index) => sample(String(708 - index), `演示商品资料-${index + 1}.md`)),
    ])
    return sessions.get(token)!
  }

  async function handle(req: IncomingMessage, res: ServerResponse, url: URL, token: string) {
    const pathname = url.pathname
    if (pathname !== path && !pathname.startsWith(path + '/')) return false
    const items = records(token)
    if (pathname === path && req.method === 'GET') {
      const status = url.searchParams.get('index_status')
      const keyword = url.searchParams.get('keyword')?.toLowerCase()
      const page = Number(url.searchParams.get('page') ?? 1)
      const page_size = Number(url.searchParams.get('page_size') ?? 20)
      const filtered = items.filter((item) => (!status || status === item.index_status)
        && (!keyword || item.original_filename.toLowerCase().includes(keyword)))
      reply(res, 200, 'OK', '成功', { items: filtered.slice((page - 1) * page_size, page * page_size),
        page, page_size, total: String(filtered.length) })
    } else if (pathname === path && req.method === 'POST') {
      const raw = await read(req, maxBytes + 65_536)
      if (!raw) { reply(res, 413, 'FILE_TOO_LARGE', '文件超出限制'); return true }
      const contentType = req.headers['content-type'] ?? ''
      const parts = await new Request('http://mock.invalid', { method: 'POST', headers: { 'Content-Type': contentType },
        body: new Uint8Array(raw) }).formData().catch(() => null)
      const file = parts?.get('file')
      if (!parts || [...parts].length !== 1 || !file || typeof file === 'string') {
        reply(res, 400, 'PARAM_INVALID', '请选择一个文件')
      } else if (file.size > maxBytes) {
        reply(res, 413, 'FILE_TOO_LARGE', '文件超出限制')
      } else if (!/\.(md|pdf)$/i.test(file.name)) {
        reply(res, 415, 'FILE_TYPE_UNSUPPORTED', '文档格式不受支持')
      } else if (!file.size) {
        reply(res, 422, 'DOCUMENT_NO_TEXT', '文件为空')
      } else {
        const now = new Date().toISOString()
        const saved = { ...sample(String(Number(items[0].id) + 1), file.name), file_size: String(file.size),
          created_at: now, updated_at: now, index_started_at: now, index_finished_at: now,
          index_deadline_at: new Date(Date.now() + 120_000).toISOString() }
        items.unshift(saved)
        reply(res, 201, 'OK', '成功', saved)
      }
    } else {
      const match = /^\/(\d+)(\/reindex)?$/.exec(pathname.slice(path.length))
      const item = match && items.find(({ id }) => id === match[1])
      if (item && !match[2] && req.method === 'GET') {
        reply(res, 200, 'OK', '成功', item)
      } else if (item && match[2] && req.method === 'POST') {
        const raw = await read(req, 4096)
        const body = raw ? JSON.parse(raw.toString('utf8')) : null
        if (item.index_attempt !== body?.expected_index_attempt) {
          reply(res, 409, 'INDEX_ATTEMPT_CONFLICT', '索引尝试号不匹配')
        } else if (item.index_status !== 'FAILED') {
          reply(res, 409, 'DOCUMENT_STATE_CONFLICT', '文档状态不支持重试')
        } else {
          const now = new Date().toISOString()
          Object.assign(item, { index_status: 'READY', index_attempt: item.index_attempt + 1, chunk_count: 3,
            error_code: null, error_message: null, index_started_at: now, index_finished_at: now, updated_at: now,
            index_deadline_at: new Date(Date.now() + 120_000).toISOString() })
          reply(res, 200, 'OK', '成功', item)
        }
      } else {
        reply(res, 404, 'RESOURCE_NOT_FOUND', '文档不可访问')
      }
    }
    return true
  }
  return { handle, clear: (token: string) => sessions.delete(token) }
}
