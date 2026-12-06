<script setup lang="ts">
import { computed, onBeforeUnmount, ref } from 'vue'
import { Check, Copy, Sparkles, UserRound } from '@lucide/vue'
import type { ChatSource } from '../../types/assistant'
import { formatShopTime } from '../../utils/commerce'
import { renderChatMarkdown } from '../../utils/chatMarkdown'
import ChatSources from './ChatSources.vue'

const props = defineProps<{
  role: 'USER' | 'ASSISTANT'
  content: string
  timestamp: string
  label?: string
  streaming?: boolean
  sources?: ChatSource[] | null
}>()
const rendered = computed(() => {
  if (props.role !== 'ASSISTANT' || props.streaming || !props.content) return ''
  try { return renderChatMarkdown(props.content) } catch { return '' }
})
const copied = ref(false)
let copiedTimer: ReturnType<typeof setTimeout> | undefined

async function copyAnswer() {
  try {
    await navigator.clipboard.writeText(props.content)
    copied.value = true
    if (copiedTimer) clearTimeout(copiedTimer)
    copiedTimer = setTimeout(() => { copied.value = false }, 1600)
  } catch {
    copied.value = false
  }
}

onBeforeUnmount(() => { if (copiedTimer) clearTimeout(copiedTimer) })
</script>

<template>
  <article class="chat-message" :class="{ 'chat-message--user': role === 'USER' }">
    <span class="chat-avatar" aria-hidden="true">
      <UserRound v-if="role === 'USER'" :size="17" /><Sparkles v-else :size="17" />
    </span>
    <div class="chat-message-body">
      <div class="chat-byline"><strong>{{ role === 'USER' ? '您' : 'ShopPilot AI' }}</strong>
        <time :datetime="timestamp">{{ formatShopTime(timestamp) }}</time><span v-if="label" class="chat-message-label">{{ label }}</span></div>
      <div class="chat-bubble">
        <div v-if="rendered" class="chat-markdown" v-html="rendered" />
        <div v-else class="chat-plain">{{ content }}<span v-if="streaming" class="chat-caret" aria-hidden="true" /></div>
      </div>
      <div v-if="role === 'ASSISTANT' && content && !streaming" class="chat-message-tools">
        <button class="chat-copy" type="button" :aria-label="copied ? '回答已复制' : '复制回答'" @click="copyAnswer">
          <Check v-if="copied" :size="13" aria-hidden="true" /><Copy v-else :size="13" aria-hidden="true" />
          {{ copied ? '已复制' : '复制回答' }}
        </button>
      </div>
      <ChatSources v-if="role === 'ASSISTANT'" :items="sources" />
      <slot />
    </div>
  </article>
</template>
