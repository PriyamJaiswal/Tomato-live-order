package com.tomato.live.dispatch;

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
import com.tomato.live.domain.Rider;
import com.tomato.live.domain.RiderRepository;
import com.tomato.live.domain.Role;
import com.tomato.live.rider.RiderLocationService;
import com.tomato.live.tracking.EtaCalculator;
import com.tomato.live.tracking.TrackingEventPublisher;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import java.time.Instant;
import java.util.List;
import java.util.UUID;

@Service
public class RiderOfferService {
    private final JdbcTemplate jdbcTemplate;
    private final OrderRepository orderRepository;
    private final DispatchOfferRepository offerRepository;
    private final RiderRepository riderRepository;
    private final OrderEventRepository orderEventRepository;
    private final RiderLocationService locationService;
    private final EtaCalculator etaCalculator;
    private final TrackingEventPublisher trackingPublisher;

    public RiderOfferService(
            JdbcTemplate jdbcTemplate,
            OrderRepository orderRepository,
            DispatchOfferRepository offerRepository,
            RiderRepository riderRepository,
            OrderEventRepository orderEventRepository,
            RiderLocationService locationService,
            EtaCalculator etaCalculator,
            TrackingEventPublisher trackingPublisher
    ) {
        this.jdbcTemplate = jdbcTemplate;
        this.orderRepository = orderRepository;
        this.offerRepository = offerRepository;
        this.riderRepository = riderRepository;
        this.orderEventRepository = orderEventRepository;
        this.locationService = locationService;
        this.etaCalculator = etaCalculator;
        this.trackingPublisher = trackingPublisher;
    }

    public record OfferItem(UUID offer_id, UUID order_id) {}
    public record OfferListResponse(List<OfferItem> offers) {}
    public record AcceptOfferResponse(UUID offer_id, UUID order_id, UUID rider_id, String status, long order_version) {}

    @Transactional(readOnly = true)
    public OfferListResponse getPendingOffers(CurrentUser actor, UUID riderId) {
        checkRiderAccess(actor, riderId);
        List<OfferItem> offers = jdbcTemplate.query(
                """
                SELECT id, order_id
                FROM dispatch_offers
                WHERE rider_id = ?
                  AND status = 'PENDING'
                  AND expires_at > clock_timestamp()
                ORDER BY created_at DESC
                """,
                (rs, rowNum) -> new OfferItem(
                        UUID.fromString(rs.getString("id")),
                        UUID.fromString(rs.getString("order_id"))
                ),
                riderId
        );
        return new OfferListResponse(offers);
    }

    @Transactional
    public AcceptOfferResponse acceptOffer(CurrentUser actor, UUID riderId, UUID offerId) {
        checkRiderAccess(actor, riderId);

        // Read order_id and rider_id first so we lock strictly in global order: orders -> dispatch_offers -> riders
        List<DispatchOfferRef> refs = jdbcTemplate.query(
                "SELECT order_id, rider_id FROM dispatch_offers WHERE id = ?",
                (rs, rowNum) -> new DispatchOfferRef(
                        UUID.fromString(rs.getString("order_id")),
                        UUID.fromString(rs.getString("rider_id"))
                ),
                offerId
        );
        if (refs.isEmpty()) {
            throw new ApiException(HttpStatus.NOT_FOUND, "OFFER_NOT_FOUND", "Dispatch offer not found");
        }
        DispatchOfferRef ref = refs.get(0);
        if (!ref.riderId().equals(riderId)) {
            throw new ApiException(HttpStatus.FORBIDDEN, "FORBIDDEN", "Offer does not belong to this rider");
        }

        // 1. Lock order
        Order order = orderRepository.findByIdForNoKeyUpdate(ref.orderId())
                .orElseThrow(() -> new ApiException(HttpStatus.NOT_FOUND, "ORDER_NOT_FOUND", "Order not found"));
        // 2. Lock offer
        DispatchOffer offer = offerRepository.findByIdForNoKeyUpdate(offerId)
                .orElseThrow(() -> new ApiException(HttpStatus.NOT_FOUND, "OFFER_NOT_FOUND", "Dispatch offer not found"));
        // 3. Lock rider
        Rider rider = riderRepository.findByIdForNoKeyUpdate(riderId)
                .orElseThrow(() -> new ApiException(HttpStatus.NOT_FOUND, "RIDER_NOT_FOUND", "Rider not found"));

        if (offer.getStatus() == OfferStatus.EXPIRED) {
            throw new ApiException(HttpStatus.CONFLICT, "OFFER_EXPIRED", "Dispatch offer has expired");
        }
        if (offer.getStatus() != OfferStatus.PENDING) {
            throw new ApiException(HttpStatus.CONFLICT, "OFFER_ALREADY_CLAIMED", "Dispatch offer is no longer pending");
        }

        // Atomic wall-clock expiry check via PostgreSQL clock_timestamp()
        Boolean stillValid = jdbcTemplate.queryForObject(
                "SELECT expires_at > clock_timestamp() FROM dispatch_offers WHERE id = ?",
                Boolean.class, offerId
        );
        if (!Boolean.TRUE.equals(stillValid)) {
            throw new ApiException(HttpStatus.CONFLICT, "OFFER_EXPIRED", "Dispatch offer has expired");
        }

        if (order.getStatus() != OrderStatus.READY) {
            throw new ApiException(HttpStatus.CONFLICT, "ORDER_NOT_READY", "Order is no longer READY for pickup");
        }
        if (order.getAssignedRiderId() != null) {
            throw new ApiException(HttpStatus.CONFLICT, "ORDER_ALREADY_ASSIGNED", "Order is already assigned to another rider");
        }
        if (rider.getActiveOrderCount() >= rider.getCapacity()) {
            throw new ApiException(HttpStatus.CONFLICT, "RIDER_AT_CAPACITY", "Rider has reached maximum active order capacity");
        }

        Instant now = Instant.now();
        offer.setStatus(OfferStatus.ACCEPTED);
        offer.setRespondedAt(now);
        offerRepository.save(offer);

        order.setAssignedRiderId(riderId);
        order.setVersion(order.getVersion() + 1);
        order.setUpdatedAt(now);
        orderRepository.save(order);

        rider.setActiveOrderCount(rider.getActiveOrderCount() + 1);
        riderRepository.save(rider);

        List<UUID> otherActive = jdbcTemplate.query(
                "SELECT id FROM orders WHERE assigned_rider_id = ? AND id <> ? AND status IN ('READY', 'PICKED_UP') LIMIT 1",
                (rs, rowNum) -> UUID.fromString(rs.getString("id")),
                riderId, order.getId()
        );
        String acceptMetadata = otherActive.isEmpty()
                ? "{\"offer_id\":\"" + offerId + "\",\"rider_id\":\"" + riderId + "\"}"
                : "{\"offer_id\":\"" + offerId + "\",\"rider_id\":\"" + riderId
                        + "\",\"batched_with_order_id\":\"" + otherActive.get(0) + "\"}";

        OrderEvent event = new OrderEvent();
        event.setOrderId(order.getId());
        event.setEventType(OrderEventType.OFFER_ACCEPTED);
        event.setFromStatus(order.getStatus().name());
        event.setToStatus(order.getStatus().name());
        event.setActorId(actor.id());
        event.setActorRole(actor.role().name());
        event.setMetadata(acceptMetadata);
        event.setCreatedAt(now);
        orderEventRepository.save(event);

        Long eta = etaCalculator.computeEtaSeconds(order, rider.getLastLat(), rider.getLastLng());
        long version = order.getVersion();
        UUID orderId = order.getId();
        String statusStr = order.getStatus().name();

        runAfterCommit(() -> {
            locationService.refreshActiveOrdersCache(riderId);
            trackingPublisher.publishStatus(orderId, statusStr, version, riderId, eta);
        });

        return new AcceptOfferResponse(offerId, orderId, riderId, OfferStatus.ACCEPTED.name(), version);
    }

    private record DispatchOfferRef(UUID orderId, UUID riderId) {}

    private void checkRiderAccess(CurrentUser actor, UUID riderId) {
        if (!actor.isAdmin() && (actor.role() != Role.RIDER || !actor.id().equals(riderId))) {
            throw new ApiException(HttpStatus.FORBIDDEN, "FORBIDDEN", "Not authorized to access this rider's offers");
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
}
