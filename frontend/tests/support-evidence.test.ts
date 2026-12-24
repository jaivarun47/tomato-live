import { describe, expect, it } from 'vitest'
import { isSupportHistorical } from '../src/support-evidence'
import type { OrderStatus, Support, TrackingSnapshot } from '../src/types'

const id = 'bfab88f8-c3d7-4f55-99a7-c9600fc6887e'
const rider = '7c107d3a-e574-4723-bea6-b32518347a83'

function support(status: OrderStatus, assigned: boolean): Support {
  return {
    order_id: id, answer: 'A point-in-time answer.', order_status: status, fulfilment_stage: 'IN_TRANSIT',
    delay_reason: null, lateness: 'NO_PROMISED_DEADLINE', payment_verified: true, dispatch_state: 'ASSIGNED',
    evidence_at: '2026-12-21T12:00:00Z', tools_used: [], response_mode: 'FALLBACK',
    evidence: {
      rider_assigned: assigned, rider_online: true, location_state: 'FRESH',
      rider_location_updated_at: '2026-12-21T11:59:59Z', eta_seconds: 240,
    },
  }
}

describe('point-in-time support evidence', () => {
  it('detects pickup even if the tracking stream still shows ready', () => {
    expect(isSupportHistorical(support('READY', true), { id, status: 'PICKED_UP', rider_id: rider },
      { order_id: id, status: 'READY', rider_id: rider })).toBe(true)
  })

  it('detects delivery immediately from the tracking event', () => {
    expect(isSupportHistorical(support('PICKED_UP', true), { id, status: 'PICKED_UP', rider_id: rider },
      { order_id: id, status: 'DELIVERED', rider_id: rider })).toBe(true)
  })

  it('detects cancellation from an authoritative order read', () => {
    expect(isSupportHistorical(support('PLACED', false), { id, status: 'CANCELLED' })).toBe(true)
  })

  it('detects a newly assigned rider while the order remains ready', () => {
    expect(isSupportHistorical(support('READY', false), { id, status: 'READY' },
      { order_id: id, status: 'READY', rider_id: rider })).toBe(true)
  })

  it('ignores lagging lifecycle and assignment data when support is ahead', () => {
    expect(isSupportHistorical(support('READY', true), { id, status: 'ACCEPTED' },
      { order_id: id, status: 'READY', rider_id: null })).toBe(false)
  })

  it('ignores mismatched order IDs', () => {
    expect(isSupportHistorical(support('PLACED', false), { id: 'another-order', status: 'DELIVERED', rider_id: rider },
      { order_id: 'another-order', status: 'DELIVERED', rider_id: rider })).toBe(false)
  })

  it('keeps rider movement and ETA changes separate from lifecycle evidence', () => {
    const locationUpdate: TrackingSnapshot = {
      order_id: id, status: 'PICKED_UP', rider_id: rider, rider_online: true,
      rider_location: { lat: 28.48, lng: 77.5 }, rider_location_updated_at: '2026-12-21T12:00:12Z', eta_seconds: 205,
    }
    expect(isSupportHistorical(support('PICKED_UP', true), undefined, locationUpdate)).toBe(false)
  })

  it('keeps a matching terminal response current', () => {
    expect(isSupportHistorical(support('DELIVERED', true), { id, status: 'PICKED_UP', rider_id: rider },
      { order_id: id, status: 'DELIVERED', rider_id: rider })).toBe(false)
  })
})
