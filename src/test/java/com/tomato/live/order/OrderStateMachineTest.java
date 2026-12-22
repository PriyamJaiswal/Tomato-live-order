package com.tomato.live.order;

import com.tomato.live.auth.CurrentUser;
import com.tomato.live.common.ApiException;
import com.tomato.live.domain.Order;
import com.tomato.live.domain.OrderStatus;
import com.tomato.live.domain.Role;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;

import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

class OrderStateMachineTest {

    private Order sampleOrder(OrderStatus status, UUID customerId, UUID restaurantId, UUID riderId) {
        Order order = new Order();
        order.setId(UUID.randomUUID());
        order.setStatus(status);
        order.setCustomerId(customerId);
        order.setRestaurantId(restaurantId);
        order.setAssignedRiderId(riderId);
        return order;
    }

    @Test
    void legalTransitionsSucceed() {
        assertDoesNotThrow(() -> OrderStateMachine.checkTransition(OrderStatus.PLACED, OrderStatus.ACCEPTED));
        assertDoesNotThrow(() -> OrderStateMachine.checkTransition(OrderStatus.ACCEPTED, OrderStatus.READY));
        assertDoesNotThrow(() -> OrderStateMachine.checkTransition(OrderStatus.READY, OrderStatus.PICKED_UP));
        assertDoesNotThrow(() -> OrderStateMachine.checkTransition(OrderStatus.PICKED_UP, OrderStatus.DELIVERED));
        assertDoesNotThrow(() -> OrderStateMachine.checkTransition(OrderStatus.PLACED, OrderStatus.CANCELLED));
        assertDoesNotThrow(() -> OrderStateMachine.checkTransition(OrderStatus.ACCEPTED, OrderStatus.CANCELLED));
        assertDoesNotThrow(() -> OrderStateMachine.checkTransition(OrderStatus.READY, OrderStatus.CANCELLED));
    }

    @Test
    void cancelAfterPickupIsIllegal() {
        ApiException ex = assertThrows(ApiException.class,
                () -> OrderStateMachine.checkTransition(OrderStatus.PICKED_UP, OrderStatus.CANCELLED));
        assertEquals(HttpStatus.CONFLICT, ex.getStatus());
        assertEquals("ILLEGAL_TRANSITION", ex.getCode());

        ApiException ex2 = assertThrows(ApiException.class,
                () -> OrderStateMachine.checkTransition(OrderStatus.DELIVERED, OrderStatus.CANCELLED));
        assertEquals(HttpStatus.CONFLICT, ex2.getStatus());
    }

    @Test
    void unauthorizedActorRejectedBeforeStateCheck() {
        UUID customer = UUID.randomUUID();
        UUID restaurant = UUID.randomUUID();
        UUID otherCustomer = UUID.randomUUID();
        Order order = sampleOrder(OrderStatus.PICKED_UP, customer, restaurant, null);

        ApiException ex = assertThrows(ApiException.class,
                () -> OrderStateMachine.checkAuthorization(order, OrderStatus.CANCELLED, new CurrentUser(otherCustomer, Role.CUSTOMER)));
        assertEquals(HttpStatus.FORBIDDEN, ex.getStatus());
        assertEquals("FORBIDDEN", ex.getCode());
    }
}
