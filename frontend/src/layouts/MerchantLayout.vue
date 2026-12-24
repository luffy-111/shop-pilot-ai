<script setup lang="ts">
import { computed, onUnmounted, watch } from 'vue'
import { RouterLink, RouterView } from 'vue-router'
import { ChevronDown, LogOut, RefreshCw, Store } from '@lucide/vue'
import { ElDropdown, ElDropdownItem, ElDropdownMenu } from 'element-plus'
import BrandMark from '../components/BrandMark.vue'
import { useDemoQuota } from '../composables/useDemoQuota'
import { navigation } from '../router/navigation'
import { useAuthStore } from '../stores/auth'

const auth = useAuthStore()
const demoQuota = useDemoQuota()
const userName = computed(() => auth.user?.display_name || auth.user?.username || '')
const avatar = computed(() => Array.from(userName.value)[0]?.toUpperCase() ?? '')
const demoMode = import.meta.env.DEV && import.meta.env.MODE === 'mock'

watch(() => auth.isDemo, (isDemo) => {
  if (isDemo) void demoQuota.refresh()
  else demoQuota.reset()
}, { immediate: true })

onUnmounted(() => {
  demoQuota.reset()
})
</script>

<template>
  <div class="workspace">
    <a href="#main-content" class="skip-link">跳到主要内容</a>
    <aside class="side-rail">
      <RouterLink to="/overview" class="side-brand" aria-label="ShopPilot AI 经营概览">
        <BrandMark />
      </RouterLink>
      <nav aria-label="商家工作台导航" class="side-nav">
        <RouterLink v-for="item in navigation" :key="item.name" :to="item.path"
          class="nav-link" exact-active-class="nav-link--active" :title="item.label">
          <component :is="item.icon" :size="19" :stroke-width="1.8" aria-hidden="true" />
          <span>{{ item.label }}</span>
        </RouterLink>
      </nav>
      <div v-if="demoMode" class="rail-foot"><span>本地演示环境</span></div>
    </aside>
    <div class="work-area">
      <header class="top-bar">
        <div class="merchant-chip" :title="auth.merchant?.name">
          <Store :size="20" aria-hidden="true" />
          <span>{{ auth.merchant?.name }}</span>
          <span v-if="auth.merchant?.merchant_code" class="merchant-code">· {{ auth.merchant.merchant_code }}</span>
        </div>
        <div class="account-bar">
          <span v-if="demoMode" class="mobile-demo" aria-label="本地演示环境">演示</span>
          <ElDropdown trigger="click" placement="bottom-end">
            <button class="profile-trigger" type="button" aria-label="用户菜单">
              <span class="profile-avatar" aria-hidden="true">{{ avatar }}</span>
              <span class="profile-name">{{ userName }}</span>
              <ChevronDown :size="15" aria-hidden="true" />
            </button>
            <template #dropdown>
              <ElDropdownMenu>
                <ElDropdownItem @click="auth.signOut()"><LogOut :size="16" aria-hidden="true" />退出登录</ElDropdownItem>
              </ElDropdownMenu>
            </template>
          </ElDropdown>
        </div>
      </header>
      <main id="main-content" class="main-content" tabindex="-1">
        <aside v-if="auth.isDemo" class="demo-banner" aria-label="演示账号说明">
          <strong>DEMO 演示环境</strong>
          <span>拾味轻食合成数据只读 · 每日额度共享 · 对话历史仅本次登录可见，重新登录不继承 · 请勿输入隐私或真实凭证。
            {{ demoMode ? '本地模拟回答，未调用模型。' : '真实模型与索引未开放，当前仅可预览问法。' }}</span>
          <div class="demo-quota" :class="{ 'demo-quota--exhausted': demoQuota.exhausted.value, 'demo-quota--unavailable': demoQuota.unavailable.value }"
            aria-label="共享提问额度" role="status">
            <span class="demo-quota-value">{{ demoQuota.label.value }}</span>
            <span class="demo-quota-note">全部访客共享 · 查询时快照，并发/费用及安全门禁仍可能拦截，不代表必然可执行</span>
            <button type="button" class="demo-quota-refresh" :disabled="demoQuota.loading.value" @click="demoQuota.refresh()">
              <RefreshCw :size="13" aria-hidden="true" />{{ demoQuota.loading.value ? '刷新中' : '刷新额度' }}
            </button>
          </div>
          <nav v-if="$route.name === 'dashboard'" aria-label="演示体验指引" class="demo-tour">
            <div class="demo-tour-head">
              <strong>四步体验路径</strong>
              <span>ShopPilot AI 智能运营工作台：连接经营数据与店铺知识库的只读演示</span>
            </div>
            <ol class="demo-tour-steps">
              <li>
                <RouterLink to="/overview">01　查看经营概览</RouterLink>
                <small>近 7 日 / 昨日销售、退款汇总与商品排行</small>
              </li>
              <li>
                <span class="demo-step-links">
                  <RouterLink to="/products">02　浏览商品</RouterLink>
                  <span aria-hidden="true">·</span>
                  <RouterLink to="/orders">订单与退款</RouterLink>
                </span>
                <small>36 件合成商品、订单明细与退款记录</small>
              </li>
              <li>
                <RouterLink :to="{ path: '/assistant', query: { sample: 'sales' } }">03　体验 Agent 经营问答</RouterLink>
                <small>通过只读业务工具查商品、订单与昨日销售额</small>
              </li>
              <li>
                <span class="demo-step-links">
                  <RouterLink :to="{ path: '/assistant', query: { sample: 'knowledge' } }">04　体验 RAG 知识库问答</RouterLink>
                  <span aria-hidden="true">·</span>
                  <RouterLink to="/knowledge">知识库</RouterLink>
                </span>
                <small>以「知识库：」前缀检索门店退货规则</small>
              </li>
            </ol>
          </nav>
        </aside>
        <RouterView />
      </main>
    </div>
    <nav class="bottom-nav" aria-label="移动端工作台导航">
      <RouterLink v-for="item in navigation" :key="item.name" :to="item.path"
        class="bottom-nav-link" exact-active-class="bottom-nav-link--active" :aria-label="item.label">
        <component :is="item.icon" :size="20" :stroke-width="1.8" aria-hidden="true" />
        <span>{{ item.label }}</span>
      </RouterLink>
    </nav>
  </div>
</template>
