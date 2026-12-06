import { terminalExecutionStatuses } from '../types/assistant'
import type { ExecutionStatus } from '../types/assistant'

export const RECOVERY_STORAGE_KEY = 'shoppilot.merchant.recovery.v1'
export interface RecoveryOwner { userId: string; merchantId: string }
export interface RecoveryMetadata {
  conversationId: string
  clientRequestId: string
  executionId: string | null
  startedAt: number
  connection: 'opening' | 'receiving' | 'disconnected' | 'ended'
  lastStatus: ExecutionStatus | null
}

const decimalId = /^[1-9]\d{0,18}$/
const connections = new Set(['opening', 'receiving', 'disconnected', 'ended'])
const statuses = new Set<string>(['RUNNING', ...terminalExecutionStatuses])

export function clearRecoveryStorage() {
  try { sessionStorage.removeItem(RECOVERY_STORAGE_KEY) } catch { /* 浏览器可能禁用存储。 */ }
}

export function readRecoveryStorage(owner: RecoveryOwner) {
  try {
    const raw = sessionStorage.getItem(RECOVERY_STORAGE_KEY)
    if (!raw) return []
    const saved = JSON.parse(raw)
    if (saved?.owner?.userId !== owner.userId || saved?.owner?.merchantId !== owner.merchantId
      || !Array.isArray(saved.pending)) {
      clearRecoveryStorage()
      return []
    }
    const records = new Map<string, RecoveryMetadata>()
    for (const item of saved.pending) {
      if (!item || typeof item.conversationId !== 'string' || !decimalId.test(item.conversationId)
        || typeof item.clientRequestId !== 'string' || !/^[A-Za-z0-9._:-]{1,64}$/.test(item.clientRequestId)
        || (item.executionId !== null && (typeof item.executionId !== 'string' || !decimalId.test(item.executionId)))
        || !Number.isSafeInteger(item.startedAt) || item.startedAt <= 0 || !connections.has(item.connection)
        || (item.lastStatus !== null && (!item.executionId || !statuses.has(item.lastStatus)))) continue
      records.set(item.conversationId, {
        conversationId: item.conversationId, clientRequestId: item.clientRequestId, executionId: item.executionId,
        startedAt: item.startedAt, connection: item.connection, lastStatus: item.lastStatus,
      })
    }
    return [...records.values()]
  } catch {
    clearRecoveryStorage()
    return []
  }
}

export function writeRecoveryStorage(owner: RecoveryOwner, entries: Iterable<RecoveryMetadata>) {
  const pending = Array.from(entries, ({ conversationId, clientRequestId, executionId, startedAt, connection, lastStatus }) =>
    ({ conversationId, clientRequestId, executionId, startedAt, connection, lastStatus }))
  if (!pending.length) {
    clearRecoveryStorage()
    return
  }
  try { sessionStorage.setItem(RECOVERY_STORAGE_KEY, JSON.stringify({ owner, pending })) } catch { /* 内存恢复仍可用。 */ }
}
