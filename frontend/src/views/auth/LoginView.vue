<script setup lang="ts">
import { computed, nextTick, ref } from 'vue'
import { useRoute, useRouter } from 'vue-router'
import { CircleAlert } from '@lucide/vue'
import { ElButton, ElInput } from 'element-plus'
import { ApiError } from '../../api/client'
import BrandMark from '../../components/BrandMark.vue'
import { loginDestination } from '../../router'
import { useAuthStore } from '../../stores/auth'

const auth = useAuthStore()
const route = useRoute()
const router = useRouter()
const username = ref('')
const password = ref('')
const busy = ref(false)
const formError = ref('')
const passwordError = ref('')
const error = computed(() => formError.value || auth.issue?.message)
const isLocalMock = import.meta.env.DEV && import.meta.env.MODE === 'mock'
const showDemoEntry = isLocalMock || import.meta.env.VITE_DEMO_ENABLED === 'true'
const demoCredentials = isLocalMock
  ? { username: 'merchant-demo', password: 'demo-only' }
  : null

const demoSelected = computed(() => showDemoEntry && username.value.trim().toLowerCase() === 'demo')

async function chooseDemo() {
  username.value = 'demo'
  password.value = passwordError.value = formError.value = ''
  await nextTick()
  document.getElementById('password')?.focus()
}

async function signIn() {
  if (busy.value) return
  formError.value = ''
  passwordError.value = ''
  if (new TextEncoder().encode(password.value).length > 72) {
    passwordError.value = '密码不能超过 72 个 UTF-8 字节。'
    return
  }
  busy.value = true
  try {
    await auth.signIn({ username: username.value.trim(), password: password.value })
    await router.replace(loginDestination(route.query.redirect, auth.role))
  } catch (failure) {
    if (demoSelected.value && failure instanceof ApiError && failure.kind === 'unauthorized') {
      formError.value = isLocalMock ? '请使用下方本地演示密码。' : '演示登录未成功，请核对简历中的演示密码。'
      return
    }
    formError.value = failure instanceof ApiError ? failure.message : '登录未完成，请稍后重试。'
  } finally {
    password.value = ''
    busy.value = false
  }
}

async function retryIdentity() {
  if (busy.value) return
  busy.value = true
  formError.value = ''
  try {
    await auth.retryRestore()
    if (auth.authenticated) await router.replace(loginDestination(route.query.redirect, auth.role))
  } finally {
    busy.value = false
  }
}
</script>

<template>
  <main class="sign-in">
    <section class="sign-in-main">
      <BrandMark />
      <div class="sign-in-body">
        <h1>登录商家工作台</h1>
        <div v-if="error" class="inline-error" role="alert">
          <CircleAlert :size="18" aria-hidden="true" />
          <span>{{ error }}</span>
          <button v-if="auth.canRetry" type="button" :disabled="busy" @click="retryIdentity">重试核验</button>
        </div>
        <form class="sign-in-form" @submit.prevent="signIn">
          <div class="form-field">
            <label for="username">用户名</label>
            <ElInput id="username" v-model="username" name="username" autocomplete="username"
              placeholder="输入用户名" size="large" maxlength="32"
              :disabled="busy" required />
          </div>
          <div class="form-field">
            <label for="password">密码</label>
            <ElInput id="password" v-model="password" name="password" type="password"
              autocomplete="current-password" placeholder="输入密码" size="large"
              :disabled="busy" :aria-invalid="Boolean(passwordError)"
              :aria-describedby="passwordError ? 'password-error' : undefined" required show-password />
            <span v-if="passwordError" id="password-error" class="field-error" role="alert">{{ passwordError }}</span>
          </div>
          <ElButton type="primary" native-type="submit" size="large" :loading="busy" class="sign-in-submit">
            {{ busy ? '正在验证' : '登录' }}
          </ElButton>
        </form>
        <section class="external-demo-entry" aria-label="独立在线演示入口">
          <p class="external-demo-title">还没有商家账户？想先体验产品？</p>
          <a
            class="external-demo-link"
            href="https://demo.wgqiang.com/"
            target="_blank"
            rel="noopener noreferrer"
          >
            在线体验 Demo ↗
          </a>
          <p class="external-demo-hint">无需注册 · 独立演示环境 · 使用模拟数据</p>
        </section>
        <div v-if="showDemoEntry" class="demo-entry">
          <ElButton :disabled="busy" @click="chooseDemo">
            体验演示账号
          </ElButton>
          <span v-if="demoSelected" role="status">
            {{ isLocalMock ? '使用下方本地演示密码。' : '请输入简历中的演示密码。' }}
            历史记录仅本次登录可见，请勿输入隐私信息。
          </span>
          <span v-else>只读体验共享的合成店铺数据，查看经营分析与订单退款。</span>
        </div>
        <p v-if="demoCredentials" class="demo-note">
          本地演示账号 <code>{{ demoSelected ? 'demo' : demoCredentials.username }}</code>，密码 <code>{{ demoCredentials.password }}</code>。
        </p>
      </div>
    </section>
    <div class="sign-in-image" aria-hidden="true">
      <div class="report-preview">
        <div><strong>经营概览</strong><span>演示数据</span></div>
        <img src="../../assets/report-preview.png" alt="" />
      </div>
    </div>
  </main>
</template>
