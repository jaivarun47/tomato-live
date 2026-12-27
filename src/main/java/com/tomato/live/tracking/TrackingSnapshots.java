package com.tomato.live.tracking;

import com.tomato.live.demo.ExecutionScope;
import com.tomato.live.order.OrderStatus;
import com.tomato.live.tracking.TrackingProjection.Order;
import com.tomato.live.tracking.TrackingSnapshot.Position;
import com.tomato.live.web.ApiException;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;

@Service
class TrackingSnapshots {

    // One statement observes the committed lifecycle and assignment in the same PostgreSQL snapshot.
    private static final String SELECT = """
            SELECT o.id, o.customer_id, o.status, o.delivery_lat, o.delivery_lng,
                   restaurant.latitude, restaurant.longitude, offer.rider_id
            FROM tomato.orders o
            JOIN tomato.actors restaurant ON restaurant.id = o.restaurant_id
            LEFT JOIN tomato.dispatch_offers offer ON offer.order_id = o.id
                AND offer.status IN ('ACCEPTED', 'COMPLETED')
            WHERE o.id IN (:ids)
            """;

    private final JdbcClient jdbc;
    private final TrackingProjection projection;

    TrackingSnapshots(JdbcClient jdbc, TrackingProjection projection) {
        this.jdbc = jdbc;
        this.projection = projection;
    }

    TrackingSnapshot initial(ExecutionScope scope, UUID orderId, UUID customerId) {
        OwnedOrder row = load(scope, List.of(orderId)).stream().findFirst().orElseThrow(() ->
                new ApiException(HttpStatus.NOT_FOUND, "NOT_FOUND", "The requested resource was not found."));
        if (!row.customerId().equals(customerId)) {
            throw new ApiException(HttpStatus.FORBIDDEN, "FORBIDDEN", "You do not have permission to perform this action.");
        }
        return projection.read(scope, row.order());
    }

    Map<UUID, TrackingSnapshot> current(ExecutionScope scope, Collection<UUID> orderIds) {
        return projection.read(scope, load(scope, orderIds).stream().map(OwnedOrder::order).toList());
    }

    private List<OwnedOrder> load(ExecutionScope scope, Collection<UUID> orderIds) {
        var query = scope.legacy() ? jdbc.sql(SELECT)
                : jdbc.sql(SELECT.replace("tomato.", "tomato_demo.") + " AND o.scope_id = :scope")
                        .param("scope", scope.id());
        return query.param("ids", orderIds).query((row, index) -> new OwnedOrder(
                row.getObject("customer_id", UUID.class),
                new Order(row.getObject("id", UUID.class), OrderStatus.valueOf(row.getString("status")),
                        row.getObject("rider_id", UUID.class),
                        new Position(row.getDouble("latitude"), row.getDouble("longitude")),
                        new Position(row.getDouble("delivery_lat"), row.getDouble("delivery_lng"))))).list();
    }

    private record OwnedOrder(UUID customerId, Order order) {
    }
}
