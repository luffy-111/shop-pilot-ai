export const indexStatusLabels = {
  PROCESSING: '正在处理',
  READY: '索引就绪',
  FAILED: '索引失败',
} as const
export type IndexStatus = keyof typeof indexStatusLabels

export interface KnowledgeDocument {
  id: string
  original_filename: string
  file_type: 'PDF' | 'MARKDOWN'
  file_size: string
  index_status: IndexStatus
  index_attempt: number
  chunk_count: number | null
  index_started_at: string | null
  index_deadline_at: string | null
  index_finished_at: string | null
  error_code: string | null
  error_message: string | null
  created_at: string
  updated_at: string
}

export interface KnowledgeFilters {
  keyword?: string
  index_status?: IndexStatus
}
