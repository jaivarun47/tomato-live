import { describe, expect, it, vi } from 'vitest'
import { ApiError, createApi } from '../src/api'
import { movementPoint } from '../src/hooks'
import { prepareSubmission, readClaims } from '../src/session'
import { delay, EventDecoder, followTracking } from '../src/sse'
import type { OrderStatus } from '../src/types'

const id = 'bfab88f8-c3d7-4f55-99a7-c9600fc6887e'
const draft = { restaurant_id: id, total: 249.50, delivery_lat: 28.47, delivery_lng: 77.5 }

describe('HTTP client', () => {
  it('sends bearer and idempotency headers with the actual order contract', async () => {
    const send = vi.fn<typeof fetch>().mockResolvedValue(Response.json({ id }, { status: 201 }))
    const api = createApi(vi.fn(), '', send)
    await api.place(draft, 'test-submission', 'unit-token')
    const [url, request] = send.mock.calls[0]
    expect(url).toBe('/api/orders')
    expect(request).toMatchObject({ method: 'POST', redirect: 'error', cache: 'no-store', body: JSON.stringify(draft) })
    expect(new Headers(request?.headers).get('Authorization')).toBe('Bearer unit-token')
    expect(new Headers(request?.headers).get('Idempotency-Key')).toBe('test-submission')
  })

  it('uses header-only authentication and forwards stream cancellation', async () => {
    const send = vi.fn<typeof fetch>().mockResolvedValue(new Response())
    const signal = new AbortController().signal
    await createApi(vi.fn(), '', send).track(id, 'unit-token', signal)
    const [path, options] = send.mock.calls[0]
    expect(path).toBe('/api/orders/' + id + '/track')
    expect(options?.signal).toBe(signal)
    expect(new Headers(options?.headers).get('Accept')).toBe('text/event-stream')
    expect(new Headers(options?.headers).get('Authorization')).toBe('Bearer unit-token')
  })

  it('invalidates only the rejected token and preserves structured API errors', async () => {
    const send = vi.fn<typeof fetch>().mockResolvedValueOnce(Response.json({ code: 'AUTHENTICATION_REQUIRED', message: 'Sign in.' },
      { status: 401 })).mockResolvedValueOnce(Response.json({ violations: [{ field: 'total', message: 'must be positive' }] },
      { status: 400 }))
    const expired = vi.fn()
    const api = createApi(expired, '', send)
    await expect(api.order(id, 'unit-token')).rejects.toMatchObject({ status: 401, code: 'AUTHENTICATION_REQUIRED' })
    await expect(api.place(draft, 'test-submission', 'other-token')).rejects.toThrow('total must be positive')
    expect(expired).toHaveBeenCalledExactlyOnceWith('unit-token')
  })
})

describe('session behavior', () => {
  it('reuses an idempotency key only for the same actor and logical draft', () => {
    const first = prepareSubmission(null, id, draft)
    expect(prepareSubmission(first, id, { ...draft })).toBe(first)
    expect(prepareSubmission(first, 'other', draft).key).not.toBe(first.key)
    expect(prepareSubmission(first, id, { ...draft, total: 123 }).key).not.toBe(first.key)
  })

  it('handles malformed claims and reads role and expiration for an evaluator token', () => {
    const token = 'header.' + btoa(JSON.stringify({ sub: id, role: 'CUSTOMER', exp: 1670000000 })) + '.signature'
    expect(readClaims(token)).toEqual({ id, role: 'customer', expiresAt: 1670000000000 })
    expect(readClaims('malformed.token')).toBeNull()
  })

  it('cancels a pending wait immediately on abort and computes bounded movement', async () => {
    const controller = new AbortController()
    const wait = delay(60_000, controller.signal)
    controller.abort(new Error('session ended'))
    await expect(wait).rejects.toThrow('session ended')
    const anchor = { lat: 28.4, lng: 77.5 }
    expect(movementPoint(anchor, 0)).toEqual(anchor)
    expect(movementPoint(anchor, 1)).not.toEqual(anchor)
    expect(movementPoint(anchor, 14)).toEqual(anchor)
  })
})

function frame(status: OrderStatus) {
  return 'event: tracking\ndata: ' + JSON.stringify({
    order_id: id, status, rider_id: null, rider_location: null,
    rider_location_updated_at: null, rider_online: null, eta_seconds: null,
  }) + '\n\n'
}

function stream(...parts: string[]) {
  return new Response(new ReadableStream({
    start(controller) {
      for (const part of parts) controller.enqueue(new TextEncoder().encode(part))
      controller.close()
    },
  }), { headers: { 'Content-Type': 'text/event-stream' } })
}

describe('SSE tracking', () => {
  it('parses chunk boundaries, CRLF, comments, and multiline data', () => {
    const decoder = new EventDecoder()
    expect(decoder.push(': keepalive\r\n\r\nevent: track')).toEqual([])
    expect(decoder.push('ing\r\ndata: first\r')).toEqual([])
    expect(decoder.push('\ndata:second\r\n\r')).toEqual([])
    expect(decoder.push('\n')).toEqual([{ type: 'tracking', data: 'first\nsecond' }])
  })

  it('bounds incomplete lines and multiline frames', () => {
    expect(() => new EventDecoder().push('x'.repeat(65_537))).toThrow('size limit')
    expect(() => new EventDecoder().push(('data: ' + 'x'.repeat(1024) + '\n').repeat(65))).toThrow('size limit')
  })

  it.each(['DELIVERED', 'CANCELLED'] as const)('does not reconnect after %s', async (status) => {
    const track = vi.fn().mockResolvedValue(stream(frame('READY'), frame(status)))
    const callbacks = { state: vi.fn(), snapshot: vi.fn() }
    await followTracking(track, id, 'unit-token', new AbortController().signal, callbacks)
    expect(track).toHaveBeenCalledTimes(1)
    expect(callbacks.state).toHaveBeenLastCalledWith('complete')
    expect(callbacks.snapshot).toHaveBeenLastCalledWith(expect.objectContaining({ status }))
  })

  it('reconnects after an unexpected close and stops on rejection', async () => {
    const track = vi.fn().mockResolvedValueOnce(stream(frame('READY')))
      .mockRejectedValueOnce(new ApiError(401, 'AUTH', 'Session expired.'))
    const callbacks = { state: vi.fn(), snapshot: vi.fn() }
    await followTracking(track, id, 'unit-token', new AbortController().signal, callbacks, [0, 0])
    expect(track).toHaveBeenCalledTimes(2)
    expect(callbacks.state).toHaveBeenCalledWith('reconnecting')
    expect(callbacks.state).toHaveBeenLastCalledWith('disconnected', 'Session expired.')
  })

  it('aborts the underlying connection and never reconnects when the workspace ends', async () => {
    const controller = new AbortController()
    const track = vi.fn((_id: string, _token: string, signal: AbortSignal) =>
      new Promise<Response>((_resolve, reject) => {
        signal.addEventListener('abort', () => reject(signal.reason), { once: true })
      }))
    const callbacks = { state: vi.fn(), snapshot: vi.fn() }
    const listening = followTracking(track, id, 'unit-token', controller.signal, callbacks, [0])
    controller.abort()
    await listening
    expect(track).toHaveBeenCalledTimes(1)
    expect(track.mock.calls[0][2].aborted).toBe(true)
    expect(callbacks.snapshot).not.toHaveBeenCalled()
  })
})
