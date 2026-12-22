package com.tomato.live.support;

import com.tomato.live.domain.Order;
import com.tomato.live.domain.OrderStatus;
import com.tomato.live.domain.PaymentStatus;
import com.tomato.live.domain.Rider;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.time.Instant;

@Component
public class DelayClassifier {
    private static final Duration PREP_DELAY_THRESHOLD = Duration.ofMinutes(15);
    private static final Duration NO_RIDER_THRESHOLD = Duration.ofMinutes(2);
    private static final Duration PICKUP_DELAY_THRESHOLD = Duration.ofMinutes(10);
    private static final Duration TRANSIT_DELAY_THRESHOLD = Duration.ofMinutes(25);
    private static final Duration RIDER_OFFLINE_THRESHOLD = Duration.ofSeconds(60);

    public DelayReason classify(Order order, Rider assignedRider, boolean hasPendingOffer, Instant now) {
        if (order.getStatus() == OrderStatus.DELIVERED || order.getStatus() == OrderStatus.CANCELLED) {
            return DelayReason.NONE;
        }
        if (order.getStatus() == OrderStatus.PLACED && order.getPaymentStatus() == PaymentStatus.PENDING) {
            return DelayReason.PAYMENT_PENDING;
        }
        if (order.getStatus() == OrderStatus.ACCEPTED && order.getAcceptedAt() != null) {
            if (Duration.between(order.getAcceptedAt(), now).compareTo(PREP_DELAY_THRESHOLD) > 0) {
                return DelayReason.RESTAURANT_PREP_DELAY;
            }
            return DelayReason.NONE;
        }
        if (order.getStatus() == OrderStatus.READY) {
            if (order.getAssignedRiderId() == null) {
                // Only classify NO_RIDER_AVAILABLE when there is no active pending offer
                if (!hasPendingOffer && order.getReadyAt() != null
                        && Duration.between(order.getReadyAt(), now).compareTo(NO_RIDER_THRESHOLD) > 0) {
                    return DelayReason.NO_RIDER_AVAILABLE;
                }
                if (!hasPendingOffer && order.getDispatchAttempts() >= 3) {
                    return DelayReason.NO_RIDER_AVAILABLE;
                }
                return DelayReason.NONE;
            }
            if (isRiderOffline(assignedRider, now)) {
                return DelayReason.RIDER_OFFLINE;
            }
            if (order.getReadyAt() != null
                    && Duration.between(order.getReadyAt(), now).compareTo(PICKUP_DELAY_THRESHOLD) > 0) {
                return DelayReason.PICKUP_DELAY;
            }
            return DelayReason.NONE;
        }
        if (order.getStatus() == OrderStatus.PICKED_UP) {
            if (isRiderOffline(assignedRider, now)) {
                return DelayReason.RIDER_OFFLINE;
            }
            if (order.getPickedUpAt() != null
                    && Duration.between(order.getPickedUpAt(), now).compareTo(TRANSIT_DELAY_THRESHOLD) > 0) {
                return DelayReason.TRANSIT_DELAY;
            }
            return DelayReason.NONE;
        }
        return DelayReason.NONE;
    }

    private boolean isRiderOffline(Rider rider, Instant now) {
        if (rider == null) {
            return false;
        }
        if (!rider.isOnline()) {
            return true;
        }
        return rider.getLastPingAt() == null
                || Duration.between(rider.getLastPingAt(), now).compareTo(RIDER_OFFLINE_THRESHOLD) > 0;
    }
}
