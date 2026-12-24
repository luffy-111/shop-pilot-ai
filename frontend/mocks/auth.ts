import { randomBytes, randomUUID } from 'node:crypto'
import type { IncomingMessage, ServerResponse } from 'node:http'
import type { Plugin } from 'vite'
import type { Merchant, User } from '../src/types/auth'
import { findDemoCommerce } from './commerce'
import { mockAssistant } from './assistant'
import { mockKnowledge } from './knowledge'

const user: User = {
  id: '101', merchant_id: '201', username: 'merchant-demo',
  display_name: '陈晓', role: 'MERCHANT_ADMIN', status: 'ACTIVE',
}
const merchant: Merchant = {
  id: '201', merchant_code: 'DEMO-201', name: '拾光生活馆', status: 'ACTIVE',
  created_at: '2026-01-01T00:00:00.000Z', updated_at: '2026-01-01T00:00:00.000Z',
}
const demoUser = { ...user, username: 'demo', display_name: '演示访客' }
const lifetime = 7_200

function reply(res: ServerResponse, status: number, code: string, message: string, data: unknown = null) {
  res.writeHead(status, { 'Content-Type': 'application/json; charset=utf-8', 'Cache-Control': 'no-store' })
  res.end(JSON.stringify({ code, message, data, timestamp: new Date().toISOString(), requestId: randomUUID() }))
}

async function readCredentials(req: IncomingMessage): Promise<unknown> {
  let body = ''
  req.setEncoding('utf8')
  for await (const chunk of req) {
    body += chunk
    if (body.length > 4096) return null
  }
  try { return JSON.parse(body) as unknown } catch { return null }
}

export function mockAuth(): Plugin {
  const sessions = new Map<string, { expires: number; demo: boolean }>()
  let demoUsedQuestions = 0
  const demoDailyQuestionsLimit = 8
  const assistant = mockAssistant(reply, (token) => {
    if (sessions.get(token)?.demo) demoUsedQuestions += 1
  })
  const knowledge = mockKnowledge(reply)
  return {
    name: 'shoppilot-mock-auth',
    apply: 'serve',
    configureServer(server) {
      server.middlewares.use((req, res, next) => {
        if (!req.url?.startsWith('/api/')) return next()
        void handle(req, res).catch(() => {
          if (!res.headersSent) reply(res, 500, 'INTERNAL_ERROR', '演示服务暂时不可用')
        })
      })
    },
  }

  async function handle(req: IncomingMessage, res: ServerResponse) {
    const url = new URL(req.url ?? '/', 'http://mock.invalid')
    const path = url.pathname
    const token = req.headers.authorization?.match(/^Bearer ([A-Za-z0-9_-]{43})$/)?.[1]
    if (path === '/api/v1/auth/login' && req.method === 'POST') {
      const body = await readCredentials(req)
      if (!body || typeof body !== 'object' || !('username' in body) || !('password' in body)) {
        return reply(res, 400, 'PARAM_INVALID', '请填写用户名和密码')
      }
      const demo = body.username === 'demo'
      if ((!demo && body.username !== user.username) || body.password !== 'demo-only') {
        return reply(res, 401, 'LOGIN_FAILED', '账号或密码错误')
      }
      const accessToken = randomBytes(32).toString('base64url')
      sessions.set(accessToken, { expires: Date.now() + lifetime * 1_000, demo })
      return reply(res, 200, 'OK', '成功', { access_token: accessToken, token_type: 'Bearer', expires_in: lifetime, user: demo ? demoUser : user })
    }
    if (path === '/api/v1/auth/logout' && req.method === 'POST') {
      if (!token) return reply(res, 401, 'AUTH_REQUIRED', '请先登录')
      sessions.delete(token)
      assistant.clear(token)
      knowledge.clear(token)
      return reply(res, 200, 'OK', '成功', { logged_out: true })
    }
    if (!token || (sessions.get(token)?.expires ?? 0) <= Date.now()) {
      if (token) {
        sessions.delete(token)
        assistant.clear(token)
        knowledge.clear(token)
      }
      return reply(res, 401, 'AUTH_REQUIRED', '请先登录')
    }
    const demo = sessions.get(token)?.demo
    if (demo && path.startsWith('/api/v1/knowledge/') && req.method !== 'GET') {
      return reply(res, 403, 'EXECUTION_SCOPE_DENIED', '演示账号仅支持查看')
    }
    if (req.method === 'GET' && path === '/api/v1/users/me') return reply(res, 200, 'OK', '成功', demo ? demoUser : user)
    if (req.method === 'GET' && path === '/api/v1/merchants/me') return reply(res, 200, 'OK', '成功', demo ? { ...merchant, merchant_code: 'SHOPPILOT_DEMO' } : merchant)
    if (path === '/api/v1/demo/quota') {
      if (!demo || req.method !== 'GET') return reply(res, 403, 'EXECUTION_SCOPE_DENIED', '仅限演示账号访问')
      const now = new Date()
      const businessDate = new Intl.DateTimeFormat('en-CA', { timeZone: 'Asia/Shanghai' }).format(now)
      return reply(res, 200, 'OK', '成功', {
        business_date: businessDate,
        time_zone: 'Asia/Shanghai',
        daily_questions_limit: demoDailyQuestionsLimit,
        used_questions: demoUsedQuestions,
        remaining_questions: Math.max(0, demoDailyQuestionsLimit - demoUsedQuestions),
        shared: true,
        snapshot_at: now.toISOString(),
      })
    }
    if (await assistant.handle(req, res, url, token)) return
    if (await knowledge.handle(req, res, url, token)) return
    if (req.method === 'GET') {
      const result = findDemoCommerce(url)
      if (result) return reply(res, result.status, result.code, result.message, result.data)
    }
    return reply(res, 404, 'RESOURCE_NOT_FOUND', '此接口未包含在本地演示中')
  }
}
