<script setup lang="ts">
import { computed } from 'vue'
import { RouterLink, RouterView } from 'vue-router'
import { ChevronDown, LogOut, Store } from '@lucide/vue'
import { ElDropdown, ElDropdownItem, ElDropdownMenu } from 'element-plus'
import BrandMark from '../components/BrandMark.vue'
import { navigation } from '../router/navigation'
import { useAuthStore } from '../stores/auth'

const auth = useAuthStore()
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
          <span>合成数据只读 · 历史记录仅本次登录可见 · 请勿输入隐私信息。
            {{ demoMode ? '本地模拟回答，未调用模型。' : 'AI 额度共享，真实问答暂未开放。' }}</span>
          <nav v-if="$route.name === 'dashboard'" aria-label="演示体验指引" class="demo-tour">
            <strong>30 秒了解店铺</strong>
            <RouterLink to="/products">01　浏览商品</RouterLink>
            <RouterLink to="/orders">02　查看订单与退款</RouterLink>
            <RouterLink to="/assistant">03　试填经营与知识库问题</RouterLink>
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
