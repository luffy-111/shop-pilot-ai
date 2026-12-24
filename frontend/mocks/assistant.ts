import { randomUUID } from 'node:crypto'
import type { IncomingMessage, ServerResponse } from 'node:http'
import { setTimeout as wait } from 'node:timers/promises'
import type { ChatSource, Conversation, ExecutionView, Message } from '../src/types/assistant'

type Reply = (response: ServerResponse, status: number, code: string, message: string, data?: unknown) => void
type History = { conversation: Conversation; messages: Message[]; executions: ExecutionView[] }
const time = '2026-12-05T07:20:00.000Z'
const savedSource: ChatSource = {
  document_id: '910', chunk_id: 'mock-history', original_filename: '演示经营说明.pdf', page: 4, heading: '统计口径',
}
const liveSource: ChatSource = {
  document_id: '911', chunk_id: 'mock-live', original_filename: '演示指标手册.md', page: null, heading: '销售数据',
}

function runningExecution(id: string, conversation: string, request: string, started: string): ExecutionView {
  return {
    id, conversation_id: conversation, client_request_id: request, status: 'RUNNING', started_at: started,
    deadline_at: new Date(Date.parse(started) + 180_000).toISOString(), finished_at: null,
    duration_ms: null, prompt_tokens: null, completion_tokens: null, assistant_message_id: null,
    error_code: null, error_message: null,
  }
}

function sample(id: string, title: string, question: string, reply: string, created = time): History {
  return {
    conversation: { id, title, created_at: created, updated_at: created },
    messages: [
      { id: id + '1', seq_no: '1', execution_id: id, role: 'USER', content: question, status: 'COMPLETE', sources: null, created_at: created },
      { id: id + '2', seq_no: '2', execution_id: id, role: 'ASSISTANT', content: reply, status: 'COMPLETE',
        sources: id === '301' ? [savedSource, savedSource] : null, created_at: created },
    ],
    executions: [{ ...runningExecution(id, id, 'demo-history-' + id, created), status: 'SUCCEEDED',
      finished_at: new Date(Date.parse(created) + 1250).toISOString(), assistant_message_id: id + '2',
      duration_ms: id === '301' ? '1250' : null, prompt_tokens: id === '301' ? '120' : null,
      completion_tokens: id === '301' ? '31' : null }],
  }
}

async function readQuestion(req: IncomingMessage) {
  let raw = ''
  req.setEncoding('utf8')
  for await (const chunk of req) {
    raw += chunk
    if (raw.length > 100_000) return null
  }
  try { return JSON.parse(raw) as Record<string, unknown> | null } catch { return null }
}

export function mockAssistant(reply: Reply, onChatStart?: (token: string) => void) {
  const sessions = new Map<string, History[]>()
  let conversationId = 310
  let executionId = 810
  let messageId = 9000
  const missing = (res: ServerResponse) => reply(res, 404, 'RESOURCE_NOT_FOUND', '会话不存在')
  const invalid = (res: ServerResponse) => reply(res, 400, 'PARAM_INVALID', '请求参数不正确')

  async function handle(req: IncomingMessage, res: ServerResponse, url: URL, token: string) {
    const { pathname, searchParams } = url
    const executionMatch = /^\/api\/v1\/agent-executions\/([1-9]\d*)$/.exec(pathname)
    if (pathname !== '/api/v1/conversations' && pathname !== '/api/v1/chat/stream'
      && !executionMatch && !/^\/api\/v1\/conversations\/[1-9]\d*\/messages$/.test(pathname)) return false
    if (!sessions.has(token)) {
      sessions.set(token, [
        sample('301', '销售统计演示', '最近七天销售额是多少？', '**历史演示回复**：这是本地会话夹具。'),
        sample('302', '订单口径演示', '销售额包含退款吗？', '另一会话的历史说明。', '2026-12-05T07:10:00.000Z'),
      ])
    }
    const entries = sessions.get(token)!
    if (executionMatch && req.method === 'GET') {
      const execution = entries.flatMap((entry) => entry.executions).find((item) => item.id === executionMatch[1])
      if (execution) reply(res, 200, 'OK', '成功', execution)
      else reply(res, 404, 'RESOURCE_NOT_FOUND', '执行记录不存在')
      return true
    }
    if (pathname === '/api/v1/conversations') {
      if (req.method === 'POST') {
        const data = await readQuestion(req)
        if (!data || (data.title !== null && typeof data.title !== 'string')) { invalid(res); return true }
        const now = new Date().toISOString()
        const conversation = { id: String(++conversationId), title: data.title, created_at: now, updated_at: now }
        entries.unshift({ conversation, messages: [], executions: [] })
        reply(res, 201, 'OK', '成功', conversation)
        return true
      }
      if (req.method === 'GET') {
        const page = Number(searchParams.get('page') ?? '1')
        const size = Number(searchParams.get('page_size') ?? '20')
        const items = entries.map((entry) => entry.conversation).sort((a, b) =>
          b.updated_at.localeCompare(a.updated_at) || Number(b.id) - Number(a.id))
        reply(res, 200, 'OK', '成功', { items: items.slice((page - 1) * size, page * size), page, page_size: size, total: String(items.length) })
        return true
      }
    }
    if (pathname.endsWith('/messages') && req.method === 'GET') {
      const entry = entries.find((item) => item.conversation.id === pathname.split('/')[4])
      if (!entry) { missing(res); return true }
      const size = Number(searchParams.get('page_size') ?? '20')
      const cursor = searchParams.get('before_seq_no')
      const candidates = entry.messages.filter((message) => !cursor || BigInt(message.seq_no) < BigInt(cursor))
      const items = candidates.slice(-size)
      const hasMore = candidates.length > items.length
      reply(res, 200, 'OK', '成功', { items, page_size: size, has_more: hasMore, next_before_seq_no: hasMore ? items[0].seq_no : null })
      return true
    }
    if (pathname === '/api/v1/chat/stream' && req.method === 'POST') {
      const data = await readQuestion(req)
      if (!data || typeof data.content !== 'string' || !data.content.trim()
        || Buffer.byteLength(data.content) > 16_384 || typeof data.client_request_id !== 'string') { invalid(res); return true }
      const entry = entries.find((item) => item.conversation.id === data.conversation_id)
      if (!entry) { missing(res); return true }
      onChatStart?.(token)

      const execution = String(++executionId)
      const requestId = randomUUID()
      const now = new Date().toISOString()
      const executionRow = runningExecution(execution, entry.conversation.id, data.client_request_id, now)
      entry.executions.push(executionRow)
      const save = (role: Message['role'], content: string, sources: ChatSource[] | null = null) => {
        const message: Message = { id: String(++messageId), execution_id: execution, seq_no: String(entry.messages.length + 1),
          role, content, status: 'COMPLETE', sources, created_at: new Date().toISOString() }
        entry.messages.push(message)
        entry.conversation.updated_at = message.created_at
        return message
      }
      save('USER', data.content)
      let seq = 0
      const frame = (name: string, fields: object, newline = '\n') =>
        `event: ${name}${newline}data: ${JSON.stringify({ requestId, execution_id: execution,
          conversation_id: entry.conversation.id, seq: ++seq, timestamp: now, ...fields })}${newline}${newline}`
      res.writeHead(200, { 'Content-Type': 'text/event-stream;charset=utf-8', 'Cache-Control': 'no-cache' })
      res.write(': heartbeat\r\n\r\n' + frame('status', { stage: 'accepted', message: '执行已登记，上游流已建立' }, '\r\n')
        + frame('status', { stage: 'planning', message: '正在分析' })
        + frame('status', { stage: 'generating', message: '正在生成' })
        + frame('sources', { items: [liveSource, liveSource] }))
      const first = '这是本地演示回复。'
      const second = '\n\n**连接已完成。** 此回答用于验证消息流和历史同步。'
      const chunk = Buffer.from(frame('delta', { text: first }, '\r\n'))
      const cut = chunk.indexOf(Buffer.from('演')) + 1
      res.write(chunk.subarray(0, cut))
      await wait(40)
      if (res.destroyed) return true
      res.write(chunk.subarray(cut))
      await wait(650)
      if (res.destroyed) return true
      const last = save('ASSISTANT', first + second, [liveSource, liveSource])
      Object.assign(executionRow, { status: 'SUCCEEDED', finished_at: last.created_at, duration_ms: '690',
        assistant_message_id: last.id, prompt_tokens: '126', completion_tokens: '22' } satisfies Partial<ExecutionView>)
      res.end(frame('delta', { text: second }) + frame('done', {
        status: 'SUCCEEDED', persisted: true, assistant_message_id: last.id,
        duration_ms: '690', prompt_tokens: '126', completion_tokens: '22',
      }))
      return true
    }
    return false
  }

  return { handle, clear: (token: string) => sessions.delete(token) }
}
