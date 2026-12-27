import type { OrderDraft, Role } from './types'

export const isUuid = (value: string) => /^[0-9a-f]{8}(?:-[0-9a-f]{4}){3}-[0-9a-f]{12}$/i.test(value)

export function readClaims(token: string) {
  const payload = token.split('.')[1]
  if (!payload) return null
  try {
    const bytes = Uint8Array.from(atob(payload.replace(/-/g, '+').replace(/_/g, '/')), (char) => char.charCodeAt(0))
    const claims = JSON.parse(new TextDecoder().decode(bytes)) as { sub?: unknown; role?: unknown; exp?: unknown }
    if (typeof claims.sub !== 'string' || !isUuid(claims.sub) || typeof claims.role !== 'string' ||
      !['CUSTOMER', 'RESTAURANT', 'RIDER', 'ADMIN', 'DEMO_ADMIN'].includes(claims.role) ||
      typeof claims.exp !== 'number' || !Number.isFinite(claims.exp)) return null
    return { id: claims.sub, role: claims.role.toLowerCase() as Role | 'demo_admin', expiresAt: claims.exp * 1000 }
  } catch {
    return null
  }
}

export type Submission = { identity: string; key: string; draft: OrderDraft }

export function prepareSubmission(prior: Submission | null, actorId: string, draft: OrderDraft): Submission {
  const identity = JSON.stringify([actorId, draft.restaurant_id, draft.total, draft.delivery_lat, draft.delivery_lng])
  return prior?.identity === identity ? prior : { identity, key: crypto.randomUUID(), draft }
}
