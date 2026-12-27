import type { Assignment, DemoActors, DemoAdminOrder, DemoConfig, DemoSession, InferencePreference, Offer, Order, OrderDraft,
  OrderStatus, Position, ProfileName, Realm, SimulationCatalog, SimulationRun, Support } from './types'

type ErrorBody = { code?: string; message?: string; violations?: { field: string; message: string }[] }

export class ApiError extends Error {
  constructor(public readonly status: number, public readonly code: string, message: string) {
    super(message)
    this.name = 'ApiError'
  }
}

export function errorText(error: unknown) {
  return error instanceof ApiError ? error.message : 'Could not reach the backend. Check the server and retry.'
}

const base = (import.meta.env.VITE_API_BASE_URL ?? '').replace(/\/+$/, '')
export const docUrl = base + '/docs'

export function createApi(expired: (token: string) => void, endpoint = base, send = fetch, realm: Realm = 'legacy') {
  const root = realm === 'demo' ? '/api/demo' : '/api'
  const orderPath = (id: string) => root + '/orders/' + encodeURIComponent(id)
  const riderPath = (id: string) => root + '/riders/' + encodeURIComponent(id)
  const runsPath = '/api/demo/simulations'
  const runPath = (id: string) => runsPath + '/' + encodeURIComponent(id)
  async function request(path: string, options: RequestInit, token?: string) {
    const headers = new Headers(options.headers)
    if (token) headers.set('Authorization', 'Bearer ' + token)
    const response = await send(endpoint + path, { ...options, headers, cache: 'no-store', redirect: 'error' })
    if (response.ok) return response
    if (response.status === 401 && token) expired(token)
    const body: ErrorBody | null = await response.json().catch(() => null)
    const detail = Array.isArray(body?.violations)
      ? body.violations.map(({ field, message }) => field + ' ' + message).join('. ')
      : ''
    throw new ApiError(
      response.status,
      body?.code ?? 'HTTP_ERROR',
      detail || body?.message || 'Backend request failed (' + response.status + ').',
    )
  }

  async function json<T>(path: string, token?: string, body?: object, signal?: AbortSignal, headers?: HeadersInit) {
    const init = new Headers(headers)
    init.set('Accept', 'application/json')
    if (body !== undefined) init.set('Content-Type', 'application/json')
    const response = await request(path, {
      method: body === undefined ? 'GET' : 'POST', body: JSON.stringify(body), signal, headers: init,
    }, token)
    return await response.json() as T
  }

  return {
    realm,
    admit: (code: string, signal: AbortSignal) => json<DemoSession>('/api/demo/sessions', undefined, {}, signal,
      { 'X-Demo-Invitation': code }),
    provision: (config: DemoConfig, signal?: AbortSignal, admin?: string) =>
      realm === 'demo' ? json<DemoActors>(root + '/actors', admin, config, signal)
        : json<DemoActors>('/api/eval/actors', undefined, config, signal),
    adminOrders: (token: string, signal: AbortSignal) =>
      json<DemoAdminOrder[]>('/api/demo/admin/orders', token, undefined, signal),
    inference: (token: string, signal: AbortSignal, requested?: boolean) =>
      json<InferencePreference>('/api/demo/admin/inference', token, requested === undefined ? undefined : { requested }, signal),
    simulations: (token: string, signal: AbortSignal) => json<SimulationCatalog>(runsPath, token, undefined, signal),
    simulation: (id: string, token: string, signal: AbortSignal) => json<SimulationRun>(runPath(id), token, undefined, signal),
    startSimulation: (config: { requestId: string; profile: ProfileName; aiRequested: boolean }, token: string, signal: AbortSignal) =>
      json<SimulationRun>(runsPath, token, config, signal),
    cancelSimulation: (id: string, token: string, signal: AbortSignal) =>
      json<SimulationRun>(runPath(id) + '/cancel', token, {}, signal),
    simulatePayment: (id: string, token: string, signal: AbortSignal) =>
      request('/api/demo/orders/' + encodeURIComponent(id) + '/payments/simulate', { method: 'POST', signal }, token),
    order: (id: string, token: string, signal?: AbortSignal) => json<Order>(orderPath(id), token, undefined, signal),
    place: (draft: OrderDraft, key: string, token: string, signal?: AbortSignal) =>
      json<Order>(root + '/orders', token, draft, signal, { 'Idempotency-Key': key }),
    status: (id: string, status: OrderStatus, token: string, signal?: AbortSignal) =>
      json<Order>(orderPath(id) + '/status', token, { status }, signal),
    offers: (id: string, token: string, signal?: AbortSignal) =>
      json<{ offers: Offer[] }>(riderPath(id) + '/offers', token, undefined, signal),
    accept: async (id: string, offer: string, token: string, signal?: AbortSignal) => {
      const response = await request(riderPath(id) + '/offers/' + encodeURIComponent(offer) + '/accept',
        { method: 'POST', signal, headers: { Accept: 'application/json' } }, token)
      return await response.json() as Assignment
    },
    ping: async (id: string, position: Position, token: string, signal?: AbortSignal) => {
      await request(riderPath(id) + '/location', {
        method: 'POST', signal, body: JSON.stringify(position), headers: { 'Content-Type': 'application/json' },
      }, token)
    },
    track: (id: string, token: string, signal: AbortSignal) => request(orderPath(id) + '/track', {
      headers: { Accept: 'text/event-stream' }, signal,
    }, token),
    ask: (id: string, question: string, token: string, signal?: AbortSignal) =>
      json<Support>(root + '/support/ask', token, { order_id: id, question }, signal),
    health: (probe: 'readiness' | 'liveness', signal?: AbortSignal) =>
      json<{ status: string }>('/actuator/health/' + probe, undefined, undefined, signal),
  }
}

export type Api = ReturnType<typeof createApi>
