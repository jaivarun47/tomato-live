import { orderStatuses, type Order, type OrderStatus, type Support, type TrackingSnapshot } from './types'

export function isSupportHistorical(
  reply: Support,
  order?: Pick<Order, 'id' | 'status' | 'rider_id'>,
  snapshot?: Pick<TrackingSnapshot, 'order_id' | 'status' | 'rider_id'>,
) {
  function hasProgressed(status: OrderStatus, assigned: boolean) {
    // A cached read or stream can lag behind support. Lifecycle status and accepted
    // assignment only advance. The backend retains the rider on completed orders.
    if (status === reply.order_status) return assigned && !reply.evidence.rider_assigned
    return orderStatuses.indexOf(status) > orderStatuses.indexOf(reply.order_status)
  }

  return Boolean(
    (order?.id === reply.order_id && hasProgressed(order.status, Boolean(order.rider_id))) ||
    (snapshot?.order_id === reply.order_id && hasProgressed(snapshot.status, Boolean(snapshot.rider_id))),
  )
}
