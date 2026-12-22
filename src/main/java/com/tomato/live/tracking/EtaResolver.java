package com.tomato.live.tracking;

import com.tomato.live.config.TomatoProperties;
import com.tomato.live.domain.Order;
import com.tomato.live.domain.OrderRepository;
import com.tomato.live.domain.Rider;
import com.tomato.live.domain.RiderRepository;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

import java.util.List;
import java.util.UUID;

/**
 * Deeper ETA module that owns Rider coordinate lookup and co-assigned Order resolution
 * so all 5 live callers automatically get batched ETA when BATCHING_ENABLED=true.
 */
@Service
public class EtaResolver {
    private final TomatoProperties properties;
    private final EtaCalculator etaCalculator;
    private final RiderRepository riderRepository;
    private final OrderRepository orderRepository;
    private final JdbcTemplate jdbcTemplate;

    public EtaResolver(
            TomatoProperties properties,
            EtaCalculator etaCalculator,
            RiderRepository riderRepository,
            OrderRepository orderRepository,
            JdbcTemplate jdbcTemplate
    ) {
        this.properties = properties;
        this.etaCalculator = etaCalculator;
        this.riderRepository = riderRepository;
        this.orderRepository = orderRepository;
        this.jdbcTemplate = jdbcTemplate;
    }

    public Long resolveEta(Order order) {
        Rider rider = order.getAssignedRiderId() == null
                ? null
                : riderRepository.findById(order.getAssignedRiderId()).orElse(null);
        Double lat = rider == null ? null : rider.getLastLat();
        Double lng = rider == null ? null : rider.getLastLng();
        return resolveEtaWithCoords(order, lat, lng);
    }

    public Long resolveEtaWithCoords(Order order, Double riderLat, Double riderLng) {
        if (properties.flags().batchingEnabled()
                && order.getAssignedRiderId() != null
                && riderLat != null
                && riderLng != null) {
            Order coAssigned = findCoAssignedOrder(order.getAssignedRiderId(), order.getId());
            if (coAssigned != null) {
                return etaCalculator.computeBatchedEtaSeconds(order, coAssigned, riderLat, riderLng);
            }
        }
        return etaCalculator.computeEtaSeconds(order, riderLat, riderLng);
    }

    private Order findCoAssignedOrder(UUID riderId, UUID currentOrderId) {
        List<UUID> otherIds = jdbcTemplate.query(
                "SELECT id FROM orders WHERE assigned_rider_id = ? AND id <> ? AND status IN ('READY', 'PICKED_UP') LIMIT 1",
                (rs, rowNum) -> UUID.fromString(rs.getString("id")),
                riderId, currentOrderId
        );
        if (otherIds.isEmpty()) {
            return null;
        }
        return orderRepository.findById(otherIds.get(0)).orElse(null);
    }
}
