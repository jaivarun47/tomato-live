export const orderStatuses = ['PLACED', 'ACCEPTED', 'READY', 'PICKED_UP', 'DELIVERED', 'CANCELLED'] as const
export type OrderStatus = typeof orderStatuses[number]
export type Role = 'customer' | 'restaurant' | 'rider' | 'admin'
export type DemoRole = Exclude<Role, 'admin'>
export type Workspace = Role | 'setup' | 'simulator'
export type Realm = 'demo' | 'legacy'
export type Position = { lat: number; lng: number }
export type Credentials = { id: string; token: string; capacity?: number }
export type Actor = Credentials & { label: string }
export type DemoConfig = {
  customers: number; restaurants: number; riders: number; rider_capacity: number; near: Position
}
export type DemoActors = { customers: Credentials[]; restaurants: Credentials[]; riders: Credentials[] }
export type DemoSession = { id: string; expires_at: string; token: string }
export type DemoAdminOrder = { id: string; total: number; status: OrderStatus; payment_verified: boolean }
export type InferencePreference = { requested: boolean; globalAiEnabled: boolean }
export type ProfileName = 'SMOKE' | 'G2' | 'EVALUATION' | 'STRESS'
export type SimulationProfile = {
  name: ProfileName; riders: number; restaurants: number; customers: number; orders: number;
  submissionSeconds: number; riderCapacity: number; supportSamples: number; trackingSamples: number; deadlineSeconds: number
}
export type RunState = 'QUEUED' | 'RUNNING' | 'CANCELLING' | 'FINALIZING' | 'COMPLETED' | 'FAILED' | 'CANCELLED' | 'INTERRUPTED'
export type RunSummary = { id: string; profile: ProfileName; state: RunState; cleaned: boolean }
export type SimulationCatalog = {
  profiles: SimulationProfile[]; reports: RunSummary[]; slotOccupied: boolean; globalAiEnabled: boolean
}
export type RunCounts = {
  submitted: number; paid: number; ready: number; assigned: number; pickedUp: number; delivered: number;
  outstandingJobs: number; activeReservations: number; duplicateAssignments: number;
  peakHistoricalOccupancy: number; historicalCapacityViolations: number
}
export type RunLatency = { samples: number; medianMillis: number; p95Millis: number; maxMillis: number }
export type RunProgress = {
  elapsedMillis: number; counts: RunCounts; remaining: number; percentComplete: number;
  submissionMillis: number | null; lastSubmissionMillis: number | null; drainMillis: number | null;
  requests: Record<string, number>; unexpectedFailures: number; expiredOfferResponses: number; aiResponses: number; fallbackResponses: number;
  streamsOpened: number; terminalEvents: number; terminalClosures: number;
  offerDiscovery: RunLatency | null; assignment: RunLatency | null; completion: RunLatency | null;
  simulatedTrip: RunLatency | null; ssePropagation: RunLatency | null; trackingConnect: RunLatency | null;
  timeline: { elapsedMillis: number; counts: RunCounts }[]
}
export type RunReport = {
  state: RunState; reason: string | null; auditedAt: string; counts: RunCounts; actors: number; offers: number;
  orderTotal: number; paidTotal: number; duplicateAssignments: number; duplicatePayments: number;
  invalidPaymentAmounts: number; peakHistoricalOccupancy: number; historicalCapacityViolations: number;
  lastCheckpoint: RunProgress | null
}
export type SimulationRun = {
  id: string; profile: SimulationProfile; aiRequested: boolean; state: RunState; reason: string | null;
  startedAt: string | null; finishedAt: string | null; deadline: string; cleanedAt: string | null; cleanupAttempts: number;
  progress: RunProgress | null; report: RunReport | null
}
export type OrderDraft = { restaurant_id: string; total: number; delivery_lat: number; delivery_lng: number }
export type Order = OrderDraft & {
  id: string; customer_id: string; status: OrderStatus; created_at: string; updated_at: string; rider_id?: string
}
export type Offer = { offer_id: string; order_id: string }
export type Assignment = Offer & { rider_id: string }
export type TrackingSnapshot = {
  order_id: string
  status: OrderStatus
  rider_id: string | null
  rider_location: Position | null
  rider_location_updated_at: string | null
  rider_online: boolean | null
  eta_seconds: number | null
}
export type Support = {
  order_id: string
  answer: string
  order_status: OrderStatus
  fulfilment_stage: string
  delay_reason: string | null
  lateness: 'NO_PROMISED_DEADLINE'
  payment_verified: boolean
  dispatch_state: string
  evidence_at: string
  evidence: {
    rider_assigned: boolean
    rider_online: boolean | null
    location_state: 'NOT_APPLICABLE' | 'FRESH' | 'LAST_KNOWN' | 'UNAVAILABLE'
    rider_location_updated_at: string | null
    eta_seconds: number | null
  }
  tools_used: string[]
  response_mode: 'AI' | 'FALLBACK'
}

export function isTerminal(status: OrderStatus) {
  return status === 'DELIVERED' || status === 'CANCELLED'
}
