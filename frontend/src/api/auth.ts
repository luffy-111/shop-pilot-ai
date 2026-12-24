import { apiRequest } from './client'
import type { Credentials, DemoQuota, LoginResult, Merchant, User } from '../types/auth'

export const authApi = {
  login: (body: Credentials) => apiRequest<LoginResult>('/v1/auth/login', { method: 'POST', body, anonymous: true }),
  logout: () => apiRequest<{ logged_out: boolean }>('/v1/auth/logout', { method: 'POST' }),
  user: () => apiRequest<User>('/v1/users/me'),
  merchant: () => apiRequest<Merchant>('/v1/merchants/me'),
  demoQuota: (signal?: AbortSignal) => apiRequest<DemoQuota>('/v1/demo/quota', { signal }),
}
