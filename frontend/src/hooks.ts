import { useEffect, useState } from 'react'
import { errorText, type Api } from './api'
import { readClaims } from './session'
import { delay, followTracking, type StreamState } from './sse'
import type { Actor, Offer, Position, TrackingSnapshot } from './types'

export function useTokenClock(tokens: string[]) {
  const [clock, setClock] = useState(Date.now)
  const next = Math.min(...tokens.map((token) => readClaims(token)?.expiresAt ?? 0).filter((at) => at > clock))
  useEffect(() => {
    if (!Number.isFinite(next)) return
    const timer = setTimeout(() => setClock(Date.now()), Math.max(1, next - Date.now() + 1))
    return () => clearTimeout(timer)
  }, [next])
  return Math.max(clock, Date.now())
}

export function useTracking(api: Api, orderId?: string, token?: string) {
  const [attempt, retry] = useState(0)
  const [view, setView] = useState<{
    id: string; token: string; attempt: number; state: StreamState; snapshot?: TrackingSnapshot; detail?: string
  }>()
  useEffect(() => {
    if (!orderId || !token) return
    const controller = new AbortController()
    const scope = { id: orderId, token, attempt }
    let snapshot: TrackingSnapshot | undefined
    void followTracking(api.track, orderId, token, controller.signal, {
      state: (state, detail) => setView({ ...scope, state, snapshot, detail }),
      snapshot: (current) => { snapshot = current },
    })
    return () => controller.abort()
  }, [api, orderId, token, attempt])
  const current = view?.id === orderId && view?.token === token && view?.attempt === attempt ? view : undefined
  return { ...current, retry: () => retry((value) => value + 1) }
}

export function movementPoint(anchor: Position, beat: number): Position {
  const angle = beat * Math.PI / 7
  return {
    lat: Math.round((anchor.lat + Math.sin(angle) * .0012) * 1e8) / 1e8,
    lng: Math.round((anchor.lng + (1 - Math.cos(angle)) * .0014) * 1e8) / 1e8,
  }
}

export function useRider(api: Api, actor?: Actor) {
  const id = actor?.id
  const token = actor?.token
  const [offers, setOffers] = useState<{ token: string; values: Offer[]; error?: string }>()
  const [ping, setPing] = useState<{ token: string; at?: number; point?: Position; error?: string }>()
  const [movement, setMovement] = useState<{ token: string; anchor: Position }>()
  const [version, refresh] = useState(0)
  const moving = Boolean(movement && movement.token === token)

  useEffect(() => {
    if (!id || !token) return
    const controller = new AbortController()
    const poll = async () => {
      while (!controller.signal.aborted) {
        try {
          const response = await api.offers(id, token, controller.signal)
          if (!controller.signal.aborted) setOffers({ token, values: response.offers })
        } catch (error) {
          if (!controller.signal.aborted) setOffers({ token, values: [], error: errorText(error) })
        }
        try { await delay(2200, controller.signal) } catch { return }
      }
    }
    void poll()
    return () => controller.abort()
  }, [api, id, token, version])

  useEffect(() => {
    if (!id || !token || movement?.token !== token) return
    const controller = new AbortController()
    const run = async () => {
      for (let beat = 0; !controller.signal.aborted; beat++) {
        const start = performance.now()
        const point = movementPoint(movement.anchor, beat)
        try {
          await api.ping(id, point, token, controller.signal)
          if (!controller.signal.aborted) setPing({ token, point, at: Date.now() })
        } catch (error) {
          if (!controller.signal.aborted) setPing({ token, error: errorText(error) })
        }
        try { await delay(Math.max(0, 5000 - (performance.now() - start)), controller.signal) } catch { return }
      }
    }
    void run()
    return () => controller.abort()
  }, [api, id, movement, token])

  return {
    offers: offers?.token === token ? offers : undefined,
    ping: ping?.token === token ? ping : undefined,
    moving,
    refresh: () => refresh((value) => value + 1),
    start: (anchor: Position) => { if (token) setMovement({ token, anchor }) },
    stop: () => setMovement(undefined),
    send: async (point: Position, signal?: AbortSignal) => {
      if (!id || !token) return
      try {
        await api.ping(id, point, token, signal)
        if (!signal?.aborted) setPing({ token, point, at: Date.now() })
      } catch (error) {
        if (!signal?.aborted) setPing({ token, error: errorText(error) })
      }
    },
  }
}

export type RiderSession = ReturnType<typeof useRider>
