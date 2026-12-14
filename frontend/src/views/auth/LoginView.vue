<script setup lang="ts">
import { computed, ref } from 'vue'
import { useRoute, useRouter } from 'vue-router'
import { ArrowRight, CircleAlert, LockKeyhole, UserRound } from '@lucide/vue'
import { ElButton, ElInput } from 'element-plus'
import { ApiError } from '../../api/client'
import BrandMark from '../../components/BrandMark.vue'
import { loginDestination } from '../../router'
import { useAuthStore } from '../../stores/auth'
import shopPhoto from '../../assets/merchant-workspace.jpg'

const auth = useAuthStore()
const route = useRoute()
const router = useRouter()
const username = ref('')
const password = ref('')
const busy = ref(false)
const formError = ref('')
const passwordError = ref('')
const error = computed(() => formError.value || auth.issue?.message)
const demoCredentials = import.meta.env.DEV && import.meta.env.MODE === 'mock'
  ? { username: 'merchant-demo', password: 'demo-only' }
  : null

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
        <p class="sign-in-intro">使用您的商家账号登录 ShopPilot AI。</p>
        <div v-if="error" class="inline-error" role="alert">
          <CircleAlert :size="18" aria-hidden="true" />
          <span>{{ error }}</span>
          <button v-if="auth.canRetry" type="button" :disabled="busy" @click="retryIdentity">重试核验</button>
        </div>
        <form class="sign-in-form" @submit.prevent="signIn">
          <div class="form-field">
            <label for="username">用户名</label>
            <ElInput id="username" v-model="username" name="username" autocomplete="username"
              placeholder="输入用户名" size="large" :prefix-icon="UserRound" maxlength="32"
              :disabled="busy" required />
          </div>
          <div class="form-field">
            <label for="password">密码</label>
            <ElInput id="password" v-model="password" name="password" type="password"
              autocomplete="current-password" placeholder="输入密码" size="large" :prefix-icon="LockKeyhole"
              :disabled="busy" :aria-invalid="Boolean(passwordError)"
              :aria-describedby="passwordError ? 'password-error' : undefined" required show-password />
            <span v-if="passwordError" id="password-error" class="field-error" role="alert">{{ passwordError }}</span>
          </div>
          <ElButton type="primary" native-type="submit" size="large" :loading="busy" class="sign-in-submit">
            {{ busy ? '正在验证' : '登录' }}<ArrowRight v-if="!busy" :size="17" aria-hidden="true" />
          </ElButton>
        </form>
        <div class="demo-entry">
          <ElButton text type="primary" :disabled="busy" @click="username = 'demo'; password = ''; formError = ''">
            Demo 演示账号
          </ElButton>
          <span v-if="username === 'demo'">请输入简历中提供的演示密码。历史记录共享，请勿输入隐私信息。</span>
          <span v-else>使用模拟数据体验商家工作台</span>
        </div>
        <p v-if="demoCredentials" class="demo-note">
          本地演示账号 <code>{{ demoCredentials.username }}</code>，密码 <code>{{ demoCredentials.password }}</code>。
        </p>
      </div>
    </section>
    <div class="sign-in-image" aria-hidden="true">
      <img :src="shopPhoto" alt="" fetchpriority="high" />
    </div>
  </main>
</template>
