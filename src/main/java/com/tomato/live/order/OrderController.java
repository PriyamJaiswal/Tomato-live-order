package com.tomato.live.order;

import com.tomato.live.auth.CurrentUser;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.UUID;

@RestController
@RequestMapping("/api/orders")
public class OrderController {
    private final OrderService orderService;

    public OrderController(OrderService orderService) {
        this.orderService = orderService;
    }

    @PostMapping
    public ResponseEntity<String> createOrder(
            Authentication authentication,
            @RequestHeader(value = "Idempotency-Key", required = false) String idempotencyKey,
            @RequestBody OrderDtos.CreateOrderRequest req
    ) {
        OrderService.CreateOrderResult result = orderService.createOrder(CurrentUser.from(authentication), idempotencyKey, req);
        return ResponseEntity.status(result.statusCode())
                .contentType(MediaType.APPLICATION_JSON)
                .body(result.rawJson());
    }

    @GetMapping("/{id}")
    public OrderDtos.OrderResponse getOrder(Authentication authentication, @PathVariable UUID id) {
        return orderService.getOrder(CurrentUser.from(authentication), id);
    }

    @PostMapping("/{id}/status")
    public OrderDtos.OrderResponse updateStatus(
            Authentication authentication,
            @PathVariable UUID id,
            @RequestBody OrderDtos.StatusUpdateRequest req
    ) {
        return orderService.updateStatus(CurrentUser.from(authentication), id, req);
    }
}
