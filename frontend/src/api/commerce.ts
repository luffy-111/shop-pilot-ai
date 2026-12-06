import { ApiError, apiRequest } from './client'
import type {
  Order, OrderDetail, OrderFilters, Page, PageQuery, Product, ProductFilters,
  RefundSummary, SalesSummary, TimeRange, TopProducts,
} from '../types/commerce'

type Params = Record<string, string | number | undefined>

async function get<T>(path: `/${string}`, params: Params, signal: AbortSignal, valid: (data: T) => boolean) {
  const query = new URLSearchParams()
  for (const [key, value] of Object.entries(params)) {
    if (value !== undefined && value !== '') query.set(key, String(value))
  }
  const suffix = query.size ? `?${query}` : ''
  const result = await apiRequest<T>(`${path}${suffix}`, { signal })
  if (!result || typeof result !== 'object' || !valid(result)) {
    throw new ApiError('protocol', '服务返回的业务数据不完整，请稍后重试。')
  }
  return result
}

function validPage<T>(result: Page<T>) {
  return Array.isArray(result.items) && /^\d+$/.test(result.total)
}

function validInterval(interval: TimeRange | undefined) {
  return Boolean(interval && Number.isFinite(Date.parse(interval.start_time))
    && Date.parse(interval.end_time) > Date.parse(interval.start_time))
}

export const productApi = {
  list: (query: PageQuery & ProductFilters, signal: AbortSignal) =>
    get<Page<Product>>('/v1/products', { ...query }, signal, validPage),
  detail: (id: string, signal: AbortSignal) =>
    get<Product>(`/v1/products/${encodeURIComponent(id)}`, {}, signal, (item) => item.id === id),
}

export const orderApi = {
  list: (query: PageQuery & OrderFilters, signal: AbortSignal) =>
    get<Page<Order>>('/v1/orders', { ...query }, signal, validPage),
  detail: (id: string, signal: AbortSignal) =>
    get<OrderDetail>(`/v1/orders/${encodeURIComponent(id)}`, {}, signal,
      (item) => item.order?.id === id && Array.isArray(item.items) && Array.isArray(item.refunds)),
}

function statisticsParams(range?: TimeRange) {
  return { time_zone: 'Asia/Shanghai', start_time: range?.start_time, end_time: range?.end_time }
}

export const analyticsApi = {
  sales: (range: TimeRange | undefined, signal: AbortSignal) =>
    get<SalesSummary>('/v1/analytics/sales-summary', statisticsParams(range), signal,
      (data) => validInterval(data.interval) && Array.isArray(data.daily)),
  topProducts: (range: TimeRange, signal: AbortSignal) =>
    get<TopProducts>('/v1/analytics/top-products', { ...statisticsParams(range), top_n: 5 }, signal,
      (data) => validInterval(data.interval) && Array.isArray(data.items)
        && data.items.every((item) => /^\d+$/.test(item?.quantity))),
  refunds: (range: TimeRange, signal: AbortSignal) =>
    get<RefundSummary>('/v1/analytics/refund-summary', statisticsParams(range), signal,
      (data) => validInterval(data.interval) && typeof data.refund_amount === 'string'),
}
