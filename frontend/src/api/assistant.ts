import { ApiError, apiEventStream, apiRequest } from './client'
import { createSseParser, type SseFrame } from './sse'
import type { Page } from '../types/commerce'
import { terminalExecutionStatuses } from '../types/assistant'
import type { ChatEvent, ChatRequest, Conversation, ExecutionView, MessageHistory } from '../types/assistant'

const PAGE_SIZE = 20
export const conversationApi = {
  list: (page: number, signal: AbortSignal) => apiRequest<Page<Conversation>>(
    `/v1/conversations?page=${page}&page_size=${PAGE_SIZE}`, { signal },
  ),
  create: (signal: AbortSignal) => apiRequest<Conversation>('/v1/conversations', {
    method: 'POST', body: { title: null }, signal,
  }),
  messages: (conversationId: string, cursor: string | null, signal: AbortSignal) => {
    const query = new URLSearchParams({ page_size: String(PAGE_SIZE) })
    if (cursor) query.set('before_seq_no', cursor)
    return apiRequest<MessageHistory>(`/v1/conversations/${encodeURIComponent(conversationId)}/messages?${query}`, { signal })
  },
}

const isId = (value: unknown): value is string => typeof value === 'string' && /^[1-9]\d*$/.test(value)
const isCounter = (value: unknown) => value === null || (typeof value === 'string' && /^\d+$/.test(value))
const protocolFailure = () => new ApiError('protocol', '收到无法识别的对话事件。')
const terminalStates = new Set<string>(terminalExecutionStatuses)
const isTime = (value: unknown): value is string =>
  typeof value === 'string' && Number.isFinite(Date.parse(value))
const textOrNull = (value: unknown) => value === null || typeof value === 'string'

export async function fetchExecution(conversationId: string, executionId: string, signal: AbortSignal) {
  const result = await apiRequest<ExecutionView>(`/v1/agent-executions/${encodeURIComponent(executionId)}`, { signal })
  if (!result || result.id !== executionId || result.conversation_id !== conversationId
    || (result.status !== 'RUNNING' && !terminalStates.has(result.status))
    || typeof result.client_request_id !== 'string' || !isTime(result.started_at) || !isTime(result.deadline_at)
    || (result.finished_at !== null && !isTime(result.finished_at))
    || !isCounter(result.duration_ms) || !isCounter(result.prompt_tokens) || !isCounter(result.completion_tokens)
    || (result.assistant_message_id !== null && !isId(result.assistant_message_id))
    || !textOrNull(result.error_code) || !textOrNull(result.error_message)) {
    throw new ApiError('protocol', '执行详情与当前会话不匹配或格式无效。')
  }
  return result
}

function decodeChatEvent(frame: SseFrame): ChatEvent {
  let fields: Record<string, unknown>
  try {
    const value: unknown = JSON.parse(frame.data)
    if (!value || typeof value !== 'object' || Array.isArray(value)) throw protocolFailure()
    fields = value as Record<string, unknown>
  } catch { throw protocolFailure() }
  if (typeof fields.requestId !== 'string' || !fields.requestId
    || !isId(fields.execution_id) || !isId(fields.conversation_id)
    || typeof fields.seq !== 'number' || !Number.isSafeInteger(fields.seq) || fields.seq < 1
    || !isTime(fields.timestamp)) throw protocolFailure()

  const header = { requestId: fields.requestId, execution_id: fields.execution_id,
    conversation_id: fields.conversation_id, seq: fields.seq, timestamp: fields.timestamp }
  switch (frame.event) {
    case 'status':
      if (typeof fields.stage === 'string' && typeof fields.message === 'string') {
        return { ...header, event: 'status', stage: fields.stage, message: fields.message }
      }
      break
    case 'delta':
      if (typeof fields.text === 'string') return { ...header, event: 'delta', text: fields.text }
      break
    case 'sources':
      if (Array.isArray(fields.items) && fields.items.every((item) =>
        item && isId(item.document_id) && typeof item.chunk_id === 'string' && typeof item.original_filename === 'string'
        && (item.page === null || (Number.isSafeInteger(item.page) && item.page > 0))
        && (item.heading === null || typeof item.heading === 'string'))) {
        return { ...header, event: 'sources', items: fields.items }
      }
      break
    case 'error':
      if (typeof fields.code === 'string' && typeof fields.message === 'string' && typeof fields.retryable === 'boolean') {
        return { ...header, event: 'error', code: fields.code, message: fields.message, retryable: fields.retryable }
      }
      break
    case 'done':
      if (typeof fields.status === 'string' && terminalStates.has(fields.status) && typeof fields.persisted === 'boolean'
        && (fields.assistant_message_id === null || isId(fields.assistant_message_id))
        && isCounter(fields.duration_ms) && isCounter(fields.prompt_tokens) && isCounter(fields.completion_tokens)
        && (fields.status !== 'SUCCEEDED' || (fields.persisted && fields.assistant_message_id !== null))) {
        return { ...header, event: 'done', status: fields.status, persisted: fields.persisted,
          assistant_message_id: fields.assistant_message_id, duration_ms: fields.duration_ms,
          prompt_tokens: fields.prompt_tokens, completion_tokens: fields.completion_tokens } as ChatEvent
      }
  }
  throw protocolFailure()
}

export async function streamChat(body: ChatRequest, signal: AbortSignal, receive: (event: ChatEvent) => void) {
  const stream = await apiEventStream('/v1/chat/stream', body, signal)
  const reader = stream.getReader()
  const parser = createSseParser()
  let seq = 0
  let sawError = false
  let identity: { execution: string; request: string } | undefined
  type Done = Extract<ChatEvent, { event: 'done' }>

  function dispatch(frames: SseFrame[]): Done | null {
    for (const frame of frames) {
      const event = decodeChatEvent(frame)
      if (event.conversation_id !== body.conversation_id) throw protocolFailure()
      if (!identity) {
        if (event.seq !== 1 || event.event !== 'status' || event.stage !== 'accepted') throw protocolFailure()
        identity = { execution: event.execution_id, request: event.requestId }
      }
      if (identity.execution !== event.execution_id || identity.request !== event.requestId) throw protocolFailure()
      if (event.seq <= seq) continue
      if (event.seq !== seq + 1) throw protocolFailure()
      seq = event.seq
      if (event.event === 'error') sawError = true
      if (event.event === 'done' && event.status === 'SUCCEEDED' && sawError) throw protocolFailure()
      receive(event)
      if (event.event === 'done') return event
    }
    return null
  }

  try {
    while (!signal.aborted) {
      const chunk = await reader.read()
      const terminal = dispatch(chunk.done ? parser.finish() : parser.push(chunk.value))
      if (terminal) return terminal
      if (chunk.done) break
    }
    throw new ApiError('network', '连接已中断，未收到回复结束确认。')
  } catch (error) {
    if (signal.aborted || error instanceof ApiError) throw error
    throw new ApiError('network', '对话连接异常，未收到回复结束确认。')
  } finally {
    // 客户端结束读取只释放浏览器资源，不代表后端执行被取消。
    void reader.cancel().catch(() => undefined)
    reader.releaseLock()
  }
}
