import type { DemoQuota } from '../types/auth'

export type DemoQuotaState = 'idle' | 'loading' | 'ready' | 'unavailable'

/** 严格校验服务端返回的 Demo 共享额度快照，防止异常响应被误显示为 0 或无限额度。 */
export function parseDemoQuota(raw: unknown): DemoQuota | null {
  if (!raw || typeof raw !== 'object' || Array.isArray(raw)) return null
  const record = raw as Record<string, unknown>
  const limit = record.daily_questions_limit
  const used = record.used_questions
  const remaining = record.remaining_questions
  if (typeof record.business_date !== 'string' || !/^\d{4}-\d{2}-\d{2}$/.test(record.business_date)) return null
  if (record.time_zone !== 'Asia/Shanghai') return null
  if (typeof limit !== 'number' || !Number.isSafeInteger(limit) || limit < 0) return null
  if (typeof used !== 'number' || !Number.isSafeInteger(used) || used < 0) return null
  if (typeof remaining !== 'number' || !Number.isSafeInteger(remaining) || remaining < 0 || remaining > limit) return null
  if (record.shared !== true) return null
  if (typeof record.snapshot_at !== 'string' || !Number.isFinite(Date.parse(record.snapshot_at))) return null
  return {
    business_date: record.business_date,
    time_zone: record.time_zone,
    daily_questions_limit: limit,
    used_questions: used,
    remaining_questions: remaining,
    shared: true,
    snapshot_at: record.snapshot_at,
  }
}

export function formatDemoQuotaText(state: DemoQuotaState, quota: DemoQuota | null): string {
  if (state === 'loading' && !quota) return '今日共享提问额度：查询中…'
  if (state === 'unavailable' || !quota) return '今日共享提问额度：暂不可用'
  const base = `今日共享提问额度：剩余 ${quota.remaining_questions} / ${quota.daily_questions_limit} 次`
  return quota.remaining_questions === 0 ? `${base}（今日共享额度已满）` : base
}
