<script setup lang="ts">
import { computed, useId } from 'vue'
import { ChevronDown } from '@lucide/vue'
import type { ChatExecution } from '../../composables/useChatExecutions'
import { executionStageLabel, executionStatus } from '../../composables/useChatExecutions'
import { assistantErrorHeadline, formatToolDisplayName, isSoftNoticeErrorCode } from '../../utils/assistantCapabilities'
import { formatCount, formatShopTime } from '../../utils/commerce'

const props = defineProps<{ record: ChatExecution; messageId?: string | null }>()
const emit = defineEmits<{ toggle: []; query: [] }>()
const panelId = useId()
const unknown = '暂无数据'
const status = computed(() => executionStatus(props.record))
const labels = {
  RUNNING: '执行中', SUCCEEDED: '执行成功', PARTIAL: '部分完成', FAILED: '执行失败',
  INTERRUPTED: '执行已中断', UNCONFIRMED: '执行结果待确认',
} as const
const latest = computed(() => props.record.stages.at(-1))
const snapshot = computed(() => props.record.snapshot)
const done = computed(() => props.record.done)
const errorCode = computed(() => (status.value === 'SUCCEEDED' ? '' : snapshot.value?.error_code || props.record.streamErrorCode || ''))
const isCapabilityNotice = computed(() => isSoftNoticeErrorCode(errorCode.value))
const displayStatus = computed(() => (isCapabilityNotice.value ? 'NOTICE' : status.value))
const summary = computed(() => {
  const headline = assistantErrorHeadline(errorCode.value)
  if (headline) return headline
  return status.value ? labels[status.value] : latest.value ? executionStageLabel(latest.value.stage) : ''
})
const toolNames = computed(() => {
  const names = snapshot.value?.tool_names
  return Array.isArray(names) && names.length ? names.map(formatToolDisplayName) : []
})
const isFastPath = computed(() => status.value === 'SUCCEEDED' && hasSavedOutcome.value
  && (snapshot.value?.prompt_tokens ?? done.value?.prompt_tokens) == null
  && (snapshot.value?.completion_tokens ?? done.value?.completion_tokens) == null)
const assistantId = computed(() => done.value?.persisted
  ? done.value.assistant_message_id : snapshot.value?.assistant_message_id)
const association = computed(() => {
  if (assistantId.value === undefined) return unknown
  if (assistantId.value === null) return '无已保存回复'
  return assistantId.value === props.messageId ? '已关联本条回复' : '已关联助手回复'
})
const hasSavedOutcome = computed(() => Boolean(done.value?.persisted || (snapshot.value && snapshot.value.status !== 'RUNNING')))
const failure = computed(() => {
  if (status.value === 'SUCCEEDED') return ''
  return snapshot.value?.error_message || props.record.streamError
})
const duration = computed(() => {
  const value = snapshot.value?.duration_ms ?? done.value?.duration_ms ?? null
  if (value === null) return unknown
  const milliseconds = BigInt(value)
  if (milliseconds < 1000n) return `${formatCount(value)} 毫秒`
  const fraction = (milliseconds % 1000n).toString().padStart(3, '0').replace(/0+$/, '')
  return `${formatCount((milliseconds / 1000n).toString())}${fraction ? '.' + fraction : ''} 秒`
})

function count(value: string | null | undefined) {
  if (value == null) return isFastPath.value ? '0（快速响应）' : unknown
  return formatCount(value)
}
</script>

<template>
  <section class="execution-details" aria-label="执行信息">
    <div class="execution-strip">
      <span v-if="summary" class="execution-state" :data-status="displayStatus" role="status"><i aria-hidden="true" />{{ summary }}</span>
      <span v-if="hasSavedOutcome && duration !== unknown" class="execution-duration">{{ duration }}</span>
      <button class="chat-secondary execution-toggle" type="button" :aria-expanded="record.expanded" :aria-controls="panelId"
        @click="emit('toggle')">执行详情<ChevronDown :size="14" aria-hidden="true" /></button>
    </div>
    <div v-show="record.expanded" :id="panelId" class="execution-panel">
      <div class="execution-panel-heading">
        <strong>执行概况</strong>
        <button class="text-button" type="button" :disabled="record.loading || record.recoveryActive" @click="emit('query')">
          {{ record.recoveryActive ? '正在核对' : record.loading ? '正在查询' : record.queryError ? '重试查询' : '查询状态' }}
        </button>
      </div>
      <p v-if="record.queryError" class="execution-error" role="alert">执行详情查询失败。{{ record.queryError }}</p>
      <dl class="execution-facts">
        <div><dt>执行结果</dt><dd>{{ summary || unknown }}</dd></div>
        <div><dt>执行耗时</dt><dd>{{ duration }}</dd></div>
        <div><dt>输入 Token</dt><dd>{{ count(snapshot?.prompt_tokens ?? done?.prompt_tokens) }}</dd></div>
        <div><dt>输出 Token</dt><dd>{{ count(snapshot?.completion_tokens ?? done?.completion_tokens) }}</dd></div>
        <div><dt>开始时间</dt><dd>{{ snapshot?.started_at ? formatShopTime(snapshot.started_at) : unknown }}</dd></div>
        <div><dt>结束时间</dt><dd>{{ snapshot?.finished_at ? formatShopTime(snapshot.finished_at) : unknown }}</dd></div>
        <div><dt>助手消息</dt><dd>{{ association }}</dd></div>
        <div><dt>执行 ID</dt><dd><code>{{ record.id }}</code></dd></div>
        <div v-if="toolNames.length"><dt>调用工具</dt><dd>{{ toolNames.join('、') }}</dd></div>
        <div v-if="errorCode"><dt>错误码</dt><dd><code>{{ errorCode }}</code></dd></div>
      </dl>
      <p v-if="failure" :class="isCapabilityNotice ? 'execution-notice' : 'execution-error'">{{ failure }}</p>
      <div v-if="record.stages.length" class="execution-stages">
        <h3>已接收的阶段记录</h3>
        <ol>
          <li v-for="stage in record.stages" :key="stage.seq">
            <span>{{ executionStageLabel(stage.stage) }}</span><time :datetime="stage.timestamp">{{ formatShopTime(stage.timestamp) }}</time>
          </li>
        </ol>
      </div>
    </div>
  </section>
</template>
