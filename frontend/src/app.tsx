import { useCallback, useEffect, useMemo, useRef, useState, type FormEvent } from 'react'
import { Activity, ArrowLeft, ArrowRight, Bike, ChevronDown, CircleHelp, ExternalLink, LogOut, Settings2, Shield, ShoppingBag, Store, Utensils } from 'lucide-react'
import { ApiError, createApi, docUrl, errorText, type Api } from './api'
import { CustomerWorkspace } from './customer'
import { DemoAdmin, DemoAdmission } from './demo'
import { useRider, useTokenClock, useTracking } from './hooks'
import { AdminTools, OrderQueue, RiderTools } from './operations'
import { readClaims } from './session'
import { Simulator } from './simulator'
import type { Actor, Assignment, DemoActors, DemoConfig, DemoRole, DemoSession, Order, Realm, Role, Workspace } from './types'
import { Alert, Button, Card, Field, shortId } from './ui'

const defaultCenter = { lat: 28.4744, lng: 77.504 }
const roles = ['customer', 'restaurant', 'rider', 'admin'] as const
const sections = {
  customer: { label: 'Customer', title: 'Your orders', detail: 'Place an order and follow it from the kitchen to your door.', icon: ShoppingBag },
  restaurant: { label: 'Restaurant', title: 'Kitchen orders', detail: 'Accept paid orders and let dispatch know when they’re ready.', icon: Store },
  rider: { label: 'Rider', title: 'Rider workspace', detail: 'Send your location, accept offers and complete deliveries.', icon: Bike },
  admin: { label: 'Admin', title: 'Operations', detail: 'Inspect orders, check service health and review the Phase 9 benchmark.', icon: Shield },
  simulator: { label: 'Simulator', title: 'Simulator', detail: 'Run a predefined workload and review its measured results.', icon: Activity },
  setup: { label: 'Demo setup', title: 'Demo setup', detail: 'Create test actors for a walkthrough of the order lifecycle.', icon: Settings2 },
}
type Actors = Record<Role, Actor[]>
const actorGroups = { customer: 'customers', restaurant: 'restaurants', rider: 'riders' } as const
const emptyActors = (): Actors => ({ customer: [], restaurant: [], rider: [], admin: [] })

export function App() {
  const [realm, setRealm] = useState<Realm>('demo')
  return <WorkspaceApp key={realm} realm={realm} switchRealm={() => setRealm(realm === 'demo' ? 'legacy' : 'demo')} />
}

function WorkspaceApp({ realm, switchRealm }: { realm: Realm; switchRealm: () => void }) {
  const [view, setView] = useState<Workspace>('customer')
  const [actors, setActors] = useState<Actors>(emptyActors)
  const [demoSession, setDemoSession] = useState<DemoSession>()
  const [demoNotice, setDemoNotice] = useState('')
  const [provisioned, setProvisioned] = useState(false)
  const [active, setActive] = useState<Partial<Record<Role, string>>>({})
  const [invalidTokens, setInvalidTokens] = useState<string[]>([])
  const [near, setNear] = useState(defaultCenter)
  const [registry, setRegistry] = useState<Record<string, Order>>({})
  const [assigned, setAssigned] = useState<Record<string, string>>({})
  const [customerOrder, selectCustomerOrder] = useState('')
  const api = useMemo(() => createApi((token) => {
    setInvalidTokens((current) => current.includes(token) ? current : [...current, token])
  }, undefined, undefined, realm), [realm])
  const clock = useTokenClock([...Object.values(actors).flat().map((actor) => actor.token), demoSession?.token ?? ''])
  const rejectedMember = realm === 'demo' && Object.values(actors).some((members) =>
    members.some((member) => invalidTokens.includes(member.token)))
  const session = demoSession && !invalidTokens.includes(demoSession.token) &&
    !rejectedMember && Math.min(Date.parse(demoSession.expires_at), readClaims(demoSession.token)?.expiresAt ?? 0) > clock
    ? demoSession : undefined
  const current = Object.fromEntries(roles.map((role) => {
    const actor = actors[role].find((item) => item.id === active[role])
    return [role, actor && (realm === 'legacy' || session) && !invalidTokens.includes(actor.token) &&
      (readClaims(actor.token)?.expiresAt ?? 0) > clock ? actor : undefined]
  })) as Record<Role, Actor | undefined>
  const records = Object.values(registry)
  const customerOrders = records.filter((order) => order.customer_id === current.customer?.id)
  const selected = customerOrders.find((order) => order.id === customerOrder) ?? customerOrders[0]
  const restaurantOrders = records.filter((order) => order.restaurant_id === current.restaurant?.id)
  const riderOrders = records.filter((order) => current.rider && order.rider_id === current.rider.id)
  const riderIds = [...new Set([...riderOrders.map(({ id }) => id),
    ...Object.keys(assigned).filter((id) => assigned[id] === current.rider?.id)])]
  const track = useTracking(api, selected?.id, current.customer?.token)
  const rider = useRider(api, current.rider)
  const resetDemo = useCallback((notice: string) => {
    setDemoSession(undefined)
    setProvisioned(false)
    setActors(emptyActors())
    setActive({})
    setInvalidTokens([])
    setRegistry({})
    setAssigned({})
    selectCustomerOrder('')
    setDemoNotice(notice)
    setView('setup')
  }, [])
  useEffect(() => {
    if (demoSession && !session) resetDemo('This demo session expired or was rejected. Enter an invitation to start a fresh session.')
  }, [demoSession, session, resetDemo])
  const remember = useCallback((order: Order) => {
    setRegistry((old) => old[order.id] && old[order.id].updated_at > order.updated_at ? old : { ...old, [order.id]: order })
  }, [])
  const rememberAssignment = useCallback((offer: Assignment) => {
    setAssigned((old) => ({ ...old, [offer.order_id]: offer.rider_id }))
  }, [])
  useEffect(() => {
    if (!selected || !track.snapshot || selected.id !== track.snapshot.order_id ||
        (selected.status === track.snapshot.status && (selected.rider_id ?? null) === track.snapshot.rider_id)) return
    const controller = new AbortController()
    if (current.customer) {
      void api.order(selected.id, current.customer.token, controller.signal).then((order) => {
        if (!controller.signal.aborted) remember(order)
      }).catch(() => {})
    }
    return () => controller.abort()
  }, [api, current.customer, remember, selected, track.snapshot])

  function choose(role: Role, id?: string) {
    if (role === 'rider') rider.stop()
    setActive((old) => ({ ...old, [role]: id }))
  }

  function end(role: Role) {
    const ending = actors[role].find(({ id }) => id === active[role])
    if (ending) setInvalidTokens((old) => old.filter((token) => token !== ending.token))
    setActors((old) => ({ ...old, [role]: old[role].filter(({ id }) => id !== active[role]) }))
    choose(role)
  }

  function provision(response: DemoActors, config: DemoConfig) {
    rider.stop()
    const provisioned = Object.fromEntries(Object.entries(actorGroups).map(([role, key]) => [
      role, response[key].map((actor, index) => ({ ...actor, label: sections[role as DemoRole].label + ' ' +
        String(index + 1).padStart(2, '0') + (realm === 'demo' ? ' · ' + shortId(actor.id) : '') })),
    ])) as Record<DemoRole, Actor[]>
    setActors((old) => ({ ...old, ...provisioned }))
    setActive((old) => ({
      ...old, customer: provisioned.customer[0]?.id, restaurant: provisioned.restaurant[0]?.id, rider: provisioned.rider[0]?.id,
    }))
    setInvalidTokens((old) => old.filter((token) => actors.admin.some((admin) => admin.token === token)))
    setRegistry({})
    setAssigned({})
    selectCustomerOrder('')
    setNear(config.near)
    setProvisioned(true)
    setView('customer')
  }

  const section = sections[view]
  const detail = view === 'admin' && realm === 'demo'
    ? 'Inspect this session’s orders and verify simulated payments.' : section.detail
  const needsSetup = actors.customer.length + actors.restaurant.length + actors.rider.length === 0
  const actorView = view !== 'setup' && view !== 'simulator' ? view : undefined
  const actor = actorView ? current[actorView] : undefined
  const expired = actorView && active[actorView] && !actor
  return <div className="app-shell">
    <aside className="sidebar">
      <button className="brand" onClick={() => setView('customer')} aria-label="Tomato Live home">
        <span className="brand-icon"><Utensils size={22} strokeWidth={2.2} /></span><span>Tomato<span className="brand-live">Live</span></span>
      </button>
      <nav className={'role-nav' + (realm === 'demo' ? ' role-nav-demo' : '')} aria-label="Workspaces">
        <p className="nav-label">Workspaces</p>
        {roles.map((role) => {
          const Icon = sections[role].icon
          return <button key={role} aria-current={view === role ? 'page' : undefined} onClick={() => setView(role)}>
            <Icon size={18} /><span>{sections[role].label}</span>{view === role && <span className="nav-dot" />}
          </button>
        })}
        {realm === 'demo' && <button aria-current={view === 'simulator' ? 'page' : undefined} onClick={() => setView('simulator')}>
          <Activity size={18} /><span>Simulator</span>{view === 'simulator' && <span className="nav-dot" />}
        </button>}
      </nav>
      <div className="sidebar-end">
        <button onClick={() => setView('setup')} aria-current={view === 'setup' ? 'page' : undefined}><Settings2 size={18} />Demo setup</button>
        <button onClick={switchRealm} title="Switching clears this tab’s session"><Shield size={18} />
          {realm === 'demo' ? 'Switch to legacy' : 'Switch to scoped demo'}</button>
        <a href={docUrl} target="_blank" rel="noreferrer"><CircleHelp size={18} />API docs<ExternalLink size={13} /></a>
      </div>
    </aside>
    <div className="work-area">
      <header className="topbar">
        <div className="breadcrumbs"><span>{realm === 'demo' ? 'Scoped demo' : 'Legacy'}</span><span aria-hidden="true">/</span><strong>{section.label}</strong></div>
        {actorView && actorView !== 'admin' && (actors[actorView].length > 0 ?
          <div className="session-control"><span className="avatar">{section.label[0]}</span>
            <label className="actor-select"><span className="visually-hidden">Active {actorView}</span>
              <select value={active[actorView] ?? ''} onChange={(event) => choose(actorView, event.target.value || undefined)}>
                <option value="">Select actor</option>
                {actors[actorView].map((item) => <option key={item.id} value={item.id}>{item.label}</option>)}
              </select><ChevronDown size={15} /></label>
            {active[actorView] && <button className="logout" aria-label={'End ' + actorView + ' session'} title={'End ' + actorView + ' session'}
              onClick={() => end(actorView)}><LogOut size={17} /></button>}
          </div> : <span className="session-none"><span className="dot" />No active actor</span>)}
      </header>
      <main id="main">
        <div className="page-head">
          <div><h1>{section.title}</h1><p>{detail}</p></div>
          {view === 'setup' ? <Button variant="secondary" onClick={() => setView('customer')}><ArrowLeft size={17} />Back to orders</Button> :
            <Button variant="secondary" onClick={() => setView('setup')}><Settings2 size={17} />Demo setup</Button>}
        </div>
        {actorView && actorView !== 'admin' && needsSetup && (realm === 'legacy' || !provisioned) && <div className="setup-banner">
          <span className="banner-icon"><Settings2 size={21} /></span>
          <div><strong>{realm === 'demo' && !session ? 'Start a scoped demo' : 'Get started with demo actors'}</strong>
            <p>{realm === 'demo' && !session ? 'Enter your invitation to open a restricted Admin session.' :
              'Create a customer, restaurant and rider to run the full workflow.'}</p></div>
          <Button onClick={() => setView('setup')}>{realm === 'demo' && !session ? 'Enter invitation' : 'Create demo actors'}<ArrowRight size={17} /></Button>
        </div>}
        {expired && <Alert>This {view} session has expired or was rejected. {view === 'admin' ?
          'Attach a fresh token from the private CLI.' : 'Select another actor or create fresh demo actors.'}</Alert>}
        {demoNotice && <Alert>{demoNotice}</Alert>}
        {view === 'setup' && (realm === 'legacy' ? <Setup api={api} near={near} provision={provision} /> :
          !session ? <DemoAdmission api={api} admit={(value) => { setDemoNotice(''); setDemoSession(value) }} /> :
          provisioned ? <div className="single-column"><Card title="Actors already provisioned">
            <p className="hint">Select an available actor in its workspace. To get new credentials, end the session in Admin and redeem an invitation.</p>
          </Card></div> : <Setup key={session.id} api={api} near={near} provision={provision} session={session} />)}
        <div hidden={view !== 'customer'}>
          <CustomerWorkspace key={current.customer?.token ?? 'inactive'} api={api} actor={current.customer}
            restaurants={actors.restaurant} center={near} orders={customerOrders} selected={selected}
            track={track} remember={remember} select={selectCustomerOrder} />
        </div>
        {view === 'restaurant' && <div className="single-column"><OrderQueue key={current.restaurant?.token ?? 'inactive'}
          api={api} actor={current.restaurant} ids={restaurantOrders.map(({ id }) => id)}
          orders={restaurantOrders} remember={remember} kind="restaurant" /></div>}
        {view === 'rider' && <div className="dashboard-grid equal">
          <RiderTools key={'controls/' + (current.rider?.id ?? 'inactive')} actor={current.rider} rider={rider}
            origin={{ lat: Number((near.lat - .003).toFixed(6)), lng: Number((near.lng - .004).toFixed(6)) }}
            api={api} assigned={rememberAssignment} remember={remember} />
          <OrderQueue key={'queue/' + (current.rider?.id ?? 'inactive')} api={api} actor={current.rider} ids={riderIds}
            orders={riderOrders} remember={remember} kind="rider" />
        </div>}
        {view === 'admin' && realm === 'demo' && <div className="single-column"><DemoAdmin api={api} session={session}
          setup={() => setView('setup')} end={() => { rider.stop(); resetDemo('') }} /></div>}
        {view === 'simulator' && realm === 'demo' && <Simulator key={session?.id ?? 'inactive'}
          api={api} session={session} setup={() => setView('setup')} />}
        {view === 'admin' && realm === 'legacy' && <div className="dashboard-grid equal">
          <AdminTools api={api} actor={current.admin} clear={() => end('admin')} install={(admin) => {
            setInvalidTokens((old) => old.filter((token) => actors.admin.every((item) => item.token !== token)))
            setActors((old) => ({ ...old, admin: [admin] }))
            choose('admin', admin.id)
          }} />
          <OrderQueue key={current.admin?.token ?? 'inactive'} api={api} actor={current.admin} ids={records.map(({ id }) => id)}
            orders={current.admin ? records : []} remember={remember} kind="admin" />
        </div>}
      </main>
    </div>
  </div>
}

function Setup({ api, near, provision, session }:
  { api: Api; near: DemoConfig['near']; provision: (actors: DemoActors, config: DemoConfig) => void; session?: DemoSession }) {
  const [inputs, setInputs] = useState({ customers: '2', restaurants: '1', riders: '1', capacity: '2',
    latitude: String(near.lat), longitude: String(near.lng) })
  const [busy, setBusy] = useState(false)
  const [error, setError] = useState('')
  const operation = useRef<AbortController | undefined>(undefined)
  useEffect(() => () => operation.current?.abort(), [])
  async function submit(event: FormEvent) {
    event.preventDefault()
    if (operation.current) return
    const controller = new AbortController()
    operation.current = controller
    setError('')
    setBusy(true)
    const config = { customers: Number(inputs.customers), restaurants: Number(inputs.restaurants),
      riders: Number(inputs.riders), rider_capacity: Number(inputs.capacity),
      near: { lat: Number(inputs.latitude), lng: Number(inputs.longitude) } }
    try {
      const response = await api.provision(config, controller.signal, session?.token)
      if (!controller.signal.aborted) provision(response, config)
    } catch (failure) {
      if (!controller.signal.aborted) {
        if (session && failure instanceof ApiError && failure.code === 'DEMO_ACTORS_PROVISIONED') {
          setError('Actors already exist for this session. Their credentials cannot be recovered here. End the session in Admin to start again.')
        } else if (session && (!(failure instanceof ApiError) || failure.status >= 500)) {
          setError('The actor response could not be confirmed. A retry may report that actors already exist.')
        } else {
          setError(!session && failure instanceof ApiError && failure.status === 404 ?
            'Legacy provisioning is unavailable. Enable the evaluator hook on the backend.' : errorText(failure))
        }
      }
    } finally {
      operation.current = undefined
      if (!controller.signal.aborted) setBusy(false)
    }
  }

  const fields = [
    { key: 'customers', label: 'Customers', min: 1, max: 8 },
    { key: 'restaurants', label: 'Restaurants', min: 1, max: 8 },
    { key: 'riders', label: 'Riders', min: 1, max: 8 },
    { key: 'capacity', label: 'Rider capacity', min: 1, max: session ? 4 : 8 },
    { key: 'latitude', label: 'Centre latitude', min: -84.99, max: 84.99, step: 'any' },
    { key: 'longitude', label: 'Centre longitude', min: -179.98, max: 179.98, step: 'any' },
  ] as const
  return <div className="single-column">
    <Card title="Provision demo actors" icon={<Settings2 size={19} />}>
      <form className="stack" onSubmit={(event) => void submit(event)}>
        {session ? <p className="hint">Restricted Admin session active until <time dateTime={session.expires_at}>
          {new Date(session.expires_at).toLocaleString()}</time>. Provision this session’s actors once.</p> :
          <p className="hint">Legacy evaluator operation. Creating actors replaces this tab’s actor selections and order list.</p>}
        <div className="form-two">{fields.map((field) => <Field key={field.key} title={field.label}>
          <input type="number" min={field.min} max={field.max} step={'step' in field ? field.step : 1} required
            value={inputs[field.key]} onChange={(event) => setInputs({ ...inputs, [field.key]: event.target.value })} />
        </Field>)}</div>
        {error && <Alert>{error}</Alert>}
        <Button type="submit" busy={busy}>Create demo actors<ArrowRight size={17} /></Button>
      </form>
    </Card>
  </div>
}
