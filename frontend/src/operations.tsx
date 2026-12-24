import { useEffect, useRef, useState, type FormEvent } from 'react'
import { Activity, Bike, ClipboardList, KeyRound, MapPin, Play, Radio, RefreshCw, Square } from 'lucide-react'
import { docUrl, errorText, type Api } from './api'
import type { RiderSession } from './hooks'
import { isUuid, readClaims } from './session'
import type { Actor, Assignment, Offer, Order, OrderStatus, Position } from './types'
import { Alert, Button, Card, Copy, Empty, ExternalLink, Field, money, shortId, Status } from './ui'

type QueueProps = {
  api: Api; actor?: Actor; ids: string[]; orders: Order[]; remember: (order: Order) => void
  kind: 'restaurant' | 'rider' | 'admin'
}

export function OrderQueue({ api, actor, ids, orders, remember, kind }: QueueProps) {
  const [typed, setTyped] = useState('')
  const [selected, setSelected] = useState('')
  const [error, setError] = useState('')
  const [busy, setBusy] = useState(false)
  const [refresh, setRefresh] = useState(0)
  const [loading, setLoading] = useState(false)
  const [verified, setVerified] = useState<string[]>([])
  const key = ids.join(',')
  const token = actor?.token
  useEffect(() => {
    if (!key || !token) return
    const controller = new AbortController()
    setLoading(true)
    void Promise.allSettled(key.split(',').map(async (id) => {
      const order = await api.order(id, token, controller.signal)
      if (!controller.signal.aborted) {
        remember(order)
        setVerified((old) => old.includes(order.id) ? old : [...old, order.id])
      }
    })).then((results) => {
      if (!controller.signal.aborted) {
        const failure = results.find((result) => result.status === 'rejected')
        if (failure?.status === 'rejected') setError(errorText(failure.reason))
        setLoading(false)
      }
    })
    return () => controller.abort()
  }, [api, key, refresh, remember, token])

  const operation = useRef<AbortController | null>(null)
  useEffect(() => () => operation.current?.abort(), [])
  async function update(run: (token: string, signal: AbortSignal) => Promise<Order>) {
    if (!token || operation.current) return
    const controller = new AbortController()
    operation.current = controller
    setBusy(true)
    setError('')
    try {
      const order = await run(token, controller.signal)
      if (!controller.signal.aborted) {
        remember(order)
        setVerified((old) => old.includes(order.id) ? old : [...old, order.id])
        setSelected(order.id)
      }
    } catch (failure) {
      if (!controller.signal.aborted) setError(errorText(failure))
    } finally {
      operation.current = null
      if (!controller.signal.aborted) setBusy(false)
    }
  }

  function inspect(event: FormEvent) {
    event.preventDefault()
    const id = typed.trim()
    if (!isUuid(id)) { setError('Enter a valid order UUID.'); return }
    void update((bearer, signal) => api.order(id, bearer, signal))
  }

  const visible = orders.filter((order) => verified.includes(order.id))
  const current = visible.find((order) => order.id === selected) ?? visible[0]
  const actions: { label: string; status: OrderStatus }[] = []
  if (kind === 'restaurant' && current?.status === 'PLACED') actions.push({ label: 'Accept paid order', status: 'ACCEPTED' })
  if (kind === 'restaurant' && current?.status === 'ACCEPTED') actions.push({ label: 'Mark ready', status: 'READY' })
  if (kind === 'restaurant' && current && ['PLACED', 'ACCEPTED'].includes(current.status)) {
    actions.push({ label: 'Cancel order', status: 'CANCELLED' })
  }
  if (kind === 'rider' && current?.status === 'READY') actions.push({ label: 'Mark picked up', status: 'PICKED_UP' })
  if (kind === 'rider' && current?.status === 'PICKED_UP') actions.push({ label: 'Mark delivered', status: 'DELIVERED' })

  return <Card title={kind === 'rider' ? 'Assigned orders' : kind === 'admin' ? 'Order inspection' : 'Restaurant orders'}
    icon={<ClipboardList size={19} />} aside={<Button variant="plain" busy={loading} disabled={!token || !key}
      onClick={() => { setError(''); setRefresh((value) => value + 1) }}><RefreshCw size={15} />Refresh</Button>}>
    <form className="inline-form" onSubmit={inspect}>
      <Field title="Order ID"><input placeholder="Paste an order UUID" value={typed} onChange={(event) => setTyped(event.target.value)}
        disabled={!actor} required /></Field>
      <Button variant="secondary" type="submit" busy={busy} disabled={!actor}>Inspect</Button>
    </form>
    {error && <Alert>{error}</Alert>}
    {visible.length > 0 && <div className="order-list queue-list">
      {visible.map((order) => <button type="button" className={'queue-row' + (current?.id === order.id ? ' queue-selected' : '')}
        aria-pressed={current?.id === order.id} key={order.id} onClick={() => setSelected(order.id)}>
        <span><strong>#{shortId(order.id)}</strong><small>{money(order.total)}</small></span><Status status={order.status} />
      </button>)}
    </div>}
    {current ? <div className="order-detail">
      <div className="order-detail-top"><strong>#{shortId(current.id)}</strong><Status status={current.status} /></div>
      <code className="order-code">{current.id}</code>
      <dl className="facts-list"><div><dt>Total</dt><dd>{money(current.total)}</dd></div>
        <div><dt>Rider assignment</dt><dd>{current.rider_id ? '#' + shortId(current.rider_id) : 'Unassigned'}</dd></div>
      </dl>
      <div className="button-row">{actions.map(({ label, status }, index) => <Button key={status}
        variant={index === 0 && status !== 'CANCELLED' ? 'primary' : 'secondary'} busy={busy}
        onClick={() => void update((bearer, signal) => api.status(current.id, status, bearer, signal))}>{label}</Button>)}
        <Copy value={current.id} label="Copy order ID" /></div>
    </div> : <Empty title={loading ? 'Loading orders' : 'No orders in this workspace'}
      detail={actor ? 'Orders from the demo session appear here. You can also inspect an individual ID.' :
        'An active actor is required to inspect orders.'} />}
  </Card>
}

export function RiderTools({ rider, actor, origin, api, assigned, remember }:
  { rider: RiderSession; actor?: Actor; origin: Position; api: Api; assigned: (assignment: Assignment) => void; remember: (order: Order) => void }) {
  const [lat, setLat] = useState(String(origin.lat))
  const [lng, setLng] = useState(String(origin.lng))
  const [sending, setSending] = useState(false)
  const [accepting, setAccepting] = useState('')
  const [error, setError] = useState('')
  const unlock = useRef<AbortController | null>(null)
  useEffect(() => () => unlock.current?.abort(), [])
  const point = { lat: Number(lat), lng: Number(lng) }
  const valid = lat && lng && Number.isFinite(point.lat) && Math.abs(point.lat) < 85 &&
    Number.isFinite(point.lng) && Math.abs(point.lng) < 179.99
  const recent = rider.ping?.at && Date.now() - rider.ping.at < 60_000
  // Expire the local indication even if there are no successful polls.
  const [, refreshTime] = useState(0)
  useEffect(() => {
    if (!rider.ping?.at) return
    const timer = setTimeout(() => refreshTime((value) => value + 1), Math.max(1, rider.ping.at + 60_001 - Date.now()))
    return () => clearTimeout(timer)
  }, [rider.ping?.at])

  async function manual(event: FormEvent) {
    event.preventDefault()
    if (!valid || sending || rider.moving || !actor) return
    const controller = new AbortController()
    unlock.current = controller
    setSending(true)
    try { await rider.send(point, controller.signal) }
    finally {
      if (!controller.signal.aborted) setSending(false)
      if (unlock.current === controller) unlock.current = null
    }
  }

  async function accept(offer: Offer) {
    if (!actor || accepting) return
    setAccepting(offer.offer_id)
    setError('')
    let accepted = false
    try {
      const result = await api.accept(actor.id, offer.offer_id, actor.token)
      if (result.rider_id !== actor.id || result.order_id !== offer.order_id) throw new Error('Mismatched assignment')
      assigned(result)
      accepted = true
      remember(await api.order(result.order_id, actor.token))
    } catch (failure) {
      setError(accepted ? 'Offer accepted. Refresh assigned orders to load its current status.' : errorText(failure))
    } finally {
      rider.refresh()
      setAccepting('')
    }
  }

  return <div className="stack">
    <Card title="Location controls" icon={<MapPin size={19} />} aside={
      <span className={'badge ' + (recent ? 'green-badge' : 'neutral-badge')}><span className="dot" />
        {recent ? 'Recent ping' : 'No recent ping'}</span>}>
      <form className="stack" onSubmit={(event) => void manual(event)}>
        <div className="form-two">
          <Field title="Rider latitude"><input type="number" step="any" required value={lat} disabled={rider.moving}
            onChange={(event) => setLat(event.target.value)} /></Field>
          <Field title="Rider longitude"><input type="number" step="any" required value={lng} disabled={rider.moving}
            onChange={(event) => setLng(event.target.value)} /></Field>
        </div>
        <div className="button-row">
          <Button type="submit" variant="secondary" busy={sending} disabled={!actor || !valid || rider.moving}>
            <Radio size={16} />Send location</Button>
          {rider.moving ? <Button variant="secondary" onClick={rider.stop}><Square size={15} />Stop movement</Button>
            : <Button disabled={!actor || !valid || sending} onClick={() => rider.start(point)}>
              <Play size={16} />Start simulated movement</Button>}
        </div>
        <p className="hint">{rider.moving
          ? 'Simulated location pings run about every five seconds, including while you view another workspace.'
          : 'Send a manual location or start a simulated loop around the coordinates.'}</p>
        {rider.ping?.at && <p className="hint">Last accepted ping {new Date(rider.ping.at).toLocaleTimeString()} · {
          rider.ping.point?.lat.toFixed(5)}, {rider.ping.point?.lng.toFixed(5)}</p>}
      </form>
      {rider.ping?.error && <Alert>{rider.ping.error}</Alert>}
    </Card>
    <Card title="Pending offers" icon={<Bike size={19} />}
      aside={actor && <span className="quiet-count">Capacity {actor.capacity}</span>}>
      {rider.offers?.error && <Alert>{rider.offers.error}</Alert>}
      {error && <Alert>{error}</Alert>}
      {rider.offers?.values.length ? <div className="stack">{rider.offers.values.map((offer) =>
        <div className="offer" key={offer.offer_id}><div><strong>Order #{shortId(offer.order_id)}</strong>
          <small>Offer {shortId(offer.offer_id)}</small></div>
          <Button busy={accepting === offer.offer_id} disabled={Boolean(accepting)}
            onClick={() => void accept(offer)}>Accept offer</Button></div>)}</div> :
        <Empty title={actor && !rider.offers ? 'Checking for offers' : 'No pending offers'}
          detail={actor ? 'Dispatch offers appear here once the backend chooses this rider.' : 'Select a rider session to see offers.'} />}
    </Card>
  </div>
}

export function AdminTools({ api, actor, install, clear }:
  { api: Api; actor?: Actor; install: (actor: Actor) => void; clear: () => void }) {
  const [token, setToken] = useState('')
  const [message, setMessage] = useState('')
  const [health, setHealth] = useState<{ readiness: string; liveness: string }>()
  const [version, refresh] = useState(0)
  useEffect(() => {
    const controller = new AbortController()
    const probe = async (name: 'readiness' | 'liveness') =>
      api.health(name, controller.signal).then((value) => value.status).catch(() => 'Unavailable')
    void Promise.all([probe('readiness'), probe('liveness')]).then(([readiness, liveness]) => {
      if (!controller.signal.aborted) setHealth({ readiness, liveness })
    })
    return () => controller.abort()
  }, [api, version])
  function attach(event: FormEvent) {
    event.preventDefault()
    const value = token.trim()
    const claims = readClaims(value)
    setToken('')
    if (!claims || claims.role !== 'admin' || claims.expiresAt <= Date.now()) {
      setMessage('Enter an unexpired admin token issued by the private backend CLI.')
      return
    }
    install({ id: claims.id, label: 'Admin', token: value })
    setMessage('')
  }
  return <div className="stack">
    <Card title="Admin session" icon={<KeyRound size={19} />}>
      {actor ? <div className="stack"><div><strong>Admin #{shortId(actor.id)}</strong>
        <p className="hint">The backend validates the token on each protected request.</p></div>
        <Button variant="secondary" onClick={clear}>End admin session</Button></div> :
        <form className="stack" onSubmit={attach}>
          <p className="hint">Attach a token from the private <code>issue-admin</code> command.</p>
          <Field title="Admin bearer token"><input type="password" value={token} onChange={(event) => setToken(event.target.value)}
            autoComplete="off" required placeholder="Paste token from the private CLI" /></Field>
          {message && <Alert>{message}</Alert>}
          <Button type="submit">Attach admin token</Button>
        </form>}
    </Card>
    <Card title="Backend health" icon={<Activity size={19} />} aside={<Button variant="plain" onClick={() => refresh((value) => value + 1)}>
      <RefreshCw size={15} />Refresh</Button>}>
      <div className="health-rows">{(['readiness', 'liveness'] as const).map((probe) =>
        <div key={probe}><span>{probe === 'readiness' ? 'Readiness' : 'Liveness'}</span>
          <span className={'badge ' + (health?.[probe] === 'UP' ? 'green-badge' : 'neutral-badge')}><span className="dot" />
            {health?.[probe] ?? 'Checking'}</span></div>)}</div>
      <ExternalLink href={docUrl}>Swagger API docs</ExternalLink>
    </Card>
    <Card title="Phase 9 qualification" icon={<ClipboardList size={19} />} aside={<span className="badge neutral-badge">Historical run</span>}>
      <dl className="benchmark">
        <div><dt>Orders submitted / delivered</dt><dd>300 / 300</dd></div>
        <div><dt>Moving riders</dt><dd>100</dd></div>
        <div><dt>Submission window</dt><dd>120.002 s</dd></div>
        <div><dt>p95 first offer / assignment</dt><dd>281 ms / 1.65 s</dd></div>
        <div><dt>Duplicate assignments / capacity violations</dt><dd>0 / 0</dd></div>
      </dl>
      <p className="hint">Measured in the committed Phase 9 evaluation on the local test stack.</p>
    </Card>
  </div>
}
