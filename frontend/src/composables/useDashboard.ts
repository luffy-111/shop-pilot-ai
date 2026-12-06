import { onMounted, shallowRef } from 'vue'
import { analyticsApi, orderApi } from '../api/commerce'
import type { Order, Page, RefundSummary, SalesSummary, TimeRange, TopProducts } from '../types/commerce'
import { useResource } from './useResource'

export function useDashboard() {
  const sales = useResource<SalesSummary>()
  const ranking = useResource<TopProducts>()
  const refunds = useResource<RefundSummary>()
  const orders = useResource<Page<Order>>()
  const updatedAt = shallowRef<Date>()
  let interval: TimeRange | undefined

  function loadRanking() {
    const range = sales.data.value?.interval
    if (range) void ranking.load((signal) => analyticsApi.topProducts(range, signal))
  }

  function loadRefunds() {
    const range = sales.data.value?.interval
    if (range) void refunds.load((signal) => analyticsApi.refunds(range, signal))
  }

  async function loadStats() {
    ranking.reset()
    refunds.reset()
    updatedAt.value = undefined
    // 默认窗口由 Java 决定。复用它的两个绝对端点，其他统计即使晚到也不会重新跨日取窗口。
    const summary = await sales.load((signal) => analyticsApi.sales(interval, signal))
    if (!summary) return
    updatedAt.value = new Date()
    loadRanking()
    loadRefunds()
  }

  function setInterval(range?: TimeRange) {
    interval = range
    void loadStats()
  }

  function loadOrders() {
    void orders.load((signal) => orderApi.list({ page: 1, page_size: 5 }, signal))
  }

  function refresh() {
    void loadStats()
    loadOrders()
  }

  onMounted(refresh)
  return { sales, ranking, refunds, orders, updatedAt, loadStats, setInterval, loadOrders, loadRanking, loadRefunds, refresh }
}
