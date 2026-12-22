package com.tomato.live.dispatch;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import tools.jackson.databind.ObjectMapper;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Computes and caches per-zone demand/supply surge factor (0.02° grid cells, ~2.2 km).
 * Does NOT modify Order.total pricing — used purely for dispatch scoring and ops observability.
 */
@Service
public class SurgeService {
    private static final Logger log = LoggerFactory.getLogger(SurgeService.class);
    public static final double CELL_SIZE_DEG = 0.02;
    private static final String CACHE_PREFIX = "surge:zone:";
    private static final Duration CACHE_TTL = Duration.ofSeconds(10);

    private final JdbcTemplate jdbcTemplate;
    private final StringRedisTemplate redisTemplate;
    private final ObjectMapper objectMapper;

    public SurgeService(JdbcTemplate jdbcTemplate, StringRedisTemplate redisTemplate, ObjectMapper objectMapper) {
        this.jdbcTemplate = jdbcTemplate;
        this.redisTemplate = redisTemplate;
        this.objectMapper = objectMapper;
    }

    public record ZoneSurge(String cell, int demand, int supply, double surge_factor, Instant updated_at) {}

    public static String cellFor(double lat, double lng) {
        long latIdx = Math.round(lat / CELL_SIZE_DEG);
        long lngIdx = Math.round(lng / CELL_SIZE_DEG);
        return latIdx + ":" + lngIdx;
    }

    public static double computeFactor(int demand, int supply) {
        double raw = (double) demand / Math.max(1, supply);
        return Math.max(1.0, Math.min(3.0, raw));
    }

    public double getSurgeFactor(double lat, double lng) {
        String cell = cellFor(lat, lng);
        String cacheKey = CACHE_PREFIX + cell;
        try {
            String cached = redisTemplate.opsForValue().get(cacheKey);
            if (cached != null) {
                return objectMapper.readValue(cached, ZoneSurge.class).surge_factor();
            }
        } catch (Exception e) {
            log.debug("Redis surge cache read failed for cell {}: {}", cell, e.getMessage());
            return 1.0;
        }

        try {
            ZoneSurge computed = computeCellFromDb(cell);
            try {
                redisTemplate.opsForValue().set(cacheKey, objectMapper.writeValueAsString(computed), CACHE_TTL);
            } catch (Exception e) {
                log.debug("Redis surge cache write failed for cell {}: {}", cell, e.getMessage());
            }
            return computed.surge_factor();
        } catch (Exception e) {
            log.warn("Failed to compute surge factor for cell {}, falling back to 1.0", cell, e);
            return 1.0;
        }
    }

    public List<ZoneSurge> summarizeActiveZones() {
        Map<String, Integer> demandByCell = new HashMap<>();
        jdbcTemplate.query(
                "SELECT pickup_lat, pickup_lng FROM orders WHERE status = 'READY' AND assigned_rider_id IS NULL",
                rs -> {
                    String cell = cellFor(rs.getDouble("pickup_lat"), rs.getDouble("pickup_lng"));
                    demandByCell.merge(cell, 1, Integer::sum);
                }
        );

        Map<String, Integer> supplyByCell = new HashMap<>();
        jdbcTemplate.query(
                """
                SELECT last_lat, last_lng FROM riders
                WHERE is_online = TRUE AND active_order_count < capacity
                  AND last_lat IS NOT NULL AND last_lng IS NOT NULL
                """,
                rs -> {
                    String cell = cellFor(rs.getDouble("last_lat"), rs.getDouble("last_lng"));
                    supplyByCell.merge(cell, 1, Integer::sum);
                }
        );

        Set<String> allCells = new HashSet<>();
        allCells.addAll(demandByCell.keySet());
        allCells.addAll(supplyByCell.keySet());

        Instant now = Instant.now();
        List<ZoneSurge> zones = new ArrayList<>();
        for (String cell : allCells) {
            int demand = demandByCell.getOrDefault(cell, 0);
            int supply = supplyByCell.getOrDefault(cell, 0);
            zones.add(new ZoneSurge(cell, demand, supply, computeFactor(demand, supply), now));
        }
        zones.sort((a, b) -> Double.compare(b.surge_factor(), a.surge_factor()));
        return zones;
    }

    private ZoneSurge computeCellFromDb(String targetCell) {
        int[] demand = {0};
        jdbcTemplate.query(
                "SELECT pickup_lat, pickup_lng FROM orders WHERE status = 'READY' AND assigned_rider_id IS NULL",
                rs -> {
                    if (targetCell.equals(cellFor(rs.getDouble("pickup_lat"), rs.getDouble("pickup_lng")))) {
                        demand[0]++;
                    }
                }
        );

        int[] supply = {0};
        jdbcTemplate.query(
                """
                SELECT last_lat, last_lng FROM riders
                WHERE is_online = TRUE AND active_order_count < capacity
                  AND last_lat IS NOT NULL AND last_lng IS NOT NULL
                """,
                rs -> {
                    if (targetCell.equals(cellFor(rs.getDouble("last_lat"), rs.getDouble("last_lng")))) {
                        supply[0]++;
                    }
                }
        );

        return new ZoneSurge(targetCell, demand[0], supply[0], computeFactor(demand[0], supply[0]), Instant.now());
    }
}
