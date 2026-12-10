import assert from 'node:assert/strict'
import test from 'node:test'
import { loginDestination, MERCHANT_ADMIN_HOME, SYSTEM_ADMIN_HOME } from '../../src/router/index'

test('routes MERCHANT_ADMIN to intended merchant module or overview default', () => {
  assert.equal(loginDestination('/orders', 'MERCHANT_ADMIN'), '/orders')
  assert.equal(loginDestination('/overview', 'MERCHANT_ADMIN'), '/overview')
  assert.equal(loginDestination('/admin', 'MERCHANT_ADMIN'), MERCHANT_ADMIN_HOME)
  assert.equal(loginDestination(undefined, 'MERCHANT_ADMIN'), MERCHANT_ADMIN_HOME)
  assert.equal(loginDestination('https://evil.example', 'MERCHANT_ADMIN'), MERCHANT_ADMIN_HOME)
})

test('routes SYSTEM_ADMIN strictly to platform admin landing route', () => {
  assert.equal(loginDestination('/admin', 'SYSTEM_ADMIN'), SYSTEM_ADMIN_HOME)
  assert.equal(loginDestination('/overview', 'SYSTEM_ADMIN'), SYSTEM_ADMIN_HOME)
  assert.equal(loginDestination('/orders', 'SYSTEM_ADMIN'), SYSTEM_ADMIN_HOME)
  assert.equal(loginDestination(undefined, 'SYSTEM_ADMIN'), SYSTEM_ADMIN_HOME)
})
