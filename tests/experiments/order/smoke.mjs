import assert from 'node:assert/strict'
import { randomUUID } from 'node:crypto'
import { setTimeout as sleep } from 'node:timers/promises'

const gateway = process.env.ORDER_TEST_GATEWAY || 'http://gateway:8080'
const auth = 'http://order-test-idp:8099/token'
const venue = 'b0000000-0000-4000-8000-000000000001'
const fighterA = 'f0000000-0000-4000-8000-000000000001'
const fighterB = 'f0000000-0000-4000-8000-000000000004'
const client = await token('client-one')
const secondClient = await token('client-two')
const firstFighter = await token('fighter-one', 'fighter')
const secondFighter = await token('fighter-two', 'fighter')
const referee = await token('referee-one', 'referee')
const admin = await token('admin-one', 'admin')

async function token(subject, role = 'client', extra = '') {
  return (await (await fetch(`${auth}?sub=${subject}&role=${role}${extra}`)).json()).token
}

async function call(path, { status = 200, bearer, body, key, method = body === undefined ? 'GET' : 'POST' } = {}) {
  const headers = { accept: 'application/json, application/problem+json' }
  if (bearer) headers.authorization = `Bearer ${bearer}`
  if (key) headers['idempotency-key'] = key
  if (body !== undefined) headers['content-type'] = 'application/json'
  const options = { method, headers, body: body === undefined ? undefined : JSON.stringify(body) }
  for (let attempt = 0; ; attempt++) {
    const response = await fetch(gateway + path, options)
    const raw = await response.text()
    if ([502, 503, 504].includes(response.status) && response.status !== status && attempt < 8) {
      await sleep(900)
      continue
    }
    assert.equal(response.status, status, `${method} ${path}: ${raw}`)
    return response.headers.get('content-type')?.includes('json') && raw ? JSON.parse(raw) : null
  }
}

async function eventually(fn, label, timeout = 25000) {
  const end = Date.now() + timeout
  let last
  do {
    last = await fn()
    if (last) return last
    await sleep(600)
  } while (Date.now() < end)
  throw new Error(`Timed out waiting for ${label}`)
}

async function create(slotId, packageType, fighterIds) {
  const selection = { package: packageType, discipline: 'BOXING', slotId, fighterIds }
  const quote = await call('/api/v1/orders/quote', { bearer: client, body: selection })
  const body = { ...selection, paymentToken: 'tok_visa_4242', quotedTotalCents: quote.price.total.amount }
  const key = randomUUID()
  const accepted = await call('/api/v1/orders', { bearer: client, body, key, status: 202 })
  assert.deepEqual(await call('/api/v1/orders', { bearer: client, body, key, status: 202 }), accepted)
  await call('/api/v1/orders', { bearer: client, body: { ...body, paymentToken: 'another-token' }, key, status: 422 })
  return accepted.id
}

const read = id => call(`/api/v1/orders/${id}`, { bearer: client })
const state = (id, status) => eventually(async () => {
  const order = await read(id)
  return order.status === status && order
}, `${id} to reach ${status}`)

async function decide(orderId, bearer, accept) {
  const booking = await eventually(async () => {
    const { items } = await call('/api/v1/fighter-bookings', { bearer })
    return items.find(item => item.orderId === orderId)
  }, 'fighter booking request')
  return call(`/api/v1/fighter-bookings/${booking.id}/decision`, { bearer, body: { accept } })
}

const [scenario = 'smoke', orderId] = process.argv.slice(2)
if (scenario === 'prepare-recovery') {
    await providerFault('ERROR_503')
    const slots = await freeSlots()
    const id = await create(slots[0].id, 'DUEL', [fighterA])
    await decide(id, firstFighter, true)
    await state(id, 'PAYMENT_PENDING')
    console.log(id)
} else if (scenario === 'prepare-confirmed') {
    const slots = await freeSlots()
    const id = await create(slots[0].id, 'DUEL', [fighterA])
    await decide(id, firstFighter, true)
    await state(id, 'CONFIRMED')
    console.log(id)
} else if (scenario === 'verify-refund') {
    await call(`/api/v1/orders/${orderId}/platform-cancel`, {
      bearer: admin, body: { reason: 'Venue unavailable' }, key: randomUUID(), status: 202,
    })
    const cancelled = await state(orderId, 'CANCELLED')
    assert.equal(cancelled.steps.find(step => step.name === 'REFUND').status, 'DONE')
    assert.equal(cancelled.steps.find(step => step.name === 'CAPTURE').status, 'COMPENSATED')
    console.log('The platform cancellation refunded the captured payment.')
} else if (scenario === 'verify-withdrawal') {
    const { items } = await call('/api/v1/fighter-bookings', { bearer: firstFighter })
    const booking = items.find(item => item.orderId === orderId)
    assert.ok(booking)
    await call(`/api/v1/fighter-bookings/${booking.id}/withdraw`, { method: 'POST', bearer: firstFighter })
    const cancelled = await state(orderId, 'CANCELLED')
    assert.equal(cancelled.steps.find(step => step.name === 'FIGHTER').status, 'FAILED')
    assert.equal(cancelled.steps.find(step => step.name === 'RELEASE').status, 'DONE')
    console.log('The withdrawal cancelled the order and released the preauthorisation.')
} else if (scenario === 'verify-recovery') {
    await providerFault('NONE')
    await state(orderId, 'CONFIRMED')
    console.log('Order recovered its preauthorisation after restart.')
} else if (scenario === 'verify-capture') {
    await state(orderId, 'PAID')
    console.log('The scheduled capture was applied.')
} else if (scenario === 'verify-result') {
    await call(`/api/v1/orders/${orderId}/result`, {
      bearer: secondClient, body: { outcome: 'DRAW', decision: 'Test' }, key: randomUUID(), status: 403,
    })
    await call(`/api/v1/orders/${orderId}/result`, {
      bearer: referee, body: { outcome: 'DRAW', decision: 'Fixture result', rounds: 2 },
      key: randomUUID(), status: 202,
    })
    const finished = await state(orderId, 'COMPLETED')
    assert.equal(finished.steps.find(step => step.name === 'PAYOUT').status, 'DONE')
    console.log('The assigned referee recorded the result and all payouts completed.')
} else {
    await smoke()
}

async function freeSlots() {
  const { items: slots } = await call(`/api/v1/venues/${venue}/slots`)
  const free = slots.filter(slot => slot.available && Date.parse(slot.startsAt) > Date.now() + 72 * 3600000)
  assert.ok(free.length >= 2, 'The fixture needs two free slots more than 72 hours away.')
  return free
}

async function providerFault(mode) {
  const response = await fetch('http://mock-provider:8090/control/faults', {
    method: 'POST', headers: { 'content-type': 'application/json' }, body: JSON.stringify({ mode }),
  })
  assert.ok(response.ok)
}

async function smoke() {
  const free = await freeSlots()
  await call('/api/v1/orders', { status: 401 })
  await call('/api/v1/orders', { bearer: await token('client-one', 'client', '&aud=other-project'), status: 401 })
  await call('/api/v1/orders', { bearer: await token('unverified', 'client', '&age=false'),
    body: {}, key: randomUUID(), status: 403 })
  await call(`/internal/orders/${randomUUID()}/events`, { status: 404 })

  const duel = await create(free[0].id, 'DUEL', [fighterA])
  await call(`/api/v1/orders/${duel}`, { bearer: secondClient, status: 404 })
  await decide(duel, firstFighter, true)
  const confirmed = await state(duel, 'CONFIRMED')
  assert.equal(confirmed.steps.find(step => step.name === 'PREAUTH').status, 'DONE')
  assert.equal(confirmed.steps.find(step => step.name === 'VENUE_CONFIRM').status, 'DONE')

  const show = await create(free[1].id, 'SHOW', [fighterA, fighterB])
  await decide(show, firstFighter, true)
  await decide(show, secondFighter, false)
  const failed = await state(show, 'FAILED')
  assert.equal(failed.steps.find(step => step.name === 'FIGHTER_A').status, 'COMPENSATED')
  assert.equal(failed.steps.find(step => step.name === 'FIGHTER_B').status, 'FAILED')
  assert.equal(failed.steps.find(step => step.name === 'PREAUTH').status, 'NOT_STARTED')

  const cancelled = await call(`/api/v1/orders/${duel}/cancel`, { bearer: client, body: {}, key: randomUUID(), status: 202 })
  assert.equal(cancelled.id, duel)
  const terminal = await state(duel, 'CANCELLED')
  assert.equal(terminal.steps.find(step => step.name === 'RELEASE').status, 'DONE')
  assert.equal(terminal.steps.find(step => step.name === 'VENUE_RELEASE').status, 'DONE')
  assert.equal((await call('/api/v1/orders?limit=1', { bearer: client })).items.length, 1)
  assert.ok((await call('/api/v1/orders?limit=1', { bearer: client })).nextCursor)
  await call(`/api/v1/orders/${duel}`, { bearer: referee })
  console.log('Duel, Show compensation, cancellation, idempotency, access control and pagination passed.')
}
