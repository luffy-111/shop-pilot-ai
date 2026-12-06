export interface Page<T> {
  items: T[]
  page: number
  page_size: number
  total: string
}

export interface PageQuery {
  page: number
  page_size: number
}

export type ProductStatus = 'ON_SALE' | 'OFF_SHELF'
export type OrderStatus = 'CREATED' | 'PAID' | 'COMPLETED' | 'CANCELLED'
export type RefundStatus = 'PROCESSING' | 'SUCCEEDED' | 'FAILED'

export interface Product {
  id: string
  sku: string
  name: string
  price: string
  status: ProductStatus
  created_at: string
  updated_at: string
}

export interface ProductFilters {
  keyword?: string
  status?: ProductStatus
}

export interface Order {
  id: string
  order_no: string
  status: OrderStatus
  order_amount: string
  paid_amount: string | null
  ordered_at: string
  paid_at: string | null
  completed_at: string | null
  cancelled_at: string | null
  created_at: string
  updated_at: string
}

export interface OrderFilters {
  order_no?: string
  status?: OrderStatus
  ordered_start?: string
  ordered_end?: string
}

export interface OrderItem {
  id: string
  line_no: number
  product_id: string
  product_name: string
  unit_price: string
  quantity: number
  line_amount: string
}

export interface Refund {
  id: string
  refund_no: string
  status: RefundStatus
  amount: string
  reason: string | null
  failure_reason: string | null
  requested_at: string
  succeeded_at: string | null
}

export interface OrderDetail {
  order: Order
  items: OrderItem[]
  refunds: Refund[]
}

export interface TimeRange {
  start_time: string
  end_time: string
}

export interface StatisticsInterval extends TimeRange {
  time_zone: 'Asia/Shanghai'
  boundary: '[start,end)'
}

export interface DailySales {
  business_date: string
  sales_amount: string
  paid_order_count: string
}

export interface SalesSummary {
  interval: StatisticsInterval
  currency: 'CNY'
  basis: 'PAID_AT_GROSS'
  sales_amount: string
  paid_order_count: string
  has_data: boolean
  daily: DailySales[]
}

export interface RankedProduct {
  rank: number
  product_id: string
  product_name: string
  quantity: string
}

export interface TopProducts {
  interval: StatisticsInterval
  basis: 'PAID_AT_GROSS_QUANTITY'
  top_n: number
  has_data: boolean
  items: RankedProduct[]
}

export interface RefundSummary {
  interval: StatisticsInterval
  currency: 'CNY'
  basis: 'SUCCEEDED_AT'
  refund_amount: string
  refund_count: string
  refunded_order_count: string
  has_data: boolean
}
