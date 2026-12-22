package com.tomato.live.domain;

import com.tomato.live.auth.CurrentUser;
import org.springframework.stereotype.Component;
import tools.jackson.databind.ObjectMapper;

import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;

/**
 * Single typed owner for constructing and persisting OrderEvent audit rows.
 * Eliminates hand-built JSON string concatenation and diverging appendEvent helpers.
 */
@Component
public class OrderEventWriter {
    private final OrderEventRepository repository;
    private final ObjectMapper objectMapper;

    public OrderEventWriter(OrderEventRepository repository, ObjectMapper objectMapper) {
        this.repository = repository;
        this.objectMapper = objectMapper;
    }

    public void record(
            UUID orderId,
            OrderEventType eventType,
            String fromStatus,
            String toStatus,
            CurrentUser actor,
            Map<String, Object> metadata,
            Instant now
    ) {
        OrderEvent event = new OrderEvent();
        event.setOrderId(orderId);
        event.setEventType(eventType);
        event.setFromStatus(fromStatus);
        event.setToStatus(toStatus);
        event.setActorId(actor == null ? null : actor.id());
        event.setActorRole(actor == null ? null : actor.role().name());
        event.setMetadata(serializeMetadata(metadata));
        event.setCreatedAt(now == null ? Instant.now() : now);
        repository.save(event);
    }

    public void recordOfferEvent(
            UUID orderId,
            OrderEventType eventType,
            OrderStatus status,
            UUID offerId,
            UUID riderId,
            UUID batchedWithOrderId,
            CurrentUser actor,
            Instant now
    ) {
        Map<String, Object> meta = new LinkedHashMap<>();
        if (offerId != null) {
            meta.put("offer_id", offerId.toString());
        }
        if (riderId != null) {
            meta.put("rider_id", riderId.toString());
        }
        if (batchedWithOrderId != null) {
            meta.put("batched_with_order_id", batchedWithOrderId.toString());
        }
        record(orderId, eventType, status.name(), status.name(), actor, meta, now);
    }

    private String serializeMetadata(Map<String, Object> metadata) {
        if (metadata == null || metadata.isEmpty()) {
            return "{}";
        }
        return objectMapper.writeValueAsString(metadata);
    }
}
