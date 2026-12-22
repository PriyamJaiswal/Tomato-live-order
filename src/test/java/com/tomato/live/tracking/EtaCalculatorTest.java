package com.tomato.live.tracking;

import com.tomato.live.config.TomatoProperties;
import com.tomato.live.domain.Order;
import com.tomato.live.domain.OrderStatus;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class EtaCalculatorTest {
    private final TomatoProperties props = new TomatoProperties(
            new TomatoProperties.Jwt("secret", "issuer", 3600),
            new TomatoProperties.Eval(false),
            new TomatoProperties.Payments("secret", 300),
            new TomatoProperties.Eta(25.0, 300),
            new TomatoProperties.Dispatch(30, 60, 500, 1000),
            new TomatoProperties.Location(25, 60, 5000),
            new TomatoProperties.Sse(15000),
            new TomatoProperties.Ai("", "", "", 5000),
            new TomatoProperties.Flags(false, false, false)
    );
    private final EtaCalculator calculator = new EtaCalculator(props);

    @Test
    void terminalStatusesHaveZeroEta() {
        Order order = new Order();
        order.setStatus(OrderStatus.DELIVERED);
        assertEquals(0L, calculator.computeEtaSeconds(order, 12.97, 77.59));

        order.setStatus(OrderStatus.CANCELLED);
        assertEquals(0L, calculator.computeEtaSeconds(order, 12.97, 77.59));
    }

    @Test
    void prepBufferIncludedBeforeReadyAndExcludedAfterPickup() {
        Order order = new Order();
        order.setPickupLat(12.9716);
        order.setPickupLng(77.5946);
        order.setDropLat(12.9900);
        order.setDropLng(77.6100);

        order.setStatus(OrderStatus.ACCEPTED);
        long acceptedEta = calculator.computeEtaSeconds(order, 12.9700, 77.5900);

        order.setStatus(OrderStatus.PICKED_UP);
        long pickedUpEta = calculator.computeEtaSeconds(order, 12.9716, 77.5946);

        assertTrue(acceptedEta > pickedUpEta);
        assertTrue(acceptedEta >= 300L);
    }
}
