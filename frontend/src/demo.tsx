import { useCallback, useEffect, useRef, useState, type FormEvent } from 'react'
import { CreditCard, KeyRound, RefreshCw } from 'lucide-react'
import { ApiError, errorText, type Api } from './api'
import type { DemoAdminOrder, DemoSession, InferencePreference } from './types'
import { Alert, Button, Card, Empty, Field, money, shortId, Status } from './ui'

export function DemoAdmission({ api, admit }: { api: Api; admit: (session: DemoSession) => void }) {
  const [code, setCode] = useState('')
  const [busy, setBusy] = useState(false)
  const [error, setError] = useState('')
  const operation = useRef<AbortController | null>(null)
  useEffect(() => () => operation.current?.abort(), [])

  async function submit(event: FormEvent) {
    event.preventDefault()
    if (!code.trim() || operation.current) return
    const controller = new AbortController()
    operation.current = controller
    setBusy(true)
    setError('')
    setCode('')
    try {
      const session = await api.admit(code.trim(), controller.signal)
      if (!controller.signal.aborted) admit(session)
    } catch (failure) {
      if (!controller.signal.aborted) {
        setError(failure instanceof ApiError && failure.status < 500
          ? [401, 404].includes(failure.status) ? 'Scoped demo admission is unavailable on this server.' : errorText(failure)
          : 'The session response could not be confirmed. If it was accepted, that session will expire on the server.')
      }
    } finally {
      operation.current = null
      if (!controller.signal.aborted) setBusy(false)
    }
  }

  return <div className="single-column"><Card title="Start a scoped demo" icon={<KeyRound size={19} />}>
    <form className="stack" onSubmit={(event) => void submit(event)} autoComplete="off">
      <p className="hint">Use the invitation provided by your evaluator contact. This opens Admin access for this session’s orders.</p>
      <Field title="Invitation code"><input type="password" value={code} onChange={(event) => setCode(event.target.value)}
        autoComplete="off" required maxLength={256} /></Field>
      {error && <Alert>{error}</Alert>}
      <Button type="submit" busy={busy} disabled={!code.trim()}>Start demo session</Button>
    </form>
  </Card></div>
}

export function DemoAdmin({ api, session, end, setup }:
  { api: Api; session?: DemoSession; end: () => void; setup: () => void }) {
  return <div className="stack">
    <Card title="Restricted Admin session" icon={<KeyRound size={19} />}>
      {session ? <div className="stack">
        <p className="hint">Session #{shortId(session.id)} · Expires <time dateTime={session.expires_at}>{new Date(session.expires_at).toLocaleString()}</time></p>
        <p className="hint">Ending the session clears credentials in this tab and preserves the orders on the server.</p>
        <div className="button-row"><Button variant="secondary" onClick={end}>End demo session</Button></div>
      </div> : <div className="stack"><p className="hint">Start a scoped demo to inspect orders and simulate payments.</p>
        <div className="button-row"><Button onClick={setup}>Enter invitation</Button></div>
      </div>}
    </Card>
    {session && <DemoPayments key={session.id} api={api} token={session.token} />}
    {session && <ManualInference key={'inference/' + session.id} api={api} token={session.token} />}
  </div>
}

function ManualInference({ api, token }: { api: Api; token: string }) {
  const [preference, setPreference] = useState<InferencePreference>()
  const [busy, setBusy] = useState(false)
  const [error, setError] = useState('')
  const operation = useRef<AbortController | null>(null)
  const update = useCallback(async (requested?: boolean) => {
    if (operation.current) return
    const controller = new AbortController()
    operation.current = controller
    setBusy(true)
    setError('')
    try {
      const value = await api.inference(token, controller.signal, requested)
      if (!controller.signal.aborted) setPreference(value)
    } catch (failure) {
      if (!controller.signal.aborted) setError(errorText(failure))
    } finally {
      if (operation.current === controller) operation.current = null
      if (!controller.signal.aborted) setBusy(false)
    }
  }, [api, token])
  useEffect(() => {
    void update()
    return () => { operation.current?.abort(); operation.current = null }
  }, [update])
  return <Card title="Session support inference"><div className="stack">
    {preference && <label className="sim-checkbox"><input type="checkbox" checked={preference.requested} disabled={busy}
      onChange={(event) => void update(event.target.checked)} />Permit AI in this manual demo session</label>}
    {preference && <p className="hint">{preference.globalAiEnabled ? 'Support can use the configured provider when this preference allows it.'
      : 'Global AI is off. This session uses deterministic support regardless of its saved preference.'}</p>}
    {error && <Alert>{error}</Alert>}
    {error && !preference && <Button variant="secondary" onClick={() => void update()}>Retry settings</Button>}
  </div></Card>
}

function DemoPayments({ api, token }: { api: Api; token: string }) {
  const [orders, setOrders] = useState<DemoAdminOrder[]>()
  const [busy, setBusy] = useState<string>()
  const [error, setError] = useState('')
  const [message, setMessage] = useState('')
  const operation = useRef<AbortController | null>(null)

  const update = useCallback(async (pay?: string) => {
    if (operation.current) return
    const controller = new AbortController()
    operation.current = controller
    setBusy(pay ?? 'refresh')
    setError('')
    setMessage('')
    try {
      if (pay) {
        await api.simulatePayment(pay, token, controller.signal)
        if (controller.signal.aborted) return
        setOrders((current) => current?.map((order) => order.id === pay ? { ...order, payment_verified: true } : order))
        setMessage('Simulated payment verified for order #' + shortId(pay) + '.')
      }
      const current = await api.adminOrders(token, controller.signal)
      if (!controller.signal.aborted) setOrders(current)
    } catch (failure) {
      if (!controller.signal.aborted) setError(errorText(failure))
    } finally {
      if (operation.current === controller) operation.current = null
      if (!controller.signal.aborted) setBusy(undefined)
    }
  }, [api, token])

  useEffect(() => {
    void update()
    return () => { operation.current?.abort(); operation.current = null }
  }, [update])

  return <Card title="Simulated payments" icon={<CreditCard size={19} />}
    aside={<Button variant="plain" disabled={Boolean(busy)} busy={busy === 'refresh'} onClick={() => void update()}><RefreshCw size={15} />Refresh orders</Button>}>
    <div className="stack">
      <p className="hint">Test transactions only. Simulating payment verifies the order’s amount and unlocks restaurant acceptance.</p>
      {error && <Alert>{error}</Alert>}
      {message && <Alert kind="success">{message}</Alert>}
      {orders?.length ? <div className="stack">{orders.map((order) => <div key={order.id} className="offer">
        <div><strong>Order #{shortId(order.id)} · {money(order.total)}</strong>
          <small className="mono">{order.id}</small><small>{order.payment_verified ? 'Payment verified' : 'Unpaid'}</small></div>
        <div className="button-row"><Status status={order.status} />
          {!order.payment_verified && order.status === 'PLACED' &&
            <Button busy={busy === order.id} disabled={Boolean(busy)} onClick={() => void update(order.id)}>Simulate payment</Button>}
        </div>
      </div>)}</div> : <Empty title={busy ? 'Loading orders' : orders ? 'No orders yet' : 'Orders unavailable'}
        detail={orders ? 'Place an order as a customer to see it here.' : 'Refresh to load this session’s orders.'} />}
    </div>
  </Card>
}
