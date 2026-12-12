import assert from 'node:assert/strict'
import test from 'node:test'
import { effectScope } from 'vue'
import { executionStatus, useChatExecutions } from '../../src/composables/useChatExecutions'

const header = {
  requestId: '11111111-1111-4111-8111-111111111111',
  execution_id: '901',
  conversation_id: '8',
  timestamp: '2026-12-12T06:30:00.000Z',
}

test('useChatExecutions records capability error code and friendly message without marking succeeded', () => {
  const scope = effectScope()
  scope.run(() => {
    const executions = useChatExecutions()
    executions.observe({
      ...header,
      seq: 1,
      event: 'error',
      code: 'CAPABILITY_UNSUPPORTED',
      message: '当前智能助手暂不支持直接查询商品列表，你可以前往商品管理页面查看。',
      retryable: false,
    })
    executions.observe({
      ...header,
      seq: 2,
      event: 'done',
      status: 'FAILED',
      persisted: true,
      assistant_message_id: null,
      duration_ms: '12',
      prompt_tokens: null,
      completion_tokens: null,
    })
    const record = executions.records.get('901')
    assert.ok(record)
    assert.equal(executionStatus(record), 'FAILED')
    assert.equal(record.streamErrorCode, 'CAPABILITY_UNSUPPORTED')
    assert.equal(record.streamError, '当前智能助手暂不支持直接查询商品列表，你可以前往商品管理页面查看。')
  })
  scope.stop()
})

test('useChatExecutions preserves fast-path succeeded zero-token done record', () => {
  const scope = effectScope()
  scope.run(() => {
    const executions = useChatExecutions()
    executions.observe({
      ...header,
      execution_id: '902',
      seq: 1,
      event: 'status',
      stage: 'accepted',
      message: '执行已登记',
    })
    executions.observe({
      ...header,
      execution_id: '902',
      seq: 2,
      event: 'done',
      status: 'SUCCEEDED',
      persisted: true,
      assistant_message_id: '55',
      duration_ms: '8',
      prompt_tokens: null,
      completion_tokens: null,
    })
    const record = executions.records.get('902')
    assert.ok(record)
    assert.equal(executionStatus(record), 'SUCCEEDED')
    assert.equal(record.streamErrorCode, '')
    assert.equal(record.done?.duration_ms, '8')
    assert.equal(record.done?.prompt_tokens, null)
  })
  scope.stop()
})
