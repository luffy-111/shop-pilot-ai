import type { OrderStatus } from '../types/commerce'

export const SHOP_ZONE = 'Asia/Shanghai'
const SHOP_DATE = new Intl.DateTimeFormat('zh-CN', {
  timeZone: SHOP_ZONE, year: 'numeric', month: '2-digit', day: '2-digit',
})
const SHOP_TIME = new Intl.DateTimeFormat('zh-CN', {
  timeZone: SHOP_ZONE, year: 'numeric', month: '2-digit', day: '2-digit',
  hour: '2-digit', minute: '2-digit', hourCycle: 'h23',
})
const CLOCK = new Intl.DateTimeFormat('zh-CN', {
  timeZone: SHOP_ZONE, hour: '2-digit', minute: '2-digit', second: '2-digit', hourCycle: 'h23',
})
const OFFSET = new Intl.DateTimeFormat('en', { timeZone: SHOP_ZONE, timeZoneName: 'longOffset' })
const CURRENCY = new Intl.NumberFormat('zh-CN', { style: 'currency', currency: 'CNY' })
const INTEGER = new Intl.NumberFormat('zh-CN')
const DAY_MS = 86_400_000

export function formatCny(value: string | null) {
  if (value === null) return '—'
  const parts = /^(-?)(\d+)\.(\d{2})$/.exec(value)
  if (!parts) return '—'
  const [, sign, whole, fraction] = parts
  const amount = BigInt(whole)
  const units = sign ? (amount === 0n ? -0 : -amount) : amount
  return CURRENCY.formatToParts(units).map((part) => part.type === 'fraction' ? fraction : part.value).join('')
}

export function formatCount(value: string | number) {
  return /^\d+$/.test(String(value)) ? INTEGER.format(BigInt(value)) : '—'
}

export function formatShopDate(value: string | Date) { return SHOP_DATE.format(new Date(value)) }
export function formatShopTime(value: string | null) {
  const instant = value ? Date.parse(value) : NaN
  return Number.isFinite(instant) ? SHOP_TIME.format(instant) : '—'
}

// 未产生实际支付与已支付 0 元是两种业务状态，不能用同一个占位符表达。
export function formatPaidAmount(value: string | null, status: OrderStatus, paidAt: string | null) {
  if (value !== null) return formatCny(value)
  if (!paidAt && (status === 'CREATED' || status === 'CANCELLED')) return '未支付'
  return '—'
}

export function paidAmountHint(value: string | null, status: OrderStatus, paidAt: string | null) {
  if (value === null && !paidAt && (status === 'CREATED' || status === 'CANCELLED')) return '该订单尚未产生实际支付'
  return undefined
}

export function formatReadTime(value: Date) { return CLOCK.format(value) }

function offsetAt(time: number) {
  const part = OFFSET.formatToParts(time).find((entry) => entry.type === 'timeZoneName')
  const offset = /^GMT([+-])(\d{2}):(\d{2})$/.exec(part?.value ?? '')
  if (!offset) throw new Error('无法确定上海时区，请重试。')
  return (offset[1] === '+' ? 1 : -1) * (Number(offset[2]) * 60 + Number(offset[3])) * 60_000
}

function midnight(localDay: number) {
  const guess = localDay - offsetAt(localDay)
  return new Date(localDay - offsetAt(guess)).toISOString()
}

function calendarDay(input: string) {
  const date = Date.parse(`${input}T00:00:00.000Z`)
  if (!/^\d{4}-\d{2}-\d{2}$/.test(input) || !Number.isFinite(date)
    || new Date(date).toISOString().slice(0, 10) !== input) {
    throw new Error('请输入有效日期。')
  }
  return date
}

// 页面日期包含结束当天，接口结束端点为次日上海零点。
export function shanghaiDateRange(from: string, through: string) {
  if (!from || !through) throw new Error('请选择完整的开始和结束日期。')
  const first = calendarDay(from)
  const last = calendarDay(through)
  if (first > last) throw new Error('结束日期不能早于开始日期。')
  return { start_time: midnight(first), end_time: midnight(last + DAY_MS) }
}

export function statisticsDateRange(from: string, through: string) {
  const range = shanghaiDateRange(from, through)
  const start = Date.parse(range.start_time)
  const end = Date.parse(range.end_time)
  if (start < Date.parse('1970-01-01T00:00:01Z') || end > Date.parse('3001-01-19T00:00:00Z')) {
    throw new Error('所选日期超出可查询的统计范围。')
  }
  if (end - start > 366 * DAY_MS) throw new Error('统计区间最长为 366 天。')
  return range
}

export const productStatusLabels = { ON_SALE: '在售', OFF_SHELF: '已下架' } as const
export const orderStatusLabels = { CREATED: '待付款', PAID: '已付款', COMPLETED: '已完成', CANCELLED: '已取消' } as const
export const refundStatusLabels = { PROCESSING: '处理中', SUCCEEDED: '已退款', FAILED: '退款失败' } as const
