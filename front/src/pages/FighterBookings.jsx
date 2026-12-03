import { useState } from 'react'
import { useAuth } from 'react-oidc-context'
import PageHeader from '../components/PageHeader.jsx'
import Button from '../components/Button.jsx'
import { requestJson, useApi } from '../lib/api.js'
import { formatDateTime } from '../lib/format.js'

export default function FighterBookings() {
  const auth = useAuth()
  const accessToken = auth.user?.access_token
  const path = '/api/v1/fighter-bookings'
  const { status, data, error, reload } = useApi(path, { accessToken, refreshMs: 5000 })
  const [failure, setFailure] = useState('')
  const [busy, setBusy] = useState(false)

  async function decide(id, action, body) {
    setBusy(true)
    setFailure('')
    try {
      await requestJson(`${path}/${id}/${action}`, { accessToken, method: 'POST', body })
      reload()
    } catch (problem) {
      setFailure(problem.message)
    } finally {
      setBusy(false)
    }
  }

  return (
    <>
      <PageHeader title="Fighter booking requests" />
      {status === 'loading' && <p role="status">Loading requests…</p>}
      {status === 'ready' && !data.items.length && <p>No pending booking requests.</p>}
      {(error || failure) && <p role="alert">{failure || error}</p>}
      <ul className="order-list">
        {data?.items.map(booking => (
          <li key={booking.id} className="panel">
            <p>{formatDateTime(booking.startsAt)}</p>
            {booking.status === 'ACCEPTED' ? (
              <Button disabled={busy} variant="danger" onClick={() => decide(booking.id, 'withdraw')}>Withdraw</Button>
            ) : (
              <>
                <p>Reply by {formatDateTime(booking.deadline)}</p>
                <Button disabled={busy} onClick={() => decide(booking.id, 'decision', { accept: true })}>Accept</Button>{' '}
                <Button disabled={busy} variant="secondary" onClick={() => decide(booking.id, 'decision', { accept: false })}>Decline</Button>
              </>
            )}
          </li>
        ))}
      </ul>
    </>
  )
}
