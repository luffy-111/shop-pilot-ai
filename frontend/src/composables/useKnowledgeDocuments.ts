import { computed, onScopeDispose, ref, shallowReactive, watch } from 'vue'
import { ApiError } from '../api/client'
import { knowledgeApi, savedFailureId } from '../api/knowledge'
import { useAuthStore } from '../stores/auth'
import type { KnowledgeDocument, KnowledgeFilters } from '../types/knowledge'
import { knowledgeError } from '../utils/knowledge'
import { usePageQuery } from './usePageQuery'

const delays = [2_000, 4_000, 8_000, 12_000, 16_000]

interface Poll {
  attempt: number
  checked: number
  deadline: number
  timer?: ReturnType<typeof setTimeout>
  active: boolean
  paused: boolean
}

export function useKnowledgeDocuments() {
  const auth = useAuthStore()
  const records = shallowReactive(new Map<string, KnowledgeDocument>())
  const reads = new Map<string, { controller: AbortController; promise: Promise<KnowledgeDocument> }>()
  const polls = new Map<string, Poll>()
  const paused = shallowReactive(new Set<string>())
  const writers = shallowReactive(new Map<string, AbortController>())
  const filters = ref<KnowledgeFilters>({})
  const selected = ref<string | null>(null)
  const detailLoaded = ref(false)
  const detailLoading = ref(false)
  const detailError = ref('')
  const routeUnavailable = ref(false)
  let viewing = true
  let detailRequest = 0

  function accept(document: KnowledgeDocument) {
    const previous = records.get(document.id)
    if (previous && (previous.index_attempt > document.index_attempt
      || (previous.index_attempt === document.index_attempt && (
        (previous.index_status !== 'PROCESSING' && previous.index_status !== document.index_status)
        || Date.parse(previous.updated_at) > Date.parse(document.updated_at))))) return previous
    records.set(document.id, document)
    return document
  }

  const list = usePageQuery<KnowledgeDocument, KnowledgeFilters>({}, async (query, signal) => {
    try {
      const page = await knowledgeApi.list(query, signal)
      signal.throwIfAborted()
      routeUnavailable.value = false
      return { ...page, items: page.items.map(accept) }
    } catch (error) {
      signal.throwIfAborted()
      routeUnavailable.value = error instanceof ApiError && [403, 404].includes(error.http?.status ?? 0)
      throw new ApiError('business', knowledgeError(error, 'list'))
    }
  })
  const rows = computed(() => (list.data.value?.items ?? []).map((item) => records.get(item.id) ?? item)
    .filter((item) => !filters.value.index_status || item.index_status === filters.value.index_status))
  const detail = computed(() => detailLoaded.value && selected.value ? records.get(selected.value) : undefined)
  const tracked = computed(() => new Set([...rows.value.map(({ id }) => id), ...(selected.value ? [selected.value] : [])]))

  function apply(next: KnowledgeFilters) {
    filters.value = next
    list.apply(next)
  }

  function read(id: string) {
    const existing = reads.get(id)
    if (existing) return existing.promise
    const controller = new AbortController()
    const promise = knowledgeApi.detail(id, controller.signal).then((document) => {
      controller.signal.throwIfAborted()
      const current = accept(document)
      if (selected.value === id) {
        detailLoaded.value = true
        detailError.value = ''
      }
      if (filters.value.index_status && current.index_status !== filters.value.index_status
        && list.data.value?.items.some((item) => item.id === id)) void list.reload()
      return current
    }).finally(() => {
      if (reads.get(id)?.controller === controller) reads.delete(id)
    })
    reads.set(id, { controller, promise })
    return promise
  }

  function cancelRead(id: string) {
    const current = reads.get(id)
    if (current) {
      reads.delete(id)
      current.controller.abort()
    }
  }

  function stopTimer(poll: Poll) {
    clearTimeout(poll.timer)
    poll.timer = undefined
  }

  function schedule(id: string, poll: Poll) {
    if (poll.active || poll.timer || poll.paused) return
    const document = records.get(id)
    const delay = delays[poll.checked]
    const serverEnd = document?.index_deadline_at ? Date.parse(document.index_deadline_at) + 5_000 : Infinity
    if (delay === undefined || Date.now() + delay >= Math.min(poll.deadline, serverEnd)) {
      poll.paused = true
      paused.add(id)
      return
    }
    poll.timer = setTimeout(async () => {
      poll.timer = undefined
      if (!viewing || !auth.authenticated || polls.get(id) !== poll || !tracked.value.has(id)) return
      if (Date.now() >= Math.min(poll.deadline, serverEnd)) {
        poll.paused = true
        paused.add(id)
        return
      }
      poll.active = true
      poll.checked++
      try {
        await read(id)
      } catch (error) {
        if (error instanceof ApiError && ([401, 403, 404].includes(error.http?.status ?? 0)
          || error.code === 'INDEX_CONFIG_UNAVAILABLE')) {
          poll.paused = true
          paused.add(id)
        }
      } finally {
        poll.active = false
        if (viewing && polls.get(id) === poll && tracked.value.has(id)
          && records.get(id)?.index_status === 'PROCESSING') schedule(id, poll)
      }
    }, delay)
  }

  function observe(id: string, restart = false) {
    const document = records.get(id)
    let poll = polls.get(id)
    if (document?.index_status !== 'PROCESSING') {
      if (poll) stopTimer(poll)
      polls.delete(id)
      paused.delete(id)
      return
    }
    if (!poll || poll.attempt !== document.index_attempt || restart) {
      if (poll) stopTimer(poll)
      poll = { attempt: document.index_attempt, checked: 0, deadline: Date.now() + 60_000, active: false, paused: false }
      polls.set(id, poll)
      paused.delete(id)
    }
    schedule(id, poll)
  }

  watch([tracked, detail], ([ids]) => {
    if (!viewing || !auth.authenticated) return
    for (const [id, poll] of polls) if (!ids.has(id)) stopTimer(poll)
    for (const id of reads.keys()) if (!ids.has(id)) cancelRead(id)
    for (const id of ids) observe(id)
  })

  async function refreshDetail(restart = false) {
    const id = selected.value
    if (!id) return
    const request = ++detailRequest
    detailLoading.value = !detailLoaded.value
    detailError.value = ''
    try {
      await read(id)
      if (viewing && selected.value === id && request === detailRequest) {
        if (restart) observe(id, true)
      }
    } catch (error) {
      if (viewing && selected.value === id && request === detailRequest) detailError.value = knowledgeError(error, 'detail')
    } finally {
      if (request === detailRequest) detailLoading.value = false
    }
  }

  function select(id: string | null) {
    if (id === selected.value) return
    detailRequest++
    selected.value = id
    detailLoaded.value = false
    detailLoading.value = false
    detailError.value = ''
    if (id) void refreshDetail()
  }

  async function write(key: string, perform: (signal: AbortSignal) => Promise<KnowledgeDocument>) {
    if (!viewing || !auth.authenticated || writers.has(key)) return
    const controller = new AbortController()
    writers.set(key, controller)
    try {
      const document = await perform(controller.signal)
      controller.signal.throwIfAborted()
      return { document: accept(document) }
    } catch (error) {
      if (controller.signal.aborted || !auth.authenticated) return
      return { error: knowledgeError(error, 'write'), savedId: savedFailureId(error) }
    } finally {
      if (viewing && auth.authenticated) {
        void list.reload()
        if (key !== 'upload' && selected.value === key) await refreshDetail()
      }
      writers.delete(key)
    }
  }

  function upload(file: File) {
    return write('upload', (signal) => knowledgeApi.upload(file, signal))
  }

  function reindex(id: string) {
    const document = records.get(id)
    if (document?.index_status !== 'FAILED') return
    return write(id, (signal) => knowledgeApi.reindex(id, document.index_attempt, signal))
  }

  function dispose() {
    viewing = false
    list.reset()
    for (const poll of polls.values()) stopTimer(poll)
    for (const id of reads.keys()) cancelRead(id)
    for (const controller of writers.values()) controller.abort()
  }

  watch(() => auth.authenticated, (value) => { if (!value) dispose() }, { flush: 'sync' })
  onScopeDispose(dispose)
  return { list, rows, apply, selected, select, detail, detailLoading, detailError, routeUnavailable, refreshDetail,
    paused, upload, reindex, writers }
}
