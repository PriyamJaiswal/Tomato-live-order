package com.tomato.live.tracking;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Component;
import tools.jackson.databind.ObjectMapper;

import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;

@Component
public class TrackingEventPublisher {
    private static final Logger log = LoggerFactory.getLogger(TrackingEventPublisher.class);
    public static final String CHANNEL_PREFIX = "order:track:";

    private final StringRedisTemplate redisTemplate;
    private final ObjectMapper objectMapper;

    public TrackingEventPublisher(StringRedisTemplate redisTemplate, ObjectMapper objectMapper) {
        this.redisTemplate = redisTemplate;
        this.objectMapper = objectMapper;
    }

    public static String channelFor(UUID orderId) {
        return CHANNEL_PREFIX + orderId;
    }

    public void publishStatus(UUID orderId, String status, long version, UUID riderId, Long etaSeconds) {
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("event", "status");
        payload.put("order_id", orderId.toString());
        payload.put("status", status);
        payload.put("version", version);
        payload.put("assigned_rider_id", riderId == null ? null : riderId.toString());
        payload.put("eta_seconds", etaSeconds);
        payload.put("updated_at", Instant.now().toString());
        send(orderId, payload);
    }

    public void publishLocation(UUID orderId, double lat, double lng, Long etaSeconds, long version) {
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("event", "location");
        payload.put("order_id", orderId.toString());
        payload.put("version", version);
        payload.put("lat", lat);
        payload.put("lng", lng);
        payload.put("eta_seconds", etaSeconds);
        payload.put("updated_at", Instant.now().toString());
        send(orderId, payload);
    }

    private void send(UUID orderId, Map<String, Object> payload) {
        try {
            redisTemplate.convertAndSend(channelFor(orderId), objectMapper.writeValueAsString(payload));
        } catch (Exception e) {
            log.warn("Failed to publish tracking event for order {}", orderId, e);
        }
    }
}
