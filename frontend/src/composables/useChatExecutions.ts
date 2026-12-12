import { onScopeDispose, reactive, shallowReactive } from 'vue'
import { fetchExecution } from '../api/assistant'
import { ApiError } from '../api/client'
import type { ChatEvent, ExecutionDone, ExecutionStatus, ExecutionView, TerminalExecutionStatus } from '../types/assistant'

const stageLabels = {
  accepted: '请求已受理',
  planning: '正在分析问题',
  generating: '正在生成回答',
  unknown: '正在处理请求',
} as const

type Stage = keyof typeof stageLabels
interface StageRecord { stage: Stage; seq: number; timestamp: string }

export interface ChatExecution {
  id: string
  conversationId: string
  stages: StageRecord[]
  done: ExecutionDone | null
  snapshot: ExecutionView | null
  streamError: string
  streamErrorCode: string
  unconfirmed: boolean
  expanded: boolean
  loading: boolean
  queryError: string
  clientRequestId?: string
  confirmedStatus?: TerminalExecutionStatus
  recoveryActive: boolean
}

function stageOf(stage: string): Stage {
  return stage === 'accepted' || stage === 'planning' || stage === 'generating' ? stage : 'unknown'
}

export function executionStageLabel(stage: Stage) { return stageLabels[stage] }

export function executionStatus(record: ChatExecution): ExecutionStatus | 'UNCONFIRMED' | null {
  if (record.done?.persisted) return record.done.status
  if (record.confirmedStatus) return record.confirmedStatus
  if (record.snapshot && (record.snapshot.status !== 'RUNNING' || !record.unconfirmed)) return record.snapshot.status
  if (record.unconfirmed) return 'UNCONFIRMED'
  return null
}

export function useChatExecutions() {
  const records = shallowReactive(new Map<string, ChatExecution>())
  const pending = new Map<string, { controller: AbortController; request: Promise<ExecutionView> }>()

  function track(conversationId: string, id: string) {
    const current = records.get(id)
    if (current) return current.conversationId === conversationId ? current : undefined
    const record = reactive<ChatExecution>({
      id, conversationId, stages: [], done: null, snapshot: null, streamError: '', streamErrorCode: '',
      unconfirmed: false, expanded: false, loading: false, queryError: '', recoveryActive: false,
    })
    records.set(id, record)
    return record
  }

  function observe(event: ChatEvent) {
    const record = track(event.conversation_id, event.execution_id)
    if (!record) return
    if (event.event === 'status') {
      const stage = stageOf(event.stage)
      if (record.stages.at(-1)?.stage !== stage) {
        record.stages.push({ stage, seq: event.seq, timestamp: event.timestamp })
      }
    }
    if (event.event === 'error') {
      record.streamError = event.message
      record.streamErrorCode = event.code
    }
    if (event.event === 'done') {
      record.done = event
      record.unconfirmed = !event.persisted
    }
  }

  function read(record: ChatExecution, signal?: AbortSignal) {
    const existing = pending.get(record.id)
    if (existing) return existing.request
    const controller = new AbortController()
    const cancel = () => controller.abort()
    signal?.addEventListener('abort', cancel, { once: true })
    if (signal?.aborted) cancel()
    record.loading = true
    record.queryError = ''
    const request = fetchExecution(record.conversationId, record.id, controller.signal).then((result) => {
      controller.signal.throwIfAborted()
      if (record.clientRequestId && record.clientRequestId !== result.client_request_id) {
        throw new ApiError('protocol', '执行记录与原请求不匹配。')
      }
      const terminal = record.done?.persisted ? record.done
        : record.snapshot?.status !== 'RUNNING' ? record.snapshot : null
      const confirmed = terminal?.status ?? record.confirmedStatus
      if ((confirmed && result.status !== confirmed)
        || (terminal?.assistant_message_id && result.assistant_message_id !== terminal.assistant_message_id)) {
        throw new ApiError('protocol', '本次查询与已确认的执行结果不一致。')
      }
      record.snapshot = result
      record.unconfirmed = false
      return result
    }).catch((error: unknown) => {
      if (!controller.signal.aborted) {
        record.queryError = error instanceof ApiError ? error.message : '暂时无法读取执行详情。'
      }
      throw error
    }).finally(() => {
      signal?.removeEventListener('abort', cancel)
      pending.delete(record.id)
      if (!controller.signal.aborted) record.loading = false
    })
    pending.set(record.id, { controller, request })
    return request
  }

  function query(record: ChatExecution) {
    if (!record.recoveryActive) void read(record).catch(() => undefined)
  }

  function cancelRead(record: ChatExecution) {
    pending.get(record.id)?.controller.abort()
    record.loading = false
  }

  function toggle(record: ChatExecution) {
    record.expanded = !record.expanded
    if (record.expanded && (!record.snapshot || record.unconfirmed) && !record.queryError) void query(record)
  }

  onScopeDispose(() => {
    for (const { controller } of pending.values()) controller.abort()
  })
  return { records, observe, track, query, toggle, read, cancelRead }
}
