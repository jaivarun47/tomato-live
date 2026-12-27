package com.tomato.live.order;

import com.tomato.live.demo.DemoJwtTokens;
import java.util.List;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.autoconfigure.condition.ConditionalOnWebApplication;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
@ConditionalOnWebApplication(type = ConditionalOnWebApplication.Type.SERVLET)
@ConditionalOnProperty(name = "tomato.demo.enabled", havingValue = "true")
class DemoAdminOrdersController {
    private final DemoOrders orders;

    DemoAdminOrdersController(DemoOrders orders) {
        this.orders = orders;
    }

    @GetMapping("/api/demo/admin/orders")
    @PreAuthorize("hasRole('DEMO_ADMIN')")
    List<DemoOrders.AdminOrder> list(@AuthenticationPrincipal Jwt jwt) {
        return orders.forAdmin(DemoJwtTokens.scope(jwt));
    }
}
