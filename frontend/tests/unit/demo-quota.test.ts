import assert from 'node:assert/strict'
import test from 'node:test'
import { formatDemoQuotaText, parseDemoQuota } from '../../src/utils/demoQuota'

test('parseDemoQuota accepts valid server-configured snapshot and formats dynamically', () => {
  const parsed = parseDemoQuota({
    business_date: '2026-12-24',
    time_zone: 'Asia/Shanghai',
    daily_questions_limit: 6,
    used_questions: 2,
    remaining_questions: 4,
    shared: true,
    snapshot_at: '2026-12-24T10:30:00.000Z',
  })
  assert.ok(parsed)
  assert.equal(formatDemoQuotaText('ready', parsed), '今日共享提问额度：剩余 4 / 6 次')
})

test('formatDemoQuotaText distinguishes exhausted and unavailable states clearly', () => {
  const exhausted = parseDemoQuota({
    business_date: '2026-12-24',
    time_zone: 'Asia/Shanghai',
    daily_questions_limit: 8,
    used_questions: 8,
    remaining_questions: 0,
    shared: true,
    snapshot_at: '2026-12-24T10:30:00.000Z',
  })
  assert.ok(exhausted)
  assert.equal(formatDemoQuotaText('ready', exhausted), '今日共享提问额度：剩余 0 / 8 次（今日共享额度已满）')
  assert.equal(formatDemoQuotaText('unavailable', null), '今日共享提问额度：暂不可用')
  assert.equal(formatDemoQuotaText('loading', null), '今日共享提问额度：查询中…')
})

test('parseDemoQuota rejects malformed or out-of-range payloads instead of faking zero or unlimited', () => {
  assert.equal(parseDemoQuota(null), null)
  assert.equal(parseDemoQuota({
    business_date: '2026-12-24',
    time_zone: 'UTC',
    daily_questions_limit: 8,
    used_questions: 0,
    remaining_questions: 8,
    shared: true,
    snapshot_at: '2026-12-24T10:30:00.000Z',
  }), null)
  assert.equal(parseDemoQuota({
    business_date: '2026-12-24',
    time_zone: 'Asia/Shanghai',
    daily_questions_limit: 8,
    used_questions: 0,
    remaining_questions: 9,
    shared: true,
    snapshot_at: '2026-12-24T10:30:00.000Z',
  }), null)
})
