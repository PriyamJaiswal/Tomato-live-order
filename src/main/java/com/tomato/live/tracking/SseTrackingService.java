package com.tomato.live.tracking;

import com.tomato.live.auth.CurrentUser;
import com.tomato.live.common.ApiException;
import com.tomato.live.domain.Order;
import com.tomato.live.domain.OrderRepository;
import com.tomato.live.domain.Rider;
import com.tomato.live.domain.RiderRepository;
import com.tomato.live.order.OrderStateMachine;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.data.redis.connection.MessageListener;
import org.springframework.data.redis.listener.ChannelTopic;
import org.springframework.data.redis.listener.RedisMessageListenerContainer;
import org.springframework.http.HttpStatus;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.locks.ReentrantLock;

@Service
public class SseTrackingService {
    private static final Logger log = LoggerFactory.getLogger(SseTrackingService.class);

    private final OrderRepository orderRepository;
    private final RiderRepository riderRepository;
    private final EtaCalculator etaCalculator;
    private final RedisMessageListenerContainer listenerContainer;
    private final ObjectMapper objectMapper;
    private final Set<EmitterHandle> activeHandles = ConcurrentHashMap.newKeySet();

    public SseTrackingService(
            OrderRepository orderRepository,
            RiderRepository riderRepository,
            EtaCalculator etaCalculator,
            RedisMessageListenerContainer listenerContainer,
            ObjectMapper objectMapper
    ) {
        this.orderRepository = orderRepository;
        this.riderRepository = riderRepository;
        this.etaCalculator = etaCalculator;
        this.listenerContainer = listenerContainer;
        this.objectMapper = objectMapper;
    }

    public SseEmitter subscribe(CurrentUser actor, UUID orderId) {
        // Authorize and verify existence before subscribing to Redis
        Order authCheck = orderRepository.findById(orderId)
                .orElseThrow(() -> new ApiException(HttpStatus.NOT_FOUND, "ORDER_NOT_FOUND", "Order not found"));
        OrderStateMachine.checkReadAccess(authCheck, actor);

        SseEmitter emitter = new SseEmitter(0L);
        EmitterHandle handle = new EmitterHandle(orderId, emitter);
        ChannelTopic topic = new ChannelTopic(TrackingEventPublisher.channelFor(orderId));

        // 1. Subscribe FIRST and buffer incoming messages during snapshot read
        MessageListener listener = (message, pattern) -> {
            String raw = new String(message.getBody(), StandardCharsets.UTF_8);
            handle.onRedisMessage(raw);
        };
        listenerContainer.addMessageListener(listener, topic);
        activeHandles.add(handle);

        Runnable cleanup = () -> {
            activeHandles.remove(handle);
            listenerContainer.removeMessageListener(listener, topic);
            handle.markClosed();
        };
        emitter.onCompletion(cleanup);
        emitter.onTimeout(() -> {
            cleanup.run();
            emitter.complete();
        });
        emitter.onError(ex -> cleanup.run());

        try {
            // 2. Read fresh snapshot (releases JDBC connection immediately — no @Transactional held)
            Order snapshotOrder = orderRepository.findById(orderId)
                    .orElseThrow(() -> new ApiException(HttpStatus.NOT_FOUND, "ORDER_NOT_FOUND", "Order not found"));
            Double riderLat = null;
            Double riderLng = null;
            if (snapshotOrder.getAssignedRiderId() != null) {
                Rider rider = riderRepository.findById(snapshotOrder.getAssignedRiderId()).orElse(null);
                if (rider != null) {
                    riderLat = rider.getLastLat();
                    riderLng = rider.getLastLng();
                }
            }
            Long eta = etaCalculator.computeEtaSeconds(snapshotOrder, riderLat, riderLng);

            Map<String, Object> snapshot = new LinkedHashMap<>();
            snapshot.put("order_id", snapshotOrder.getId().toString());
            snapshot.put("status", snapshotOrder.getStatus().name());
            snapshot.put("version", snapshotOrder.getVersion());
            snapshot.put("assigned_rider_id", snapshotOrder.getAssignedRiderId() == null ? null : snapshotOrder.getAssignedRiderId().toString());
            snapshot.put("lat", riderLat);
            snapshot.put("lng", riderLng);
            snapshot.put("eta_seconds", eta);

            // 3. Emit snapshot, drain buffered events with version > snapshot.version, then go live
            handle.sendSnapshotAndDrainBuffer(snapshotOrder.getVersion(), objectMapper.writeValueAsString(snapshot));
        } catch (Exception e) {
            cleanup.run();
            emitter.completeWithError(e);
        }

        return emitter;
    }

    @Scheduled(fixedDelayString = "${tomato.sse.keepalive-interval-ms:15000}")
    public void sendKeepAlives() {
        for (EmitterHandle handle : activeHandles) {
            handle.sendKeepAlive();
        }
    }

    /**
     * Thread-safe SSE wrapper using a ReentrantLock and a latest-pending location slot
     * so slow clients never block Redis Pub/Sub publisher threads.
     */
    final class EmitterHandle {
        private final UUID orderId;
        private final SseEmitter emitter;
        private final ReentrantLock lock = new ReentrantLock();
        private final List<String> buffer = new ArrayList<>();
        private boolean snapshotSent = false;
        private volatile boolean closed = false;
        private String pendingLocationJson = null;

        EmitterHandle(UUID orderId, SseEmitter emitter) {
            this.orderId = orderId;
            this.emitter = emitter;
        }

        void onRedisMessage(String rawJson) {
            if (closed) {
                return;
            }
            if (!lock.tryLock()) {
                // If another thread is currently flushing a location event, keep only the latest
                synchronized (this) {
                    if (rawJson.contains("\"event\":\"location\"")) {
                        pendingLocationJson = rawJson;
                    }
                }
                return;
            }
            try {
                if (closed) {
                    return;
                }
                if (!snapshotSent) {
                    buffer.add(rawJson);
                    return;
                }
                dispatchMessage(rawJson);
                drainPendingLocation();
            } finally {
                lock.unlock();
            }
        }

        void sendSnapshotAndDrainBuffer(long snapshotVersion, String snapshotJson) throws IOException {
            lock.lock();
            try {
                if (closed) {
                    return;
                }
                emitter.send(SseEmitter.event().name("snapshot").data(snapshotJson));
                snapshotSent = true;
                for (String buffered : buffer) {
                    if (shouldEmitAfterSnapshot(buffered, snapshotVersion)) {
                        dispatchMessage(buffered);
                    }
                }
                buffer.clear();
                drainPendingLocation();
            } finally {
                lock.unlock();
            }
        }

        void sendKeepAlive() {
            if (closed || !lock.tryLock()) {
                return;
            }
            try {
                if (!closed && snapshotSent) {
                    emitter.send(SseEmitter.event().comment("keep-alive"));
                }
            } catch (Exception e) {
                closed = true;
                activeHandles.remove(this);
                try {
                    emitter.complete();
                } catch (Exception ignored) {
                }
            } finally {
                lock.unlock();
            }
        }

        void markClosed() {
            closed = true;
        }

        private void drainPendingLocation() {
            while (!closed) {
                String next;
                synchronized (this) {
                    next = pendingLocationJson;
                    pendingLocationJson = null;
                }
                if (next == null) {
                    return;
                }
                dispatchMessage(next);
            }
        }

        private boolean shouldEmitAfterSnapshot(String rawJson, long snapshotVersion) {
            try {
                JsonNode node = objectMapper.readTree(rawJson);
                long version = node.path("version").asLong(0L);
                String event = node.path("event").asString("status");
                if ("location".equals(event)) {
                    return version >= snapshotVersion;
                }
                return version > snapshotVersion;
            } catch (Exception e) {
                return false;
            }
        }

        private void dispatchMessage(String rawJson) {
            try {
                JsonNode node = objectMapper.readTree(rawJson);
                String eventName = node.path("event").asString("status");
                emitter.send(SseEmitter.event().name(eventName).data(rawJson));
            } catch (Exception e) {
                log.debug("Closing SSE emitter for order {} after write error: {}", orderId, e.getMessage());
                closed = true;
                activeHandles.remove(this);
                try {
                    emitter.complete();
                } catch (Exception ignored) {
                }
            }
        }
    }
}
