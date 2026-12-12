export interface Conversation {
  id: string
  title: string | null
  created_at: string
  updated_at: string
}

export interface ChatSource {
  document_id: string
  chunk_id: string
  original_filename: string
  page: number | null
  heading: string | null
}

export interface Message {
  id: string
  execution_id: string
  seq_no: string
  role: 'USER' | 'ASSISTANT'
  content: string
  status: 'COMPLETE' | 'PARTIAL'
  sources: ChatSource[] | null
  created_at: string
}

export interface MessageHistory {
  items: Message[]
  page_size: number
  has_more: boolean
  next_before_seq_no: string | null
}

export interface ChatRequest {
  conversation_id: string
  client_request_id: string
  content: string
}

interface EventHeader {
  requestId: string
  execution_id: string
  conversation_id: string
  seq: number
  timestamp: string
}

export const terminalExecutionStatuses = ['SUCCEEDED', 'PARTIAL', 'FAILED', 'INTERRUPTED'] as const
export type TerminalExecutionStatus = typeof terminalExecutionStatuses[number]
export type ExecutionStatus = 'RUNNING' | TerminalExecutionStatus

export interface ExecutionView {
  id: string
  conversation_id: string
  client_request_id: string
  status: ExecutionStatus
  started_at: string
  deadline_at: string
  finished_at: string | null
  duration_ms: string | null
  prompt_tokens: string | null
  completion_tokens: string | null
  assistant_message_id: string | null
  error_code: string | null
  error_message: string | null
  tool_names?: string[] | null
}

export type ChatEvent = EventHeader & (
  | { event: 'status'; stage: string; message: string }
  | { event: 'delta'; text: string }
  | { event: 'sources'; items: ChatSource[] }
  | { event: 'error'; code: string; message: string; retryable: boolean }
  | { event: 'done'; status: TerminalExecutionStatus; persisted: boolean;
      assistant_message_id: string | null; duration_ms: string | null; prompt_tokens: string | null; completion_tokens: string | null }
)

export type ExecutionDone = Extract<ChatEvent, { event: 'done' }>
