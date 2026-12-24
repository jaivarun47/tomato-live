import { ApiError, errorText, type Api } from './api'
import { isTerminal, orderStatuses, type TrackingSnapshot } from './types'

type EventFrame = { type: string; data: string }

export class EventDecoder {
  private buffer = ''
  private type = ''
  private data: string[] = []
  private dataLength = 0

  push(chunk: string) {
    this.buffer += chunk
    const frames: EventFrame[] = []
    let start = 0
    for (let index = 0; index < this.buffer.length; index++) {
      const char = this.buffer[index]
      if (char !== '\r' && char !== '\n') continue
      if (char === '\r' && index === this.buffer.length - 1) break
      const line = this.buffer.slice(start, index)
      if (char === '\r' && this.buffer[index + 1] === '\n') index++
      start = index + 1
      if (!line) {
        if (this.data.length) frames.push({ type: this.type || 'message', data: this.data.join('\n') })
        this.type = ''
        this.data = []
        this.dataLength = 0
      } else if (!line.startsWith(':')) {
        const colon = line.indexOf(':')
        const field = colon < 0 ? line : line.slice(0, colon)
        const value = colon < 0 ? '' : line.slice(colon + 1).replace(/^ /, '')
        if (field === 'event') this.type = value
        if (field === 'data') {
          this.data.push(value)
          this.dataLength += value.length + 1
          if (this.dataLength > 65_536) throw new Error('Tracking event exceeded the size limit.')
        }
      }
    }
    this.buffer = this.buffer.slice(start)
    if (this.buffer.length > 65_536) throw new Error('Tracking line exceeded the size limit.')
    return frames
  }
}

export type StreamState = 'connecting' | 'live' | 'reconnecting' | 'complete' | 'disconnected'
type Callbacks = {
  state: (state: StreamState, detail?: string) => void
  snapshot: (snapshot: TrackingSnapshot) => void
}

function parseSnapshot(data: string, id: string): TrackingSnapshot {
  const value = JSON.parse(data) as TrackingSnapshot
  if (!value || value.order_id !== id || !orderStatuses.includes(value.status) ||
      (value.rider_id !== null && typeof value.rider_id !== 'string') ||
      (value.rider_online !== null && typeof value.rider_online !== 'boolean') ||
      (value.rider_location_updated_at !== null && !Number.isFinite(Date.parse(value.rider_location_updated_at))) ||
      (value.eta_seconds !== null && (!Number.isSafeInteger(value.eta_seconds) || value.eta_seconds < 0)) ||
      (value.rider_location !== null && (!Number.isFinite(value.rider_location?.lat) || !Number.isFinite(value.rider_location?.lng)))) {
    throw new Error('Invalid tracking event.')
  }
  return value
}

export function delay(ms: number, signal: AbortSignal) {
  return new Promise<void>((resolve, reject) => {
    if (signal.aborted) { reject(signal.reason); return }
    const timer = setTimeout(() => {
      signal.removeEventListener('abort', abort)
      resolve()
    }, ms)
    function abort() {
      clearTimeout(timer)
      reject(signal.reason)
    }
    signal.addEventListener('abort', abort, { once: true })
  })
}

export async function followTracking(
  track: Api['track'], id: string, token: string, signal: AbortSignal, callbacks: Callbacks,
  backoff: number[] = [1000, 2000, 4000, 8000],
) {
  for (let attempt = 0; !signal.aborted; attempt++) {
    callbacks.state(attempt ? 'reconnecting' : 'connecting')
    const channel = new AbortController()
    const abort = () => channel.abort(signal.reason)
    signal.addEventListener('abort', abort, { once: true })
    let idle: ReturnType<typeof setTimeout> | undefined
    const heartbeat = () => {
      clearTimeout(idle)
      idle = setTimeout(() => channel.abort(), 25_000)
    }
    heartbeat()
    try {
      const response = await track(id, token, channel.signal)
      if (!response.body || !response.headers.get('Content-Type')?.startsWith('text/event-stream')) {
        throw new Error('Expected an event stream.')
      }
      const reader = response.body.getReader()
      const decoder = new TextDecoder()
      const events = new EventDecoder()
      try {
        while (!channel.signal.aborted) {
          const { done, value } = await reader.read()
          if (done) throw new Error('Tracking connection closed.')
          heartbeat()
          for (const event of events.push(decoder.decode(value, { stream: true }))) {
            if (event.type !== 'tracking') continue
            const snapshot = parseSnapshot(event.data, id)
            if (signal.aborted) return
            callbacks.snapshot(snapshot)
            if (isTerminal(snapshot.status)) {
              callbacks.state('complete')
              return
            }
            callbacks.state('live')
          }
        }
      } finally {
        await reader.cancel().catch(() => {})
        reader.releaseLock()
      }
    } catch (error) {
      if (signal.aborted) return
      if ((error instanceof ApiError && [400, 401, 403, 404, 406].includes(error.status)) || attempt >= backoff.length) {
        callbacks.state('disconnected', error instanceof ApiError ? errorText(error) : 'Tracking disconnected. Retry to reconnect.')
        return
      }
    } finally {
      clearTimeout(idle)
      signal.removeEventListener('abort', abort)
      channel.abort()
    }
    try { await delay(backoff[attempt], signal) } catch { return }
  }
}
