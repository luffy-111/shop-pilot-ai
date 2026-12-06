<script setup lang="ts">
import { ElDrawer } from 'element-plus'
import ViewState from './ViewState.vue'

defineProps<{ title: string; loading: boolean; error: string }>()
defineEmits<{ retry: [] }>()
const open = defineModel<boolean>({ required: true })
</script>

<template>
  <ElDrawer v-model="open" :title="title" size="min(100%, 590px)" class="commerce-drawer" destroy-on-close>
    <ViewState v-if="loading" kind="loading" title="正在读取详情" />
    <ViewState v-else-if="error" kind="error" title="无法读取详情" :message="error" action="重试" @action="$emit('retry')" />
    <slot v-else />
  </ElDrawer>
</template>
