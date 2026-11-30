// E3 (RES-1, RES-2), at the level of the payment service: payments keep arriving while the provider does not answer
// for a while, then the provider comes back by itself.
//
//   node tests/experiments/payment/e3-provider-outage.mjs
//   E3_OUTAGE_SEC=60 node tests/experiments/payment/e3-provider-outage.mjs     (shorter run)
//
// Expected: no payment lost, no double authorisation, payments accepted quickly during the outage, calls to the
// provider stop once the circuit breaker opens, and every payment authorised within 1 minute after recovery.
import { check, newPayment, payment, percentile, provider, round, sleep, writeResult } from './lib.mjs'
import { randomUUID } from 'node:crypto'

const RATE = Number(process.env.E3_RATE ?? 10)                 // payments per second
const WARMUP_SEC = Number(process.env.E3_WARMUP_SEC ?? 10)
const OUTAGE_SEC = Number(process.env.E3_OUTAGE_SEC ?? 300)
const RECOVERY_LIMIT_SEC = Number(process.env.E3_RECOVERY_LIMIT_SEC ?? 120)

const created = []       // { id, phase, status, ms }
const samples = []       // provider calls over time
const pending = new Set()

function sendAt(rate, seconds, phase) {
  return new Promise((resolve) => {
    let sent = 0
    const total = rate * seconds
    const timer = setInterval(() => {
      if (sent >= total) {
        clearInterval(timer)
        resolve()
        return
      }
      sent += 1
      const request = payment('POST', '/internal/payments', { key: randomUUID(), body: newPayment() })
        .then((r) => created.push({ id: r.json?.id, phase, status: r.status, ms: r.ms }))
        .catch((error) => created.push({ id: null, phase, status: `error: ${error.message}`, ms: null }))
      pending.add(request)
      request.finally(() => pending.delete(request))
    }, 1000 / rate)
  })
}

async function statuses() {
  const counts = {}
  const ids = created.filter((c) => c.id)
  for (let i = 0; i < ids.length; i += 50) {
    const batch = await Promise.all(ids.slice(i, i + 50).map((c) => payment('GET', `/internal/payments/${c.id}`)))
    for (const r of batch) counts[r.json.status] = (counts[r.json.status] ?? 0) + 1
  }
  return counts
}

const started = Date.now()
const elapsed = () => round((Date.now() - started) / 1000)
const sampler = setInterval(async () => {
  try {
    const [stats, faults] = await Promise.all([provider('GET', '/control/stats'), provider('GET', '/control/faults')])
    samples.push({ t: elapsed(), calls: stats.calls, authorisations: stats.authorisationsCreated, mode: faults.mode })
  } catch { /* the sample is skipped */ }
}, 1000)

await provider('POST', '/control/reset')

console.log(`Phase nominale : ${WARMUP_SEC} s à ${RATE} paiements/s`)
await sendAt(RATE, WARMUP_SEC, 'nominal')

console.log(`Panne du prestataire (TIMEOUT) : ${OUTAGE_SEC} s, toujours ${RATE} paiements/s`)
const outageStart = elapsed()
await provider('POST', '/control/faults', { mode: 'TIMEOUT', durationSec: OUTAGE_SEC })
await sendAt(RATE, OUTAGE_SEC, 'outage')
await Promise.all(pending)
const peak = await statuses()
const outageEnd = elapsed()

// The mock goes back to normal by itself at the end of durationSec. Recovery is measured from that moment, as seen
// by the sampler, not from the end of the load (which comes later: the last requests and a status read).
console.log('Retour du prestataire : attente de l\'autorisation de tous les paiements')
const recoveryAt = () => samples.find((s) => s.t > outageStart && s.mode === 'NONE')?.t ?? null
let recoveredAfter = null
let final = {}
while (recoveryAt() === null || elapsed() - recoveryAt() < RECOVERY_LIMIT_SEC) {
  final = await statuses()
  if (recoveryAt() !== null && (final.AUTHORISED ?? 0) === created.filter((c) => c.id).length) {
    recoveredAfter = round(elapsed() - recoveryAt())
    break
  }
  await sleep(1000)
}
const providerBackAt = recoveryAt()
// First new authorisation after the provider came back: when the circuit breaker let calls through again.
const authorisedBefore = samples.findLast((s) => providerBackAt !== null && s.t <= providerBackAt)?.authorisations ?? 0
const resumedSample = samples.find((s) => providerBackAt !== null && s.t > providerBackAt
  && s.authorisations > authorisedBefore)
const callsResumedAfter = resumedSample ? round(resumedSample.t - providerBackAt) : null
clearInterval(sampler)
const stats = await provider('GET', '/control/stats')

// Provider calls while it was down (until it came back): once the breaker is open, only half-open trials get through.
const outageWindowEnd = providerBackAt ?? outageEnd
const outageSamples = samples.filter((s) => s.t >= outageStart && s.t < outageWindowEnd)
const firstOutage = outageSamples[0]?.calls ?? 0
const callsDuringOutage = (outageSamples.at(-1)?.calls ?? 0) - firstOutage
const lastMinute = outageSamples.filter((s) => s.t >= outageWindowEnd - 60)
const callsLastMinute = lastMinute.length > 1 ? lastMinute.at(-1).calls - lastMinute[0].calls : null

const accepted = created.filter((c) => c.status === 202)
const outageLatencies = created.filter((c) => c.phase === 'outage' && c.status === 202).map((c) => c.ms)
const nominalLatencies = created.filter((c) => c.phase === 'nominal' && c.status === 202).map((c) => c.ms)
const lost = accepted.length - (final.AUTHORISED ?? 0)

const results = [
  {
    case: 'Paiements acceptés (202)',
    expected: `${created.length}`,
    observed: `${accepted.length} / ${created.length}`,
    ok: accepted.length === created.length,
  },
  {
    case: 'Temps d\'acceptation p95 pendant la panne',
    expected: '< 500 ms (aucun appel au prestataire dans la requête)',
    observed: `${round(percentile(outageLatencies, 95))} ms (nominal : ${round(percentile(nominalLatencies, 95))} ms)`,
    ok: percentile(outageLatencies, 95) < 500,
  },
  {
    case: 'Paiements en attente au plus fort de la panne',
    expected: 'en PENDING_PROVIDER ou REQUESTED, aucun refusé',
    observed: JSON.stringify(peak),
    ok: !peak.REFUSED,
  },
  {
    case: 'Appels reçus par le prestataire pendant la panne',
    expected: 'bien moins que les paiements créés : le disjoncteur coupe les appels (RES-2)',
    observed: `${callsDuringOutage} appels pour ${outageLatencies.length} paiements ; dernière minute de panne : ${callsLastMinute ?? 'n/a'} appels`,
    ok: callsDuringOutage < outageLatencies.length,
  },
  {
    case: 'Reprise des appels après le retour du prestataire',
    expected: '≤ 35 s (le disjoncteur reste ouvert 30 s au plus, ADR-08)',
    observed: callsResumedAfter === null ? 'n/a' : `${callsResumedAfter} s`,
    ok: callsResumedAfter !== null && callsResumedAfter <= 35,
  },
  {
    case: 'Tous les paiements autorisés après le retour du prestataire',
    expected: '< 60 s (RES-1)',
    observed: recoveredAfter === null ? `non terminé après ${RECOVERY_LIMIT_SEC} s : ${JSON.stringify(final)}` : `${recoveredAfter} s`,
    ok: recoveredAfter !== null && recoveredAfter < 60,
  },
  {
    case: 'Paiements perdus',
    expected: '0',
    observed: `${lost}`,
    ok: lost === 0,
  },
  {
    case: 'Doubles autorisations (autorisations créées − paiements)',
    expected: '0',
    observed: `${stats.authorisationsCreated - accepted.length}`,
    ok: stats.authorisationsCreated === accepted.length,
  },
]

const passed = results.every((r) => r.ok)
const markdown = `# E3 — Panne du prestataire de paiement (RES-1, RES-2), niveau service de paiement

- Date : ${new Date().toISOString()}
- Environnement : stack Docker Compose locale (service de paiement, prestataire simulé, PostgreSQL), une réplique
- Charge : ${RATE} paiements/s ; ${WARMUP_SEC} s nominal, puis ${OUTAGE_SEC} s de panne \`TIMEOUT\` (le prestataire ne répond pas, délai client 3 s), puis retour automatique
- Portée : appels directs à \`/internal/payments\`. La version complète (pendant E2, à travers Order, avec la latence de recherche en parallèle) viendra quand Order existera.
- Résultat global : ${check(passed)} ${passed ? 'conforme' : 'NON conforme'}

| Mesure | Attendu | Observé | |
|--------|---------|---------|-|
${results.map((r) => `| ${r.case} | ${r.expected} | ${r.observed} | ${check(r.ok)} |`).join('\n')}

Appels cumulés reçus par le prestataire (un point toutes les 10 s) :

| t (s) | appels | autorisations |
|------:|-------:|--------------:|
${samples.filter((_, i) => i % 10 === 0).map((s) => `| ${s.t} | ${s.calls} | ${s.authorisations} |`).join('\n')}
`
const file = writeResult('e3-provider-outage', markdown, {
  experiment: 'E3', passed, rate: RATE, warmupSec: WARMUP_SEC, outageSec: OUTAGE_SEC, results, samples, peak, final,
})
console.log(markdown)
console.log(`Résultats : ${file}`)
process.exit(passed ? 0 : 1)
