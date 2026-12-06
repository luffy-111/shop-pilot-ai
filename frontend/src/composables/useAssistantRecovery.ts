import { onMounted, onScopeDispose, reactive, shallowReactive, watch } from 'vue'
import { conversationApi } from '../api/assistant'
import { ApiError } from '../api/client'
import { useAuthStore } from '../stores/auth'
import type { ExecutionDone, Message, TerminalExecutionStatus } from '../types/assistant'
import { readRecoveryStorage, writeRecoveryStorage, type RecoveryMetadata } from '../utils/recoveryStorage'
import type { useChatExecutions } from './useChatExecutions'

const BACKOFF = [1000, 2000, 3000, 5000, 8000]
const WINDOW_MS = 35_000
const DEADLINE_GRACE_MS = 5_000
const HISTORY_PAGE_LIMIT = 5
const uncertain = '请求执行结果待确认。请刷新会话历史核对，原请求不会自动重发。'
const paused = '执行结果待确认。自动查询已结束，可手动查询执行结果。'
const syncPending = '执行终态已确认，回复同步待确认。'

export interface RecoveryItem extends RecoveryMetadata {
  working: boolean
  message: string
}

interface ConfirmedResult {
  status: TerminalExecutionStatus
  assistantId: string | null
  error: string
}

interface RecoveryOutcome extends ConfirmedResult {
  recovered: boolean
}

function wait(milliseconds: number, signal: AbortSignal) {
  return new Promise<void>((resolve) => {
    if (signal.aborted) { resolve(); return }
    const finish = () => {
      clearTimeout(timer)
      signal.removeEventListener('abort', finish)
      resolve()
    }
    const timer = setTimeout(finish, milliseconds)
    signal.addEventListener('abort', finish, { once: true })
  })
}

function retryable(error: unknown) {
  return error instanceof ApiError && (error.kind === 'network'
    || (error.http != null && [500, 502, 503, 504].includes(error.http.status)))
}

export function executionFromRejection(error: unknown) {
  if (!(error instanceof ApiError) || !error.http || error.code === 'CONVERSATION_BUSY'
    || error.code === 'REQUEST_CONTENT_CONFLICT' || error.kind === 'unauthorized' || error.kind === 'forbidden') return null
  const data = error.http.data
  if (!data || typeof data !== 'object' || !('execution_id' in data)) return null
  return typeof data.execution_id === 'string' && /^[1-9]\d{0,18}$/.test(data.execution_id) ? data.execution_id : null
}

export function knownUnadmitted(error: unknown) {
  return error instanceof ApiError && (error.kind === 'unauthorized' || error.kind === 'forbidden'
    || (error.http?.status != null && [400, 404, 405, 413, 415, 429].includes(error.http.status))
    || error.code === 'CONVERSATION_BUSY' || error.code === 'REQUEST_CONTENT_CONFLICT')
}

export function useAssistantRecovery(
  executions: ReturnType<typeof useChatExecutions>,
  accept: (item: RecoveryItem, outcome: RecoveryOutcome, saved: Message[]) => void,
) {
  const auth = useAuthStore()
  const owner = auth.user && auth.merchant ? { userId: auth.user.id, merchantId: auth.merchant.id } : null
  const isOwner = () => Boolean(owner && auth.authenticated && auth.user?.id === owner.userId && auth.merchant?.id === owner.merchantId)
  const pending = shallowReactive(new Map<string, RecoveryItem>())
  const notices = shallowReactive(new Map<string, string>())
  const jobs = new Map<string, AbortController>()
  let disposed = false

  function persist() {
    if (owner && isOwner()) writeRecoveryStorage(owner, pending.values())
  }

  function isCurrent(item: RecoveryItem) {
    return !disposed && isOwner() && pending.get(item.conversationId) === item
  }

  function add(meta: RecoveryMetadata) {
    const item = reactive<RecoveryItem>({ ...meta, working: false, message: '' })
    pending.set(item.conversationId, item)
    return item
  }

  if (owner && isOwner()) {
    for (const meta of readRecoveryStorage(owner)) {
      const item = add({ ...meta, connection: meta.connection === 'ended' ? 'ended' : 'disconnected' })
      item.message = item.executionId ? '正在确认执行结果。' : uncertain
    }
  }

  function begin(conversationId: string, clientRequestId: string, startedAt: number) {
    if (!isOwner() || pending.has(conversationId)) return null
    notices.delete(conversationId)
    const item = add({ conversationId, clientRequestId, startedAt, connection: 'opening', executionId: null, lastStatus: null })
    persist()
    return item
  }

  function bind(item: RecoveryItem, executionId: string) {
    if (!isCurrent(item) || (item.executionId && item.executionId !== executionId)) return
    const record = executions.track(item.conversationId, executionId)
    if (!record || (record.clientRequestId && record.clientRequestId !== item.clientRequestId)
      || (record.snapshot && record.snapshot.client_request_id !== item.clientRequestId)) return
    record.clientRequestId = item.clientRequestId
    item.executionId = executionId
    persist()
    return record
  }

  function received(item: RecoveryItem, executionId: string) {
    if (item.connection === 'receiving') return
    item.connection = 'receiving'
    bind(item, executionId)
  }

  function remove(item: RecoveryItem) {
    if (!isCurrent(item)) return
    pending.delete(item.conversationId)
    persist()
  }

  async function synchronize(item: RecoveryItem, result: ConfirmedResult, signal: AbortSignal, recovered: boolean) {
    item.message = '执行已完成，正在同步回复。'
    const messages: Message[] = []
    let cursor: string | null = null
    const execution = item.executionId
    for (let page = 0; page < HISTORY_PAGE_LIMIT; page++) {
      const history = await conversationApi.messages(item.conversationId, cursor, signal)
      signal.throwIfAborted()
      if (!isCurrent(item)) return
      messages.push(...history.items.filter((message) => message.execution_id === execution
        && (message.role === 'USER' || (message.role === 'ASSISTANT' && message.id === result.assistantId))))
      const verified = result.assistantId !== null
        && messages.some((message) => message.role === 'ASSISTANT' && message.id === result.assistantId)
      if (verified || (result.assistantId === null && result.status !== 'SUCCEEDED' && result.status !== 'PARTIAL')) {
        accept(item, { ...result, recovered }, messages)
        if (recovered) {
          const message = result.status === 'SUCCEEDED' ? '已恢复回答。' : result.status === 'PARTIAL' ? '已恢复部分回答。'
            : result.status === 'INTERRUPTED' ? '执行已中断。' : '请求执行失败。'
          notices.set(item.conversationId, result.error ? `${message}${result.error}` : message)
        }
        remove(item)
        return
      }
      const next = history.next_before_seq_no
      if (!history.has_more || typeof next !== 'string' || !/^[1-9]\d{0,18}$/.test(next)
        || (cursor && BigInt(next) >= BigInt(cursor))) break
      cursor = next
    }
    item.message = syncPending
  }

  async function run(item: RecoveryItem, confirmed?: ConfirmedResult) {
    if (!item.executionId || !isCurrent(item) || jobs.has(item.conversationId)) return
    const record = bind(item, item.executionId)
    if (!record) { item.message = '执行记录与当前会话不匹配。'; return }
    const controller = new AbortController()
    jobs.set(item.conversationId, controller)
    item.working = true
    record.recoveryActive = true
    const openedAt = Date.now()
    const clientEnd = openedAt + WINDOW_MS
    let latestEnd = clientEnd
    const timeout = setTimeout(() => controller.abort(), WINDOW_MS)
    const stopRead = () => executions.cancelRead(record)
    const hasConfirmedResult = () => Boolean(record.done?.persisted || record.confirmedStatus)
    controller.signal.addEventListener('abort', stopRead, { once: true })
    try {
      if (confirmed) {
        await synchronize(item, confirmed, controller.signal, false)
        return
      }
      for (let attempt = 0; attempt <= BACKOFF.length; attempt++) {
        controller.signal.throwIfAborted()
        try {
          const snapshot = await executions.read(record, controller.signal)
          controller.signal.throwIfAborted()
          if (!isCurrent(item)) return
          item.lastStatus = snapshot.status
          if (snapshot.status !== 'RUNNING') record.confirmedStatus = snapshot.status
          persist()
          if (snapshot.status !== 'RUNNING') {
            await synchronize(item, { status: snapshot.status, assistantId: snapshot.assistant_message_id,
              error: snapshot.error_message ?? '' }, controller.signal, true)
            return
          }
          latestEnd = Math.min(clientEnd, Date.parse(snapshot.deadline_at) + DEADLINE_GRACE_MS)
          item.message = '任务仍在处理中。'
        } catch (error) {
          controller.signal.throwIfAborted()
          if (!isCurrent(item)) return
          if (hasConfirmedResult() && retryable(error)) {
            item.message = syncPending
          } else if (hasConfirmedResult()) {
            item.message = `${syncPending}${error instanceof ApiError ? error.message : ''}`
            return
          } else if (!retryable(error)) {
            item.message = error instanceof ApiError ? `暂时无法获取执行状态。${error.message}` : '暂时无法获取执行状态。'
            return
          } else {
            item.message = '暂时无法获取执行状态，正在重试。'
          }
        }
        const delay = BACKOFF[attempt]
        if (delay === undefined || Date.now() + delay >= latestEnd) break
        await wait(delay, controller.signal)
      }
      item.message = hasConfirmedResult() ? syncPending : record.snapshot?.status === 'RUNNING' && !record.unconfirmed
        ? '任务仍在处理中，自动查询已暂停。可手动查询执行结果。' : paused
    } catch {
      if (isCurrent(item)) item.message = hasConfirmedResult() ? syncPending : paused
    } finally {
      clearTimeout(timeout)
      controller.signal.removeEventListener('abort', stopRead)
      jobs.delete(item.conversationId)
      record.recoveryActive = false
      item.working = false
    }
  }

  function disconnected(item: RecoveryItem, message = '连接中断，正在确认执行结果。') {
    if (!isCurrent(item)) return
    item.connection = 'disconnected'
    const record = item.executionId ? executions.records.get(item.executionId) : undefined
    if (record) record.unconfirmed = true
    item.message = item.executionId ? message : uncertain
    persist()
    if (item.executionId) void run(item)
  }

  function finished(item: RecoveryItem, done: ExecutionDone, error: string) {
    if (!isCurrent(item)) return
    item.connection = 'ended'
    if (done.persisted) item.lastStatus = done.status
    persist()
    if (done.persisted) return run(item, { status: done.status, assistantId: done.assistant_message_id, error })
    item.message = '执行结果待确认，正在查询。'
    void run(item)
  }

  function dismiss(item: RecoveryItem) {
    if (!item.working && isCurrent(item)) remove(item)
  }

  function cancel() {
    for (const controller of jobs.values()) controller.abort()
  }

  watch(isOwner, (matches) => { if (!matches) cancel() }, { flush: 'sync' })
  onMounted(() => {
    for (const item of pending.values()) if (item.executionId) void run(item)
  })
  onScopeDispose(() => {
    disposed = true
    cancel()
    for (const item of pending.values()) {
      if (item.connection === 'opening' || item.connection === 'receiving') item.connection = 'disconnected'
    }
    persist()
  })
  return { pending, notices, begin, received, bind, finished, disconnected, remove, run, dismiss }
}
