<script setup lang="ts">
import type { OrderDetail } from '../../types/commerce'
import { formatCny, formatCount, formatPaidAmount, formatShopTime, orderStatusLabels, paidAmountHint, refundStatusLabels } from '../../utils/commerce'
defineProps<{ detail: OrderDetail }>()
</script>

<template>
  <div class="drawer-record-heading">
    <h2 class="numeric">{{ detail.order.order_no }}</h2>
    <span class="commerce-status" :class="'commerce-status--' + detail.order.status">{{ orderStatusLabels[detail.order.status] }}</span>
  </div>
  <dl class="record-facts">
    <div><dt>订单金额</dt><dd class="amount">{{ formatCny(detail.order.order_amount) }}</dd></div>
    <div><dt>实际支付</dt><dd class="amount" :class="{ 'amount--unpaid': detail.order.paid_amount === null && !detail.order.paid_at }"
      :title="paidAmountHint(detail.order.paid_amount, detail.order.status, detail.order.paid_at)">
      {{ formatPaidAmount(detail.order.paid_amount, detail.order.status, detail.order.paid_at) }}</dd></div>
    <div><dt>下单时间</dt><dd>{{ formatShopTime(detail.order.ordered_at) }}</dd></div>
    <div><dt>付款时间</dt><dd>{{ formatShopTime(detail.order.paid_at) }}</dd></div>
    <div v-if="detail.order.completed_at"><dt>完成时间</dt><dd>{{ formatShopTime(detail.order.completed_at) }}</dd></div>
    <div v-if="detail.order.cancelled_at"><dt>取消时间</dt><dd>{{ formatShopTime(detail.order.cancelled_at) }}</dd></div>
  </dl>

  <section class="drawer-section" aria-labelledby="order-items-title">
    <h3 id="order-items-title">商品明细</h3>
    <p v-if="!detail.items.length" class="contract-note">暂无商品明细。</p>
    <ul v-else class="detail-lines">
      <li v-for="item in detail.items" :key="item.id">
        <div><strong>{{ item.product_name }}</strong><p>单价 {{ formatCny(item.unit_price) }} · 数量 {{ formatCount(item.quantity) }}</p></div>
        <strong class="amount">{{ formatCny(item.line_amount) }}</strong>
      </li>
    </ul>
  </section>

  <section class="drawer-section" aria-labelledby="refunds-title">
    <h3 id="refunds-title">退款记录</h3>
    <p v-if="!detail.refunds.length" class="contract-note">暂无退款记录。</p>
    <ul v-else class="detail-lines">
      <li v-for="refund in detail.refunds" :key="refund.id">
        <div><strong class="numeric">{{ refund.refund_no }}</strong>
          <p>申请时间 {{ formatShopTime(refund.requested_at) }}</p>
          <p v-if="refund.succeeded_at">退款完成 {{ formatShopTime(refund.succeeded_at) }}</p>
          <p v-if="refund.reason">退款原因 {{ refund.reason }}</p>
          <p v-if="refund.failure_reason">失败原因 {{ refund.failure_reason }}</p>
        </div>
        <div class="refund-total"><strong class="amount">{{ formatCny(refund.amount) }}</strong>
          <span class="commerce-status" :class="'commerce-status--' + refund.status">{{ refundStatusLabels[refund.status] }}</span>
        </div>
      </li>
    </ul>
  </section>
  <p class="contract-note">订单接口暂未提供收货信息。</p>
</template>
