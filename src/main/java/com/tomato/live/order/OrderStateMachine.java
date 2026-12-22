package com.tomato.live.order;

import com.tomato.live.common.ApiException;
import com.tomato.live.domain.Order;
import com.tomato.live.domain.OrderStatus;
import com.tomato.live.domain.Role;
import com.tomato.live.auth.CurrentUser;
import org.springframework.http.HttpStatus;

import java.util.Map;
import java.util.Set;

public final class OrderStateMachine {
    private static final Map<OrderStatus, Set<OrderStatus>> ALLOWED = Map.of(
            OrderStatus.PLACED, Set.of(OrderStatus.ACCEPTED, OrderStatus.CANCELLED),
            OrderStatus.ACCEPTED, Set.of(OrderStatus.READY, OrderStatus.CANCELLED),
            OrderStatus.READY, Set.of(OrderStatus.PICKED_UP, OrderStatus.CANCELLED),
            OrderStatus.PICKED_UP, Set.of(OrderStatus.DELIVERED),
            OrderStatus.DELIVERED, Set.of(),
            OrderStatus.CANCELLED, Set.of()
    );

    private OrderStateMachine() {}

    /**
     * Enforces ownership/role (403) BEFORE state-machine validation (409).
     */
    public static void checkAuthorization(Order order, OrderStatus target, CurrentUser actor) {
        if (actor.isAdmin()) {
            return;
        }
        boolean allowed = switch (target) {
            case ACCEPTED, READY -> actor.role() == Role.RESTAURANT && order.getRestaurantId().equals(actor.id());
            case PICKED_UP, DELIVERED -> actor.role() == Role.RIDER && actor.id().equals(order.getAssignedRiderId());
            case CANCELLED -> (actor.role() == Role.CUSTOMER && order.getCustomerId().equals(actor.id()))
                    || (actor.role() == Role.RESTAURANT && order.getRestaurantId().equals(actor.id()));
            case PLACED -> false;
        };
        if (!allowed) {
            throw new ApiException(
                    HttpStatus.FORBIDDEN,
                    "FORBIDDEN",
                    "Actor is not permitted to transition this order to " + target
            );
        }
    }

    public static void checkTransition(OrderStatus from, OrderStatus to) {
        Set<OrderStatus> targets = ALLOWED.getOrDefault(from, Set.of());
        if (!targets.contains(to)) {
            throw new ApiException(
                    HttpStatus.CONFLICT,
                    "ILLEGAL_TRANSITION",
                    "Cannot transition order from " + from + " to " + to
            );
        }
    }

    public static void checkReadAccess(Order order, CurrentUser actor) {
        if (actor.isAdmin()) {
            return;
        }
        boolean allowed = (actor.role() == Role.CUSTOMER && order.getCustomerId().equals(actor.id()))
                || (actor.role() == Role.RESTAURANT && order.getRestaurantId().equals(actor.id()))
                || (actor.role() == Role.RIDER && actor.id().equals(order.getAssignedRiderId()));
        if (!allowed) {
            throw new ApiException(HttpStatus.FORBIDDEN, "FORBIDDEN", "Not authorized to view this order");
        }
    }
}
