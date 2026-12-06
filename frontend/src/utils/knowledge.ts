import { ApiError } from '../api/client'

export const MAX_DOCUMENT_BYTES = 10 * 1024 * 1024
const errorLabels: Record<string, string> = {
  FILE_TOO_LARGE: '文件大小不能超过 10 MiB。',
  FILE_TYPE_UNSUPPORTED: '请选择 PDF 或 Markdown（.md）文件。',
  PARAM_INVALID: '请求参数无效，请检查文件名或筛选条件。',
  DOCUMENT_NO_TEXT: '未提取到有效文本。请使用可选中文本的 PDF 或 UTF-8 Markdown 文件。',
  DOCUMENT_INVALID: '无法读取文件内容，请检查文件格式和编码。',
  DOCUMENT_FILE_MISSING: '原文件不可用，请联系管理员。',
  DOCUMENT_STATE_CONFLICT: '文档状态已变化，请查看最新状态。',
  INDEX_ATTEMPT_CONFLICT: '索引尝试号已变化，请查看最新状态。',
  INDEX_ATTEMPT_EXHAUSTED: '索引尝试次数已达上限，请联系管理员。',
  INDEX_PREVIOUS_ATTEMPT_UNCERTAIN: '暂时无法确认上次索引已结束，请稍后查询。',
  INDEX_ALREADY_RUNNING: '文档正在处理，请稍后查询。',
  INDEX_CONFIG_UNAVAILABLE: '知识库索引配置暂不可用，请联系管理员。',
  AUTH_STATE_UNAVAILABLE: '暂时无法核验登录状态，请稍后再试。',
  MILVUS_UNAVAILABLE: '索引服务暂不可用，请稍后再试。',
  AGENT_UNAVAILABLE: '索引服务暂不可用，请稍后再试。',
  EMBEDDING_FAILED: '文档向量处理失败，请稍后再试。',
  INDEX_FAILED: '文档索引处理失败，请查看文档详情。',
  INDEX_TIMEOUT: '索引处理超时，请查询文档状态。',
}

export function indexErrorMessage(code: string | null) {
  return code && Object.hasOwn(errorLabels, code) ? errorLabels[code] : '索引未完成，请查看最新状态。'
}

export function knowledgeError(error: unknown, action: 'list' | 'detail' | 'write') {
  if (!(error instanceof ApiError)) return '暂时无法获取文档信息，请稍后再试。'
  if (error.kind === 'unauthorized') return '登录已失效，请重新登录。'
  if (error.kind === 'forbidden') return '当前账号无权访问知识库。'
  if (error.http?.status === 404) return action === 'list'
    ? '当前环境的知识库文档管理尚未开放。' : '该文档不可访问，或知识库文档管理尚未开放。'
  if (error.code && Object.hasOwn(errorLabels, error.code)) return errorLabels[error.code]
  if (action === 'write' && (error.kind === 'network' || error.kind === 'protocol' || (error.http?.status ?? 0) >= 500)) {
    return '暂时无法确认操作结果，请刷新文档列表或详情后再决定是否重试。'
  }
  return action === 'write' ? '操作未完成，请稍后再试。' : '暂时无法获取文档信息，请重试。'
}

export function validateDocumentFile(file: File) {
  if (!/\.(pdf|md)$/i.test(file.name)) return errorLabels.FILE_TYPE_UNSUPPORTED
  if (file.size > MAX_DOCUMENT_BYTES) return errorLabels.FILE_TOO_LARGE
  if (file.size === 0) return '文件为空，请选择有内容的文件。'
  if (Array.from(file.name).length > 255 || /[/\\\x00-\x1f\x7f-\x9f]/.test(file.name)) {
    return '文件名过长或含有不支持的字符。'
  }
  return ''
}

export function formatFileSize(value: string) {
  const bytes = Number(value)
  if (bytes >= 1024 ** 2) return `${(bytes / 1024 ** 2).toFixed(1)} MiB`
  if (bytes >= 1024) return `${(bytes / 1024).toFixed(1)} KiB`
  return `${value} B`
}
