import { useState } from 'react'
import Button from '../components/Button.jsx'
import { requestJson } from '../lib/api.js'

export default function OrderActions({ order, accessToken, reload }) {
  const [busy, setBusy] = useState(false)
  const [error, setError] = useState('')
  const [confirmation, setConfirmation] = useState(false)
  const [outcome, setOutcome] = useState('DRAW')
  const [key, setKey] = useState(null)
  const [accepted, setAccepted] = useState(false)

  async function send(action, body) {
    setBusy(true)
    setError('')
    const requestKey = key ?? crypto.randomUUID()
    setKey(requestKey)
    try {
      await requestJson(`/api/v1/orders/${order.id}/${action}`, { method: 'POST', accessToken, body, key: requestKey })
      setAccepted(true)
      reload()
    } catch (failure) {
      setError(failure.message)
    } finally {
      setBusy(false)
    }
  }

  return (
    <>
      {order.canCancel && !accepted && (
        <section className="panel">
          {confirmation ? (
            <>
              <p>Cancel this booking? A cancellation less than 48 hours before the fight may be charged.</p>
              <Button variant="danger" disabled={busy} onClick={() => send('cancel')}>Confirm cancellation</Button>{' '}
              <Button variant="secondary" disabled={busy} onClick={() => setConfirmation(false)}>Keep order</Button>
            </>
          ) : <Button variant="danger" onClick={() => setConfirmation(true)}>Cancel order</Button>}
        </section>
      )}
      {order.canRecordResult && !accepted && (
        <form className="panel order-form" onChange={() => setKey(null)} onSubmit={event => {
          event.preventDefault()
          const fields = new FormData(event.currentTarget)
          const body = { outcome, decision: fields.get('decision') }
          if (outcome === 'WIN') body.winnerFighterId = fields.get('winner')
          if (fields.get('rounds') !== '') body.rounds = Number(fields.get('rounds'))
          void send('result', body)
        }}>
          <h2 className="section-title">Record the result</h2>
          <fieldset disabled={busy}>
            <label>
              Outcome
              <select value={outcome} onChange={event => setOutcome(event.target.value)}>
                <option value="DRAW">Draw</option>
                <option value="WIN">Win</option>
                <option value="NO_CONTEST">No contest</option>
                <option value="NO_SHOW">Fighter no-show</option>
              </select>
            </label>
            {outcome === 'WIN' && <label>Winner<select name="winner" required>
              {order.fighters.map(fighter => <option key={fighter.id} value={fighter.id}>{fighter.displayName}</option>)}
            </select></label>}
            <label>Decision<input required name="decision" maxLength={500} /></label>
            <label>Rounds<input name="rounds" type="number" min={0} max={32767} /></label>
            <Button type="submit">Submit result</Button>
          </fieldset>
        </form>
      )}
      {accepted && <p role="status">Request accepted. The timeline will update as it is processed.</p>}
      {error && <p role="alert">{error}</p>}
    </>
  )
}
