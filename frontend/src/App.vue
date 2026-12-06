<script setup lang="ts">
import { shallowRef, watch } from 'vue'
import { RouterView, useRoute, useRouter } from 'vue-router'
import ViewState from './components/ViewState.vue'
import { useAuthStore } from './stores/auth'

const auth = useAuthStore()
const route = useRoute()
const router = useRouter()
const initialNavigation = shallowRef<'loading' | 'ready' | 'error'>('loading')
void router.isReady().then(() => { initialNavigation.value = 'ready' },
  () => { initialNavigation.value = 'error' })
function reload() { window.location.reload() }

watch(() => auth.authenticated, (authenticated) => {
  if (!authenticated && route.meta.requiresAuth) {
    void router.replace({ name: 'login', query: { redirect: route.path } })
  }
})
</script>

<template>
  <RouterView v-if="initialNavigation === 'ready'" />
  <main v-else class="startup">
    <ViewState v-if="initialNavigation === 'loading'" kind="loading" title="正在打开工作台" />
    <ViewState v-else kind="error" title="工作台暂时无法打开" action="重新加载" @action="reload" />
  </main>
</template>
