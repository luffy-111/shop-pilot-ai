<script setup lang="ts">
import { computed } from 'vue'
import { LogOut, ShieldCheck } from '@lucide/vue'
import { ElButton } from 'element-plus'
import BrandMark from '../../components/BrandMark.vue'
import { useAuthStore } from '../../stores/auth'

const auth = useAuthStore()
const displayName = computed(() => auth.user?.display_name || auth.user?.username || '')
</script>

<template>
  <main class="admin-shell">
    <header class="admin-header">
      <BrandMark />
      <ElButton plain @click="auth.signOut()">
        <LogOut :size="16" aria-hidden="true" />
        <span>退出登录</span>
      </ElButton>
    </header>

    <section class="admin-card" aria-labelledby="admin-title">
      <div class="admin-badge">
        <ShieldCheck :size="18" aria-hidden="true" />
        <span>SYSTEM_ADMIN 已认证</span>
      </div>
      <h1 id="admin-title">平台管理入口</h1>
      <p class="admin-subtitle">
        当前会话已通过平台超级管理员身份核验。平台级运营管理模块尚未开放；
        本角色不绑定任何商户上下文，且受后端租户边界强制限制，无法绕过商户数据隔离访问业务接口。
      </p>

      <dl class="admin-meta">
        <div>
          <dt>管理员显示名</dt>
          <dd>{{ displayName }}</dd>
        </div>
        <div>
          <dt>登录用户名</dt>
          <dd><code>{{ auth.user?.username }}</code></dd>
        </div>
        <div>
          <dt>角色标识</dt>
          <dd><code>{{ auth.user?.role }}</code></dd>
        </div>
        <div>
          <dt>账号状态</dt>
          <dd><code>{{ auth.user?.status }}</code></dd>
        </div>
        <div>
          <dt>所属商户</dt>
          <dd><code>NULL（无商户归属）</code></dd>
        </div>
      </dl>
    </section>
  </main>
</template>

<style scoped>
.admin-shell {
  min-height: 100svh;
  padding: 28px 24px 48px;
  max-width: 820px;
  margin: 0 auto;
  display: flex;
  flex-direction: column;
  gap: 28px;
}
.admin-header {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 16px;
}
.admin-card {
  background: var(--panel);
  border: 1px solid var(--line);
  border-radius: var(--panel-radius);
  box-shadow: var(--shadow-soft);
  padding: 32px;
  display: flex;
  flex-direction: column;
  gap: 18px;
}
.admin-badge {
  align-self: flex-start;
  display: inline-flex;
  align-items: center;
  gap: 8px;
  padding: 6px 12px;
  border-radius: 999px;
  background: var(--success-tint);
  color: var(--success);
  font-size: 13px;
  font-weight: 600;
}
.admin-card h1 {
  font-size: 26px;
  font-weight: 700;
  letter-spacing: -0.4px;
}
.admin-subtitle {
  color: var(--muted);
  line-height: 1.65;
  font-size: 14px;
}
.admin-meta {
  display: grid;
  grid-template-columns: repeat(auto-fit, minmax(210px, 1fr));
  gap: 14px;
  padding-top: 8px;
  border-top: 1px solid var(--line);
}
.admin-meta > div {
  display: flex;
  flex-direction: column;
  gap: 4px;
}
.admin-meta dt {
  font-size: 12px;
  color: var(--muted);
}
.admin-meta dd {
  font-size: 14px;
  font-weight: 600;
}
</style>
