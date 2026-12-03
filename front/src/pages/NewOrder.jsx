import { useState } from 'react'
import { useNavigate, useSearchParams } from 'react-router-dom'
import { useAuth } from 'react-oidc-context'
import Button from '../components/Button.jsx'
import PageHeader from '../components/PageHeader.jsx'
import { requestJson, useApi } from '../lib/api.js'
import { formatMoney } from '../lib/format.js'

export default function NewOrder() {
  const [params] = useSearchParams()
  const navigate = useNavigate()
  const auth = useAuth()
  const venueId = params.get('venue') || ''
  const slotId = params.get('slot') || ''
  const { data: venue, error: venueError } = useApi(`/api/v1/venues/${encodeURIComponent(venueId)}`)
  const [selection, setSelection] = useState({ package: 'DUEL', discipline: '', first: '', second: '' })
  const { data: fighters, error: fightersError } = useApi(`/api/v1/fighters?limit=100&discipline=${encodeURIComponent(selection.discipline)}`)
  const [quote, setQuote] = useState(null)
  const [paymentToken, setPaymentToken] = useState('')
  const [error, setError] = useState('')
  const [busy, setBusy] = useState(false)
  const accessToken = auth.user?.access_token

  function update(field, value) {
    setSelection(previous => ({ ...previous, [field]: value }))
    setQuote(null)
  }

  async function submit(event) {
    event.preventDefault()
    const { package: packageType, first, second, discipline } = selection
    const body = { package: packageType, fighterIds: packageType === 'DUEL' ? [first] : [first, second], discipline, slotId }
    setError('')
    setBusy(true)
    try {
      if (!quote) {
        const data = await requestJson('/api/v1/orders/quote', { accessToken, body, method: 'POST' })
        setQuote({ data, key: crypto.randomUUID() })
      } else {
        const order = await requestJson('/api/v1/orders', {
          accessToken, method: 'POST', key: quote.key,
          body: { ...body, paymentToken, quotedTotalCents: quote.data.price.total.amount },
        })
        navigate(`/orders/${order.id}`)
      }
    } catch (failure) {
      setError(failure.message)
    } finally {
      setBusy(false)
    }
  }

  return (
    <>
      <PageHeader title="Book a supervised fight" />
      {(!venueId || !slotId) ? <Button to="/venues">Choose a venue slot</Button> : (
        <form className="panel order-form" onSubmit={submit}>
          {venue && <p>{venue.name}</p>}
          <fieldset disabled={busy}>
            <label>
              Package
              <select value={selection.package} onChange={event => update('package', event.target.value)}>
                <option value="DUEL">Duel</option>
                <option value="SHOW">Show</option>
              </select>
            </label>
            <label>
              Discipline
              <select required value={selection.discipline} onChange={event => {
                setSelection(previous => ({ ...previous, discipline: event.target.value, first: '', second: '' }))
                setQuote(null)
              }}>
                <option value="">Select a discipline</option>
                {venue?.disciplines.map(value => <option key={value} value={value}>{value.replaceAll('_', ' ')}</option>)}
              </select>
            </label>
            {(selection.package === 'DUEL' ? ['first'] : ['first', 'second']).map((field, index) => (
              <label key={field}>
                Fighter {selection.package === 'SHOW' && index + 1}
                <select required value={selection[field]} onChange={event => update(field, event.target.value)}>
                  <option value="">Select a fighter</option>
                  {fighters?.items.filter(fighter => selection[field === 'first' ? 'second' : 'first'] !== fighter.id
                    || selection.package === 'DUEL').map(fighter => (
                      <option key={fighter.id} value={fighter.id}>{fighter.displayName}</option>
                    ))}
                </select>
              </label>
            ))}
            {quote && (
              <>
                <dl>
                  {Object.entries(quote.data.price).map(([field, amount]) => (
                    <div key={field}><dt>{field}</dt><dd>{formatMoney(amount)}</dd></div>
                  ))}
                </dl>
                <label>
                  Payment provider token
                  <input value={paymentToken} type="password" autoComplete="off" maxLength={255} required
                    onChange={event => {
                      setPaymentToken(event.target.value)
                      setQuote(previous => ({ ...previous, key: crypto.randomUUID() }))
                    }} />
                </label>
              </>
            )}
            <div className="page-actions">
              <Button type="submit" disabled={busy}>{quote ? 'Place order' : 'Get quote'}</Button>
              {quote && <Button variant="secondary" onClick={() => setQuote(null)}>Refresh quote</Button>}
            </div>
          </fieldset>
          {(error || venueError || fightersError) && <p role="alert">{error || venueError || fightersError}</p>}
        </form>
      )}
    </>
  )
}
