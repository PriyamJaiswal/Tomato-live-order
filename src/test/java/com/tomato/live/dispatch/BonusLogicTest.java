package com.tomato.live.dispatch;

import com.tomato.live.config.TomatoProperties;
import com.tomato.live.domain.Order;
import com.tomato.live.domain.OrderStatus;
import com.tomato.live.tracking.EtaCalculator;
import org.junit.jupiter.api.Test;

import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class BonusLogicTest {
    private final RouteBatchingService batchingService = new RouteBatchingService();
    private final EtaCalculator etaCalculator = new EtaCalculator(new TomatoProperties(
            new TomatoProperties.Jwt("secret", "issuer", 3600),
            new TomatoProperties.Eval(false),
            new TomatoProperties.Payments("secret", 300),
            new TomatoProperties.Eta(25.0, 300),
            new TomatoProperties.Dispatch(30, 60, 500, 1000),
            new TomatoProperties.Location(25, 60, 5000),
            new TomatoProperties.Sse(15000),
            new TomatoProperties.Ai("", "", "", 5000),
            new TomatoProperties.Flags(true, true, true)
    ));

    @Test
    void surgeFactorClampsBetweenOneAndThree() {
        assertEquals(1.0, SurgeService.computeFactor(0, 5));
        assertEquals(1.0, SurgeService.computeFactor(2, 2));
        assertEquals(2.0, SurgeService.computeFactor(4, 2));
        assertEquals(3.0, SurgeService.computeFactor(10, 1));
        assertEquals(3.0, SurgeService.computeFactor(5, 0));
    }

    @Test
    void routeBatchingAcceptsNearbyAndRejectsFarPairs() {
        Order a = new Order();
        a.setId(UUID.randomUUID());
        a.setStatus(OrderStatus.READY);
        a.setPickupLat(12.9716);
        a.setPickupLng(77.5946);
        a.setDropLat(12.9800);
        a.setDropLng(77.6000);

        Order bNear = new Order();
        bNear.setId(UUID.randomUUID());
        bNear.setStatus(OrderStatus.READY);
        bNear.setPickupLat(12.9720);
        bNear.setPickupLng(77.5950);
        bNear.setDropLat(12.9810);
        bNear.setDropLng(77.6010);

        RouteBatchingService.BatchEvaluation ok = batchingService.evaluate(a, bNear, 12.9715, 77.5945);
        assertTrue(ok.eligible());
        assertEquals(a.getId(), ok.existingOrderId());
        assertTrue(ok.detourKm() <= RouteBatchingService.MAX_DETOUR_KM);

        Order bFarDrop = new Order();
        bFarDrop.setId(UUID.randomUUID());
        bFarDrop.setStatus(OrderStatus.READY);
        bFarDrop.setPickupLat(12.9720);
        bFarDrop.setPickupLng(77.5950);
        bFarDrop.setDropLat(13.0500);
        bFarDrop.setDropLng(77.6800);

        assertFalse(batchingService.evaluate(a, bFarDrop, 12.9715, 77.5945).eligible());
    }

    @Test
    void batchedEtaIsAtLeastSoloEta() {
        Order a = new Order();
        a.setStatus(OrderStatus.READY);
        a.setPickupLat(12.9716);
        a.setPickupLng(77.5946);
        a.setDropLat(12.9850);
        a.setDropLng(77.6050);

        Order b = new Order();
        b.setStatus(OrderStatus.READY);
        b.setPickupLat(12.9730);
        b.setPickupLng(77.5960);
        b.setDropLat(12.9820);
        b.setDropLng(77.6020);

        long solo = etaCalculator.computeEtaSeconds(a, 12.9710, 77.5940);
        long batched = etaCalculator.computeBatchedEtaSeconds(a, b, 12.9710, 77.5940);
        assertTrue(batched >= solo);
    }
}
