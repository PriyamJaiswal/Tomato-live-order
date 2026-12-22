package com.tomato.live.order;

import com.tomato.live.common.ApiException;
import com.tomato.live.domain.Order;
import com.tomato.live.domain.OrderStatus;
import com.tomato.live.domain.PaymentStatus;
import org.springframework.http.HttpStatus;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.UUID;

public final class OrderDtos {
    private OrderDtos() {}

    public record OrderItem(String name, Integer qty, BigDecimal price) {
        public int safeQty() {
            return qty == null ? 1 : qty;
        }

        public BigDecimal safePrice() {
            return price == null ? BigDecimal.ZERO : price;
        }
    }

    public record LocationPoint(Double lat, Double lng) {}

    public record CreateOrderRequest(
            UUID restaurant_id,
            java.util.List<OrderItem> items,
            LocationPoint delivery_location,
            Double drop_lat,
            Double drop_lng
    ) {
        public double resolveDropLat() {
            if (delivery_location != null && delivery_location.lat() != null) {
                return delivery_location.lat();
            }
            if (drop_lat != null) {
                return drop_lat;
            }
            throw new ApiException(HttpStatus.BAD_REQUEST, "MISSING_DROP_LOCATION", "delivery_location.lat or drop_lat is required");
        }

        public double resolveDropLng() {
            if (delivery_location != null && delivery_location.lng() != null) {
                return delivery_location.lng();
            }
            if (drop_lng != null) {
                return drop_lng;
            }
            throw new ApiException(HttpStatus.BAD_REQUEST, "MISSING_DROP_LOCATION", "delivery_location.lng or drop_lng is required");
        }
    }

    public record StatusUpdateRequest(OrderStatus status, String reason) {}

    public record OrderResponse(
            UUID id,
            UUID customer_id,
            UUID restaurant_id,
            UUID assigned_rider_id,
            OrderStatus status,
            PaymentStatus payment_status,
            BigDecimal total,
            double pickup_lat,
            double pickup_lng,
            double drop_lat,
            double drop_lng,
            long version,
            Long eta_seconds,
            Instant placed_at,
            Instant accepted_at,
            Instant ready_at,
            Instant picked_up_at,
            Instant delivered_at,
            Instant cancelled_at,
            String cancel_reason,
            Instant updated_at
    ) {
        public static OrderResponse from(Order order, Long etaSeconds) {
            return new OrderResponse(
                    order.getId(),
                    order.getCustomerId(),
                    order.getRestaurantId(),
                    order.getAssignedRiderId(),
                    order.getStatus(),
                    order.getPaymentStatus(),
                    order.getTotal(),
                    order.getPickupLat(),
                    order.getPickupLng(),
                    order.getDropLat(),
                    order.getDropLng(),
                    order.getVersion(),
                    etaSeconds,
                    order.getPlacedAt(),
                    order.getAcceptedAt(),
                    order.getReadyAt(),
                    order.getPickedUpAt(),
                    order.getDeliveredAt(),
                    order.getCancelledAt(),
                    order.getCancelReason(),
                    order.getUpdatedAt()
            );
        }
    }
}
