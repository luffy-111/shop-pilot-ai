<script setup lang="ts">
import { computed, nextTick, ref, watch } from 'vue'
import { useRoute } from 'vue-router'
import { ArrowUp, BookOpen, ChartNoAxesColumnIncreasing, ChevronLeft, CircleAlert, MessageSquare, Package, ReceiptText } from '@lucide/vue'
import { ElButton, ElDrawer } from 'element-plus'
import ViewState from '../../components/ViewState.vue'
import { QUESTION_LIMIT, useAssistant } from '../../composables/useAssistant'
import { executionStageLabel } from '../../composables/useChatExecutions'
import { useAuthStore } from '../../stores/auth'
import type { Conversation } from '../../types/assistant'
import { ASSISTANT_CAPABILITY_SUMMARY } from '../../utils/assistantCapabilities'
import ChatMessage from './ChatMessage.vue'
import ConversationPanel from './ConversationPanel.vue'
import ExecutionDetails from './ExecutionDetails.vue'
import '../../styles/assistant.css'

const auth = useAuthStore()
const route = useRoute()
const assistant = useAssistant()
const {
  conversations, current, currentTurn, messages, draft, draftBytes, canSend, previewOnly, running,
  before, hasMoreConversations, listing, creation, history, pendingRecovery, recoveryNotice, executions,
} = assistant
const mobileOpen = ref(false)
const transcript = ref<HTMLElement>()
const input = ref<HTMLTextAreaElement>()
let follow = true
const starterQuestions = [
  { key: 'products', label: '我的店铺商品', question: '我的店铺现在有什么商品？', icon: Package },
  { key: 'orders', label: '最近订单列表', question: '我最近有哪些订单？', icon: ReceiptText },
  { key: 'sales', label: '昨天销售额', question: '昨天的销售额是多少？', icon: ChartNoAxesColumnIncreasing },
  { key: 'knowledge', label: '退货规则（知识库）', question: '知识库：本店的退货规则是什么？', icon: BookOpen },
]
let appliedSample = ''
const userAlreadySaved = computed(() => currentTurn.value?.executionId && messages.value.some((message) =>
  message.role === 'USER' && message.execution_id === currentTurn.value?.executionId))
const assistantAlreadySaved = computed(() => currentTurn.value?.executionId && messages.value.some((message) =>
  message.role === 'ASSISTANT' && message.execution_id === currentTurn.value?.executionId
  && (!currentTurn.value.assistantId || message.id === currentTurn.value.assistantId)))
function executionFor(id?: string | null) {
  const record = id ? executions.records.get(id) : undefined
  return record?.conversationId === current.value?.id ? record : undefined
}
const currentExecution = computed(() => executionFor(currentTurn.value?.executionId ?? pendingRecovery.value?.executionId))
const savedMessages = computed(() => messages.value.map((message) => ({
  message, execution: message.role === 'ASSISTANT' ? executionFor(message.execution_id) : undefined,
})))
const currentSources = computed(() => {
  const done = currentExecution.value?.done
  return done?.persisted && done.assistant_message_id ? currentTurn.value?.sources : null
})
const streaming = computed(() => currentTurn.value?.phase === 'sending' || currentTurn.value?.phase === 'streaming')
const status = computed(() => {
  if (currentTurn.value?.phase === 'sending') return '正在连接'
  if (streaming.value) {
    const latest = currentExecution.value?.stages.at(-1)
    return latest ? executionStageLabel(latest.stage) : '正在接收回复'
  }
  if (running.value && running.value !== current.value?.id) return '另一会话正在接收回复'
  return ''
})
const panel = computed(() => ({
  items: conversations.value, selected: current.value?.id, running: running.value,
  loading: listing.loading.value, error: listing.error.value, creating: creation.loading.value,
  createError: creation.error.value, hasMore: hasMoreConversations.value,
}))

function select(conversation: Conversation) {
  assistant.select(conversation)
  mobileOpen.value = false
}

async function create() {
  if (await assistant.createConversation()) {
    mobileOpen.value = false
    await nextTick()
    input.value?.focus()
  }
}

function updateScroll() {
  const element = transcript.value
  if (element) follow = element.scrollHeight - element.scrollTop - element.clientHeight < 90
}

function followTranscript() {
  if (follow && transcript.value) transcript.value.scrollTop = transcript.value.scrollHeight
}

watch(() => current.value?.id, () => { follow = true }, { flush: 'sync' })
watch([messages, () => currentTurn.value?.text, () => currentTurn.value?.phase, () => pendingRecovery.value?.message],
  followTranscript, { flush: 'post' })

async function older() {
  const element = transcript.value
  const id = current.value?.id
  if (!element || history.loading.value) return
  follow = false
  const originalHeight = element.scrollHeight
  const originalTop = element.scrollTop
  await assistant.moreMessages()
  await nextTick()
  if (id === current.value?.id && element === transcript.value) {
    element.scrollTop = originalTop + element.scrollHeight - originalHeight
  }
}

function send() {
  if (!canSend.value) return
  follow = true
  void assistant.send()
}

function onKeydown(event: KeyboardEvent) {
  if (event.key !== 'Enter' || event.shiftKey || event.isComposing || event.keyCode === 229) return
  event.preventDefault()
  send()
}

async function choose(question: string) {
  if (!current.value) {
    if (!await assistant.createConversation()) return
    await nextTick()
  }
  draft.value = question
  input.value?.focus()
}

// 从 Demo 四步体验路径跳转携带 ?sample= 时，仅预填草稿不自动发送，且不影响普通商家。
watch([() => route.query.sample, () => current.value?.id, () => auth.isDemo], ([sample, id, isDemo]) => {
  if (!isDemo || !id || typeof sample !== 'string' || !sample || sample === appliedSample) return
  const matched = starterQuestions.find((item) => item.key === sample)
  if (!matched) return
  appliedSample = sample
  if (!draft.value.trim()) draft.value = matched.question
}, { immediate: true })
</script>

<template>
  <div class="assistant-page">
    <div class="page-heading">
      <h1>经营助手</h1>
      <button type="button" class="chat-secondary mobile-conversations" @click="mobileOpen = true">
        <MessageSquare :size="17" aria-hidden="true" />会话列表
      </button>
    </div>

    <section class="surface assistant-workspace" aria-label="智能助手工作区">
      <aside class="thread-sidebar">
        <ConversationPanel v-bind="panel" @create="create" @select="select"
          @retry="assistant.retryConversations" @more="assistant.moreConversations" />
      </aside>
      <div class="thread">
        <header class="thread-header">
          <h2>{{ current ? current.title || '未命名会话' : '开始对话' }}</h2>
          <span v-if="status" class="thread-status" role="status"><span class="thread-status-dot" />{{ status }}</span>
        </header>

        <div ref="transcript" class="transcript" role="region" aria-label="对话消息" @scroll.passive="updateScroll">
          <ViewState v-if="!current && listing.loading.value" kind="loading" title="正在加载会话" />
          <div v-else-if="!current" class="chat-welcome">
            <h3>向助手提问</h3>
            <p>新建一个会话，{{ ASSISTANT_CAPABILITY_SUMMARY }}</p>
            <ElButton v-if="!listing.error.value" type="primary" :loading="creation.loading.value" @click="create">新建会话</ElButton>
            <ElButton v-else @click="assistant.retryConversations">重试会话列表</ElButton>
            <template v-if="auth.isDemo && !listing.error.value">
              <p class="chat-welcome-note">
                {{ previewOnly ? '点击下方示例将新建本次登录会话并预填问法（仅供预览，不发送模型）：' : '点击下方示例将新建本次登录会话并预填问法，确认后再发送：' }}
              </p>
              <div class="question-starters" aria-label="示例问题">
                <button v-for="example in starterQuestions" :key="example.label" class="chat-secondary" type="button"
                  :disabled="creation.loading.value" @click="choose(example.question)">
                  <component :is="example.icon" :size="16" aria-hidden="true" />{{ example.label }}
                </button>
              </div>
            </template>
          </div>
          <template v-else>
            <div v-if="before" class="older-messages">
              <button type="button" class="chat-secondary" :disabled="history.loading.value" @click="older">
                <ChevronLeft :size="15" class="older-icon" aria-hidden="true" />{{ history.loading.value ? '正在加载' : '加载更早消息' }}
              </button>
            </div>
            <ViewState v-if="history.loading.value && !messages.length && !currentTurn" kind="loading" title="正在加载历史消息" />
            <ViewState v-if="history.error.value" kind="error" title="历史消息加载失败" :message="history.error.value"
              action="重试" @action="assistant.retryMessages" />
            <div v-if="!history.loading.value && !history.error.value && !messages.length && !currentTurn && !pendingRecovery" class="chat-welcome">
              <h3>从一个经营问题开始</h3>
              <p v-if="previewOnly">选择示例预览经营查询和知识库问法，暂不发送给模型。</p>
              <p v-else>销售问题可直接提问；查询店铺文档时，请以「知识库：」开头。点击示例会先填入输入框，确认后再发送。</p>
              <div class="question-starters" aria-label="示例问题">
                <button v-for="example in starterQuestions" :key="example.label" class="chat-secondary" type="button"
                  @click="choose(example.question)"><component :is="example.icon" :size="16" aria-hidden="true" />{{ example.label }}</button>
              </div>
              <p class="chat-welcome-note">当前支持商品、订单、销售额只读查询与已就绪知识库文档问答。</p>
            </div>
            <div v-if="messages.length || currentTurn" class="message-list">
              <ChatMessage v-for="{ message, execution } in savedMessages" :key="message.id" :role="message.role" :content="message.content"
                :timestamp="message.created_at" :sources="message.sources"
                :label="message.status === 'PARTIAL' ? '部分回复' : message.role === 'ASSISTANT' ? '已保存' : undefined">
                <ExecutionDetails v-if="execution" :record="execution" :message-id="message.id"
                  @toggle="executions.toggle(execution)" @query="executions.query(execution)" />
              </ChatMessage>
              <template v-if="currentTurn">
                <ChatMessage v-if="!userAlreadySaved" role="USER" :content="currentTurn.question" :timestamp="currentTurn.sentAt" />
                <ChatMessage v-if="!assistantAlreadySaved && (streaming || currentTurn.text)" role="ASSISTANT"
                  :content="currentTurn.text || '正在等待回复…'" :timestamp="currentTurn.replyAt || currentTurn.sentAt" :streaming="streaming"
                  :label="currentTurn.phase === 'complete' ? '已完成' : currentTurn.phase === 'failed' ? '回复未完成'
                    : currentTurn.phase === 'unconfirmed' ? '临时内容 · 尚未核实' : '接收中'"
                  :sources="currentSources">
                  <ExecutionDetails v-if="currentExecution" :record="currentExecution" :message-id="currentTurn.assistantId"
                    @toggle="executions.toggle(currentExecution)" @query="executions.query(currentExecution)" />
                </ChatMessage>
                <ExecutionDetails v-else-if="currentExecution && !assistantAlreadySaved" :record="currentExecution"
                  @toggle="executions.toggle(currentExecution)" @query="executions.query(currentExecution)" />
              </template>
            </div>
            <p v-if="currentTurn?.error && (currentTurn.phase === 'failed' || currentTurn.phase === 'unconfirmed')"
              :class="['chat-alert', { 'chat-alert--notice': currentTurn.errorCode === 'CAPABILITY_UNSUPPORTED' || currentTurn.errorCode === 'MISSING_BUSINESS_PARAM' }]"
              role="alert">
              <CircleAlert :size="17" aria-hidden="true" />
              <span>{{ currentTurn.error }}</span>
              <code v-if="currentTurn.errorCode && currentTurn.errorCode !== 'CAPABILITY_UNSUPPORTED' && currentTurn.errorCode !== 'MISSING_BUSINESS_PARAM'" class="chat-alert-code">
                {{ currentTurn.errorCode }}{{ currentTurn.executionId ? ` · #${currentTurn.executionId}` : '' }}
              </code>
            </p>
            <section v-if="pendingRecovery?.message || recoveryNotice" class="chat-recovery" aria-label="执行恢复">
              <p role="status">{{ pendingRecovery?.message || recoveryNotice }}</p>
              <template v-if="pendingRecovery">
                <ExecutionDetails v-if="!currentTurn && currentExecution && !savedMessages.some(({ execution }) => execution === currentExecution)"
                  :record="currentExecution" @toggle="executions.toggle(currentExecution)" @query="executions.query(currentExecution)" />
                <div class="chat-recovery-actions">
                  <button v-if="pendingRecovery.executionId" class="chat-secondary" type="button"
                    :disabled="pendingRecovery.working" @click="assistant.queryRecovery(pendingRecovery)">查询执行结果</button>
                  <template v-else>
                    <button class="chat-secondary" type="button" :disabled="history.loading.value"
                      @click="assistant.refreshHistory">刷新会话历史</button>
                    <button class="text-button" type="button" @click="assistant.dismissRecovery(pendingRecovery)">结束本次核对</button>
                  </template>
                </div>
                <p v-if="!pendingRecovery.executionId" class="chat-recovery-help">结束核对仅清除本地记录，原请求仍可能已执行。</p>
              </template>
            </section>
          </template>
        </div>

        <form v-if="current" class="chat-composer" @submit.prevent="send">
          <label class="sr-only" for="assistant-question">输入经营问题</label>
          <div class="chat-input-row">
            <textarea id="assistant-question" ref="input" v-model="draft" rows="2" placeholder="输入经营问题…"
              aria-describedby="composer-help" :disabled="running === current.id" @keydown="onKeydown" />
            <ElButton type="primary" native-type="submit" :disabled="!canSend" class="chat-send">
              <ArrowUp :size="17" aria-hidden="true" />{{ running === current.id ? '等待回复' : '发送' }}
            </ElButton>
          </div>
          <p v-if="draftBytes > QUESTION_LIMIT" id="composer-help" class="chat-limit" role="alert">问题超过 16 KiB，请缩短后发送。</p>
          <p v-else id="composer-help" class="chat-composer-help">
            <span>查询文档请以「知识库：」开头。</span>
            <span v-if="previewOnly">仅供预览 · 真实问答尚未开放</span>
            <span v-else>回车发送 · Shift + 回车换行</span>
          </p>
        </form>
      </div>
    </section>
    <ElDrawer v-if="mobileOpen" v-model="mobileOpen" title="会话列表" direction="ltr" size="min(90vw, 320px)"
      class="conversation-drawer" append-to-body>
      <ConversationPanel v-bind="panel" @create="create" @select="select"
        @retry="assistant.retryConversations" @more="assistant.moreConversations" />
    </ElDrawer>
  </div>
</template>
