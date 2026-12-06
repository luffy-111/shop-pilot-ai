<script setup lang="ts">
import { ref, watch } from 'vue'
import { ArrowUpRight, Search } from '@lucide/vue'
import { ElButton } from 'element-plus'
import { orderApi } from '../../api/commerce'
import OrderDetails from './OrderDetails.vue'
import PageControls from '../../components/PageControls.vue'
import RecordDrawer from '../../components/RecordDrawer.vue'
import ViewState from '../../components/ViewState.vue'
import { usePageQuery } from '../../composables/usePageQuery'
import { useResource } from '../../composables/useResource'
import type { Order, OrderDetail, OrderFilters, OrderStatus } from '../../types/commerce'
import { formatCny, formatPaidAmount, formatShopTime, orderStatusLabels, paidAmountHint, shanghaiDateRange } from '../../utils/commerce'

const orderNo = ref('')
const status = ref<OrderStatus | ''>('')
const from = ref('')
const through = ref('')
const filterError = ref('')
const open = ref(false)
const selected = ref('')
const { data, error, loading, page, pageSize, total, hasNext, reload, apply, changePage, changeSize } =
  usePageQuery<Order, OrderFilters>({}, orderApi.list)
const { data: detail, error: detailError, loading: detailLoading, load: loadDetail, reset: resetDetail } =
  useResource<OrderDetail>()

function search() {
  const number = orderNo.value.trim()
  if (number && !/^[\x00-\x7f]{1,64}$/.test(number)) {
    filterError.value = '订单编号最多 64 位，请输入完整编号。'
    return
  }
  try {
    const range = from.value || through.value ? shanghaiDateRange(from.value, through.value) : undefined
    filterError.value = ''
    apply({ order_no: number || undefined, status: status.value || undefined,
      ordered_start: range?.start_time, ordered_end: range?.end_time })
  } catch (failure) {
    filterError.value = failure instanceof Error ? failure.message : '无效的日期范围。'
  }
}

function clearFilters() {
  orderNo.value = ''
  status.value = ''
  from.value = ''
  through.value = ''
  search()
}

function showDetails(id: string) {
  selected.value = id
  open.value = true
  retryDetail()
}

function retryDetail() {
  void loadDetail((signal) => orderApi.detail(selected.value, signal))
}

watch(open, (visible) => { if (!visible) resetDetail() })
</script>

<template>
  <div class="commerce">
    <div class="page-heading">
      <div><h1>订单管理</h1><p>筛选店铺订单，查看商品明细与退款记录。</p></div>
    </div>
    <section class="surface list-panel" aria-labelledby="orders-title">
      <div class="list-heading"><h2 id="orders-title">订单列表</h2><span>按创建时间倒序</span></div>
      <form class="filter-bar" @submit.prevent="search">
        <label class="business-field search-field">
          <span>订单编号</span>
          <span class="field-icon-wrap"><Search :size="17" aria-hidden="true" />
            <input v-model="orderNo" placeholder="输入完整订单编号" type="search" maxlength="64" />
          </span>
        </label>
        <div class="business-field">
          <label for="order-status">订单状态</label>
          <select id="order-status" v-model="status"><option value="">全部状态</option>
            <option v-for="(label, value) in orderStatusLabels" :key="value" :value="value">{{ label }}</option>
          </select>
        </div>
        <div class="date-inputs" aria-label="下单日期，上海时间">
          <label class="business-field"><span>下单开始日期</span><input v-model="from" type="date" max="9999-12-30" /></label>
          <label class="business-field"><span>下单结束日期</span><input v-model="through" type="date" max="9999-12-30" /></label>
        </div>
        <div class="filter-actions"><ElButton type="primary" native-type="submit">查询</ElButton><ElButton @click="clearFilters">重置</ElButton></div>
      </form>
      <p v-if="filterError" class="filter-error" role="alert">{{ filterError }}</p>

      <ViewState v-if="loading" kind="loading" title="正在加载订单" />
      <ViewState v-else-if="error" kind="error" title="订单加载失败" :message="error" action="重试" @action="reload" />
      <ViewState v-else-if="data && !data.items.length" kind="empty" title="暂无订单" message="可以调整编号、状态或下单日期后重新查询。" />
      <div v-else-if="data" class="table-wrap">
        <table class="data-table order-table" aria-label="订单列表">
          <thead><tr><th scope="col">订单编号</th><th scope="col">下单时间</th><th scope="col">订单金额</th><th scope="col">实际支付</th><th scope="col">订单状态</th><th scope="col" class="table-action">操作</th></tr></thead>
          <tbody>
            <tr v-for="item in data.items" :key="item.id">
              <td class="primary-cell numeric"><strong>{{ item.order_no }}</strong></td>
              <td data-label="下单时间">{{ formatShopTime(item.ordered_at) }}</td>
              <td class="amount" data-label="订单金额">{{ formatCny(item.order_amount) }}</td>
              <td class="amount" :class="{ 'amount--unpaid': item.paid_amount === null && !item.paid_at }"
                :title="paidAmountHint(item.paid_amount, item.status, item.paid_at)" data-label="实际支付">
                {{ formatPaidAmount(item.paid_amount, item.status, item.paid_at) }}</td>
              <td data-label="订单状态"><span class="commerce-status" :class="'commerce-status--' + item.status">{{ orderStatusLabels[item.status] }}</span></td>
              <td class="table-action"><button class="text-button" type="button" @click="showDetails(item.id)">查看详情<ArrowUpRight :size="14" aria-hidden="true" /></button></td>
            </tr>
          </tbody>
        </table>
      </div>
      <PageControls v-if="data || page > 1" :page="page" :page-size="pageSize" :total="total" :has-next="hasNext" :loading="loading"
        @page="changePage" @size="changeSize" />
    </section>
    <p class="contract-note">订单日期按上海时间筛选。</p>

    <RecordDrawer v-model="open" title="订单详情" :loading="detailLoading" :error="detailError" @retry="retryDetail">
      <OrderDetails v-if="detail" :detail="detail" />
    </RecordDrawer>
  </div>
</template>
