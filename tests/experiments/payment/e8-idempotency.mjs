// E8 (SEC-3), at the level of the payment service: the same request replayed with the same Idempotency-Key gives
// one effect and the same answer; the same key with another body gives 422.
//
//   node tests/experiments/payment/e8-idempotency.mjs
import { randomUUID } from 'node:crypto'
import { check, newPayment, payment, provider, sleep, writeResult } from './lib.mjs'

const REPLAYS = Number(process.env.E8_REPLAYS ?? 5)

async function awaitStatus(id, status, timeoutMs = 30000) {
  const deadline = Date.now() + timeoutMs
  while (Date.now() < deadline) {
    if ((await payment('GET', `/internal/payments/${id}`)).json.status === status) return true
    await sleep(100)
  }
  return false
}

await provider('POST', '/control/reset')
const results = []

// 1. Creation replayed one after the other, then in parallel, with the same key and body.
const createKey = randomUUID()
const body = newPayment(12000)
const sequential = []
for (let i = 0; i < REPLAYS; i += 1) sequential.push(await payment('POST', '/internal/payments', { key: createKey, body }))
const parallel = await Promise.all(Array.from({ length: REPLAYS },
  () => payment('POST', '/internal/payments', { key: createKey, body })))
const creations = [...sequential, ...parallel]
const paymentId = creations[0].json.id
results.push({
  case: `POST /internal/payments ×${creations.length} (${REPLAYS} à la suite, ${REPLAYS} en parallèle), même clé et même corps`,
  expected: 'toutes 202, même réponse, un seul paiement',
  observed: `${creations.filter((r) => r.status === 202).length}×202, ${new Set(creations.map((r) => r.json?.id)).size} identifiant(s) de paiement, ${new Set(creations.map((r) => r.text)).size} réponse(s) distincte(s)`,
  ok: creations.every((r) => r.status === 202) && new Set(creations.map((r) => r.text)).size === 1,
})

// 2. Same key, another body.
const conflict = await payment('POST', '/internal/payments', { key: createKey, body: { ...body, amount: { amount: 12001, currency: 'EUR' } } })
results.push({
  case: 'POST /internal/payments, même clé, montant différent',
  expected: '422',
  observed: String(conflict.status),
  ok: conflict.status === 422,
})

// 3. Another key for the same order: still one payment per order (BR-10).
const secondKey = await payment('POST', '/internal/payments', { key: randomUUID(), body })
results.push({
  case: 'POST /internal/payments, autre clé, même commande',
  expected: '409 (un paiement par commande, BR-10)',
  observed: String(secondKey.status),
  ok: secondKey.status === 409,
})

// 4. One authorisation at the provider for all those requests.
const authorised = await awaitStatus(paymentId, 'AUTHORISED')
const afterCreation = await provider('GET', '/control/stats')
results.push({
  case: 'Autorisations créées chez le prestataire',
  expected: '1',
  observed: `${afterCreation.authorisationsCreated} (paiement ${authorised ? 'AUTHORISED' : 'pas encore autorisé'})`,
  ok: authorised && afterCreation.authorisationsCreated === 1,
})

// 5. Capture replayed with the same key.
const captureKey = randomUUID()
const captures = await Promise.all(Array.from({ length: REPLAYS },
  () => payment('POST', `/internal/payments/${paymentId}/capture`, { key: captureKey })))
const captured = await awaitStatus(paymentId, 'CAPTURED')
const afterCapture = await provider('GET', '/control/stats')
results.push({
  case: `POST /internal/payments/{id}/capture ×${REPLAYS} en parallèle, même clé`,
  expected: 'toutes 202, même réponse, une seule capture chez le prestataire',
  observed: `${captures.filter((r) => r.status === 202).length}×202, ${new Set(captures.map((r) => r.text)).size} réponse(s) distincte(s), ${afterCapture.effects.capture} capture(s) chez le prestataire`,
  ok: captured && captures.every((r) => r.status === 202) && new Set(captures.map((r) => r.text)).size === 1
    && afterCapture.effects.capture === 1,
})

const passed = results.every((r) => r.ok)
const markdown = `# E8 — Idempotence (SEC-3), niveau service de paiement

- Date : ${new Date().toISOString()}
- Environnement : stack Docker Compose locale (service de paiement, prestataire simulé, PostgreSQL)
- Portée : appels directs à \`/internal/payments\`. Le rejeu de \`POST /api/v1/orders\` sera mesuré quand Order existera.
- Résultat global : ${check(passed)} ${passed ? 'conforme' : 'NON conforme'}

| Cas | Attendu | Observé | |
|-----|---------|---------|-|
${results.map((r) => `| ${r.case} | ${r.expected} | ${r.observed} | ${check(r.ok)} |`).join('\n')}
`
const file = writeResult('e8-idempotency', markdown, { experiment: 'E8', passed, replays: REPLAYS, results })
console.log(markdown)
console.log(`Résultats : ${file}`)
process.exit(passed ? 0 : 1)
