<script setup lang="ts">
import { ChevronLeft, ChevronRight } from '@lucide/vue'
import { formatCount } from '../utils/commerce'

defineProps<{ page: number; pageSize: number; total: string; hasNext: boolean; loading: boolean }>()
const emit = defineEmits<{ page: [value: number]; size: [value: number] }>()
function changeSize(event: Event) {
  emit('size', Number((event.target as HTMLSelectElement).value))
}
</script>

<template>
  <div class="list-footer">
    <span>共 {{ formatCount(total) }} 条</span>
    <div class="pagination" aria-label="分页">
      <select :value="pageSize" aria-label="每页条数" :disabled="loading" @change="changeSize">
        <option v-for="size in [10, 20, 50]" :key="size" :value="size">{{ size }} 条/页</option>
      </select>
      <button type="button" aria-label="上一页" :disabled="page <= 1 || loading" @click="emit('page', page - 1)">
        <ChevronLeft :size="16" aria-hidden="true" />
      </button>
      <span class="page-number">第 {{ page }} 页</span>
      <button type="button" aria-label="下一页" :disabled="!hasNext || loading" @click="emit('page', page + 1)">
        <ChevronRight :size="16" aria-hidden="true" />
      </button>
    </div>
  </div>
</template>
