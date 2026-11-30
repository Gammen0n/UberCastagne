// Simulated external payment provider, with injectable faults (SAD section 2.2). Not a business service.
// Also records the callbacks it receives on /internal/orders/{id}/events, standing in for Order until it exists.
import { createHmac, randomUUID } from 'node:crypto'
import { createServer } from 'node:http'

const PORT = Number(process.env.PORT ?? 8090)
const WEBHOOK_URL = process.env.PAYMENT_WEBHOOK_URL ?? 'http://payment:8080/webhooks/provider'
const WEBHOOK_SECRET = process.env.PROVIDER_WEBHOOK_SECRET ?? ''
const AUTHORISATION_TTL_SECONDS = Number(process.env.AUTHORISATION_TTL_SECONDS ?? 7 * 24 * 3600)

const DEFAULT_CONTROL = {
  // normal | down (503) | hang (no answer) | ack-then-hang (effect applied, answer lost) | refuse (402) | async (202 + webhook)
  mode: 'normal',
  latencyMs: 0,
  // Number of next requests answered 503 before going back to the mode above.
  failNext: 0,
  // Percentage of recorded callbacks answered 503 on their first delivery.
  dropCallbacksPercent: 0,
}

let control = { ...DEFAULT_CONTROL }
let responses = new Map() // Idempotency-Key -> { status, body }
let authorisations = new Map()
let transfers = []
let callbacks = []
let seenCallbacks = new Set()
let stats = { requests: 0, effects: { authorise: 0, renew: 0, capture: 0, cancel: 0, refund: 0, transfer: 0 } }

function reset() {
  control = { ...DEFAULT_CONTROL }
  responses = new Map()
  authorisations = new Map()
  transfers = []
  callbacks = []
  seenCallbacks = new Set()
  stats = { requests: 0, effects: { authorise: 0, renew: 0, capture: 0, cancel: 0, refund: 0, transfer: 0 } }
}

const expiry = () => new Date(Date.now() + AUTHORISATION_TTL_SECONDS * 1000).toISOString()
const sleep = (ms) => new Promise((resolve) => setTimeout(resolve, ms))

function send(response, status, body) {
  response.statusCode = status
  response.setHeader('Content-Type', 'application/json')
  response.end(body === undefined ? undefined : JSON.stringify(body))
}

const refused = (status, code, message) => ({ status, body: { code, message } })

function authorise(request) {
  if (control.mode === 'refuse' || request.paymentToken === 'tok_refused') {
    return refused(402, 'CARD_REFUSED', 'The card was refused.')
  }
  stats.effects.authorise += 1
  const authorisation = { id: `auth_${randomUUID()}`, status: 'AUTHORISED', amount: request.amount, expiresAt: expiry() }
  authorisations.set(authorisation.id, authorisation)
  return { status: 201, body: authorisation }
}

function onAuthorisation(id, action, request) {
  const authorisation = authorisations.get(id)
  if (!authorisation) return refused(404, 'AUTHORISATION_NOT_FOUND', 'Unknown authorisation.')

  const allowedFrom = { renew: 'AUTHORISED', capture: 'AUTHORISED', cancel: 'AUTHORISED', refund: 'CAPTURED' }[action]
  if (authorisation.status !== allowedFrom) {
    return refused(409, 'WRONG_STATE', `Cannot ${action} an authorisation in status ${authorisation.status}.`)
  }
  if (control.mode === 'refuse') return refused(402, `${action.toUpperCase()}_REFUSED`, `The ${action} was refused.`)

  stats.effects[action] += 1
  if (action === 'renew') authorisation.expiresAt = expiry()
  if (action === 'capture') authorisation.status = 'CAPTURED'
  if (action === 'cancel') authorisation.status = 'CANCELLED'
  if (action === 'refund') authorisation.status = 'REFUNDED'
  return { status: 200, body: { ...authorisation, amount: request.amount ?? authorisation.amount } }
}

function transfer(request) {
  if (control.mode === 'refuse') return refused(402, 'TRANSFER_REFUSED', 'The transfer was refused.')
  stats.effects.transfer += 1
  const result = { id: `tr_${randomUUID()}`, status: 'PAID', ...request }
  transfers.push(result)
  return { status: 201, body: result }
}

function execute(method, path, request) {
  if (method === 'POST' && path === '/v1/authorisations') return authorise(request)
  if (method === 'POST' && path === '/v1/transfers') return transfer(request)
  const match = path.match(/^\/v1\/authorisations\/([^/]+)\/(renew|capture|cancel|refund)$/)
  if (method === 'POST' && match) return onAuthorisation(match[1], match[2], request)
  return refused(404, 'NOT_FOUND', 'Unknown provider endpoint.')
}

async function sendWebhook(key, result) {
  const authorised = result.status < 300
  const body = JSON.stringify({
    id: `evt_${randomUUID()}`,
    type: authorised ? 'authorisation.authorised' : 'authorisation.refused',
    idempotencyKey: key,
    authorisationId: result.body.id,
    expiresAt: result.body.expiresAt,
    code: result.body.code,
    message: result.body.message,
  })
  const timestamp = Math.floor(Date.now() / 1000)
  const signature = createHmac('sha256', WEBHOOK_SECRET).update(`${timestamp}.${body}`).digest('hex')
  try {
    await fetch(WEBHOOK_URL, {
      method: 'POST',
      headers: { 'Content-Type': 'application/json', 'X-Provider-Signature': `t=${timestamp},v1=${signature}` },
      body,
    })
  } catch (error) {
    console.warn(`webhook not delivered: ${error.message}`)
  }
}

async function handleProvider(request, response, path, body) {
  stats.requests += 1
  if (control.latencyMs) await sleep(control.latencyMs)
  if (control.failNext > 0) {
    control.failNext -= 1
    return send(response, 503, { code: 'UNAVAILABLE', message: 'Injected failure.' })
  }
  if (control.mode === 'down') return send(response, 503, { code: 'UNAVAILABLE', message: 'Provider is down.' })
  if (control.mode === 'hang') return undefined

  const key = request.headers['idempotency-key']
  if (!key) return send(response, 400, { code: 'MISSING_KEY', message: 'Idempotency-Key is required.' })

  const known = responses.get(key)
  if (known) return send(response, known.status, known.body)

  // Refusals are stored too: the same key always gets the same answer.
  if (control.mode === 'async' && path === '/v1/authorisations') {
    responses.set(key, { status: 202, body: { status: 'PENDING' } })
    send(response, 202, { status: 'PENDING' })
    await sleep(200)
    const result = execute(request.method, path, body)
    responses.set(key, result)
    return sendWebhook(key, result)
  }

  const result = execute(request.method, path, body)
  responses.set(key, result)
  if (control.mode === 'ack-then-hang') return undefined
  return send(response, result.status, result.body)
}

function handleCallback(request, response, body) {
  const firstDelivery = !seenCallbacks.has(body.eventId)
  seenCallbacks.add(body.eventId)
  if (firstDelivery && Math.random() * 100 < control.dropCallbacksPercent) return send(response, 503)
  callbacks.push({
    receivedAt: new Date().toISOString(),
    correlationId: request.headers['x-correlation-id'],
    authenticated: Boolean(request.headers.authorization),
    event: body,
  })
  return send(response, 204)
}

function handleControl(request, response, path, body) {
  if (request.method === 'POST' && path === '/__control') {
    control = { ...control, ...body }
    return send(response, 200, control)
  }
  if (request.method === 'POST' && path === '/__control/reset') {
    reset()
    return send(response, 200, control)
  }
  if (request.method === 'GET' && path === '/__control') {
    return send(response, 200, { control, stats, authorisations: [...authorisations.values()], transfers, callbacks })
  }
  return send(response, 404, { code: 'NOT_FOUND', message: 'Unknown control endpoint.' })
}

async function readJson(request) {
  const chunks = []
  for await (const chunk of request) chunks.push(chunk)
  return chunks.length ? JSON.parse(Buffer.concat(chunks).toString()) : {}
}

const server = createServer(async (request, response) => {
  try {
    const path = new URL(request.url, 'http://localhost').pathname
    if (path === '/health') return send(response, 200, { status: 'ok' })
    const body = await readJson(request)
    if (path.startsWith('/__control')) return handleControl(request, response, path, body)
    if (/^\/internal\/orders\/[^/]+\/events$/.test(path)) return handleCallback(request, response, body)
    return await handleProvider(request, response, path, body)
  } catch (error) {
    console.error(error)
    return send(response, 500, { code: 'MOCK_ERROR', message: error.message })
  }
})

server.listen(PORT, () => console.log(`mock payment provider on port ${PORT}`))
