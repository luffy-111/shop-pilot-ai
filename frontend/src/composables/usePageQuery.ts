import { computed, onMounted, ref } from 'vue'
import type { Page, PageQuery } from '../types/commerce'
import { useResource } from './useResource'

export function usePageQuery<T, F extends object>(
  initial: F, request: (query: PageQuery & F, signal: AbortSignal) => Promise<Page<T>>,
) {
  const resource = useResource<Page<T>>()
  const page = ref(1)
  const pageSize = ref(10)
  let filters = initial
  const total = ref('0')
  const hasNext = computed(() => page.value < 10_000
    && BigInt(page.value * pageSize.value) < BigInt(total.value))

  async function reload() {
    const result = await resource.load((signal) => request({ ...filters, page: page.value, page_size: pageSize.value }, signal))
    if (result) total.value = result.total
  }

  function apply(next: F) {
    filters = next
    page.value = 1
    void reload()
  }

  function changePage(next: number) {
    if (next < 1 || next > 10_000 || next === page.value) return
    page.value = next
    void reload()
  }

  function changeSize(next: number) {
    pageSize.value = next
    page.value = 1
    void reload()
  }

  onMounted(reload)
  return { ...resource, page, pageSize, total, hasNext, reload, apply, changePage, changeSize }
}
