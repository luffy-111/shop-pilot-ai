<script setup lang="ts">
import { computed, ref, watch } from 'vue'
import { ChevronRight, FileText, RefreshCw, Search, Upload } from '@lucide/vue'
import { ElButton } from 'element-plus'
import PageControls from '../../components/PageControls.vue'
import RecordDrawer from '../../components/RecordDrawer.vue'
import ViewState from '../../components/ViewState.vue'
import { useKnowledgeDocuments } from '../../composables/useKnowledgeDocuments'
import { indexStatusLabels, type IndexStatus } from '../../types/knowledge'
import { formatCount, formatShopTime } from '../../utils/commerce'
import { formatFileSize, indexErrorMessage, validateDocumentFile } from '../../utils/knowledge'
import { useAuthStore } from '../../stores/auth'
import '../../styles/knowledge.css'

const auth = useAuthStore()

const { list, rows, apply, selected, select, detail, detailLoading, detailError, routeUnavailable, refreshDetail,
  paused, upload, reindex, writers } = useKnowledgeDocuments()
const { data, error, loading, page, pageSize, total, hasNext, reload, changePage, changeSize } = list
const keyword = ref('')
const status = ref<IndexStatus | ''>('')
const filterError = ref('')
const filtered = ref(false)
const uploadOpen = ref(false)
const file = ref<File | null>(null)
const uploadInput = ref<HTMLInputElement>()
const fileError = ref('')
const feedback = ref<{ text: string; isError: boolean; id?: string }>()
const retryFeedback = ref('')
const uploading = computed(() => writers.has('upload'))
const detailOpen = computed({ get: () => selected.value !== null, set: (open) => { if (!open) select(null) } })
const canUpload = computed(() => Boolean(data.value) && !routeUnavailable.value && !uploading.value)
const uploadHint = computed(() => routeUnavailable.value ? '知识库暂不可用，暂时无法上传'
  : !data.value ? '文档列表加载完成后可上传' : uploading.value ? '正在处理上传请求' : undefined)

function statusGuidance(status: IndexStatus) {
  if (status === 'READY') return '该文档现在可用于知识库问答。'
  if (status === 'FAILED') return '可在文档详情中查看原因并重新索引。'
  return '索引完成前暂不能用于问答。'
}

function search() {
  const term = keyword.value.trim()
  if (Array.from(term).length > 128) {
    filterError.value = '文件名称最多输入 128 个字符。'
    return
  }
  filterError.value = ''
  filtered.value = Boolean(term || status.value)
  apply({ keyword: term || undefined, index_status: status.value || undefined })
}

function resetFilters() {
  keyword.value = ''
  status.value = ''
  search()
}

function showDetails(id: string) {
  retryFeedback.value = ''
  select(id)
}

function selectFile(event: Event) {
  file.value = (event.target as HTMLInputElement).files?.[0] ?? null
  fileError.value = file.value ? validateDocumentFile(file.value) : ''
}

async function sendFile() {
  if (!file.value || fileError.value || uploading.value) return
  const result = await upload(file.value)
  file.value = null
  if (uploadInput.value) uploadInput.value.value = ''
  if (!result) return
  uploadOpen.value = false
  if (result.document) {
    const document = result.document
    feedback.value = { text: `文件已保存，${indexStatusLabels[document.index_status]}。${statusGuidance(document.index_status)}`,
      isError: document.index_status === 'FAILED', id: document.id }
  } else {
    feedback.value = { text: result.savedId ? `文件已保存。${result.error}` : result.error,
      isError: true, id: result.savedId ?? undefined }
  }
}

async function retry() {
  const id = selected.value
  if (!id || writers.has(id)) return
  retryFeedback.value = ''
  const result = await reindex(id)
  if (selected.value === id && result) retryFeedback.value = result.document
    ? `本次索引状态为「${indexStatusLabels[result.document.index_status]}」。` : result.error
}

watch(uploadOpen, (open) => {
  if (!open && !uploading.value) {
    file.value = null
    fileError.value = ''
  }
})
</script>

<template>
  <div class="commerce knowledge-page">
    <div class="page-heading knowledge-heading">
      <h1>知识库管理</h1>
      <ElButton v-if="!auth.isDemo" type="primary" :disabled="!canUpload" :title="uploadHint" @click="uploadOpen = true">
        <Upload :size="16" aria-hidden="true" />上传文档
      </ElButton>
    </div>

    <section class="surface list-panel" aria-labelledby="knowledge-list-title">
      <h2 class="sr-only" id="knowledge-list-title">文档列表</h2>
      <form class="filter-bar" @submit.prevent="search">
        <label class="business-field search-field">
          <span>文件名称</span>
          <span class="field-icon-wrap"><Search :size="17" aria-hidden="true" />
            <input v-model="keyword" type="search" placeholder="搜索文件名称" />
          </span>
        </label>
        <label class="business-field">
          <span>索引状态</span>
          <select v-model="status">
            <option value="">全部状态</option>
            <option v-for="(label, value) in indexStatusLabels" :key="value" :value="value">{{ label }}</option>
          </select>
        </label>
        <div class="filter-actions">
          <ElButton type="primary" native-type="submit">查询</ElButton>
          <ElButton @click="resetFilters">重置</ElButton>
        </div>
        <button class="outline-action" type="button" :disabled="loading" @click="reload">
          <RefreshCw :size="14" aria-hidden="true" />刷新列表
        </button>
      </form>
      <p v-if="filterError" class="filter-error" role="alert">{{ filterError }}</p>
      <div v-if="feedback" class="knowledge-feedback" :class="{ 'knowledge-feedback--error': feedback.isError }">
        <p :role="feedback.isError ? 'alert' : 'status'">{{ feedback.text }}</p>
        <button v-if="feedback.id" class="text-button" type="button" @click="showDetails(feedback.id)">查看文档</button>
      </div>

      <ViewState v-if="loading" kind="loading" title="正在加载文档" />
      <ViewState v-else-if="error" kind="error" :title="routeUnavailable ? '知识库暂不可用' : '文档加载失败'"
        :message="error" action="重试" @action="reload" />
      <ViewState v-else-if="data && !rows.length" kind="empty" :title="filtered ? '没有符合条件的文档' : '暂无文档'"
        :message="filtered ? '可以调整文件名称或索引状态后重新查询。'
          : auth.isDemo ? '演示账号仅支持只读查看；6 篇合成门店规则文档需经独立授权索引后展示。'
            : '上传 PDF 或 Markdown 文件，开始整理店铺知识。'" />
      <div v-else-if="data" class="table-wrap">
        <table class="data-table knowledge-table" aria-label="文档列表">
          <thead><tr><th scope="col">文档</th><th scope="col">文件大小</th><th scope="col">索引状态</th>
            <th scope="col">分块</th><th scope="col">创建时间</th><th scope="col">更新时间</th><th scope="col" class="table-action">操作</th></tr></thead>
          <tbody>
            <tr v-for="item in rows" :key="item.id">
              <td class="primary-cell">
                <span class="item-name"><span class="catalog-icon"><FileText :size="19" aria-hidden="true" /></span>
                  <span class="knowledge-document-name"><strong>{{ item.original_filename }}</strong>
                    <small>{{ item.file_type === 'PDF' ? 'PDF' : 'Markdown' }}</small></span>
                </span>
              </td>
              <td class="numeric" data-label="文件大小">{{ formatFileSize(item.file_size) }}</td>
              <td data-label="索引状态">
                <span class="commerce-status" :class="'commerce-status--' + item.index_status">{{ indexStatusLabels[item.index_status] }}</span>
                <small v-if="paused.has(item.id)" class="knowledge-poll-note">自动查询已暂停</small>
              </td>
              <td class="numeric" data-label="分块">{{ item.chunk_count === null ? '—' : formatCount(item.chunk_count) }}</td>
              <td class="optional-cell" data-label="创建时间">{{ formatShopTime(item.created_at) }}</td>
              <td class="optional-cell" data-label="更新时间">{{ formatShopTime(item.updated_at) }}</td>
              <td class="table-action"><button class="text-button" type="button" aria-label="查看详情" @click="showDetails(item.id)">
                详情<ChevronRight :size="14" aria-hidden="true" /></button></td>
            </tr>
          </tbody>
        </table>
      </div>
      <PageControls v-if="data || page > 1" :page="page" :page-size="pageSize" :total="total" :has-next="hasNext"
        :loading="loading" @page="changePage" @size="changeSize" />
    </section>

    <RecordDrawer v-model="detailOpen" title="文档详情" :loading="detailLoading" :error="detailError" @retry="refreshDetail(true)">
      <template v-if="detail">
        <div class="drawer-record-heading knowledge-detail-heading">
          <span class="catalog-icon"><FileText :size="23" aria-hidden="true" /></span>
          <div><h2>{{ detail.original_filename }}</h2><p>{{ detail.file_type === 'PDF' ? 'PDF' : 'Markdown' }}</p></div>
        </div>
        <dl class="record-facts">
          <div><dt>索引状态</dt><dd><span class="commerce-status" :class="'commerce-status--' + detail.index_status">{{ indexStatusLabels[detail.index_status] }}</span></dd></div>
          <div><dt>索引尝试号</dt><dd>{{ formatCount(detail.index_attempt) }}</dd></div>
          <div><dt>文件大小</dt><dd>{{ formatFileSize(detail.file_size) }}</dd></div>
          <div><dt>分块数量</dt><dd>{{ detail.chunk_count === null ? '—' : formatCount(detail.chunk_count) }}</dd></div>
          <div><dt>开始处理</dt><dd>{{ formatShopTime(detail.index_started_at) }}</dd></div>
          <div><dt>处理期限</dt><dd>{{ formatShopTime(detail.index_deadline_at) }}</dd></div>
          <div><dt>处理完成</dt><dd>{{ formatShopTime(detail.index_finished_at) }}</dd></div>
          <div><dt>创建时间</dt><dd>{{ formatShopTime(detail.created_at) }}</dd></div>
          <div><dt>更新时间</dt><dd>{{ formatShopTime(detail.updated_at) }}</dd></div>
        </dl>
        <p v-if="detail.index_status === 'PROCESSING'" class="knowledge-detail-note">文件已保存，正在建立索引。可稍后刷新状态；离开页面不会中断服务端处理。</p>
        <p v-else-if="detail.index_status === 'FAILED'" class="knowledge-detail-note">
          {{ indexErrorMessage(detail.error_code) }} 可先尝试重新索引；如果再次失败，请检查文件能否正常提取文本。
        </p>
        <p v-else class="knowledge-detail-note">索引就绪表示该文档可用于知识库问答；生产 RAG 启用仍需独立验收。</p>
        <p v-if="paused.has(detail.id)" class="knowledge-detail-note" role="status">自动查询已暂停，可手动刷新状态。</p>
        <p v-if="retryFeedback" class="knowledge-detail-note" role="status">{{ retryFeedback }}</p>
        <div class="knowledge-actions">
          <ElButton @click="refreshDetail(true)">刷新状态</ElButton>
          <ElButton v-if="!auth.isDemo && detail.index_status === 'FAILED'" type="primary" :loading="writers.has(detail.id)" @click="retry">
            {{ writers.has(detail.id) ? '正在提交索引请求' : '重新索引' }}
          </ElButton>
        </div>
      </template>
    </RecordDrawer>

    <RecordDrawer v-model="uploadOpen" title="上传知识文档" :loading="false" error="">
      <form class="knowledge-upload" @submit.prevent="sendFile">
        <p>选择文件后，系统会先保存文档，再自动建立索引。索引完成前，文档不会用于问答。</p>
        <ul class="knowledge-upload-guide">
          <li>支持 PDF 或 UTF-8 Markdown（.md），单个文件最大 10 MiB。</li>
          <li>PDF 需要能够提取文本；扫描图片型 PDF 可能无法建立索引。</li>
          <li>上传会等待本次索引结果，页面不会显示虚假进度。离开页面不会中断服务端处理。</li>
        </ul>
        <label for="knowledge-file">选择文件</label>
        <input id="knowledge-file" ref="uploadInput" type="file" accept=".pdf,.md" :disabled="uploading" @change="selectFile" />
        <p v-if="fileError" class="knowledge-file-error" role="alert">{{ fileError }}</p>
        <p v-if="uploading" role="status">文件已提交，正在等待索引结果，请稍候。</p>
        <div class="knowledge-status-guide">
          <strong>状态说明</strong>
          <p><span class="commerce-status commerce-status--PROCESSING">正在处理</span> 文件已保存，索引尚未完成。</p>
          <p><span class="commerce-status commerce-status--READY">索引就绪</span> 可用于知识库问答，不代表生产 RAG 验收通过。</p>
          <p><span class="commerce-status commerce-status--FAILED">索引失败</span> 可在文档详情查看原因并重新索引。</p>
        </div>
        <div class="knowledge-actions">
          <ElButton type="primary" native-type="submit" :loading="uploading" :disabled="!file || Boolean(fileError)">
            {{ uploading ? '正在处理请求' : '确认上传' }}
          </ElButton>
        </div>
      </form>
    </RecordDrawer>
  </div>
</template>
