// Smoke test of the payment service on a running Docker Compose stack (about 10 s, writes no file).
// Exits with an error if a check fails, so it can be chained after `docker compose up --wait`.
//
//   node tests/e2e/payment-smoke.mjs
//   ENV_FILE=.env.example PAYMENT_URL=http://127.0.0.1:58084 PROVIDER_URL=http://127.0.0.1:58090 node tests/e2e/payment-smoke.mjs
import { randomUUID } from 'node:crypto'
import { config, newPayment, payment, provider, sleep } from '../experiments/payment/lib.mjs'

const checks = []
async function check(name, run) {
  try {
    const detail = await run()
    checks.push({ name, ok: true })
    console.log(`✅ ${name}${detail ? ` — ${detail}` : ''}`)
  } catch (error) {
    checks.push({ name, ok: false })
    console.log(`❌ ${name} — ${error.message}`)
  }
}

function expect(condition, message) {
  if (!condition) throw new Error(message)
}

async function waitFor(id, status, timeoutMs = 15000) {
  const deadline = Date.now() + timeoutMs
  let last
  while (Date.now() < deadline) {
    last = (await payment('GET', `/internal/payments/${id}`)).json?.status
    if (last === status) return
    await sleep(100)
  }
  throw new Error(`still ${last}, expected ${status}`)
}

async function create(token = 'tok_ok', key = randomUUID(), body = { ...newPayment(), paymentToken: token }) {
  const response = await payment('POST', '/internal/payments', { key, body })
  expect(response.status === 202, `POST /internal/payments -> ${response.status}`)
  return { id: response.json.id, orderId: body.orderId, response, key, body }
}

console.log(`Service de paiement : ${config.paymentUrl} · prestataire simulé : ${config.providerUrl}\n`)

await check('Le prestataire simulé répond et repart de zéro', async () => {
  await provider('POST', '/control/reset')
  expect((await provider('GET', '/control/faults')).mode === 'NONE', 'fault mode is not NONE')
})

await check('Un appel sans jeton est refusé (401)', async () => {
  const response = await fetch(`${config.paymentUrl}/internal/payments/${randomUUID()}`)
  expect(response.status === 401, `got ${response.status}`)
})

let nominal
await check('Parcours complet : préautorisation, capture, versements', async () => {
  nominal = await create()
  await waitFor(nominal.id, 'AUTHORISED')
  const capture = await payment('POST', `/internal/payments/${nominal.id}/capture`, { key: randomUUID() })
  expect(capture.status === 202, `capture -> ${capture.status}`)
  await waitFor(nominal.id, 'CAPTURED')
  const payouts = await payment('POST', `/internal/payments/${nominal.id}/payouts`, {
    key: randomUUID(),
    body: { shares: [
      { beneficiaryType: 'FIGHTER', beneficiaryId: randomUUID(), amount: { amount: 8000, currency: 'EUR' } },
      { beneficiaryType: 'PLATFORM', amount: { amount: 2000, currency: 'EUR' } },
    ] },
  })
  expect(payouts.status === 202, `payouts -> ${payouts.status}`)
  await waitFor(nominal.id, 'PAID_OUT')
  return 'PAID_OUT'
})

await check('Des parts dont la somme est fausse sont refusées (400, BR-9)', async () => {
  const other = await create()
  await waitFor(other.id, 'AUTHORISED')
  await payment('POST', `/internal/payments/${other.id}/capture`, { key: randomUUID() })
  await waitFor(other.id, 'CAPTURED')
  const response = await payment('POST', `/internal/payments/${other.id}/payouts`, {
    key: randomUUID(),
    body: { shares: [{ beneficiaryType: 'PLATFORM', amount: { amount: 9999, currency: 'EUR' } }] },
  })
  expect(response.status === 400, `got ${response.status}`)
})

await check('Une carte refusée termine le paiement en REFUSED', async () => {
  const refused = await create('tok_refused')
  await waitFor(refused.id, 'REFUSED')
})

await check('Une préautorisation peut être libérée (compensation)', async () => {
  const released = await create()
  await waitFor(released.id, 'AUTHORISED')
  const response = await payment('POST', `/internal/payments/${released.id}/release`, { key: randomUUID() })
  expect(response.status === 202, `release -> ${response.status}`)
  await waitFor(released.id, 'RELEASED')
})

await check('Un rejeu avec la même clé renvoie la même réponse, sans second paiement', async () => {
  const first = await create()
  const replay = await payment('POST', '/internal/payments', { key: first.key, body: first.body })
  expect(replay.status === 202 && replay.text === first.response.text, 'replay differs from the first answer')
  const otherBody = await payment('POST', '/internal/payments', {
    key: first.key, body: { ...first.body, amount: { amount: 1, currency: 'EUR' } },
  })
  expect(otherBody.status === 422, `same key, other body -> ${otherBody.status}`)
})

await check('Order (ici le prestataire simulé) reçoit les callbacks, authentifiés et tracés', async () => {
  await sleep(1500)
  const received = (await provider('GET', '/control')).callbacks.filter((c) => c.event.orderId === nominal?.orderId)
  const steps = received.map((c) => `${c.event.step}/${c.event.outcome}`)
  for (const expected of ['PREAUTH/AUTHORISED', 'CAPTURE/CAPTURED', 'PAYOUT/PAID_OUT']) {
    expect(steps.includes(expected), `missing ${expected} (got ${steps.join(', ') || 'none'})`)
  }
  expect(received.every((c) => c.authenticated), 'a callback came without a service token')
  expect(received.every((c) => /^00-[0-9a-f]{32}-[0-9a-f]{16}-[0-9a-f]{2}$/.test(c.traceparent ?? '')),
    'a callback came without traceparent')
  return steps.join(', ')
})

await check('Le prestataire n\'a créé aucune autorisation en double', async () => {
  const stats = await provider('GET', '/control/stats')
  // tok_ok payments created above: nominal, BR-9 check, release, replay (the refused card creates none).
  expect(stats.authorisationsCreated === 4, `${stats.authorisationsCreated} authorisations for 4 payments`)
})

const failed = checks.filter((c) => !c.ok).length
console.log(`\n${checks.length - failed}/${checks.length} vérifications réussies`)
process.exit(failed === 0 ? 0 : 1)
