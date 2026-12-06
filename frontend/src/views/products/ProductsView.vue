<script setup lang="ts">
import { ref, watch } from 'vue'
import { ArrowUpRight, Package, Search } from '@lucide/vue'
import { ElButton } from 'element-plus'
import { productApi } from '../../api/commerce'
import PageControls from '../../components/PageControls.vue'
import RecordDrawer from '../../components/RecordDrawer.vue'
import ViewState from '../../components/ViewState.vue'
import { usePageQuery } from '../../composables/usePageQuery'
import { useResource } from '../../composables/useResource'
import type { Product, ProductFilters, ProductStatus } from '../../types/commerce'
import { formatCny, formatShopTime, productStatusLabels } from '../../utils/commerce'

const keyword = ref('')
const status = ref<ProductStatus | ''>('')
const filterError = ref('')
const open = ref(false)
const selected = ref('')
const { data, error, loading, page, pageSize, total, hasNext, reload, apply, changePage, changeSize } =
  usePageQuery<Product, ProductFilters>({}, productApi.list)
const { data: detail, error: detailError, loading: detailLoading, load: loadDetail, reset: resetDetail } =
  useResource<Product>()

function search() {
  const term = keyword.value.trim()
  if (Array.from(term).length > 128) {
    filterError.value = '商品名称最多输入 128 个字符。'
    return
  }
  filterError.value = ''
  apply({ keyword: term || undefined, status: status.value || undefined })
}

function clearFilters() {
  keyword.value = ''
  status.value = ''
  search()
}

function showDetails(id: string) {
  selected.value = id
  open.value = true
  retryDetail()
}

function retryDetail() {
  void loadDetail((signal) => productApi.detail(selected.value, signal))
}

watch(open, (visible) => { if (!visible) resetDetail() })
</script>

<template>
  <div class="commerce">
    <div class="page-heading">
      <div><h1>商品管理</h1><p>查询店铺商品、价格和在售状态。</p></div>
    </div>

    <section class="surface list-panel" aria-labelledby="products-title">
      <div class="list-heading"><h2 id="products-title">商品列表</h2><span>按创建时间倒序</span></div>
      <form class="filter-bar" @submit.prevent="search">
        <label class="business-field search-field">
          <span>商品名称</span>
          <span class="field-icon-wrap"><Search :size="17" aria-hidden="true" />
            <input v-model="keyword" placeholder="搜索商品名称" type="search" />
          </span>
        </label>
        <div class="business-field">
          <label for="product-status">商品状态</label>
          <select id="product-status" v-model="status"><option value="">全部状态</option>
            <option v-for="(label, value) in productStatusLabels" :key="value" :value="value">{{ label }}</option>
          </select>
        </div>
        <div class="filter-actions"><ElButton type="primary" native-type="submit">查询</ElButton><ElButton @click="clearFilters">重置</ElButton></div>
      </form>
      <p v-if="filterError" class="filter-error" role="alert">{{ filterError }}</p>

      <ViewState v-if="loading" kind="loading" title="正在加载商品" />
      <ViewState v-else-if="error" kind="error" title="商品加载失败" :message="error" action="重试" @action="reload" />
      <ViewState v-else-if="data && !data.items.length" kind="empty" title="暂无商品" message="可以调整商品名称或状态后重新查询。" />
      <div v-else-if="data" class="table-wrap">
        <table class="data-table product-table" aria-label="商品列表">
          <thead><tr><th scope="col">商品</th><th scope="col">商品编号</th><th scope="col">价格</th><th scope="col">状态</th><th scope="col">更新时间</th><th scope="col" class="table-action">操作</th></tr></thead>
          <tbody>
            <tr v-for="item in data.items" :key="item.id">
              <td class="primary-cell"><span class="item-name"><span class="catalog-icon"><Package :size="19" aria-hidden="true" /></span><strong>{{ item.name }}</strong></span></td>
              <td class="numeric" data-label="商品编号">{{ item.sku }}</td>
              <td class="amount" data-label="价格">{{ formatCny(item.price) }}</td>
              <td data-label="状态"><span class="commerce-status" :class="'commerce-status--' + item.status">{{ productStatusLabels[item.status] }}</span></td>
              <td class="optional-cell" data-label="更新时间">{{ formatShopTime(item.updated_at) }}</td>
              <td class="table-action"><button class="text-button" type="button" @click="showDetails(item.id)">查看详情<ArrowUpRight :size="14" aria-hidden="true" /></button></td>
            </tr>
          </tbody>
        </table>
      </div>
      <PageControls v-if="data || page > 1" :page="page" :page-size="pageSize" :total="total" :has-next="hasNext" :loading="loading"
        @page="changePage" @size="changeSize" />
    </section>
    <p class="contract-note">商品图片和库存暂未提供。</p>

    <RecordDrawer v-model="open" title="商品详情" :loading="detailLoading" :error="detailError" @retry="retryDetail">
      <template v-if="detail">
        <div class="drawer-record-heading"><span class="catalog-icon"><Package :size="23" aria-hidden="true" /></span>
          <div><h2>{{ detail.name }}</h2><p>{{ detail.sku }}</p></div>
        </div>
        <dl class="record-facts">
          <div><dt>商品编号</dt><dd class="numeric">{{ detail.sku }}</dd></div>
          <div><dt>商品价格</dt><dd class="amount">{{ formatCny(detail.price) }}</dd></div>
          <div><dt>商品状态</dt><dd><span class="commerce-status" :class="'commerce-status--' + detail.status">{{ productStatusLabels[detail.status] }}</span></dd></div>
          <div><dt>创建时间</dt><dd>{{ formatShopTime(detail.created_at) }}</dd></div>
          <div><dt>更新时间</dt><dd>{{ formatShopTime(detail.updated_at) }}</dd></div>
        </dl>
      </template>
    </RecordDrawer>
  </div>
</template>
