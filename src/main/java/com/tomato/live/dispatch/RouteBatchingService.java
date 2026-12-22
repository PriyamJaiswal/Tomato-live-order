package com.tomato.live.dispatch;

import com.tomato.live.domain.Order;
import com.tomato.live.domain.OrderStatus;
import com.tomato.live.tracking.GeoMath;
import org.springframework.stereotype.Component;

import java.util.UUID;

/**
 * Pure 2-order route batching eligibility & detour calculator (BATCHING_ENABLED).
 * Zero Flyway migration needed: co-assigned order is recorded in order_events.metadata.
 */
@Component
public class RouteBatchingService {
    public static final double MAX_RESTAURANT_DISTANCE_KM = 1.5;
    public static final double MAX_DROP_DISTANCE_KM = 3.0;
    public static final double MAX_DETOUR_KM = 2.0;
    public static final double IMMEDIATE_BATCH_DETOUR_KM = 0.5;

    public record BatchEvaluation(boolean eligible, UUID existingOrderId, double detourKm) {}

    public BatchEvaluation evaluate(Order existingOrder, Order candidateOrder, double riderLat, double riderLng) {
        if (existingOrder == null || candidateOrder == null) {
            return new BatchEvaluation(false, null, Double.MAX_VALUE);
        }
        if (existingOrder.getStatus() != OrderStatus.READY && existingOrder.getStatus() != OrderStatus.PICKED_UP) {
            return new BatchEvaluation(false, null, Double.MAX_VALUE);
        }

        double restaurantDistKm = GeoMath.haversineKm(
                existingOrder.getPickupLat(), existingOrder.getPickupLng(),
                candidateOrder.getPickupLat(), candidateOrder.getPickupLng()
        );
        if (restaurantDistKm > MAX_RESTAURANT_DISTANCE_KM) {
            return new BatchEvaluation(false, existingOrder.getId(), Double.MAX_VALUE);
        }

        double dropDistKm = GeoMath.haversineKm(
                existingOrder.getDropLat(), existingOrder.getDropLng(),
                candidateOrder.getDropLat(), candidateOrder.getDropLng()
        );
        if (dropDistKm > MAX_DROP_DISTANCE_KM) {
            return new BatchEvaluation(false, existingOrder.getId(), Double.MAX_VALUE);
        }

        double detourKm = computeDetourKm(existingOrder, candidateOrder, riderLat, riderLng);
        boolean eligible = detourKm <= MAX_DETOUR_KM;
        return new BatchEvaluation(eligible, existingOrder.getId(), detourKm);
    }

    /**
     * Extra distance added to existingOrder A when also picking up and delivering B.
     */
    static double computeDetourKm(Order a, Order b, double riderLat, double riderLng) {
        double soloA;
        double batchedToA;
        if (a.getStatus() == OrderStatus.PICKED_UP) {
            soloA = GeoMath.haversineKm(riderLat, riderLng, a.getDropLat(), a.getDropLng());
            double pickupBFirst = GeoMath.haversineKm(riderLat, riderLng, b.getPickupLat(), b.getPickupLng())
                    + GeoMath.haversineKm(b.getPickupLat(), b.getPickupLng(), a.getDropLat(), a.getDropLng());
            batchedToA = pickupBFirst;
        } else {
            soloA = GeoMath.haversineKm(riderLat, riderLng, a.getPickupLat(), a.getPickupLng())
                    + GeoMath.haversineKm(a.getPickupLat(), a.getPickupLng(), a.getDropLat(), a.getDropLng());
            double viaPickupB = GeoMath.haversineKm(riderLat, riderLng, a.getPickupLat(), a.getPickupLng())
                    + GeoMath.haversineKm(a.getPickupLat(), a.getPickupLng(), b.getPickupLat(), b.getPickupLng())
                    + GeoMath.haversineKm(b.getPickupLat(), b.getPickupLng(), a.getDropLat(), a.getDropLng());
            batchedToA = viaPickupB;
        }
        return Math.max(0.0, batchedToA - soloA);
    }
}
