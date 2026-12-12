/**
 * 智能助手前端能力与工具名称单一真源；与后端 Batch 02 六项已开放能力保持一致。
 */

export const ASSISTANT_CAPABILITY_SUMMARY =
  '查询店铺商品列表与商品详情、订单列表与订单详情、指定时间区间的销售额统计，以及已就绪的知识库文档。'

export const ASSISTANT_TOOL_LABELS: Record<string, string> = {
  get_sales_summary: '销售额与付款订单统计',
  list_products: '商品列表查询',
  get_product_detail: '商品详情查询',
  list_orders: '订单列表查询',
  get_order_detail: '订单详情查询',
  search_store_knowledge: '店铺知识库检索',
}

export function formatToolDisplayName(toolName: string): string {
  return ASSISTANT_TOOL_LABELS[toolName] ?? toolName
}

export function isSoftNoticeErrorCode(errorCode: string): boolean {
  return errorCode === 'CAPABILITY_UNSUPPORTED' || errorCode === 'MISSING_BUSINESS_PARAM'
}

export function assistantErrorHeadline(errorCode: string): string {
  switch (errorCode) {
    case 'CAPABILITY_UNSUPPORTED':
      return '当前能力暂不支持'
    case 'MISSING_BUSINESS_PARAM':
      return '需补充查询条件'
    case 'PARAM_INVALID':
      return '请求参数不合法'
    case 'TOOL_CALL_FAILED':
    case 'TOOL_TIMEOUT':
      return '业务工具查询失败'
    case 'MODEL_CALL_FAILED':
    case 'MODEL_TIMEOUT':
    case 'MODEL_UNAVAILABLE':
      return '模型服务暂时不可用'
    case 'EXECUTION_SCOPE_DENIED':
    case 'MERCHANT_SCOPE_REQUIRED':
      return '权限不足'
    default:
      return ''
  }
}
