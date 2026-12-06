<script setup lang="ts">
import { computed } from 'vue'
import { Sparkles, UserRound } from '@lucide/vue'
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
      <ChatSources v-if="role === 'ASSISTANT'" :items="sources" />
      <slot />
    </div>
  </article>
</template>
