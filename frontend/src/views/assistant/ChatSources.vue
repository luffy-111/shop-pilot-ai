<script setup lang="ts">
import { computed } from 'vue'
import { BookOpen } from '@lucide/vue'
import type { ChatSource } from '../../types/assistant'

const props = defineProps<{ items?: ChatSource[] | null }>()
const sources = computed(() => {
  const unique = new Map<string, ChatSource>()
  for (const entry of props.items ?? []) {
    const key = entry.document_id + ':' + entry.chunk_id
    if (!unique.has(key)) unique.set(key, entry)
  }
  return unique
})
</script>

<template>
  <section v-if="sources.size" class="chat-references" aria-label="参考来源">
    <h3><BookOpen :size="14" aria-hidden="true" />参考来源</h3>
    <ul class="chat-sources">
      <li v-for="[key, source] in sources" :key="key">
        <strong>{{ source.original_filename }}</strong>
        <span v-if="source.page !== null"> · 第 {{ source.page }} 页</span>
        <span v-if="source.heading"> · {{ source.heading }}</span>
        <span v-if="source.page === null && !source.heading" class="chat-source-missing"> · 文档未提供页码或章节</span>
      </li>
    </ul>
  </section>
</template>
