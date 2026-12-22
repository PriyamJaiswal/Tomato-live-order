package com.tomato.live.support;

import com.tomato.live.domain.DispatchOfferRepository;
import com.tomato.live.domain.OfferStatus;
import com.tomato.live.domain.Order;
import com.tomato.live.domain.OrderRepository;
import com.tomato.live.domain.OrderStatus;
import com.tomato.live.domain.Rider;
import com.tomato.live.domain.RiderRepository;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Instant;
import java.util.ArrayList;
import java.util.EnumMap;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

/**
 * Deeper DelayReason seam that owns fetching assigned Riders and PENDING DispatchOffers
 * for both single-Order support answers and batched ops delay summaries.
 */
@Service
public class DelayClassificationService {
    private final OrderRepository orderRepository;
    private final RiderRepository riderRepository;
    private final DispatchOfferRepository offerRepository;
    private final JdbcTemplate jdbcTemplate;
    private final DelayClassifier delayClassifier;

    public DelayClassificationService(
            OrderRepository orderRepository,
            RiderRepository riderRepository,
            DispatchOfferRepository offerRepository,
            JdbcTemplate jdbcTemplate,
            DelayClassifier delayClassifier
    ) {
        this.orderRepository = orderRepository;
        this.riderRepository = riderRepository;
        this.offerRepository = offerRepository;
        this.jdbcTemplate = jdbcTemplate;
        this.delayClassifier = delayClassifier;
    }

    @Transactional(readOnly = true)
    public DelayReason classifyOrder(Order order) {
        Rider rider = order.getAssignedRiderId() == null
                ? null
                : riderRepository.findById(order.getAssignedRiderId()).orElse(null);
        boolean hasPendingOffer = !offerRepository
                .findByOrderIdAndStatusIn(order.getId(), List.of(OfferStatus.PENDING))
                .isEmpty();
        return delayClassifier.classify(order, rider, hasPendingOffer, Instant.now());
    }

    @Transactional(readOnly = true)
    public Map<DelayReason, List<String>> classifyActiveOrders() {
        Instant now = Instant.now();
        List<UUID> activeIds = jdbcTemplate.query(
                "SELECT id FROM orders WHERE status NOT IN ('DELIVERED', 'CANCELLED')",
                (rs, rowNum) -> UUID.fromString(rs.getString("id"))
        );
        List<Order> activeOrders = activeIds.isEmpty() ? List.of() : orderRepository.findAllById(activeIds);

        Set<UUID> riderIds = new HashSet<>();
        for (Order o : activeOrders) {
            if (o.getAssignedRiderId() != null) {
                riderIds.add(o.getAssignedRiderId());
            }
        }
        Map<UUID, Rider> ridersById = new HashMap<>();
        if (!riderIds.isEmpty()) {
            for (Rider r : riderRepository.findAllById(riderIds)) {
                ridersById.put(r.getId(), r);
            }
        }

        // Batch-load all orders that currently have an active PENDING offer (fixes NO_RIDER_AVAILABLE drift)
        Set<UUID> ordersWithPendingOffer = new HashSet<>(jdbcTemplate.query(
                "SELECT DISTINCT order_id FROM dispatch_offers WHERE status = 'PENDING'",
                (rs, rowNum) -> UUID.fromString(rs.getString("order_id"))
        ));

        Map<DelayReason, List<String>> grouped = new EnumMap<>(DelayReason.class);
        for (DelayReason r : DelayReason.values()) {
            grouped.put(r, new ArrayList<>());
        }
        for (Order o : activeOrders) {
            if (o.getStatus() == OrderStatus.DELIVERED || o.getStatus() == OrderStatus.CANCELLED) {
                continue;
            }
            Rider rider = o.getAssignedRiderId() == null ? null : ridersById.get(o.getAssignedRiderId());
            boolean hasPendingOffer = ordersWithPendingOffer.contains(o.getId());
            DelayReason reason = delayClassifier.classify(o, rider, hasPendingOffer, now);
            grouped.get(reason).add(o.getId().toString());
        }
        return grouped;
    }
}
