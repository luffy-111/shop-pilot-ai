import assert from 'node:assert/strict'
import test from 'node:test'
import { effectScope } from 'vue'
import { executionStatus, useChatExecutions } from '../../src/composables/useChatExecutions'
import {
  ASSISTANT_CAPABILITY_SUMMARY,
  assistantErrorHeadline,
  formatToolDisplayName,
  isSoftNoticeErrorCode,
} from '../../src/utils/assistantCapabilities'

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

test('assistantCapabilities maps all six tools and error headlines cleanly', () => {
  assert.equal(formatToolDisplayName('get_sales_summary'), '销售额与付款订单统计')
  assert.equal(formatToolDisplayName('list_products'), '商品列表查询')
  assert.equal(formatToolDisplayName('get_product_detail'), '商品详情查询')
  assert.equal(formatToolDisplayName('list_orders'), '订单列表查询')
  assert.equal(formatToolDisplayName('get_order_detail'), '订单详情查询')
  assert.equal(formatToolDisplayName('search_store_knowledge'), '店铺知识库检索')

  assert.equal(assistantErrorHeadline('CAPABILITY_UNSUPPORTED'), '当前能力暂不支持')
  assert.equal(assistantErrorHeadline('MISSING_BUSINESS_PARAM'), '需补充查询条件')
  assert.equal(assistantErrorHeadline('TOOL_CALL_FAILED'), '业务工具查询失败')
  assert.equal(assistantErrorHeadline('MODEL_TIMEOUT'), '模型服务暂时不可用')
  assert.equal(isSoftNoticeErrorCode('CAPABILITY_UNSUPPORTED'), true)
  assert.equal(isSoftNoticeErrorCode('TOOL_CALL_FAILED'), false)
  assert.ok(ASSISTANT_CAPABILITY_SUMMARY.includes('商品列表'))
  assert.ok(ASSISTANT_CAPABILITY_SUMMARY.includes('订单列表'))
})
