import type {
  Order, OrderDetail, OrderStatus, Page, Product, Refund, RefundSummary, SalesSummary, StatisticsInterval, TopProducts,
} from '../src/types/commerce'

const fixtureProductNames = [
  '雾白陶瓷咖啡杯', '月光玻璃水壶', '原木托盘', '亚麻收纳袋', '手作早餐盘', '棉麻餐桌布',
  '织纹置物篮', '青釉小碗', '木柄咖啡勺', '海盐香薰蜡烛', '双层玻璃随行杯', '陶瓷花器',
]
const catalog: Product[] = fixtureProductNames.map((name, index) => ({
  id: String(301 + index), sku: `SG-${String(301 + index).padStart(4, '0')}`, name,
  price: (48 + index * 7.5).toFixed(2), status: index === 2 || index === 8 ? 'OFF_SHELF' : 'ON_SALE',
  created_at: `2026-11-${String(27 - index).padStart(2, '0')}T03:00:00.000Z`, updated_at: '2026-12-05T02:00:00.000Z',
}))
const day = 86_400_000
const defaultInterval: StatisticsInterval = {
  start_time: '2026-11-28T16:00:00.000Z', end_time: '2026-12-05T16:00:00.000Z',
  time_zone: 'Asia/Shanghai', boundary: '[start,end)',
}
const toCents = (value: string) => Number(value.replace('.', ''))
const toMoney = (cents: number) => (cents / 100).toFixed(2)
const iso = (time: number) => new Date(time).toISOString()
const statuses: OrderStatus[] = ['PAID', 'COMPLETED', 'CREATED', 'CANCELLED', 'COMPLETED']
const orders: OrderDetail[] = Array.from({ length: 16 }, (_, index) => {
  const date = Date.parse('2026-12-05T09:30:00Z') - index * 34_560_000
  const status = statuses[index % statuses.length]
  const product = catalog[[0, 1, 4, 0, 3, 5, 1, 0][index % 8]]
  const quantity = [3, 2, 1, 4, 2, 5, 3, 1][index % 8]
  const paid = status === 'PAID' || status === 'COMPLETED'
  const amount = toMoney(toCents(product.price) * quantity)
  const orderedAt = iso(date)
  const order: Order = {
    id: String(701 + index), order_no: `DD-DEMO-${String(index + 1).padStart(4, '0')}`, status,
    order_amount: amount, paid_amount: paid ? amount : null, ordered_at: orderedAt,
    paid_at: paid ? iso(date + 60_000) : null,
    completed_at: status === 'COMPLETED' ? iso(date + 960_000) : null,
    cancelled_at: status === 'CANCELLED' ? iso(date + 330_000) : null,
    created_at: orderedAt, updated_at: iso(date + 960_000),
  }
  const refunds: Refund[] = index === 0 || index === 4 ? [{
    id: String(900 + index), refund_no: `TK-DEMO-${index + 1}`, status: index === 0 ? 'SUCCEEDED' : 'FAILED',
    amount: product.price, reason: '顾客申请退回一件商品', failure_reason: index === 4 ? '演示退款未确认' : null,
    requested_at: iso(date + 4_000_000), succeeded_at: index === 0 ? iso(date + 4_060_000) : null,
  }] : []
  return { order, items: [{ id: String(801 + index), line_no: 1, product_id: product.id,
    product_name: product.name, unit_price: product.price, quantity, line_amount: amount }], refunds }
})

function intervalFrom(query: URLSearchParams): StatisticsInterval | null {
  if (query.get('time_zone') !== 'Asia/Shanghai') return null
  const start = query.get('start_time')
  const end = query.get('end_time')
  if (start === null && end === null) return defaultInterval
  if (!start || !end) return null
  const runtime = Date.parse(end) - Date.parse(start)
  if (!Number.isFinite(runtime) || runtime <= 0 || runtime > 366 * day) return null
  return { ...defaultInterval, start_time: iso(Date.parse(start)), end_time: iso(Date.parse(end)) }
}

function inside(value: string | null, start: string | null, end: string | null) {
  return value !== null && (!start || Date.parse(value) >= Date.parse(start))
    && (!end || Date.parse(value) < Date.parse(end))
}

function pageOf<T>(items: T[], query: URLSearchParams): Page<T> {
  const page = Number(query.get('page') ?? 1)
  const size = Number(query.get('page_size') ?? 20)
  return { page, page_size: size, items: items.slice((page - 1) * size, page * size), total: String(items.length) }
}

function stats(path: string, query: URLSearchParams, interval: StatisticsInterval) {
  const { start_time: start, end_time: end } = interval
  const paid = orders.filter(({ order }) => inside(order.paid_at, start, end))
  if (path === '/api/v1/analytics/sales-summary') {
    const dateFormat = new Intl.DateTimeFormat('sv-SE', { timeZone: 'Asia/Shanghai', dateStyle: 'short' })
    const first = Date.parse(dateFormat.format(new Date(start)))
    const last = Date.parse(dateFormat.format(new Date(Date.parse(end) - 1)))
    const daily = []
    for (let date = first; date <= last; date += day) {
      const businessDate = iso(date).slice(0, 10)
      const matches = paid.filter(({ order }) => order.paid_at && dateFormat.format(new Date(order.paid_at)) === businessDate)
      daily.push({ business_date: businessDate, sales_amount: toMoney(matches.reduce((sum, { order }) =>
        sum + toCents(order.paid_amount ?? '0.00'), 0)), paid_order_count: String(matches.length) })
    }
    return { interval, currency: 'CNY', basis: 'PAID_AT_GROSS', has_data: paid.length > 0,
      sales_amount: toMoney(daily.reduce((sum, row) => sum + toCents(row.sales_amount), 0)),
      paid_order_count: String(paid.length), daily } satisfies SalesSummary
  }
  if (path === '/api/v1/analytics/top-products') {
    const top = Number(query.get('top_n') ?? 10)
    const quantities = new Map<string, number>()
    for (const { items } of paid) {
      for (const item of items) quantities.set(item.product_id, (quantities.get(item.product_id) ?? 0) + item.quantity)
    }
    const items = [...quantities].sort(([a, quantityA], [b, quantityB]) => quantityB - quantityA || Number(a) - Number(b))
      .slice(0, top).map(([id, quantity], index) => ({ rank: index + 1, product_id: id, quantity: String(quantity),
        product_name: catalog.find((product) => product.id === id)!.name }))
    return { interval, basis: 'PAID_AT_GROSS_QUANTITY', top_n: top, has_data: items.length > 0, items } satisfies TopProducts
  }
  if (path === '/api/v1/analytics/refund-summary') {
    const matches = orders.map(({ refunds }) => refunds.filter((refund) => inside(refund.succeeded_at, start, end)))
    const refunds = matches.flat()
    return { interval, currency: 'CNY', basis: 'SUCCEEDED_AT', has_data: refunds.length > 0,
      refund_amount: toMoney(refunds.reduce((sum, refund) => sum + toCents(refund.amount), 0)),
      refund_count: String(refunds.length), refunded_order_count: String(matches.filter((items) => items.length > 0).length) } satisfies RefundSummary
  }
}

export function findDemoCommerce(url: URL): { status: number; code: string; message: string; data?: unknown } | null {
  const { pathname, searchParams: query } = url
  const success = (data: unknown) => ({ status: 200, code: 'OK', message: '成功', data })
  const missing = { status: 404, code: 'RESOURCE_NOT_FOUND', message: '记录不存在' }
  const invalid = { status: 400, code: 'PARAM_INVALID', message: '日期或时区无效' }
  if (pathname === '/api/v1/products') {
    return success(pageOf(catalog.filter((product) =>
      (!query.get('status') || product.status === query.get('status'))
      && product.name.includes(query.get('keyword') ?? '')), query))
  }
  if (pathname.startsWith('/api/v1/products/')) {
    const product = catalog.find((entry) => entry.id === pathname.split('/').at(-1))
    return product ? success(product) : missing
  }
  if (pathname === '/api/v1/orders') {
    const filtered = orders.map(({ order }) => order).filter((order) =>
      (!query.get('order_no') || order.order_no === query.get('order_no'))
      && (!query.get('status') || order.status === query.get('status'))
      && inside(order.ordered_at, query.get('ordered_start'), query.get('ordered_end')))
    return success(pageOf(filtered, query))
  }
  if (pathname.startsWith('/api/v1/orders/')) {
    const detail = orders.find(({ order }) => order.id === pathname.split('/').at(-1))
    return detail ? success(detail) : missing
  }
  if (pathname.startsWith('/api/v1/analytics/')) {
    const interval = intervalFrom(query)
    if (!interval) return invalid
    const result = stats(pathname, query, interval)
    return result ? success(result) : null
  }
  return null
}
