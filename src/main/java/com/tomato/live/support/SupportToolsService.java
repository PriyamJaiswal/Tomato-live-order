package com.tomato.live.support;

import com.tomato.live.domain.DispatchOfferRepository;
import com.tomato.live.domain.OfferStatus;
import com.tomato.live.domain.Order;
import com.tomato.live.domain.OrderEvent;
import com.tomato.live.domain.OrderEventRepository;
import com.tomato.live.domain.Rider;
import com.tomato.live.domain.RiderRepository;
import com.tomato.live.tracking.EtaCalculator;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * Exposes the 4 exact read-only internal tools for AI Support (M7).
 */
@Service
public class SupportToolsService {
    private final OrderEventRepository orderEventRepository;
    private final RiderRepository riderRepository;
    private final DispatchOfferRepository offerRepository;
    private final EtaCalculator etaCalculator;
    private final DelayClassifier delayClassifier;

    public SupportToolsService(
            OrderEventRepository orderEventRepository,
            RiderRepository riderRepository,
            DispatchOfferRepository offerRepository,
            EtaCalculator etaCalculator,
            DelayClassifier delayClassifier
    ) {
        this.orderEventRepository = orderEventRepository;
        this.riderRepository = riderRepository;
        this.offerRepository = offerRepository;
        this.etaCalculator = etaCalculator;
        this.delayClassifier = delayClassifier;
    }

    @Transactional(readOnly = true)
    public Map<String, Object> getOrderSnapshot(Order order) {
        Map<String, Object> snap = new LinkedHashMap<>();
        snap.put("order_id", order.getId().toString());
        snap.put("status", order.getStatus().name());
        snap.put("payment_status", order.getPaymentStatus().name());
        snap.put("total", order.getTotal().toPlainString());
        snap.put("assigned_rider_id", order.getAssignedRiderId() == null ? null : order.getAssignedRiderId().toString());
        snap.put("version", order.getVersion());
        snap.put("dispatch_attempts", order.getDispatchAttempts());
        snap.put("placed_at", order.getPlacedAt());
        snap.put("accepted_at", order.getAcceptedAt());
        snap.put("ready_at", order.getReadyAt());
        snap.put("picked_up_at", order.getPickedUpAt());
        snap.put("delivered_at", order.getDeliveredAt());
        snap.put("cancelled_at", order.getCancelledAt());
        return snap;
    }

    @Transactional(readOnly = true)
    public List<Map<String, Object>> getOrderTimeline(UUID orderId) {
        List<OrderEvent> events = orderEventRepository.findByOrderIdOrderByCreatedAtAscIdAsc(orderId);
        return events.stream().map(e -> {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("event_type", e.getEventType().name());
            m.put("from_status", e.getFromStatus());
            m.put("to_status", e.getToStatus());
            m.put("created_at", e.getCreatedAt().toString());
            return m;
        }).toList();
    }

    @Transactional(readOnly = true)
    public Map<String, Object> getLiveTracking(Order order) {
        Rider rider = order.getAssignedRiderId() == null
                ? null
                : riderRepository.findById(order.getAssignedRiderId()).orElse(null);
        Double lat = rider == null ? null : rider.getLastLat();
        Double lng = rider == null ? null : rider.getLastLng();
        Long eta = etaCalculator.computeEtaSeconds(order, lat, lng);

        Map<String, Object> tracking = new LinkedHashMap<>();
        tracking.put("rider_online", rider != null && rider.isOnline());
        tracking.put("lat", lat);
        tracking.put("lng", lng);
        tracking.put("last_ping_at", rider == null || rider.getLastPingAt() == null ? null : rider.getLastPingAt().toString());
        tracking.put("eta_seconds", eta);
        return tracking;
    }

    @Transactional(readOnly = true)
    public DelayReason classifyDelay(Order order) {
        Rider rider = order.getAssignedRiderId() == null
                ? null
                : riderRepository.findById(order.getAssignedRiderId()).orElse(null);
        boolean hasPendingOffer = !offerRepository
                .findByOrderIdAndStatusIn(order.getId(), List.of(OfferStatus.PENDING))
                .isEmpty();
        return delayClassifier.classify(order, rider, hasPendingOffer, Instant.now());
    }
}
