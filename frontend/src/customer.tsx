import { useEffect, useRef, useState, type FormEvent } from 'react'
import {
  ArrowRight, Clock3, CreditCard, LocateFixed, MessageSquare, Package, Radio, ShoppingBag, Sparkles,
} from 'lucide-react'
import { errorText, type Api } from './api'
import type { useTracking } from './hooks'
import { prepareSubmission, type Submission } from './session'
import { isSupportHistorical } from './support-evidence'
import type { Actor, Order, Position, Support, TrackingSnapshot } from './types'
import { isTerminal } from './types'
import { Alert, Button, Card, CoordinateMap, Copy, Empty, etaText, Field, humanize, OrderRow, shortId, Status, Timeline } from './ui'

export function CustomerWorkspace({ api, actor, restaurants, center, orders, selected, track, remember, select }:
  {
    api: Api; actor?: Actor; restaurants: Actor[]; center: Position; orders: Order[]; selected?: Order
    track: ReturnType<typeof useTracking>; remember: (order: Order) => void; select: (id: string) => void
  }) {
  return <>
    <div className="dashboard-grid">
      <PlaceOrder api={api} actor={actor} restaurants={restaurants} center={center}
        success={(order) => { remember(order); select(order.id) }} />
      <LiveTracking order={selected} track={track} />
    </div>
    <div className="dashboard-grid below">
      <Card title="Session orders" icon={<Package size={19} />} aside={<span className="quiet-count">{orders.length}</span>}>
        {orders.length ? <div className="order-list">{orders.map((order) =>
          <OrderRow key={order.id} order={order} selected={selected?.id === order.id} onSelect={() => select(order.id)} />)}</div>
          : <Empty title="No orders yet" detail="Orders placed by this customer will appear here." />}
        {actor && selected && <TestPayment key={selected.id} order={selected} api={api} actor={actor} remember={remember} />}
      </Card>
      <SupportPanel key={selected?.id ?? 'no-order'} api={api} order={selected} actor={actor} snapshot={track.snapshot} />
    </div>
  </>
}

function PlaceOrder({ api, actor, restaurants, center, success }:
  { api: Api; actor?: Actor; restaurants: Actor[]; center: Position; success: (order: Order) => void }) {
  const [restaurant, setRestaurant] = useState('')
  const [amount, setAmount] = useState('249.50')
  const [lat, setLat] = useState((center.lat + .006).toFixed(6))
  const [lng, setLng] = useState((center.lng + .005).toFixed(6))
  const [preset, setPreset] = useState('nearby')
  const [result, setResult] = useState<{ id: string; repeated: boolean }>()
  const [error, setError] = useState('')
  const [busy, setBusy] = useState(false)
  const last = useRef<Submission | null>(null)
  const abort = useRef<AbortController | null>(null)
  useEffect(() => () => abort.current?.abort(), [])
  const restaurantId = restaurants.some((item) => item.id === restaurant) ? restaurant : restaurants[0]?.id ?? ''

  function applyPreset(which: string) {
    setPreset(which)
    setAmount(which === 'nearby' ? '249.50' : '329.00')
    setLat((center.lat + (which === 'nearby' ? .006 : .014)).toFixed(6))
    setLng((center.lng + (which === 'nearby' ? .005 : .008)).toFixed(6))
  }

  async function send(repeat: boolean) {
    if (!actor || !restaurantId || abort.current) return
    const draft = { restaurant_id: restaurantId, total: Number(amount), delivery_lat: Number(lat), delivery_lng: Number(lng) }
    const submission = repeat ? last.current : prepareSubmission(last.current, actor.id, draft)
    if (!submission) return
    last.current = submission
    const controller = new AbortController()
    abort.current = controller
    setBusy(true)
    setError('')
    try {
      const order = await api.place(submission.draft, submission.key, actor.token, controller.signal)
      if (controller.signal.aborted) return
      success(order)
      setResult({ id: order.id, repeated: repeat })
    } catch (failure) {
      if (!controller.signal.aborted) setError(errorText(failure))
    } finally {
      abort.current = null
      if (!controller.signal.aborted) setBusy(false)
    }
  }

  function submit(event: FormEvent) {
    event.preventDefault()
    if (result) { setResult(undefined); last.current = null; setError(''); return }
    void send(false)
  }

  return <Card title="Place an order" icon={<ShoppingBag size={19} />} className="make-order">
    <form className="stack order-form" onSubmit={submit}>
      <div className="preset-head"><span>Sample orders</span><small>Demo presets</small></div>
      <div className="presets">
        {[['nearby', 'Nearby delivery', '₹249.50'], ['longer', 'Longer delivery', '₹329.00']].map(([key, title, price]) =>
          <button key={key} type="button" className={preset === key ? 'preset selected' : 'preset'}
            onClick={() => applyPreset(key)} aria-pressed={preset === key}><strong>{title}</strong><span>{price}</span></button>)}
      </div>
      <Field title="Restaurant">
        <select value={restaurantId} onChange={(event) => setRestaurant(event.target.value)} required>
          {!restaurants.length && <option value="">Create demo actors to choose a restaurant</option>}
          {restaurants.map((item) => <option value={item.id} key={item.id}>{item.label} · {shortId(item.id)}</option>)}
        </select>
      </Field>
      <Field title="Order total (₹)">
        <input value={amount} onChange={(event) => { setAmount(event.target.value); setPreset('') }}
          type="number" min="0.01" max="9999999999.99" step="0.01" required />
      </Field>
      <div className="form-two">
        <Field title="Delivery latitude"><input type="number" min="-90" max="90" step="0.00000001" value={lat}
          onChange={(event) => { setLat(event.target.value); setPreset('') }} required /></Field>
        <Field title="Delivery longitude"><input type="number" min="-180" max="180" step="0.00000001" value={lng}
          onChange={(event) => { setLng(event.target.value); setPreset('') }} required /></Field>
      </div>
      {error && <Alert>{error}</Alert>}
      {result && <Alert kind="success">{result.repeated ? 'Same order confirmed' : 'Order placed'} · #{shortId(result.id)}</Alert>}
      <Button type="submit" className="fill" busy={busy} disabled={!actor || !restaurantId}>
        {result ? 'Start a new order' : 'Place order'}<ArrowRight size={17} /></Button>
      {last.current && (error || result) && <Button variant="plain" onClick={() => void send(true)} disabled={busy || !actor}>
        Retry same submission
      </Button>}
    </form>
  </Card>
}

function LiveTracking({ order, track }: { order?: Order; track: ReturnType<typeof useTracking> }) {
  const snapshot = track.snapshot
  const status = snapshot?.status ?? order?.status
  const rider = snapshot?.rider_id ?? order?.rider_id
  const presence = snapshot?.rider_online === true ? 'Fresh position' : snapshot?.rider_online === false
    ? snapshot.rider_location ? 'Offline · last known' : 'Offline · no retained point'
    : status && isTerminal(status) ? 'Tracking ended' : rider ? 'Tracking unavailable' : 'Awaiting assignment'
  const connected = track.state === 'live'
  const stream = track.state === 'complete' ? 'Stream closed' : connected ? 'Live stream' :
    track.state === 'reconnecting' ? 'Reconnecting' : track.state === 'disconnected' ? 'Disconnected' :
      order ? 'Connecting' : 'No active order'
  return <Card title="Live tracking" icon={<LocateFixed size={20} />}
    aside={<span className={'badge ' + (connected ? 'green-badge' : 'neutral-badge')}><span className="dot" />{stream}</span>}>
    <div className="tracking-stack">
      <div className="tracking-label"><span>{order ? 'Order #' + shortId(order.id) : 'Delivery progress'}</span>{status && <Status status={status} />}</div>
      <CoordinateMap order={order} snapshot={snapshot} />
      <div className="track-facts">
        <div><span><Clock3 size={14} /> Straight-line ETA</span><strong>{order ? etaText(snapshot?.eta_seconds) : '—'}</strong></div>
        <div><span><Radio size={14} /> Rider location</span><strong>{order ? presence : '—'}</strong>
          {rider && <small>Rider #{shortId(rider)}</small>}
          {snapshot?.rider_location_updated_at && <small title={snapshot.rider_location_updated_at}>
            Last recorded {new Date(snapshot.rider_location_updated_at).toLocaleTimeString()}</small>}
          {snapshot?.rider_location && <small className="mono">{snapshot.rider_location.lat.toFixed(5)}, {snapshot.rider_location.lng.toFixed(5)}</small>}
        </div>
      </div>
      <Timeline assigned={Boolean(rider)} status={status} />
      {track.detail && <Alert>{track.detail}</Alert>}
      {track.state === 'disconnected' && <Button variant="secondary" onClick={track.retry}>Retry tracking</Button>}
    </div>
  </Card>
}

function TestPayment({ order, api, actor, remember }:
  { order: Order; api: Api; actor: Actor; remember: (order: Order) => void }) {
  const [error, setError] = useState('')
  const [busy, setBusy] = useState(false)
  const command = '.\\frontend\\scripts\\pay-demo-order.ps1 -OrderId ' + order.id + ' -Amount ' + order.total.toFixed(2)
  async function refresh() {
    setBusy(true)
    setError('')
    try { remember(await api.order(order.id, actor.token)) }
    catch (failure) { setError(errorText(failure)) }
    finally { setBusy(false) }
  }
  async function cancel() {
    setBusy(true)
    setError('')
    try { remember(await api.status(order.id, 'CANCELLED', actor.token)) }
    catch (failure) { setError(errorText(failure)) }
    finally { setBusy(false) }
  }
  return <div className="payment-box">
    {order.status === 'PLACED' && api.realm === 'demo' && <>
      <p className="hint">Use the Admin workspace to verify a simulated payment for this order.</p>
      <Button variant="secondary" busy={busy} onClick={() => void cancel()}>Cancel order</Button>
    </>}
    {order.status === 'PLACED' && api.realm === 'legacy' && <details>
      <summary><CreditCard size={16} /> Test payment for #{shortId(order.id)}</summary>
      <p>Run this in the demo’s private PowerShell session. It uses the local backend and signing secret configured there.</p>
      <code className="payment-command">{command}</code>
      <div className="button-row"><Copy value={command} label="Copy command" />
        <Button variant="secondary" busy={busy} onClick={() => void cancel()}>Cancel order</Button></div>
    </details>}
    <div className="button-row"><Copy value={order.id} label="Copy order ID" />
      <Button variant="plain" busy={busy} onClick={() => void refresh()}>Refresh order</Button></div>
    {error && <Alert>{error}</Alert>}
  </div>
}

function SupportPanel({ api, order, actor, snapshot }:
  { api: Api; order?: Order; actor?: Actor; snapshot?: TrackingSnapshot }) {
  const [question, setQuestion] = useState('')
  const [result, setResult] = useState<{ reply: Support; historical: boolean }>()
  const [busy, setBusy] = useState(false)
  const [error, setError] = useState('')
  const abort = useRef<AbortController | null>(null)
  useEffect(() => () => abort.current?.abort(), [])
  const reply = result?.reply
  const historical = result && (result.historical || isSupportHistorical(result.reply, order, snapshot))
  useEffect(() => {
    if (result && historical && !result.historical) {
      setResult((current) => current === result ? { ...result, historical: true } : current)
    }
  }, [historical, result])

  async function ask(event: FormEvent) {
    event.preventDefault()
    if (!actor || !order || !question.trim() || abort.current) return
    const controller = new AbortController()
    abort.current = controller
    setBusy(true)
    setError('')
    try {
      const reply = await api.ask(order.id, question, actor.token, controller.signal)
      if (controller.signal.aborted) return
      if (reply.order_id !== order.id) {
        setError('Support returned a response for a different order. Please ask again.')
        return
      }
      setResult({ reply, historical: false })
    } catch (failure) {
      if (!controller.signal.aborted) setError(errorText(failure))
    } finally {
      abort.current = null
      if (!controller.signal.aborted) setBusy(false)
    }
  }
  return <Card title="Order support" icon={<MessageSquare size={19} />} aside={reply &&
    <span className={'badge ' + (reply.response_mode === 'AI' ? 'green-badge' : 'neutral-badge')}>{reply.response_mode}</span>}>
    <form className="stack support-form" onSubmit={(event) => void ask(event)}>
      <div className="suggestions">
        {['Where is my order?', 'Why is it late?'].map((suggestion) => <Button
          key={suggestion} variant="secondary" disabled={!order || busy} onClick={() => setQuestion(suggestion)}>{suggestion}</Button>)}
      </div>
      <Field title="Ask about this order"><textarea rows={2} maxLength={500} placeholder="When will my order arrive?"
        value={question} onChange={(event) => setQuestion(event.target.value)} disabled={!order || !actor} required /></Field>
      <Button type="submit" variant="secondary" busy={busy} disabled={!order || !actor || !question.trim()}>
        <Sparkles size={16} />Ask support</Button>
    </form>
    {!order && <p className="hint">Select an order to ask about its current status.</p>}
    {error && <Alert>{error}</Alert>}
    {reply && <div className="support-result" aria-live="polite">
      {historical && <Alert kind="info"><strong>Historical response.</strong> The order has progressed since this answer. Ask again for current information.</Alert>}
      <p>{reply.answer}</p>
      <p className="hint">Support evidence is a snapshot. See Live tracking for updates.</p>
      <dl className="facts-list">
        <div><dt>Evidence recorded</dt><dd><time dateTime={reply.evidence_at} title={reply.evidence_at}>
          {new Date(reply.evidence_at).toLocaleString(undefined, { dateStyle: 'medium', timeStyle: 'long' })}
        </time></dd></div>
        <div><dt>Order at that time</dt><dd>{humanize(reply.order_status)} · {reply.evidence.rider_assigned ? 'Rider assigned' : 'No rider assigned'}</dd></div>
        <div><dt>Stage</dt><dd>{humanize(reply.fulfilment_stage)}</dd></div>
        <div><dt>Delay reason</dt><dd>{reply.delay_reason ? humanize(reply.delay_reason) : 'None recorded'}</dd></div>
        <div><dt>ETA at that time</dt><dd>{etaText(reply.evidence.eta_seconds)}</dd></div>
        <div><dt>Location</dt><dd>{humanize(reply.evidence.location_state)}</dd></div>
      </dl>
      <details><summary>Tools used</summary><p>{reply.tools_used.join(', ')}</p></details>
    </div>}
  </Card>
}
