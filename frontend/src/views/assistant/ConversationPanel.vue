<script setup lang="ts">
import { MessageSquare, Plus } from '@lucide/vue'
import { ElButton } from 'element-plus'
import ViewState from '../../components/ViewState.vue'
import type { Conversation } from '../../types/assistant'
import { formatShopTime } from '../../utils/commerce'

defineProps<{
  items: Conversation[]; selected?: string; running: string | null; loading: boolean; error: string;
  creating: boolean; createError: string; hasMore: boolean;
}>()
const emit = defineEmits<{ create: []; select: [conversation: Conversation]; retry: []; more: [] }>()
</script>

<template>
  <div class="conversation-panel">
    <div class="conversation-header">
      <h2>会话</h2>
      <ElButton type="primary" :loading="creating" class="new-conversation" @click="emit('create')">
        <Plus :size="16" aria-hidden="true" />新建会话
      </ElButton>
    </div>
    <p v-if="createError" class="chat-list-error" role="alert">{{ createError }}</p>
    <nav class="conversation-list" aria-label="会话列表">
      <button v-for="item in items" :key="item.id" type="button" class="conversation"
        :class="{ 'conversation--active': item.id === selected }"
        :aria-current="item.id === selected ? 'true' : undefined" @click="emit('select', item)">
        <MessageSquare :size="16" aria-hidden="true" />
        <span class="conversation-label">
          <strong>{{ item.title || '未命名会话' }}</strong>
          <span>{{ item.id === running ? '正在接收回复' : formatShopTime(item.updated_at) }}</span>
        </span>
      </button>
      <ViewState v-if="loading && !items.length" kind="loading" title="正在加载会话" />
      <ViewState v-else-if="error" kind="error" title="会话加载失败" :message="error" action="重试" @action="emit('retry')" />
      <p v-else-if="!items.length" class="conversation-empty">暂无会话。新建会话后开始提问。</p>
      <button v-if="hasMore" type="button" class="chat-secondary" :disabled="loading" @click="emit('more')">
        {{ loading ? '正在加载' : '加载更多会话' }}
      </button>
    </nav>
  </div>
</template>
