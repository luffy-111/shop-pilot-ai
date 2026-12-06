<script setup lang="ts">
import { computed, ref } from 'vue'
import { RouterLink } from 'vue-router'
import { ArrowRight, CalendarDays, CircleDollarSign, ReceiptText, RefreshCw, RotateCcw, ShoppingCart } from '@lucide/vue'
import { ElButton } from 'element-plus'
import ViewState from '../../components/ViewState.vue'
import { useDashboard } from '../../composables/useDashboard'
import { useAuthStore } from '../../stores/auth'
import shopPhoto from '../../assets/merchant-workspace.jpg'
import {
  formatCny, formatCount, formatPaidAmount, formatReadTime, formatShopDate, formatShopTime, orderStatusLabels, paidAmountHint,
  statisticsDateRange,
} from '../../utils/commerce'
import SalesTrend from './SalesTrend.vue'

const auth = useAuthStore()
const greetingName = computed(() => auth.user?.display_name || auth.user?.username)
const mode = ref<'default' | 'custom'>('default')
const from = ref('')
const through = ref('')
const dateError = ref('')
const { sales, ranking, refunds, orders, updatedAt, setInterval, loadStats, loadOrders, loadRanking, loadRefunds, refresh } =
  useDashboard()
const { data: salesData, loading: salesLoading, error: salesError } = sales
const { data: rankData, loading: rankLoading, error: rankError } = ranking
const { data: refundData, loading: refundLoading, error: refundError } = refunds
const { data: orderData, loading: orderLoading, error: orderError } = orders
const busy = computed(() => salesLoading.value || rankLoading.value || refundLoading.value || orderLoading.value)

const period = computed(() => {
  const interval = salesData.value?.interval
  if (!interval) return ''
  return `${formatShopDate(interval.start_time)} 至 ${formatShopDate(new Date(Date.parse(interval.end_time) - 1))}`
})

const metrics = computed(() => [
  { label: '销售额', icon: CircleDollarSign, tone: 'violet', value: salesData.value && formatCny(salesData.value.sales_amount),
    description: '按付款时间 · 未扣退款', loading: salesLoading.value, unavailable: Boolean(salesError.value) },
  { label: '付款订单数', icon: ShoppingCart, tone: 'blue', value: salesData.value && formatCount(salesData.value.paid_order_count),
    description: '区间内已付款订单', loading: salesLoading.value, unavailable: Boolean(salesError.value) },
  { label: '退款金额', icon: RotateCcw, tone: 'rose', value: refundData.value && formatCny(refundData.value.refund_amount),
    description: '按退款成功时间', loading: salesLoading.value || refundLoading.value, unavailable: Boolean(refundError.value || salesError.value) },
  { label: '成功退款笔数', icon: ReceiptText, tone: 'green', value: refundData.value && formatCount(refundData.value.refund_count),
    description: refundData.value ? `涉及 ${formatCount(refundData.value.refunded_order_count)} 笔订单` : '按退款成功时间',
    loading: salesLoading.value || refundLoading.value, unavailable: Boolean(refundError.value || salesError.value) },
])

function changeMode() {
  dateError.value = ''
  if (mode.value === 'default') setInterval()
}

function applyDates() {
  try {
    const range = statisticsDateRange(from.value, through.value)
    dateError.value = ''
    setInterval(range)
  } catch (error) {
    dateError.value = error instanceof Error ? error.message : '日期范围无效。'
  }
}

function rankWidth(quantity: string) {
  const peak = BigInt(rankData.value?.items[0]?.quantity ?? '0')
  return peak > 0n ? `${Number(BigInt(quantity) * 1_000n / peak) / 10}%` : '0%'
}
</script>

<template>
  <div class="commerce overview">
    <div class="page-heading overview-heading">
      <div><h1>经营概览</h1><p>查看销售、退款和最近订单。</p></div>
      <button class="outline-action" type="button" :disabled="busy" @click="refresh">
        <RefreshCw :size="16" aria-hidden="true" />刷新数据
      </button>
    </div>

    <section class="welcome-banner overview-welcome" aria-labelledby="welcome-title">
      <img :src="shopPhoto" alt="" fetchpriority="high" />
      <div class="welcome-content">
        <h2 id="welcome-title">你好，{{ greetingName }}</h2>
        <p>{{ auth.merchant?.name }}<span v-if="auth.merchant?.merchant_code"> · {{ auth.merchant.merchant_code }}</span></p>
      </div>
    </section>

    <section class="statistics-toolbar" aria-label="统计日期筛选">
      <div class="statistics-period"><span class="period-icon"><CalendarDays :size="18" aria-hidden="true" /></span>
        <div><strong>{{ period || '统计区间' }}</strong><p>上海时间 <span v-if="updatedAt">· 销售数据读取于 {{ formatReadTime(updatedAt) }}</span></p></div>
      </div>
      <form class="statistics-form" @submit.prevent="applyDates">
        <select v-model="mode" aria-label="统计日期范围" @change="changeMode">
          <option value="default">最近七个完整自然日</option>
          <option value="custom">自定义日期</option>
        </select>
        <div v-if="mode === 'custom'" class="date-inputs">
          <label class="business-field"><span>开始日期</span><input v-model="from" type="date" min="1970-01-02" max="3001-01-18" /></label>
          <label class="business-field"><span>结束日期</span><input v-model="through" type="date" min="1970-01-02" max="3001-01-18" /></label>
          <ElButton type="primary" native-type="submit">应用日期</ElButton>
        </div>
      </form>
      <p v-if="dateError" class="filter-error" role="alert">{{ dateError }}</p>
    </section>

    <section class="metrics-grid" aria-label="核心经营指标">
      <article v-for="metric in metrics" :key="metric.label" class="surface metric-card">
        <div class="metric-heading"><h2>{{ metric.label }}</h2><span class="metric-icon" :class="'metric-icon--' + metric.tone">
          <component :is="metric.icon" :size="19" aria-hidden="true" />
        </span></div>
        <p class="metric-value">{{ metric.value ?? '—' }}</p>
        <p class="metric-note">{{ metric.loading ? '读取中…' : metric.unavailable ? '暂未取得数据' : metric.description }}</p>
      </article>
    </section>
    <p v-if="refundError" class="section-error" role="alert">
      退款统计加载失败。{{ refundError }} <button class="text-button" type="button" @click="loadRefunds">重试退款统计</button>
    </p>

    <div class="overview-grid">
      <section class="surface overview-panel" aria-labelledby="trend-title">
        <div class="section-heading"><h2 id="trend-title">销售趋势</h2><p>按上海自然日查看付款销售额。</p></div>
        <ViewState v-if="salesLoading" kind="loading" title="正在加载销售趋势" />
        <ViewState v-else-if="salesError" kind="error" title="销售趋势加载失败" :message="salesError" action="重试" @action="loadStats" />
        <ViewState v-else-if="salesData && (!salesData.has_data || !salesData.daily.length)" kind="empty"
          title="所选日期暂无付款记录" message="可切换日期范围查看其他时段。" />
        <SalesTrend v-else-if="salesData" :daily="salesData.daily" />
      </section>

      <section class="surface overview-panel ranking-panel" aria-labelledby="ranking-title">
        <div class="section-heading"><h2 id="ranking-title">商品销量排行</h2><p>按已付款商品件数排序，最多显示 5 项。</p></div>
        <ViewState v-if="rankLoading || salesLoading" kind="loading" title="正在加载销量排行" />
        <ViewState v-else-if="rankError" kind="error" title="销量排行加载失败" :message="rankError" action="重试" @action="loadRanking" />
        <ViewState v-else-if="salesError" kind="error" title="未取得统计区间" message="请先重试销售趋势。" />
        <ViewState v-else-if="rankData && !rankData.items.length" kind="empty" title="所选日期暂无商品销量" />
        <ol v-else-if="rankData" class="ranking-list">
          <li v-for="item in rankData.items" :key="item.product_id">
            <span class="rank-number" :class="{ 'rank-lead': item.rank === 1 }">{{ item.rank }}</span>
            <div class="rank-product"><strong>{{ item.product_name }}</strong>
              <span class="rank-track" aria-hidden="true"><span :style="{ width: rankWidth(item.quantity) }" /></span>
            </div>
            <span class="rank-quantity amount">{{ formatCount(item.quantity) }} 件</span>
          </li>
        </ol>
      </section>
    </div>

    <section class="surface list-panel recent-panel" aria-labelledby="recent-title">
      <div class="list-heading"><div><h2 id="recent-title">最近订单</h2><p>按创建时间倒序，最多显示 5 笔。</p></div>
        <RouterLink class="text-button" to="/orders">全部订单<ArrowRight :size="16" aria-hidden="true" /></RouterLink>
      </div>
      <ViewState v-if="orderLoading" kind="loading" title="正在加载最近订单" />
      <ViewState v-else-if="orderError" kind="error" title="最近订单加载失败" :message="orderError" action="重试" @action="loadOrders" />
      <ViewState v-else-if="orderData && !orderData.items.length" kind="empty" title="暂无订单记录" />
      <div v-else-if="orderData" class="table-wrap">
        <table class="data-table recent-table" aria-label="最近订单">
          <thead><tr><th scope="col">订单编号</th><th scope="col">下单时间</th><th scope="col">订单金额</th><th scope="col">实际支付</th><th scope="col">订单状态</th></tr></thead>
          <tbody>
            <tr v-for="item in orderData.items" :key="item.id">
              <td class="primary-cell numeric"><strong>{{ item.order_no }}</strong></td>
              <td data-label="下单时间">{{ formatShopTime(item.ordered_at) }}</td>
              <td class="amount" data-label="订单金额">{{ formatCny(item.order_amount) }}</td>
              <td class="amount" :class="{ 'amount--unpaid': item.paid_amount === null && !item.paid_at }"
                :title="paidAmountHint(item.paid_amount, item.status, item.paid_at)" data-label="实际支付">
                {{ formatPaidAmount(item.paid_amount, item.status, item.paid_at) }}</td>
              <td data-label="订单状态"><span class="commerce-status" :class="'commerce-status--' + item.status">{{ orderStatusLabels[item.status] }}</span></td>
            </tr>
          </tbody>
        </table>
      </div>
    </section>
  </div>
</template>
