import { ArrowUpRight, Check, ChevronRight, CircleAlert, Clipboard, LoaderCircle, MapPin, PackageOpen } from 'lucide-react'
import { useState, type ButtonHTMLAttributes, type ReactNode } from 'react'
import type { Order, OrderStatus, Position, TrackingSnapshot } from './types'

const labels: Record<OrderStatus, string> = {
  PLACED: 'Placed', ACCEPTED: 'Accepted', READY: 'Ready', PICKED_UP: 'Picked up',
  DELIVERED: 'Delivered', CANCELLED: 'Cancelled',
}
const currency = new Intl.NumberFormat('en-IN', { style: 'currency', currency: 'INR', maximumFractionDigits: 2 })
export const shortId = (id: string) => id.substring(0, 8).toUpperCase()
export const money = (amount: number) => currency.format(amount)
export const humanize = (value: string) => value.replaceAll('_', ' ').toLowerCase().replace(/^./, (first) => first.toUpperCase())
export const etaText = (eta: number | null | undefined) => eta == null ? 'Unavailable'
  : eta === 0 ? 'Delivered' : eta < 60 ? eta + ' sec' : Math.round(eta / 60) + ' min'

export function Button({ children, variant = 'primary', busy = false, className = '', disabled, ...props }:
  ButtonHTMLAttributes<HTMLButtonElement> & { variant?: 'primary' | 'secondary' | 'plain'; busy?: boolean }) {
  return <button type="button" {...props} disabled={busy || disabled} className={'button button-' + variant + ' ' + className}>
    {busy && <LoaderCircle className="spin" size={16} aria-hidden />}
    {children}
  </button>
}

export function Card({ title, icon, aside, children, className = '' }:
  { title: string; icon?: ReactNode; aside?: ReactNode; children: ReactNode; className?: string }) {
  return <section className={'card ' + className}>
    <header className="card-head"><div className="card-title">{icon && <span className="card-icon">{icon}</span>}
      <h2>{title}</h2></div>{aside}</header>
    <div className="card-body">{children}</div>
  </section>
}

export function Field({ title, children }: { title: string; children: ReactNode }) {
  return <label className="field"><span>{title}</span>{children}</label>
}

export function Status({ status }: { status: OrderStatus }) {
  return <span className={'badge status-' + status.toLowerCase()}><span className="dot" />{labels[status]}</span>
}

export function Alert({ children, kind = 'error' }: { children: ReactNode; kind?: 'error' | 'info' | 'success' }) {
  return <p className={'notice notice-' + kind} role={kind === 'error' ? 'alert' : 'status'}>
    {kind === 'success' ? <Check size={16} /> : <CircleAlert size={16} />}
    <span>{children}</span>
  </p>
}

export function Empty({ title, detail, icon }: { title: string; detail: string; icon?: ReactNode }) {
  return <div className="empty"><div className="empty-icon">{icon ?? <PackageOpen size={21} />}</div>
    <strong>{title}</strong><p>{detail}</p></div>
}

export function Copy({ value, label }: { value: string; label: string }) {
  const [copied, setCopied] = useState('')
  return <Button variant="plain" className="copy" onClick={() => {
    void navigator.clipboard.writeText(value).then(() => setCopied(value), () => setCopied('unavailable'))
  }}>
    {copied === value ? <Check size={15} /> : <Clipboard size={15} />}
    {copied === value ? 'Copied' : copied === 'unavailable' ? 'Copy unavailable' : label}
  </Button>
}

export function Timeline({ status, assigned }: { status?: OrderStatus; assigned: boolean }) {
  const steps: [string, OrderStatus | 'ASSIGNED'][] = [
    ['Placed', 'PLACED'], ['Accepted', 'ACCEPTED'], ['Ready', 'READY'],
    ['Assigned', 'ASSIGNED'], ['Picked up', 'PICKED_UP'], ['Delivered', 'DELIVERED'],
  ]
  if (status === 'CANCELLED') return <div className="cancel-timeline"><Status status={status} /></div>
  const current = status === 'READY' && assigned ? 3 : steps.findIndex(([, code]) => code === status)
  return <ol className="timeline" aria-label="Order timeline">
    {steps.map(([label], index) => <li key={label} className={index === current ? 'step-current' : index < current ? 'step-past' : ''}
      aria-current={index === current ? 'step' : undefined}>
      <span className="step-dot">{index < current ? <Check size={13} /> : index + 1}</span><span>{label}</span>
    </li>)}
  </ol>
}

function plotRider(rider: Position, destination: Position) {
  const scale = Math.max(.003, Math.abs(rider.lng - destination.lng), Math.abs(rider.lat - destination.lat))
  return {
    left: (62 + (rider.lng - destination.lng) / scale * 27) + '%',
    top: (53 - (rider.lat - destination.lat) / scale * 31) + '%',
  }
}

export function CoordinateMap({ order, snapshot }: { order?: Order; snapshot?: TrackingSnapshot }) {
  const destination = order ? { lat: order.delivery_lat, lng: order.delivery_lng } : undefined
  const point = snapshot?.rider_location
  const riderPlot = destination && point ? plotRider(point, destination) : undefined
  const freshness = snapshot?.rider_online ? 'Rider live' : 'Last known rider'
  return <figure className="map">
    <figcaption className="map-caption"><MapPin size={13} /> Coordinate schematic</figcaption>
    <span className="north" aria-label="North">↑ N</span>
    {destination ? <div className="map-point map-destination" style={{ left: '62%', top: '53%' }}>
      <span className="marker"><MapPin size={16} /></span><span className="marker-label">Destination</span>
    </div> : <div className="map-placeholder"><span className="ghost-pin"><MapPin size={27} /></span>
      <strong>Waiting for an order</strong><small>The destination and rider will appear here.</small></div>}
    {riderPlot && <div className={'map-point map-rider ' + (snapshot?.rider_online ? '' : 'map-muted')} style={riderPlot}>
      <span className="marker"><span className="dot" /></span><span className="marker-label">{freshness}</span></div>}
  </figure>
}

export function OrderRow({ order, onSelect, selected }: { order: Order; onSelect?: () => void; selected?: boolean }) {
  return <div className={'order-row' + (selected ? ' row-selected' : '')}>
    <span className="row-symbol"><PackageOpen size={17} /></span>
    <div><strong>#{shortId(order.id)}</strong><small>{money(order.total)}</small></div>
    <Status status={order.status} />
    {onSelect && <Button variant="plain" aria-label={'Track order ' + shortId(order.id)} onClick={onSelect}><ChevronRight size={17} /></Button>}
  </div>
}

export function ExternalLink({ href, children }: { href: string; children: ReactNode }) {
  return <a className="external-link" href={href} target="_blank" rel="noreferrer">{children}<ArrowUpRight size={15} /></a>
}
