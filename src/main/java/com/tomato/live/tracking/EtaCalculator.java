package com.tomato.live.tracking;

import com.tomato.live.config.TomatoProperties;
import com.tomato.live.domain.Order;
import com.tomato.live.domain.OrderStatus;
import org.springframework.stereotype.Component;

@Component
public class EtaCalculator {
    private final TomatoProperties properties;

    public EtaCalculator(TomatoProperties properties) {
        this.properties = properties;
    }

    public Long computeEtaSeconds(Order order, Double riderLat, Double riderLng) {
        if (order.getStatus() == OrderStatus.DELIVERED || order.getStatus() == OrderStatus.CANCELLED) {
            return 0L;
        }
        double speedKmPerSec = Math.max(1.0, properties.eta().speedKmh()) / 3600.0;
        long prepBuffer = (order.getStatus() == OrderStatus.PLACED || order.getStatus() == OrderStatus.ACCEPTED)
                ? properties.eta().prepBufferSeconds()
                : 0L;

        double distanceKm;
        if (order.getStatus() == OrderStatus.PICKED_UP) {
            if (riderLat != null && riderLng != null) {
                distanceKm = GeoMath.haversineKm(riderLat, riderLng, order.getDropLat(), order.getDropLng());
            } else {
                distanceKm = GeoMath.haversineKm(order.getPickupLat(), order.getPickupLng(), order.getDropLat(), order.getDropLng());
            }
        } else {
            double legToCustomer = GeoMath.haversineKm(order.getPickupLat(), order.getPickupLng(), order.getDropLat(), order.getDropLng());
            if (riderLat != null && riderLng != null) {
                double legToRestaurant = GeoMath.haversineKm(riderLat, riderLng, order.getPickupLat(), order.getPickupLng());
                distanceKm = legToRestaurant + legToCustomer;
            } else {
                distanceKm = legToCustomer;
            }
        }

        long travelSeconds = Math.round(distanceKm / speedKmPerSec);
        return Math.max(0L, prepBuffer + travelSeconds);
    }

    /**
     * Nearest-next-stop Haversine ETA for a Rider carrying 2 active Orders.
     * Unpicked pickups are visited nearest-first, followed by remaining drops nearest-first.
     */
    public Long computeBatchedEtaSeconds(Order target, Order coAssigned, double riderLat, double riderLng) {
        if (coAssigned == null) {
            return computeEtaSeconds(target, riderLat, riderLng);
        }
        if (target.getStatus() == OrderStatus.DELIVERED || target.getStatus() == OrderStatus.CANCELLED) {
            return 0L;
        }
        double speedKmPerSec = Math.max(1.0, properties.eta().speedKmh()) / 3600.0;
        double curLat = riderLat;
        double curLng = riderLng;
        double totalKm = 0.0;

        boolean targetNeedsPickup = target.getStatus() != OrderStatus.PICKED_UP;
        boolean otherNeedsPickup = coAssigned.getStatus() != OrderStatus.PICKED_UP;

        // Pickups nearest-first
        while (targetNeedsPickup || otherNeedsPickup) {
            double dTarget = targetNeedsPickup
                    ? GeoMath.haversineKm(curLat, curLng, target.getPickupLat(), target.getPickupLng())
                    : Double.MAX_VALUE;
            double dOther = otherNeedsPickup
                    ? GeoMath.haversineKm(curLat, curLng, coAssigned.getPickupLat(), coAssigned.getPickupLng())
                    : Double.MAX_VALUE;
            if (dTarget <= dOther) {
                totalKm += dTarget;
                curLat = target.getPickupLat();
                curLng = target.getPickupLng();
                targetNeedsPickup = false;
            } else {
                totalKm += dOther;
                curLat = coAssigned.getPickupLat();
                curLng = coAssigned.getPickupLng();
                otherNeedsPickup = false;
            }
        }

        // Drops nearest-first until target is dropped
        double dTargetDrop = GeoMath.haversineKm(curLat, curLng, target.getDropLat(), target.getDropLng());
        double dOtherDrop = GeoMath.haversineKm(curLat, curLng, coAssigned.getDropLat(), coAssigned.getDropLng());
        if (dOtherDrop < dTargetDrop) {
            totalKm += dOtherDrop;
            totalKm += GeoMath.haversineKm(coAssigned.getDropLat(), coAssigned.getDropLng(), target.getDropLat(), target.getDropLng());
        } else {
            totalKm += dTargetDrop;
        }

        long prepBuffer = (target.getStatus() == OrderStatus.PLACED || target.getStatus() == OrderStatus.ACCEPTED)
                ? properties.eta().prepBufferSeconds()
                : 0L;
        return Math.max(0L, prepBuffer + Math.round(totalKm / speedKmPerSec));
    }
}
