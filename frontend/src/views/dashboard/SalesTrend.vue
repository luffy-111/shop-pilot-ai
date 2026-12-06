<script setup lang="ts">
import { computed, ref, watch } from 'vue'
import type { DailySales } from '../../types/commerce'
import { formatCny, formatCount } from '../../utils/commerce'

const props = defineProps<{ daily: DailySales[] }>()
const width = 650
const height = 180
const focused = ref(0)
const axis = new Intl.NumberFormat('zh-CN', { notation: 'compact', maximumFractionDigits: 2 })
const values = computed(() => props.daily.map((row) => Number(row.sales_amount)))
const maximum = computed(() => {
  const peak = Math.max(0, ...values.value)
  const power = peak > 0 ? 10 ** Math.floor(Math.log10(peak)) : 1
  return peak > 0 ? Math.ceil(peak / power) * power : 1
})
const points = computed(() => values.value.map((value, index) => ({
  x: values.value.length === 1 ? width / 2 : index * width / (values.value.length - 1),
  y: height * (1 - value / maximum.value),
})))
const line = computed(() => points.value.map(({ x, y }) => `${x},${y}`).join(' '))
const labels = computed(() => {
  const days = props.daily
  return [...new Set([0, Math.floor((days.length - 1) / 2), days.length - 1])]
    .map((index) => days[index]?.business_date.slice(5).replace('-', '/')).filter(Boolean)
})
const selected = computed(() => props.daily[focused.value])
const selection = computed(() => points.value[focused.value])
watch(() => props.daily, () => { focused.value = Math.max(0, props.daily.length - 1) }, { immediate: true })

function select(index: number) {
  focused.value = Math.min(props.daily.length - 1, Math.max(0, index))
}

function onPointer(event: PointerEvent) {
  const bounds = (event.currentTarget as SVGElement).getBoundingClientRect()
  select(Math.round((event.clientX - bounds.left) / bounds.width * (props.daily.length - 1)))
}
</script>

<template>
  <figure class="trend-figure">
    <div class="trend-reading" aria-live="polite">
      <span class="legend-dot" aria-hidden="true" />
      <strong>{{ selected?.business_date }}</strong>
      <span v-if="selected" class="amount">{{ formatCny(selected.sales_amount) }}</span>
      <span v-if="selected" class="trend-paid">{{ formatCount(selected.paid_order_count) }} 笔付款</span>
    </div>
    <div class="trend-volume">
      <div class="trend-axis" aria-hidden="true">
        <span v-for="step in [1, .75, .5, .25, 0]" :key="step">¥{{ axis.format(maximum * step) }}</span>
      </div>
      <div class="trend-main">
        <svg class="trend-plot" :viewBox="`0 0 ${width} ${height}`" preserveAspectRatio="none"
          tabindex="0" aria-label="每日销售额走势，按左右方向键选择日期"
          @pointermove="onPointer" @pointerdown="onPointer"
          @keydown.left.prevent="select(focused - 1)" @keydown.right.prevent="select(focused + 1)">
          <defs>
            <linearGradient id="trend-fill" x1="0" x2="0" y1="0" y2="1" gradientUnits="objectBoundingBox">
              <stop offset="0" stop-color="#7956e8" stop-opacity=".24" /><stop offset="1" stop-color="#7956e8" stop-opacity=".02" />
            </linearGradient>
          </defs>
          <line v-for="step in [0, 1, 2, 3, 4]" :key="step" x1="0" :x2="width" :y1="step * height / 4" :y2="step * height / 4"
            class="trend-gridline" vector-effect="non-scaling-stroke" />
          <polygon v-if="daily.length > 1" :points="`0,${height} ${line} ${width},${height}`" fill="url(#trend-fill)" />
          <polyline :points="line" fill="none" class="trend-line" vector-effect="non-scaling-stroke" />
          <template v-if="selection">
            <line :x1="selection.x" :x2="selection.x" y1="0" :y2="height" class="trend-marker" vector-effect="non-scaling-stroke" />
            <circle :cx="selection.x" :cy="selection.y" r="4" fill="#fff" class="trend-line" vector-effect="non-scaling-stroke" />
          </template>
        </svg>
        <div class="trend-labels" aria-hidden="true"><span v-for="(label, index) in labels" :key="index">{{ label }}</span></div>
      </div>
    </div>
  </figure>
</template>
