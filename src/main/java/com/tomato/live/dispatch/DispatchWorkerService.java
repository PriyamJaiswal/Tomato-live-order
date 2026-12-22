package com.tomato.live.dispatch;

import com.tomato.live.config.TomatoProperties;
import com.tomato.live.domain.DispatchOffer;
import com.tomato.live.domain.DispatchOfferRepository;
import com.tomato.live.domain.OfferStatus;
import com.tomato.live.domain.Order;
import com.tomato.live.domain.OrderEvent;
import com.tomato.live.domain.OrderEventRepository;
import com.tomato.live.domain.OrderEventType;
import com.tomato.live.domain.OrderRepository;
import com.tomato.live.domain.OrderStatus;
import com.tomato.live.order.OrderService;
import com.tomato.live.rider.RiderLocationService;
import com.tomato.live.tracking.GeoMath;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.data.geo.Circle;
import org.springframework.data.geo.Distance;
import org.springframework.data.geo.GeoResult;
import org.springframework.data.geo.GeoResults;
import org.springframework.data.geo.Point;
import org.springframework.data.redis.connection.RedisGeoCommands;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;

import java.sql.Timestamp;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;

@Service
public class DispatchWorkerService {
    private static final Logger log = LoggerFactory.getLogger(DispatchWorkerService.class);
    private static final double[] SEARCH_RINGS_KM = {3.0, 7.0, 15.0};
    private static final int BATCH_SIZE = 20;

    private final TomatoProperties properties;
    private final JdbcTemplate jdbcTemplate;
    private final TransactionTemplate transactionTemplate;
    private final OrderRepository orderRepository;
    private final DispatchOfferRepository offerRepository;
    private final OrderEventRepository orderEventRepository;
    private final StringRedisTemplate redisTemplate;
    private final SurgeService surgeService;
    private final RouteBatchingService batchingService;

    public DispatchWorkerService(
            TomatoProperties properties,
            JdbcTemplate jdbcTemplate,
            TransactionTemplate transactionTemplate,
            OrderRepository orderRepository,
            DispatchOfferRepository offerRepository,
            OrderEventRepository orderEventRepository,
            StringRedisTemplate redisTemplate,
            SurgeService surgeService,
            RouteBatchingService batchingService
    ) {
        this.properties = properties;
        this.jdbcTemplate = jdbcTemplate;
        this.transactionTemplate = transactionTemplate;
        this.orderRepository = orderRepository;
        this.offerRepository = offerRepository;
        this.orderEventRepository = orderEventRepository;
        this.redisTemplate = redisTemplate;
        this.surgeService = surgeService;
        this.batchingService = batchingService;
    }

    @Scheduled(fixedDelayString = "${tomato.dispatch.poll-interval-ms:500}")
    public void pollAndDispatch() {
        for (int i = 0; i < BATCH_SIZE; i++) {
            Boolean processed = transactionTemplate.execute(status -> dispatchOneOrder());
            if (!Boolean.TRUE.equals(processed)) {
                break;
            }
        }
    }

    /**
     * Triggered by Redis dispatch:nudge Pub/Sub for sub-second wakeup.
     */
    public void onNudge() {
        try {
            pollAndDispatch();
        } catch (Exception e) {
            log.warn("Dispatch nudge handling failed", e);
        }
    }

    boolean dispatchOneOrder() {
        List<UUID> orderIds = jdbcTemplate.query(
                """
                SELECT id
                FROM orders
                WHERE status = 'READY'
                  AND assigned_rider_id IS NULL
                  AND (next_dispatch_at IS NULL OR next_dispatch_at <= clock_timestamp())
                  AND NOT EXISTS (
                      SELECT 1 FROM dispatch_offers o
                      WHERE o.order_id = orders.id AND o.status IN ('PENDING', 'ACCEPTED')
                  )
                ORDER BY COALESCE(next_dispatch_at, ready_at), ready_at
                LIMIT 1
                FOR NO KEY UPDATE SKIP LOCKED
                """,
                (rs, rowNum) -> UUID.fromString(rs.getString("id"))
        );

        if (orderIds.isEmpty()) {
            return false;
        }

        UUID orderId = orderIds.get(0);
        Order order = orderRepository.findById(orderId).orElse(null);
        if (order == null || order.getStatus() != OrderStatus.READY || order.getAssignedRiderId() != null) {
            return false;
        }

        Set<UUID> cooledDownRiders = findRecentlyExpiredRiders(orderId, properties.dispatch().cooldownSeconds());
        SelectionResult selection = selectCandidateRider(order, cooledDownRiders);

        if (selection == null) {
            // Back off slightly so we don't spin on an order with zero nearby riders
            jdbcTemplate.update(
                    """
                    UPDATE orders
                    SET dispatch_attempts = dispatch_attempts + 1,
                        next_dispatch_at = clock_timestamp() + interval '5 seconds',
                        needs_ops_attention = (dispatch_attempts + 1 >= 5)
                    WHERE id = ?
                    """,
                    orderId
            );
            return true;
        }

        UUID selectedRiderId = selection.riderId();
        int timeoutSec = properties.dispatch().offerTimeoutSeconds();
        UUID offerId = UUID.randomUUID();
        int attemptNo = order.getDispatchAttempts() + 1;

        // Compute expires_at using Postgres clock_timestamp()
        Timestamp expiresAtTs = jdbcTemplate.queryForObject(
                """
                INSERT INTO dispatch_offers (id, order_id, rider_id, status, attempt_no, expires_at, created_at)
                VALUES (?, ?, ?, 'PENDING', ?, clock_timestamp() + (? || ' seconds')::interval, clock_timestamp())
                RETURNING expires_at
                """,
                Timestamp.class,
                offerId, orderId, selectedRiderId, attemptNo, timeoutSec
        );

        jdbcTemplate.update(
                """
                UPDATE orders
                SET dispatch_attempts = ?,
                    next_dispatch_at = ?
                WHERE id = ?
                """,
                attemptNo, expiresAtTs, orderId
        );

        String metadata = selection.batchedWithOrderId() == null
                ? "{\"offer_id\":\"" + offerId + "\",\"rider_id\":\"" + selectedRiderId + "\"}"
                : "{\"offer_id\":\"" + offerId + "\",\"rider_id\":\"" + selectedRiderId
                        + "\",\"batched_with_order_id\":\"" + selection.batchedWithOrderId() + "\"}";

        OrderEvent event = new OrderEvent();
        event.setOrderId(orderId);
        event.setEventType(OrderEventType.OFFER_CREATED);
        event.setFromStatus(OrderStatus.READY.name());
        event.setToStatus(OrderStatus.READY.name());
        event.setMetadata(metadata);
        event.setCreatedAt(Instant.now());
        orderEventRepository.save(event);

        return true;
    }

    private record Candidate(UUID riderId, double distanceKm, int activeOrderCount, int capacity, double lat, double lng) {}
    private record SelectionResult(UUID riderId, UUID batchedWithOrderId) {}

    private SelectionResult selectCandidateRider(Order order, Set<UUID> cooledDownRiders) {
        boolean surgeMode = properties.flags().surgeDispatchEnabled();
        boolean batchingMode = properties.flags().batchingEnabled();
        double surgeFactor = surgeMode ? surgeService.getSurgeFactor(order.getPickupLat(), order.getPickupLng()) : 1.0;

        // Try Redis GEO expanding rings: 3 -> 7 -> 15 km
        for (double radiusKm : SEARCH_RINGS_KM) {
            List<Candidate> geoCandidates = queryRedisGeoCandidates(order.getPickupLat(), order.getPickupLng(), radiusKm);
            SelectionResult pick = pickBest(order, geoCandidates, cooledDownRiders, radiusKm, surgeMode, surgeFactor, batchingMode);
            if (pick != null) {
                return pick;
            }
        }
        // Fallback to PostgreSQL Haversine query when Redis GEO is empty or unavailable
        List<Candidate> dbCandidates = queryPostgresFallbackCandidates(order.getPickupLat(), order.getPickupLng(), 15.0);
        SelectionResult pick = pickBest(order, dbCandidates, cooledDownRiders, 15.0, surgeMode, surgeFactor, batchingMode);
        if (pick != null) {
            return pick;
        }
        // Final fallback: allow cooled-down riders if no other eligible rider is in range
        if (!cooledDownRiders.isEmpty()) {
            return pickBest(order, dbCandidates, Set.of(), 15.0, surgeMode, surgeFactor, batchingMode);
        }
        return null;
    }

    private SelectionResult pickBest(
            Order targetOrder,
            List<Candidate> candidates,
            Set<UUID> excluded,
            double radiusKm,
            boolean surgeMode,
            double surgeFactor,
            boolean batchingMode
    ) {
        List<Candidate> eligible = candidates.stream()
                .filter(c -> !excluded.contains(c.riderId()))
                .toList();
        if (eligible.isEmpty()) {
            return null;
        }

        Comparator<Candidate> comparator = surgeMode
                ? Comparator.comparingDouble((Candidate c) -> c.distanceKm() + (c.activeOrderCount() * 1.5 * surgeFactor))
                        .thenComparingInt(Candidate::activeOrderCount)
                        .thenComparingDouble(Candidate::distanceKm)
                : Comparator.comparingDouble(Candidate::distanceKm)
                        .thenComparingInt(Candidate::activeOrderCount);

        // When batching is enabled, prefer idle riders in the 3 km ring unless surge_factor >= 2.0
        boolean allowImmediateBatch = surgeMode && surgeFactor >= 2.0;
        List<Candidate> idleInRing = eligible.stream().filter(c -> c.activeOrderCount() == 0).toList();

        if (!batchingMode) {
            return eligible.stream()
                    .min(comparator)
                    .map(c -> new SelectionResult(c.riderId(), null))
                    .orElse(null);
        }

        if (!allowImmediateBatch && radiusKm <= 3.0 && !idleInRing.isEmpty()) {
            return idleInRing.stream()
                    .min(comparator)
                    .map(c -> new SelectionResult(c.riderId(), null))
                    .orElse(null);
        }

        Candidate bestCandidate = null;
        UUID bestBatchOrderId = null;
        double bestScore = Double.MAX_VALUE;

        for (Candidate c : eligible) {
            UUID batchedWith = null;
            if (c.activeOrderCount() == 1) {
                if (c.capacity() < 2) {
                    continue;
                }
                List<Order> active = findActiveOrdersForRider(c.riderId());
                if (active.size() != 1) {
                    continue;
                }
                RouteBatchingService.BatchEvaluation eval = batchingService.evaluate(active.get(0), targetOrder, c.lat(), c.lng());
                if (!eval.eligible()) {
                    continue;
                }
                if (!allowImmediateBatch && radiusKm <= 3.0 && !idleInRing.isEmpty()
                        && eval.detourKm() >= RouteBatchingService.IMMEDIATE_BATCH_DETOUR_KM) {
                    continue;
                }
                batchedWith = eval.existingOrderId();
            } else if (c.activeOrderCount() > 1) {
                // Batching caps strictly at 2 concurrent orders
                continue;
            }

            double score = surgeMode
                    ? c.distanceKm() + (c.activeOrderCount() * 1.5 * surgeFactor)
                    : c.distanceKm();
            if (score < bestScore) {
                bestScore = score;
                bestCandidate = c;
                bestBatchOrderId = batchedWith;
            }
        }

        return bestCandidate == null ? null : new SelectionResult(bestCandidate.riderId(), bestBatchOrderId);
    }

    private List<Order> findActiveOrdersForRider(UUID riderId) {
        List<UUID> ids = jdbcTemplate.query(
                "SELECT id FROM orders WHERE assigned_rider_id = ? AND status IN ('READY', 'PICKED_UP')",
                (rs, rowNum) -> UUID.fromString(rs.getString("id")),
                riderId
        );
        return ids.stream().map(id -> orderRepository.findById(id).orElse(null))
                .filter(java.util.Objects::nonNull)
                .toList();
    }

    private List<Candidate> queryRedisGeoCandidates(double lat, double lng, double radiusKm) {
        try {
            GeoResults<RedisGeoCommands.GeoLocation<String>> results = redisTemplate.opsForGeo().radius(
                    RiderLocationService.RIDERS_GEO_KEY,
                    new Circle(new Point(lng, lat), new Distance(radiusKm, RedisGeoCommands.DistanceUnit.KILOMETERS)),
                    RedisGeoCommands.GeoRadiusCommandArgs.newGeoRadiusArgs().includeDistance().sortAscending().limit(50)
            );
            if (results == null || results.getContent().isEmpty()) {
                return List.of();
            }

            List<UUID> ids = new ArrayList<>();
            java.util.Map<UUID, Double> distanceById = new java.util.HashMap<>();
            for (GeoResult<RedisGeoCommands.GeoLocation<String>> r : results.getContent()) {
                UUID id = UUID.fromString(r.getContent().getName());
                ids.add(id);
                distanceById.put(id, r.getDistance().getValue());
            }

            return jdbcTemplate.query(
                    """
                    SELECT id, active_order_count, capacity, last_lat, last_lng
                    FROM riders
                    WHERE id = ANY(?)
                      AND is_online = TRUE
                      AND active_order_count < capacity
                    """,
                    (rs, rowNum) -> {
                        UUID id = UUID.fromString(rs.getString("id"));
                        return new Candidate(
                                id,
                                distanceById.getOrDefault(id, Double.MAX_VALUE),
                                rs.getInt("active_order_count"),
                                rs.getInt("capacity"),
                                rs.getDouble("last_lat"),
                                rs.getDouble("last_lng")
                        );
                    },
                    (Object) ids.toArray(UUID[]::new)
            );
        } catch (Exception e) {
            log.debug("Redis GEO search unavailable, falling back to Postgres: {}", e.getMessage());
            return List.of();
        }
    }

    private List<Candidate> queryPostgresFallbackCandidates(double pickupLat, double pickupLng, double maxKm) {
        List<Candidate> rows = jdbcTemplate.query(
                """
                SELECT id, last_lat, last_lng, active_order_count, capacity
                FROM riders
                WHERE is_online = TRUE
                  AND active_order_count < capacity
                  AND last_lat IS NOT NULL AND last_lng IS NOT NULL
                """,
                (rs, rowNum) -> {
                    UUID id = UUID.fromString(rs.getString("id"));
                    double lat = rs.getDouble("last_lat");
                    double lng = rs.getDouble("last_lng");
                    double dist = GeoMath.haversineKm(pickupLat, pickupLng, lat, lng);
                    return new Candidate(id, dist, rs.getInt("active_order_count"), rs.getInt("capacity"), lat, lng);
                }
        );
        return rows.stream().filter(c -> c.distanceKm() <= maxKm).toList();
    }

    private Set<UUID> findRecentlyExpiredRiders(UUID orderId, int cooldownSeconds) {
        List<UUID> rows = jdbcTemplate.query(
                """
                SELECT DISTINCT rider_id
                FROM dispatch_offers
                WHERE order_id = ?
                  AND status = 'EXPIRED'
                  AND created_at >= clock_timestamp() - (? || ' seconds')::interval
                """,
                (rs, rowNum) -> UUID.fromString(rs.getString("rider_id")),
                orderId, cooldownSeconds
        );
        return new HashSet<>(rows);
    }

    @Scheduled(fixedDelayString = "${tomato.dispatch.sweeper-interval-ms:1000}")
    public void sweepExpiredOffers() {
        List<UUID> expiredOfferIds = jdbcTemplate.query(
                """
                SELECT o.id
                FROM dispatch_offers o
                WHERE o.status = 'PENDING' AND o.expires_at <= clock_timestamp()
                ORDER BY o.expires_at
                LIMIT 50
                """,
                (rs, rowNum) -> UUID.fromString(rs.getString("id"))
        );

        boolean nudgedAny = false;
        for (UUID offerId : expiredOfferIds) {
            Boolean expired = transactionTemplate.execute(status -> expireSingleOffer(offerId));
            if (Boolean.TRUE.equals(expired)) {
                nudgedAny = true;
            }
        }
        if (nudgedAny) {
            try {
                redisTemplate.convertAndSend(OrderService.DISPATCH_NUDGE_CHANNEL, "sweep");
            } catch (Exception e) {
                log.debug("Failed to publish dispatch:nudge after expiry sweep", e);
            }
        }
    }

    private boolean expireSingleOffer(UUID offerId) {
        // Look up order_id first so we lock in strict global order: orders -> dispatch_offers
        List<UUID> orderIds = jdbcTemplate.query(
                "SELECT order_id FROM dispatch_offers WHERE id = ?",
                (rs, rowNum) -> UUID.fromString(rs.getString("order_id")),
                offerId
        );
        if (orderIds.isEmpty()) {
            return false;
        }
        UUID orderId = orderIds.get(0);
        Order order = orderRepository.findByIdForNoKeyUpdate(orderId).orElse(null);
        DispatchOffer offer = offerRepository.findByIdForNoKeyUpdate(offerId).orElse(null);
        if (order == null || offer == null || offer.getStatus() != OfferStatus.PENDING) {
            return false;
        }

        Boolean isExpired = jdbcTemplate.queryForObject(
                "SELECT expires_at <= clock_timestamp() FROM dispatch_offers WHERE id = ?",
                Boolean.class, offerId
        );
        if (!Boolean.TRUE.equals(isExpired)) {
            return false;
        }

        jdbcTemplate.update(
                "UPDATE dispatch_offers SET status = 'EXPIRED', responded_at = clock_timestamp() WHERE id = ?",
                offerId
        );
        jdbcTemplate.update(
                "UPDATE orders SET next_dispatch_at = clock_timestamp() WHERE id = ? AND status = 'READY' AND assigned_rider_id IS NULL",
                orderId
        );

        OrderEvent event = new OrderEvent();
        event.setOrderId(orderId);
        event.setEventType(OrderEventType.OFFER_EXPIRED);
        event.setFromStatus(order.getStatus().name());
        event.setToStatus(order.getStatus().name());
        event.setMetadata("{\"offer_id\":\"" + offerId + "\",\"rider_id\":\"" + offer.getRiderId() + "\"}");
        event.setCreatedAt(Instant.now());
        orderEventRepository.save(event);
        return true;
    }
}
