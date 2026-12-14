<script setup lang="ts">
import { computed } from 'vue'
import { RouterLink, RouterView, useRoute } from 'vue-router'
import { ChevronDown, ChevronRight, CircleHelp, LogOut, Store } from '@lucide/vue'
import { ElDropdown, ElDropdownItem, ElDropdownMenu } from 'element-plus'
import BrandMark from '../components/BrandMark.vue'
import { navigation } from '../router/navigation'
import { useAuthStore } from '../stores/auth'

const auth = useAuthStore()
const route = useRoute()
const userName = computed(() => auth.user?.display_name || auth.user?.username || '')
const avatar = computed(() => Array.from(userName.value)[0]?.toUpperCase() ?? '')
const demoMode = import.meta.env.DEV && import.meta.env.MODE === 'mock'
</script>

<template>
  <div class="workspace">
    <a href="#main-content" class="skip-link">跳到主要内容</a>
    <aside class="side-rail">
      <RouterLink to="/overview" class="side-brand" aria-label="ShopPilot AI 经营概览">
        <BrandMark />
      </RouterLink>
      <nav aria-label="商家工作台导航" class="side-nav">
        <span class="nav-caption">工作台</span>
        <RouterLink v-for="item in navigation" :key="item.name" :to="item.path"
          class="nav-link" exact-active-class="nav-link--active" :title="item.label">
          <component :is="item.icon" :size="19" :stroke-width="1.8" aria-hidden="true" />
          <span>{{ item.label }}</span>
        </RouterLink>
      </nav>
      <div v-if="demoMode" class="rail-foot"><CircleHelp :size="16" aria-hidden="true" /><span>本地演示环境</span></div>
    </aside>
    <div class="work-area">
      <header class="top-bar">
        <div class="breadcrumbs" aria-label="当前位置">
          <span>工作台</span><ChevronRight :size="14" aria-hidden="true" />
          <span aria-current="page">{{ route.meta.title }}</span>
        </div>
        <div class="account-bar">
          <span v-if="demoMode" class="mobile-demo" aria-label="本地演示环境">演示</span>
          <div class="merchant-chip" :title="auth.merchant?.name">
            <Store :size="17" aria-hidden="true" /><span>{{ auth.merchant?.name }}</span>
          </div>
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
          <span>商品和订单均为模拟数据，业务只读。访客共享账号、AI 额度和历史记录，请勿输入隐私信息。
            AI 提问次数有限，额度用完后可在 AI 智能助手中查看「预置示例」。</span>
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
