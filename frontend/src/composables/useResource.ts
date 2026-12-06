import { onScopeDispose, shallowRef } from 'vue'
import { ApiError } from '../api/client'

export function useResource<T>() {
  const data = shallowRef<T | null>(null)
  const error = shallowRef('')
  const loading = shallowRef(false)
  let active: AbortController | undefined

  function reset() {
    active?.abort()
    active = undefined
    data.value = null
    error.value = ''
    loading.value = false
  }

  async function load(request: (signal: AbortSignal) => Promise<T>) {
    reset()
    const controller = new AbortController()
    active = controller
    loading.value = true
    try {
      const result = await request(controller.signal)
      if (active === controller) {
        data.value = result
        return result
      }
    } catch (failure) {
      if (active === controller) {
        error.value = failure instanceof ApiError ? failure.message : '暂时无法读取数据，请重试。'
      }
    } finally {
      if (active === controller) loading.value = false
    }
    return null
  }

  onScopeDispose(reset)
  return { data, error, loading, load, reset }
}
