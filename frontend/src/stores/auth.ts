import { computed, shallowRef } from 'vue'
import { defineStore } from 'pinia'
import { authApi } from '../api/auth'
import { ApiError, bindApiSession } from '../api/client'
import type { Credentials, Merchant, User } from '../types/auth'
import { isBearerToken, readSessionToken, writeSessionToken } from '../utils/session'
import { clearRecoveryStorage, readRecoveryStorage } from '../utils/recoveryStorage'

export const useAuthStore = defineStore('auth', () => {
  const token = shallowRef(readSessionToken())
  const user = shallowRef<User | null>(null)
  const merchant = shallowRef<Merchant | null>(null)
  const issue = shallowRef<ApiError | null>(null)
  const role = computed(() => user.value?.role ?? null)
  const isSystemAdmin = computed(() => Boolean(
    token.value && user.value?.role === 'SYSTEM_ADMIN' && user.value.merchant_id === null,
  ))
  const isMerchantAdmin = computed(() => Boolean(
    token.value && user.value?.role === 'MERCHANT_ADMIN'
    && user.value.merchant_id !== null && merchant.value !== null
    && merchant.value.id === user.value.merchant_id,
  ))
  const authenticated = computed(() => isSystemAdmin.value || isMerchantAdmin.value)
  let verification: Promise<void> | undefined

  function clear(error: ApiError | null = null) {
    token.value = null
    user.value = null
    merchant.value = null
    issue.value = error
    writeSessionToken(null)
    clearRecoveryStorage()
  }

  bindApiSession(
    () => token.value,
    (rejectedToken) => {
      if (token.value === rejectedToken) {
        clear(new ApiError('unauthorized', '登录已失效，请重新登录。'))
      }
    },
  )

  async function verifyIdentity(expectedToken: string) {
    const currentUser = await authApi.user()
    if (token.value !== expectedToken) throw new ApiError('unauthorized', '登录已失效，请重新登录。')
    if (!currentUser || currentUser.status !== 'ACTIVE') {
      throw new ApiError('forbidden', '当前账号状态异常，无法访问系统。')
    }

    // 平台超级管理员：严格核验 role=SYSTEM_ADMIN 且 merchant_id=null，不调用商户归属接口。
    if (currentUser.role === 'SYSTEM_ADMIN') {
      if (currentUser.merchant_id !== null) {
        throw new ApiError('forbidden', '平台超级管理员身份上下文异常。')
      }
      user.value = currentUser
      merchant.value = null
      clearRecoveryStorage()
      return
    }

    // 商户管理员：必须绑定有效商户且商户状态 ACTIVE，保留完整商户数据隔离。
    if (currentUser.role === 'MERCHANT_ADMIN') {
      if (!currentUser.merchant_id) {
        throw new ApiError('forbidden', '此账号没有有效的商家工作台权限。')
      }
      const currentMerchant = await authApi.merchant()
      if (token.value !== expectedToken) throw new ApiError('unauthorized', '登录已失效，请重新登录。')
      if (currentMerchant?.status !== 'ACTIVE' || currentMerchant.id !== currentUser.merchant_id) {
        throw new ApiError('forbidden', '此账号没有有效的商家工作台权限。')
      }
      user.value = currentUser
      merchant.value = currentMerchant
      readRecoveryStorage({ userId: currentUser.id, merchantId: currentMerchant.id })
      return
    }

    throw new ApiError('forbidden', '此账号没有有效的系统访问权限。')
  }

  async function restore() {
    if (verification) return verification
    if (!token.value || authenticated.value || issue.value) return
    const expectedToken = token.value
    verification = verifyIdentity(expectedToken).catch((failure: unknown) => {
      if (token.value !== expectedToken) return
      const error = failure instanceof ApiError ? failure : new ApiError('protocol', '暂时无法核验登录状态。')
      if (error.kind === 'unauthorized' || error.kind === 'forbidden') clear(error)
      else issue.value = error
    }).finally(() => { verification = undefined })
    return verification
  }

  async function retryRestore() {
    issue.value = null
    await restore()
  }

  async function signIn(credentials: Credentials) {
    clear()
    const login = await authApi.login(credentials)
    if (!isBearerToken(login?.access_token) || login.token_type?.toLowerCase() !== 'bearer') {
      throw new ApiError('protocol', '服务返回的登录状态无效，请稍后重试。')
    }
    token.value = login.access_token
    try {
      await verifyIdentity(login.access_token)
      writeSessionToken(login.access_token)
    } catch (error) {
      clear()
      throw error
    }
  }

  async function signOut() {
    const revoke = token.value ? authApi.logout() : null
    clear()
    try {
      await revoke
    } catch {
      issue.value = new ApiError('network', '您已退出此页面，服务端会话撤销暂未确认。')
    }
  }

  const canRetry = computed(() => Boolean(token.value && !authenticated.value && issue.value))
  return {
    user,
    merchant,
    role,
    isSystemAdmin,
    isMerchantAdmin,
    isDemo: computed(() => user.value?.username?.toLowerCase() === 'demo'
      && merchant.value?.merchant_code === 'SHOPPILOT_DEMO'),
    issue,
    authenticated,
    canRetry,
    restore,
    retryRestore,
    signIn,
    signOut,
  }
})
