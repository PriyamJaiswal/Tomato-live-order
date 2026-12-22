package com.tomato.live.order;

import com.tomato.live.auth.CurrentUser;
import com.tomato.live.common.ApiException;
import com.tomato.live.domain.DispatchOffer;
import com.tomato.live.domain.DispatchOfferRepository;
import com.tomato.live.domain.OfferStatus;
import com.tomato.live.domain.Order;
import com.tomato.live.domain.OrderEvent;
import com.tomato.live.domain.OrderEventRepository;
import com.tomato.live.domain.OrderEventType;
import com.tomato.live.domain.OrderRepository;
import com.tomato.live.domain.OrderStatus;
import com.tomato.live.domain.PaymentStatus;
import com.tomato.live.domain.Restaurant;
import com.tomato.live.domain.RestaurantRepository;
import com.tomato.live.domain.Rider;
import com.tomato.live.domain.RiderRepository;
import com.tomato.live.domain.Role;
import com.tomato.live.rider.RiderLocationService;
import com.tomato.live.tracking.EtaCalculator;
import com.tomato.live.tracking.TrackingEventPublisher;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import tools.jackson.databind.ObjectMapper;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.Instant;
import java.util.List;
import java.util.UUID;

@Service
public class OrderService {
    private static final Logger log = LoggerFactory.getLogger(OrderService.class);
    public static final String CREATE_ENDPOINT = "POST /api/orders";
    public static final String DISPATCH_NUDGE_CHANNEL = "dispatch:nudge";

    private final OrderRepository orderRepository;
    private final OrderEventRepository orderEventRepository;
    private final RestaurantRepository restaurantRepository;
    private final DispatchOfferRepository dispatchOfferRepository;
    private final RiderRepository riderRepository;
    private final IdempotencyService idempotencyService;
    private final StringRedisTemplate redisTemplate;
    private final ObjectMapper objectMapper;
    private final EtaCalculator etaCalculator;
    private final TrackingEventPublisher trackingPublisher;
    private final RiderLocationService locationService;

    public OrderService(
            OrderRepository orderRepository,
            OrderEventRepository orderEventRepository,
            RestaurantRepository restaurantRepository,
            DispatchOfferRepository dispatchOfferRepository,
            RiderRepository riderRepository,
            IdempotencyService idempotencyService,
            StringRedisTemplate redisTemplate,
            ObjectMapper objectMapper,
            EtaCalculator etaCalculator,
            TrackingEventPublisher trackingPublisher,
            RiderLocationService locationService
    ) {
        this.orderRepository = orderRepository;
        this.orderEventRepository = orderEventRepository;
        this.restaurantRepository = restaurantRepository;
        this.dispatchOfferRepository = dispatchOfferRepository;
        this.riderRepository = riderRepository;
        this.idempotencyService = idempotencyService;
        this.redisTemplate = redisTemplate;
        this.objectMapper = objectMapper;
        this.etaCalculator = etaCalculator;
        this.trackingPublisher = trackingPublisher;
        this.locationService = locationService;
    }

    public record CreateOrderResult(int statusCode, String rawJson) {}

    @Transactional
    public CreateOrderResult createOrder(CurrentUser actor, String idempotencyKey, OrderDtos.CreateOrderRequest req) {
        if (actor.role() != Role.CUSTOMER && !actor.isAdmin()) {
            throw new ApiException(HttpStatus.FORBIDDEN, "FORBIDDEN", "Only CUSTOMER can create orders");
        }
        if (idempotencyKey == null || idempotencyKey.isBlank()) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "MISSING_HEADER", "Idempotency-Key header is required");
        }
        if (req.restaurant_id() == null) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "MISSING_RESTAURANT", "restaurant_id is required");
        }
        double dropLat = req.resolveDropLat();
        double dropLng = req.resolveDropLng();
        validateCoords(dropLat, dropLng);

        List<OrderDtos.OrderItem> items = req.items() == null ? List.of() : req.items();
        BigDecimal total = computeTotal(items);

        String canonicalRequest = canonicalize(req.restaurant_id(), dropLat, dropLng, items, total);
        String requestHash = IdempotencyService.sha256Hex(canonicalRequest);

        IdempotencyService.StoredResponse existing = idempotencyService.findExisting(actor.id(), CREATE_ENDPOINT, idempotencyKey);
        if (existing != null) {
            idempotencyService.validateHashMatches(existing, requestHash);
            return new CreateOrderResult(existing.statusCode(), existing.responseBody());
        }

        Restaurant restaurant = restaurantRepository.findById(req.restaurant_id())
                .orElseThrow(() -> new ApiException(HttpStatus.NOT_FOUND, "RESTAURANT_NOT_FOUND", "Restaurant not found"));

        Instant now = Instant.now();
        Order order = new Order();
        order.setId(UUID.randomUUID());
        order.setCustomerId(actor.id());
        order.setRestaurantId(restaurant.getId());
        order.setStatus(OrderStatus.PLACED);
        order.setPaymentStatus(PaymentStatus.PENDING);
        order.setTotal(total);
        order.setItems(objectMapper.writeValueAsString(items));
        order.setPickupLat(restaurant.getLat());
        order.setPickupLng(restaurant.getLng());
        order.setDropLat(dropLat);
        order.setDropLng(dropLng);
        order.setVersion(1L);
        order.setPlacedAt(now);
        order.setUpdatedAt(now);

        OrderDtos.OrderResponse responseDto = OrderDtos.OrderResponse.from(order, null);
        String responseJson = objectMapper.writeValueAsString(responseDto);

        boolean reserved = idempotencyService.tryInsert(
                actor.id(), CREATE_ENDPOINT, idempotencyKey, requestHash, HttpStatus.CREATED.value(), responseJson
        );
        if (!reserved) {
            IdempotencyService.StoredResponse winner = idempotencyService.findExisting(actor.id(), CREATE_ENDPOINT, idempotencyKey);
            if (winner != null) {
                idempotencyService.validateHashMatches(winner, requestHash);
                return new CreateOrderResult(winner.statusCode(), winner.responseBody());
            }
            throw new ApiException(HttpStatus.CONFLICT, "IDEMPOTENCY_CONFLICT", "Concurrent request conflict");
        }

        orderRepository.save(order);
        appendEvent(order.getId(), OrderEventType.ORDER_CREATED, null, OrderStatus.PLACED.name(), actor, "{}", now);
        return new CreateOrderResult(HttpStatus.CREATED.value(), responseJson);
    }

    @Transactional(readOnly = true)
    public OrderDtos.OrderResponse getOrder(CurrentUser actor, UUID orderId) {
        Order order = orderRepository.findById(orderId)
                .orElseThrow(() -> new ApiException(HttpStatus.NOT_FOUND, "ORDER_NOT_FOUND", "Order not found"));
        OrderStateMachine.checkReadAccess(order, actor);
        return OrderDtos.OrderResponse.from(order, computeOrderEta(order));
    }

    @Transactional
    public OrderDtos.OrderResponse updateStatus(CurrentUser actor, UUID orderId, OrderDtos.StatusUpdateRequest req) {
        if (req.status() == null) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "MISSING_STATUS", "status is required");
        }
        OrderStatus target = req.status();

        // Global lock order: 1. orders -> 2. dispatch_offers -> 3. riders
        Order order = orderRepository.findByIdForNoKeyUpdate(orderId)
                .orElseThrow(() -> new ApiException(HttpStatus.NOT_FOUND, "ORDER_NOT_FOUND", "Order not found"));

        // 403 ownership check BEFORE 409 state checks
        OrderStateMachine.checkAuthorization(order, target, actor);

        OrderStatus from = order.getStatus();
        OrderStateMachine.checkTransition(from, target);

        Instant now = Instant.now();
        switch (target) {
            case ACCEPTED -> {
                if (order.getPaymentStatus() != PaymentStatus.PAID) {
                    throw new ApiException(
                            HttpStatus.CONFLICT,
                            "PAYMENT_REQUIRED",
                            "Order must be PAID before restaurant can accept"
                    );
                }
                order.setAcceptedAt(now);
            }
            case READY -> {
                order.setReadyAt(now);
                order.setNextDispatchAt(now);
                UUID idToNudge = order.getId();
                runAfterCommit(() -> publishDispatchNudge(idToNudge));
            }
            case PICKED_UP -> {
                if (order.getAssignedRiderId() == null) {
                    throw new ApiException(HttpStatus.CONFLICT, "NO_RIDER_ASSIGNED", "Cannot pick up unassigned order");
                }
                order.setPickedUpAt(now);
            }
            case DELIVERED -> {
                if (order.getAssignedRiderId() == null) {
                    throw new ApiException(HttpStatus.CONFLICT, "NO_RIDER_ASSIGNED", "Cannot deliver unassigned order");
                }
                order.setDeliveredAt(now);
                UUID riderId = order.getAssignedRiderId();
                riderRepository.findByIdForNoKeyUpdate(riderId).ifPresent(rider -> {
                    if (rider.getActiveOrderCount() > 0) {
                        rider.setActiveOrderCount(rider.getActiveOrderCount() - 1);
                        riderRepository.save(rider);
                    }
                });
            }
            case CANCELLED -> {
                order.setCancelledAt(now);
                order.setCancelReason(req.reason());
                if (from == OrderStatus.READY) {
                    cancelActiveOffersAndReleaseRider(order, actor, now);
                }
            }
            case PLACED -> throw new ApiException(HttpStatus.CONFLICT, "ILLEGAL_TRANSITION", "Cannot transition to PLACED");
        }

        order.setStatus(target);
        order.setVersion(order.getVersion() + 1);
        order.setUpdatedAt(now);
        orderRepository.save(order);

        appendEvent(order.getId(), OrderEventType.STATUS_CHANGED, from.name(), target.name(), actor, "{}", now);
        Long eta = computeOrderEta(order);
        UUID assignedRiderId = order.getAssignedRiderId();
        long version = order.getVersion();
        UUID finalOrderId = order.getId();
        runAfterCommit(() -> {
            if ((target == OrderStatus.DELIVERED || target == OrderStatus.CANCELLED) && assignedRiderId != null) {
                locationService.refreshActiveOrdersCache(assignedRiderId);
            }
            trackingPublisher.publishStatus(finalOrderId, target.name(), version, assignedRiderId, eta);
        });
        return OrderDtos.OrderResponse.from(order, eta);
    }

    private Long computeOrderEta(Order order) {
        Double riderLat = null;
        Double riderLng = null;
        if (order.getAssignedRiderId() != null) {
            Rider rider = riderRepository.findById(order.getAssignedRiderId()).orElse(null);
            if (rider != null) {
                riderLat = rider.getLastLat();
                riderLng = rider.getLastLng();
            }
        }
        return etaCalculator.computeEtaSeconds(order, riderLat, riderLng);
    }

    private void cancelActiveOffersAndReleaseRider(Order order, CurrentUser actor, Instant now) {
        List<DispatchOffer> activeOffers = dispatchOfferRepository.findByOrderIdAndStatusIn(
                order.getId(), List.of(OfferStatus.PENDING, OfferStatus.ACCEPTED)
        );
        for (DispatchOffer offer : activeOffers) {
            DispatchOffer lockedOffer = dispatchOfferRepository.findByIdForNoKeyUpdate(offer.getId()).orElse(null);
            if (lockedOffer != null && (lockedOffer.getStatus() == OfferStatus.PENDING || lockedOffer.getStatus() == OfferStatus.ACCEPTED)) {
                lockedOffer.setStatus(OfferStatus.CANCELLED);
                lockedOffer.setRespondedAt(now);
                dispatchOfferRepository.save(lockedOffer);
                appendEvent(order.getId(), OrderEventType.OFFER_CANCELLED, order.getStatus().name(), OrderStatus.CANCELLED.name(), actor, "{}", now);
            }
        }
        if (order.getAssignedRiderId() != null) {
            riderRepository.findByIdForNoKeyUpdate(order.getAssignedRiderId()).ifPresent(rider -> {
                if (rider.getActiveOrderCount() > 0) {
                    rider.setActiveOrderCount(rider.getActiveOrderCount() - 1);
                    riderRepository.save(rider);
                }
            });
        }
    }

    private void appendEvent(
            UUID orderId,
            OrderEventType type,
            String fromStatus,
            String toStatus,
            CurrentUser actor,
            String metadataJson,
            Instant now
    ) {
        OrderEvent event = new OrderEvent();
        event.setOrderId(orderId);
        event.setEventType(type);
        event.setFromStatus(fromStatus);
        event.setToStatus(toStatus);
        event.setActorId(actor == null ? null : actor.id());
        event.setActorRole(actor == null ? null : actor.role().name());
        event.setMetadata(metadataJson);
        event.setCreatedAt(now);
        orderEventRepository.save(event);
    }

    private static BigDecimal computeTotal(List<OrderDtos.OrderItem> items) {
        BigDecimal total = BigDecimal.ZERO;
        for (OrderDtos.OrderItem item : items) {
            if (item.safeQty() < 0) {
                throw new ApiException(HttpStatus.BAD_REQUEST, "INVALID_ITEM_QTY", "Item qty cannot be negative");
            }
            if (item.safePrice().signum() < 0) {
                throw new ApiException(HttpStatus.BAD_REQUEST, "INVALID_ITEM_PRICE", "Item price cannot be negative");
            }
            total = total.add(item.safePrice().multiply(BigDecimal.valueOf(item.safeQty())));
        }
        return total.setScale(2, RoundingMode.HALF_UP);
    }

    private String canonicalize(
            UUID restaurantId,
            double dropLat,
            double dropLng,
            List<OrderDtos.OrderItem> items,
            BigDecimal total
    ) {
        return restaurantId + "|" + dropLat + "|" + dropLng + "|" + total.toPlainString() + "|" + objectMapper.writeValueAsString(items);
    }

    private static void validateCoords(double lat, double lng) {
        if (lat < -85.05112878 || lat > 85.05112878 || lng < -180.0 || lng > 180.0) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "INVALID_COORDINATES", "Coordinates out of valid bounds");
        }
    }

    private void runAfterCommit(Runnable action) {
        if (TransactionSynchronizationManager.isSynchronizationActive()) {
            TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                @Override
                public void afterCommit() {
                    action.run();
                }
            });
        } else {
            action.run();
        }
    }

    private void publishDispatchNudge(UUID orderId) {
        try {
            redisTemplate.convertAndSend(DISPATCH_NUDGE_CHANNEL, orderId.toString());
        } catch (Exception e) {
            log.warn("Failed to publish dispatch:nudge for order {}", orderId, e);
        }
    }
}
