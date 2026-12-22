package com.tomato.live.support;

import com.tomato.live.domain.Order;
import com.tomato.live.domain.OrderStatus;
import com.tomato.live.domain.PaymentStatus;
import com.tomato.live.domain.Rider;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.time.Instant;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class DelayClassifierTest {
    private final DelayClassifier classifier = new DelayClassifier();
    private final Instant now = Instant.parse("2026-12-23T12:00:00Z");

    @Test
    void noRiderAvailableRequiresNoPendingOffer() {
        Order order = new Order();
        order.setStatus(OrderStatus.READY);
        order.setPaymentStatus(PaymentStatus.PAID);
        order.setReadyAt(now.minus(Duration.ofMinutes(5)));

        assertEquals(DelayReason.NONE, classifier.classify(order, null, true, now));
        assertEquals(DelayReason.NO_RIDER_AVAILABLE, classifier.classify(order, null, false, now));
    }

    @Test
    void detectsRiderOfflineAndPaymentPending() {
        Order placed = new Order();
        placed.setStatus(OrderStatus.PLACED);
        placed.setPaymentStatus(PaymentStatus.PENDING);
        assertEquals(DelayReason.PAYMENT_PENDING, classifier.classify(placed, null, false, now));

        Order pickedUp = new Order();
        pickedUp.setStatus(OrderStatus.PICKED_UP);
        pickedUp.setAssignedRiderId(UUID.randomUUID());
        pickedUp.setPickedUpAt(now.minus(Duration.ofMinutes(3)));
        Rider offlineRider = new Rider();
        offlineRider.setOnline(false);
        assertEquals(DelayReason.RIDER_OFFLINE, classifier.classify(pickedUp, offlineRider, false, now));
    }

    @Test
    void groundingVerifierRejectsWrongStatus() {
        assertTrue(AiSupportService.isGrounded("Your order is currently READY and waiting for a rider.", OrderStatus.READY));
        assertFalse(AiSupportService.isGrounded("Your order has been DELIVERED.", OrderStatus.READY));
    }
}
