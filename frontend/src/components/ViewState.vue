<script setup lang="ts">
import { CircleAlert, Inbox, LoaderCircle } from '@lucide/vue'
import { RouterLink } from 'vue-router'
import { ElButton } from 'element-plus'

defineProps<{
  kind: 'loading' | 'empty' | 'error'
  title: string
  message?: string
  action?: string
  to?: string
}>()
defineEmits<{ action: [] }>()
</script>

<template>
  <div class="view-state" :class="`view-state--${kind}`" :role="kind === 'error' ? 'alert' : 'status'">
    <span class="state-icon" aria-hidden="true">
      <LoaderCircle v-if="kind === 'loading'" class="state-spinner" :size="25" />
      <CircleAlert v-else-if="kind === 'error'" :size="25" />
      <Inbox v-else :size="25" />
    </span>
    <div>
      <strong>{{ title }}</strong>
      <p v-if="message">{{ message }}</p>
    </div>
    <RouterLink v-if="action && to" class="state-link" :to="to">{{ action }}</RouterLink>
    <ElButton v-else-if="action" @click="$emit('action')">{{ action }}</ElButton>
  </div>
</template>
