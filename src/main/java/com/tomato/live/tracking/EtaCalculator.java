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
}
