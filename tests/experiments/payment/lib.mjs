// Shared helpers for the payment experiments. Node 20+, no dependency.
import { createHmac, randomUUID } from 'node:crypto'
import { existsSync, mkdirSync, readFileSync, writeFileSync } from 'node:fs'
import { dirname, join } from 'node:path'
import { fileURLToPath } from 'node:url'

export const ROOT = join(dirname(fileURLToPath(import.meta.url)), '..', '..', '..')

// Values of the .env file at the root (or ENV_FILE), overridden by the environment.
function settings() {
  const file = process.env.ENV_FILE ?? join(ROOT, '.env')
  const values = {}
  if (existsSync(file)) {
    for (const line of readFileSync(file, 'utf8').split(/\r?\n/)) {
      const match = line.match(/^([A-Z0-9_]+)=(.*)$/)
      if (match) values[match[1]] = match[2]
    }
  }
  return { ...values, ...process.env }
}

const env = settings()
export const config = {
  paymentUrl: env.PAYMENT_URL ?? `http://127.0.0.1:${env.PAYMENT_HOST_PORT ?? 8084}`,
  providerUrl: env.PROVIDER_URL ?? `http://127.0.0.1:${env.MOCK_PROVIDER_HOST_PORT ?? 8090}`,
  jwtSecret: env.SERVICE_JWT_SECRET,
}
if (!config.jwtSecret) throw new Error('SERVICE_JWT_SECRET is missing (.env or environment)')

const base64url = (value) => Buffer.from(value).toString('base64url')

// Service token, as Order would send it (HS256 until the identity provider is in the stack).
export function serviceToken() {
  const header = base64url(JSON.stringify({ alg: 'HS256', typ: 'JWT' }))
  const payload = base64url(JSON.stringify({
    iss: 'ubercastagne-internal', sub: 'experiment', roles: ['service'],
    exp: Math.floor(Date.now() / 1000) + 3600,
  }))
  const signature = createHmac('sha256', config.jwtSecret).update(`${header}.${payload}`).digest('base64url')
  return `${header}.${payload}.${signature}`
}

const token = serviceToken()

/** Call to the payment service. Returns status, parsed body, raw body and duration in ms. */
export async function payment(method, path, { key, body } = {}) {
  const headers = { Authorization: `Bearer ${token}`, 'Content-Type': 'application/json' }
  if (key) headers['Idempotency-Key'] = key
  const started = performance.now()
  const response = await fetch(`${config.paymentUrl}${path}`, {
    method, headers, body: body === undefined ? undefined : JSON.stringify(body),
  })
  const text = await response.text()
  return { status: response.status, json: text ? JSON.parse(text) : null, text, ms: performance.now() - started }
}

/** Call to the simulated provider's control API. */
export async function provider(method, path, body) {
  const response = await fetch(`${config.providerUrl}${path}`, {
    method, headers: { 'Content-Type': 'application/json' }, body: body === undefined ? undefined : JSON.stringify(body),
  })
  if (!response.ok) throw new Error(`${method} ${path} -> ${response.status}`)
  return response.json()
}

/** Body of POST /internal/payments; callbacks go to the mock, which stands in for Order. */
export function newPayment(amount = 10000, orderId = randomUUID()) {
  return {
    orderId,
    amount: { amount, currency: 'EUR' },
    paymentToken: 'tok_ok',
    callbackUrl: `http://mock-provider:8090/internal/orders/${orderId}/events`,
  }
}

export const sleep = (ms) => new Promise((resolve) => setTimeout(resolve, ms))

export function percentile(values, p) {
  if (values.length === 0) return null
  const sorted = [...values].sort((a, b) => a - b)
  return sorted[Math.min(sorted.length - 1, Math.ceil((p / 100) * sorted.length) - 1)]
}

export const round = (value) => (value === null ? null : Math.round(value * 10) / 10)

/** Writes docs/results/<name>-<date>.md and .json, and returns the markdown path. */
export function writeResult(name, markdown, data) {
  const folder = join(ROOT, 'docs', 'results')
  mkdirSync(folder, { recursive: true })
  const stamp = new Date().toISOString().replace(/[:.]/g, '-').slice(0, 19)
  const file = join(folder, `${name}-${stamp}`)
  writeFileSync(`${file}.md`, markdown)
  writeFileSync(`${file}.json`, `${JSON.stringify(data, null, 2)}\n`)
  return `${file}.md`
}

export const check = (ok) => (ok ? '✅' : '❌')
