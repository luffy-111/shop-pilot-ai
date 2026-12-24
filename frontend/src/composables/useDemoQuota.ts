import { computed, shallowRef } from 'vue'
import { authApi } from '../api/auth'
import { useAuthStore } from '../stores/auth'
import type { DemoQuota } from '../types/auth'
import { formatDemoQuotaText, parseDemoQuota, type DemoQuotaState } from '../utils/demoQuota'

const quota = shallowRef<DemoQuota | null>(null)
const state = shallowRef<DemoQuotaState>('idle')
let controller: AbortController | undefined
let sequence = 0

export function resetDemoQuota() {
  controller?.abort()
  controller = undefined
  sequence += 1
  quota.value = null
  state.value = 'idle'
}

export async function refreshDemoQuota() {
  const auth = useAuthStore()
  if (!auth.isDemo) {
    resetDemoQuota()
    return
  }
  controller?.abort()
  const active = new AbortController()
  controller = active
  const currentSeq = ++sequence
  state.value = 'loading'
  try {
    const raw = await authApi.demoQuota(active.signal)
    if (currentSeq !== sequence || !auth.isDemo) return
    const parsed = parseDemoQuota(raw)
    if (!parsed) {
      quota.value = null
      state.value = 'unavailable'
      return
    }
    quota.value = parsed
    state.value = 'ready'
  } catch {
    if (currentSeq !== sequence || active.signal.aborted) return
    quota.value = null
    state.value = 'unavailable'
  } finally {
    if (controller === active) controller = undefined
  }
}

export function useDemoQuota() {
  const label = computed(() => formatDemoQuotaText(state.value, quota.value))
  const exhausted = computed(() => state.value === 'ready' && quota.value?.remaining_questions === 0)
  const unavailable = computed(() => state.value === 'unavailable')
  const loading = computed(() => state.value === 'loading')
  return {
    quota,
    state,
    label,
    exhausted,
    unavailable,
    loading,
    refresh: refreshDemoQuota,
    reset: resetDemoQuota,
  }
}
