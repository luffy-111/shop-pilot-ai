import { computed, onMounted, onScopeDispose, reactive, shallowReactive, shallowRef } from 'vue'
import { conversationApi, streamChat } from '../api/assistant'
import { ApiError } from '../api/client'
import { useAuthStore } from '../stores/auth'
import type { Page } from '../types/commerce'
import type { ChatSource, Conversation, Message, MessageHistory } from '../types/assistant'
import { executionFromRejection, knownUnadmitted, useAssistantRecovery } from './useAssistantRecovery'
import { useChatExecutions } from './useChatExecutions'
import { refreshDemoQuota } from './useDemoQuota'
import { useResource } from './useResource'

interface LocalTurn {
  clientRequestId: string
  question: string
  sentAt: string
  replyAt: string | null
  text: string
  sources: ChatSource[]
  executionId: string | null
  assistantId: string | null
  phase: 'sending' | 'streaming' | 'complete' | 'failed' | 'unconfirmed'
  error: string
  errorCode: string
}

function mergeMessages(previous: Message[], received: Message[]) {
  return [...new Map([...previous, ...received].map((message) => [message.id, message])).values()]
    .sort((a, b) => BigInt(a.seq_no) === BigInt(b.seq_no) ? 0 : BigInt(a.seq_no) < BigInt(b.seq_no) ? -1 : 1)
}

export const QUESTION_LIMIT = 16 * 1024

export function useAssistant() {
  const auth = useAuthStore()
  const listing = useResource<Page<Conversation>>()
  const creation = useResource<Conversation>()
  const history = useResource<MessageHistory>()
  const executions = useChatExecutions()
  const conversations = shallowRef<Conversation[]>([])
  const selected = shallowRef<Conversation | null>(null)
  const messages = shallowRef<Message[]>([])
  const before = shallowRef<string | null>(null)
  const drafts = reactive(new Map<string, string>())
  const turns = shallowReactive(new Map<string, LocalTurn>())
  const running = shallowRef<string | null>(null)
  const savedOutsideView = new Map<string, Message[]>()
  const recovery = useAssistantRecovery(executions, (item, result, saved) => {
    const id = item.conversationId
    if (selected.value?.id === id) {
      messages.value = mergeMessages(messages.value, saved)
    } else if (saved.length) {
      savedOutsideView.set(id, mergeMessages(savedOutsideView.get(id) ?? [], saved))
    }
    const turn = turns.get(id)
    if (!turn || turn.clientRequestId !== item.clientRequestId) return
    turn.executionId = item.executionId
    turn.assistantId = result.assistantId
    if (result.status === 'SUCCEEDED' && drafts.get(id) === turn.question) drafts.delete(id)
    if (saved.some((message) => message.role === 'ASSISTANT' && message.id === result.assistantId)) {
      turns.delete(id)
    } else if (result.recovered) {
      turn.phase = 'failed'
      turn.error = result.error
    }
  })
  let attached = true
  let streamController: AbortController | undefined
  let requestedPage = 1
  let historyCursor: string | null = null

  const current = computed(() => conversations.value.find((item) => item.id === selected.value?.id) ?? selected.value)
  const currentTurn = computed(() => selected.value ? turns.get(selected.value.id) : undefined)
  const draft = computed({
    get: () => selected.value ? drafts.get(selected.value.id) ?? '' : '',
    set: (value: string) => { if (selected.value) drafts.set(selected.value.id, value) },
  })
  const draftBytes = computed(() => new TextEncoder().encode(draft.value).length)
  const pendingRecovery = computed(() => selected.value ? recovery.pending.get(selected.value.id) : undefined)
  const recoveryNotice = computed(() => selected.value ? recovery.notices.get(selected.value.id) : undefined)
  const previewOnly = computed(() => auth.isDemo && !(import.meta.env.DEV && import.meta.env.MODE === 'mock'))
  const canSend = computed(() => Boolean(!previewOnly.value && selected.value && !pendingRecovery.value && !running.value
    && draft.value.trim() && draftBytes.value <= QUESTION_LIMIT))
  const hasMoreConversations = computed(() => {
    const result = listing.data.value
    return Boolean(result && result.page < 10_000 && /^\d+$/.test(result.total)
      && BigInt(result.page * result.page_size) < BigInt(result.total))
  })

  function acceptHistory(id: string, result: MessageHistory, updateCursor: boolean) {
    if (selected.value?.id !== id) return
    for (const message of result.items) {
      if (message.role === 'ASSISTANT') executions.track(id, message.execution_id)
    }
    messages.value = mergeMessages(messages.value, result.items)
    if (updateCursor) before.value = result.next_before_seq_no
    const turn = turns.get(id)
    if (!recovery.pending.has(id) && turn?.phase === 'complete' && messages.value.some((message) =>
      message.role === 'ASSISTANT' && message.id === turn.assistantId && message.execution_id === turn.executionId)) {
      turns.delete(id)
    }
  }

  async function loadMessages(cursor: string | null = null) {
    const id = selected.value?.id
    if (!id) return
    historyCursor = cursor
    const result = await history.load((signal) => conversationApi.messages(id, cursor, signal))
    if (attached && result) acceptHistory(id, result, true)
  }

  function select(conversation: Conversation) {
    if (selected.value?.id === conversation.id) return
    selected.value = conversation
    history.reset()
    messages.value = savedOutsideView.get(conversation.id) ?? []
    savedOutsideView.delete(conversation.id)
    before.value = null
    // 正在接收的流继续绑定原会话，切换列表时只替换当前视图。
    void loadMessages()
  }

  async function loadConversations(page = 1) {
    requestedPage = page
    const result = await listing.load((signal) => conversationApi.list(page, signal))
    if (!attached || !result) return
    const previous = page === 1 ? [] : conversations.value
    conversations.value = [...new Map([...previous, ...result.items].map((item) => [item.id, item])).values()]
    if (!selected.value && conversations.value[0]) {
      select(conversations.value.find((item) => recovery.pending.has(item.id) || recovery.notices.has(item.id)) ?? conversations.value[0])
    }
  }

  async function createConversation() {
    if (creation.loading.value) return null
    const created = await creation.load(conversationApi.create)
    if (!attached || !created) return null
    conversations.value = [created, ...conversations.value.filter((item) => item.id !== created.id)]
    select(created)
    void loadConversations()
    return created
  }

  async function send() {
    const id = selected.value?.id
    if (!canSend.value || !id) return
    const question = draft.value
    const key = Array.from(crypto.getRandomValues(new Uint8Array(16)), (byte) => byte.toString(16).padStart(2, '0')).join('')
    const item = recovery.begin(id, key, Date.now())
    if (!item) return
    const controller = new AbortController()
    const turn = reactive<LocalTurn>({
      clientRequestId: key, question, sentAt: new Date().toISOString(), replyAt: null, text: '', sources: [], executionId: null,
      assistantId: null, phase: 'sending', error: '', errorCode: '',
    })
    streamController = controller
    running.value = id
    drafts.set(id, '')
    turns.set(id, turn)
    try {
      const done = await streamChat({ conversation_id: id, client_request_id: key, content: question }, controller.signal, (event) => {
        if (!attached || controller.signal.aborted) return
        turn.executionId = event.execution_id
        recovery.received(item, event.execution_id)
        executions.observe(event)
        if (event.event === 'status') turn.phase = 'streaming'
        if (event.event === 'delta') {
          turn.replyAt ??= event.timestamp
          turn.text += event.text
        }
        if (event.event === 'sources') turn.sources = [...turn.sources, ...event.items]
        if (event.event === 'error') {
          turn.error = event.message || '回复未完成。'
          turn.errorCode = event.code || ''
        }
      })
      if (!attached) return
      turn.replyAt = done.timestamp
      turn.assistantId = done.assistant_message_id
      if (done.status === 'SUCCEEDED' && done.persisted) {
        turn.phase = 'complete'
      } else {
        turn.phase = done.persisted ? 'failed' : 'unconfirmed'
        turn.error ||= '回复未完成，输入已保留。'
        drafts.set(id, question)
      }
      if (done.persisted) {
        void loadConversations()
      }
      void recovery.finished(item, done, turn.error)
    } catch (error) {
      if (!attached) return
      turn.error = error instanceof ApiError ? error.message : '暂时无法发送，请稍后重试。'
      turn.errorCode = error instanceof ApiError && error.code ? error.code : ''
      if (auth.isDemo && error instanceof ApiError && error.http?.status === 429) {
        turn.error = '演示额度已用完或当前任务较多，请稍后重试。'
      }
      const executionId = turn.executionId ?? executionFromRejection(error)
      if (executionId) recovery.bind(item, executionId)
      if (!executionId && knownUnadmitted(error)) {
        turn.phase = 'failed'
        recovery.remove(item)
        if (error instanceof ApiError && error.code === 'CONVERSATION_BUSY') {
          turn.error = '当前会话还有执行未结束，或会话保护尚未释放。请稍后再试。'
        }
      } else {
        turn.phase = 'unconfirmed'
        recovery.disconnected(item)
      }
      drafts.set(id, question)
    } finally {
      if (attached) {
        running.value = null
        if (auth.isDemo) void refreshDemoQuota()
      }
      if (streamController === controller) streamController = undefined
    }
  }

  onMounted(() => { void loadConversations() })
  onScopeDispose(() => {
    attached = false
    streamController?.abort()
  })

  return {
    listing, creation, history, messages, conversations, current, currentTurn, executions,
    draft, draftBytes, canSend, previewOnly, running, before, hasMoreConversations, select, createConversation, send, pendingRecovery, recoveryNotice,
    moreConversations: () => loadConversations((listing.data.value?.page ?? 1) + 1),
    retryConversations: () => loadConversations(requestedPage),
    moreMessages: () => loadMessages(before.value),
    retryMessages: () => loadMessages(historyCursor),
    refreshHistory: () => loadMessages(),
    queryRecovery: (item: NonNullable<typeof pendingRecovery.value>) => recovery.run(item),
    dismissRecovery: (item: NonNullable<typeof pendingRecovery.value>) => recovery.dismiss(item),
  }
}
