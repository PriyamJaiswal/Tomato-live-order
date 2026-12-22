package com.tomato.live.rider;

import com.tomato.live.auth.CurrentUser;
import com.tomato.live.common.ApiException;
import com.tomato.live.common.SharedUtils;
import com.tomato.live.config.TomatoProperties;
import com.tomato.live.domain.Order;
import com.tomato.live.domain.OrderRepository;
import com.tomato.live.domain.OrderStatus;
import com.tomato.live.domain.Rider;
import com.tomato.live.domain.RiderRepository;
import com.tomato.live.domain.Role;
import com.tomato.live.tracking.EtaResolver;
import com.tomato.live.tracking.TrackingEventPublisher;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.data.redis.connection.RedisConnection;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;

import java.nio.charset.StandardCharsets;
import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Set;
import java.util.UUID;

@Service
public class RiderLocationService {
    private static final Logger log = LoggerFactory.getLogger(RiderLocationService.class);

    public static final String RIDERS_GEO_KEY = "riders:geo";
    public static final String RIDERS_LAST_SEEN_KEY = "riders:last_seen";
    private static final String DB_SYNC_PREFIX = "rider:db_sync:";
    private static final String ACTIVE_ORDERS_PREFIX = "rider:active_orders:";

    // Atomic Lua script: pops riders whose last_seen < cutoffMs and removes them from riders:geo.
    private static final DefaultRedisScript<List> OFFLINE_SWEEP_SCRIPT = new DefaultRedisScript<>(
            """
            local cutoff = tonumber(ARGV[1])
            local stale = redis.call('ZRANGEBYSCORE', KEYS[1], '-inf', cutoff)
            if #stale > 0 then
                for i, id in ipairs(stale) do
                    redis.call('ZREM', KEYS[1], id)
                    redis.call('ZREM', KEYS[2], id)
                end
            end
            return stale
            """,
            List.class
    );

    // Startup warm-up using ZADD GT so newer live pings are never overwritten.
    private static final DefaultRedisScript<Long> WARMUP_ZADD_GT_SCRIPT = new DefaultRedisScript<>(
            """
            return redis.call('ZADD', KEYS[1], 'GT', ARGV[1], ARGV[2])
            """,
            Long.class
    );

    private final TomatoProperties properties;
    private final StringRedisTemplate redisTemplate;
    private final RiderRepository riderRepository;
    private final OrderRepository orderRepository;
    private final JdbcTemplate jdbcTemplate;
    private final EtaResolver etaResolver;
    private final TrackingEventPublisher trackingPublisher;

    public RiderLocationService(
            TomatoProperties properties,
            StringRedisTemplate redisTemplate,
            RiderRepository riderRepository,
            OrderRepository orderRepository,
            JdbcTemplate jdbcTemplate,
            EtaResolver etaResolver,
            TrackingEventPublisher trackingPublisher
    ) {
        this.properties = properties;
        this.redisTemplate = redisTemplate;
        this.riderRepository = riderRepository;
        this.orderRepository = orderRepository;
        this.jdbcTemplate = jdbcTemplate;
        this.etaResolver = etaResolver;
        this.trackingPublisher = trackingPublisher;
    }

    public record LocationUpdateRequest(double lat, double lng) {}
    public record LocationUpdateResponse(UUID rider_id, double lat, double lng, boolean db_synced, Instant updated_at) {}

    public LocationUpdateResponse updateLocation(CurrentUser actor, UUID riderId, LocationUpdateRequest req) {
        if (!actor.isAdmin() && (actor.role() != Role.RIDER || !actor.id().equals(riderId))) {
            throw new ApiException(HttpStatus.FORBIDDEN, "FORBIDDEN", "Not authorized to update location for this rider");
        }
        SharedUtils.validateCoords(req.lat(), req.lng());

        Instant now = Instant.now();
        long nowMs = now.toEpochMilli();
        String riderIdStr = riderId.toString();

        // 1. Single pipelined Redis write: GEOADD + ZADD riders:last_seen
        redisTemplate.executePipelined((RedisConnection connection) -> {
            byte[] geoKey = RIDERS_GEO_KEY.getBytes(StandardCharsets.UTF_8);
            byte[] zsetKey = RIDERS_LAST_SEEN_KEY.getBytes(StandardCharsets.UTF_8);
            byte[] member = riderIdStr.getBytes(StandardCharsets.UTF_8);
            connection.geoCommands().geoAdd(geoKey, new org.springframework.data.geo.Point(req.lng(), req.lat()), member);
            connection.zSetCommands().zAdd(zsetKey, nowMs, member);
            return null;
        });

        // 2. Throttled Postgres write: SET rider:db_sync:<id> 1 NX EX 25 (DEL on DB failure)
        String syncKey = DB_SYNC_PREFIX + riderIdStr;
        Boolean acquired = redisTemplate.opsForValue().setIfAbsent(
                syncKey, "1", Duration.ofSeconds(properties.location().dbSyncTtlSeconds())
        );
        boolean dbSynced = false;
        if (Boolean.TRUE.equals(acquired)) {
            try {
                int updated = jdbcTemplate.update(
                        """
                        UPDATE riders
                        SET last_lat = ?, last_lng = ?, last_ping_at = clock_timestamp(), is_online = TRUE
                        WHERE id = ?
                        """,
                        req.lat(), req.lng(), riderId
                );
                if (updated == 0) {
                    redisTemplate.delete(syncKey);
                    throw new ApiException(HttpStatus.NOT_FOUND, "RIDER_NOT_FOUND", "Rider not found");
                }
                dbSynced = true;
            } catch (ApiException e) {
                throw e;
            } catch (Exception e) {
                redisTemplate.delete(syncKey);
                log.warn("Throttled DB location sync failed for rider {}", riderId, e);
            }
        }

        // 3. Fan out live tracking + recomputed ETA to active orders
        publishActiveOrderLocations(riderId, req.lat(), req.lng());

        return new LocationUpdateResponse(riderId, req.lat(), req.lng(), dbSynced, now);
    }

    public void refreshActiveOrdersCache(UUID riderId) {
        String key = ACTIVE_ORDERS_PREFIX + riderId;
        try {
            List<String> activeIds = jdbcTemplate.queryForList(
                    "SELECT id::text FROM orders WHERE assigned_rider_id = ? AND status IN ('READY', 'PICKED_UP')",
                    String.class, riderId
            );
            redisTemplate.delete(key);
            if (!activeIds.isEmpty()) {
                redisTemplate.opsForSet().add(key, activeIds.toArray(String[]::new));
                redisTemplate.expire(key, Duration.ofSeconds(30));
            }
        } catch (Exception e) {
            log.warn("Failed to refresh active orders cache for rider {}", riderId, e);
        }
    }

    private void publishActiveOrderLocations(UUID riderId, double lat, double lng) {
        String key = ACTIVE_ORDERS_PREFIX + riderId;
        Set<String> cachedOrderIds;
        try {
            cachedOrderIds = redisTemplate.opsForSet().members(key);
            if (cachedOrderIds == null || cachedOrderIds.isEmpty()) {
                // Avoid hitting Postgres on every idle rider ping; only refresh if the key is missing
                Boolean exists = redisTemplate.hasKey(key);
                if (Boolean.FALSE.equals(exists)) {
                    List<String> dbIds = jdbcTemplate.queryForList(
                            "SELECT id::text FROM orders WHERE assigned_rider_id = ? AND status IN ('READY', 'PICKED_UP')",
                            String.class, riderId
                    );
                    if (!dbIds.isEmpty()) {
                        redisTemplate.opsForSet().add(key, dbIds.toArray(String[]::new));
                        redisTemplate.expire(key, Duration.ofSeconds(30));
                        cachedOrderIds = Set.copyOf(dbIds);
                    } else {
                        return;
                    }
                } else {
                    return;
                }
            }
        } catch (Exception e) {
            log.debug("Could not read active orders cache for rider {}", riderId, e);
            return;
        }

        for (String orderIdText : cachedOrderIds) {
            try {
                UUID orderId = UUID.fromString(orderIdText);
                Order order = orderRepository.findById(orderId).orElse(null);
                if (order == null || (order.getStatus() != OrderStatus.READY && order.getStatus() != OrderStatus.PICKED_UP)) {
                    redisTemplate.opsForSet().remove(key, orderIdText);
                    continue;
                }
                Long eta = etaResolver.resolveEtaWithCoords(order, lat, lng);
                trackingPublisher.publishLocation(orderId, lat, lng, eta, order.getVersion());
            } catch (Exception e) {
                log.debug("Failed to publish live location for order {}", orderIdText, e);
            }
        }
    }

    @Scheduled(fixedDelayString = "${tomato.location.offline-sweep-interval-ms:5000}")
    public void sweepOfflineRiders() {
        long cutoffMs = Instant.now().toEpochMilli() - (properties.location().offlineThresholdSeconds() * 1000L);
        List<?> staleRaw;
        try {
            staleRaw = redisTemplate.execute(
                    OFFLINE_SWEEP_SCRIPT,
                    List.of(RIDERS_LAST_SEEN_KEY, RIDERS_GEO_KEY),
                    String.valueOf(cutoffMs)
            );
        } catch (Exception e) {
            log.warn("Redis offline sweep failed", e);
            return;
        }
        if (staleRaw == null || staleRaw.isEmpty()) {
            return;
        }

        int thresholdSec = properties.location().offlineThresholdSeconds();
        List<UUID> staleIds = new java.util.ArrayList<>(staleRaw.size());
        for (Object item : staleRaw) {
            try {
                staleIds.add(UUID.fromString(item.toString()));
            } catch (IllegalArgumentException e) {
                log.warn("Ignoring invalid rider ID in offline sweep: {}", item);
            }
        }
        if (staleIds.isEmpty()) {
            return;
        }
        try {
            jdbcTemplate.update(
                    """
                    UPDATE riders
                    SET is_online = FALSE
                    WHERE id = ANY(?)
                      AND is_online = TRUE
                      AND (last_ping_at IS NULL OR last_ping_at < clock_timestamp() - (? || ' seconds')::interval)
                    """,
                    staleIds.toArray(UUID[]::new), thresholdSec
            );
        } catch (Exception e) {
            log.warn("Failed batched offline update in Postgres for {} riders", staleIds.size(), e);
        }
    }

    @EventListener(ApplicationReadyEvent.class)
    public void warmUpFromDatabase() {
        try {
            int thresholdSec = properties.location().offlineThresholdSeconds();
            List<Rider> onlineRiders = jdbcTemplate.query(
                    """
                    SELECT id, last_lat, last_lng, last_ping_at
                    FROM riders
                    WHERE is_online = TRUE
                      AND last_lat IS NOT NULL AND last_lng IS NOT NULL
                      AND last_ping_at IS NOT NULL
                      AND last_ping_at >= clock_timestamp() - (? || ' seconds')::interval
                    """,
                    (rs, rowNum) -> {
                        Rider r = new Rider();
                        r.setId(UUID.fromString(rs.getString("id")));
                        r.setLastLat(rs.getDouble("last_lat"));
                        r.setLastLng(rs.getDouble("last_lng"));
                        Timestamp ts = rs.getTimestamp("last_ping_at");
                        r.setLastPingAt(ts == null ? null : ts.toInstant());
                        return r;
                    },
                    thresholdSec
            );
            for (Rider r : onlineRiders) {
                redisTemplate.opsForGeo().add(
                        RIDERS_GEO_KEY,
                        new org.springframework.data.geo.Point(r.getLastLng(), r.getLastLat()),
                        r.getId().toString()
                );
                redisTemplate.execute(
                        WARMUP_ZADD_GT_SCRIPT,
                        List.of(RIDERS_LAST_SEEN_KEY),
                        String.valueOf(r.getLastPingAt().toEpochMilli()),
                        r.getId().toString()
                );
            }
            if (!onlineRiders.isEmpty()) {
                log.info("Warmed up {} online riders into Redis GEO/ZSET", onlineRiders.size());
            }
        } catch (Exception e) {
            log.warn("Skipping Redis warm-up on startup: {}", e.getMessage());
        }
    }
}
