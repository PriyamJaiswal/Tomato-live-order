package com.tomato.live;

import com.tomato.live.auth.CurrentUser;
import com.tomato.live.common.ApiException;
import com.tomato.live.dispatch.DispatchWorkerService;
import com.tomato.live.dispatch.RiderOfferService;
import com.tomato.live.domain.OfferStatus;
import com.tomato.live.domain.OrderStatus;
import com.tomato.live.domain.PaymentStatus;
import com.tomato.live.domain.Role;
import com.tomato.live.order.OrderDtos;
import com.tomato.live.order.OrderService;
import com.tomato.live.payment.PaymentWebhookService;
import com.tomato.live.payment.WebhookSignatureVerifier;
import com.tomato.live.rider.RiderLocationService;
import com.tomato.live.support.AiSupportService;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.TestPropertySource;
import tools.jackson.databind.ObjectMapper;

import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

@Import(TestcontainersConfiguration.class)
@SpringBootTest
@TestPropertySource(properties = {
        "tomato.payments.webhook-secret=test-it-webhook-secret",
        "tomato.eval.hooks-enabled=true",
        "tomato.dispatch.poll-interval-ms=60000",
        "tomato.dispatch.sweeper-interval-ms=60000",
        "tomato.location.offline-sweep-interval-ms=60000"
})
class TomatoLiveIntegrationTests {

    private static final String WEBHOOK_SECRET = "test-it-webhook-secret";

    @Autowired private JdbcTemplate jdbcTemplate;
    @Autowired private OrderService orderService;
    @Autowired private PaymentWebhookService webhookService;
    @Autowired private RiderLocationService locationService;
    @Autowired private DispatchWorkerService dispatchWorkerService;
    @Autowired private RiderOfferService offerService;
    @Autowired private AiSupportService aiSupportService;
    @Autowired private ObjectMapper objectMapper;

    private record Actors(UUID customerId, UUID restaurantId, List<UUID> riderIds) {}

    private Actors seedActors(int riderCount, int riderCapacity) {
        UUID customerId = UUID.randomUUID();
        UUID restaurantId = UUID.randomUUID();
        jdbcTemplate.update("INSERT INTO users (id, role, name) VALUES (?, 'CUSTOMER', 'cust')", customerId);
        jdbcTemplate.update("INSERT INTO users (id, role, name) VALUES (?, 'RESTAURANT', 'rest')", restaurantId);
        jdbcTemplate.update("INSERT INTO restaurants (id, lat, lng, is_open) VALUES (?, 12.9716, 77.5946, TRUE)", restaurantId);

        List<UUID> riderIds = new ArrayList<>();
        for (int i = 0; i < riderCount; i++) {
            UUID riderId = UUID.randomUUID();
            jdbcTemplate.update("INSERT INTO users (id, role, name) VALUES (?, 'RIDER', ?)", riderId, "rider-" + i);
            jdbcTemplate.update(
                    "INSERT INTO riders (id, capacity, active_order_count, is_online, last_lat, last_lng, last_ping_at) "
                            + "VALUES (?, ?, 0, TRUE, 12.9720, 77.5950, clock_timestamp())",
                    riderId, riderCapacity
            );
            locationService.updateLocation(new CurrentUser(riderId, Role.RIDER), riderId,
                    new RiderLocationService.LocationUpdateRequest(12.9720, 77.5950));
            riderIds.add(riderId);
        }
        return new Actors(customerId, restaurantId, riderIds);
    }

    private UUID createOrder(UUID customerId, UUID restaurantId, String idempKey, BigDecimal price) {
        OrderDtos.CreateOrderRequest req = new OrderDtos.CreateOrderRequest(
                restaurantId,
                List.of(new OrderDtos.OrderItem("Margherita", 1, price)),
                new OrderDtos.LocationPoint(12.9800, 77.6000),
                null,
                null
        );
        OrderService.CreateOrderResult result = orderService.createOrder(
                new CurrentUser(customerId, Role.CUSTOMER), idempKey, req
        );
        assertEquals(201, result.statusCode());
        return UUID.fromString(objectMapper.readTree(result.rawJson()).path("id").asString());
    }

    private void payOrder(UUID orderId, String eventId, String amount) {
        String body = "{\"id\":\"" + eventId + "\",\"type\":\"payment.succeeded\",\"data\":{\"order_id\":\"" + orderId + "\",\"amount\":" + amount + "}}";
        byte[] raw = body.getBytes(StandardCharsets.UTF_8);
        long t = Instant.now().getEpochSecond();
        String sig = "t=" + t + ",v1=" + WebhookSignatureVerifier.computeHmacSha256Hex(WEBHOOK_SECRET, t, raw);
        PaymentWebhookService.WebhookResult res = webhookService.handleWebhook(sig, raw);
        assertEquals(200, res.httpStatus());
    }

    @Test
    void idempotencyMismatchAndAuthorizationOrder() {
        Actors actors = seedActors(0, 2);
        String key = "idemp-" + UUID.randomUUID();
        UUID orderId = createOrder(actors.customerId(), actors.restaurantId(), key, new BigDecimal("299.00"));

        // Different payload with same key -> 422 IDEMPOTENCY_KEY_REUSED
        OrderDtos.CreateOrderRequest differentReq = new OrderDtos.CreateOrderRequest(
                actors.restaurantId(),
                List.of(new OrderDtos.OrderItem("Margherita", 2, new BigDecimal("299.00"))),
                new OrderDtos.LocationPoint(12.9800, 77.6000),
                null, null
        );
        ApiException mismatch = assertThrows(ApiException.class,
                () -> orderService.createOrder(new CurrentUser(actors.customerId(), Role.CUSTOMER), key, differentReq));
        assertEquals(HttpStatus.UNPROCESSABLE_ENTITY, mismatch.getStatus());
        assertEquals("IDEMPOTENCY_KEY_REUSED", mismatch.getCode());

        // Unauthorized actor gets 403 before 409 state check
        UUID stranger = UUID.randomUUID();
        ApiException forbidden = assertThrows(ApiException.class,
                () -> orderService.updateStatus(new CurrentUser(stranger, Role.CUSTOMER), orderId,
                        new OrderDtos.StatusUpdateRequest(OrderStatus.DELIVERED, null)));
        assertEquals(HttpStatus.FORBIDDEN, forbidden.getStatus());
    }

    @Test
    void webhookSecurityReplayAndAmountMismatch() {
        Actors actors = seedActors(0, 2);
        UUID orderId = createOrder(actors.customerId(), actors.restaurantId(), "pay-" + UUID.randomUUID(), new BigDecimal("199.00"));

        String validBody = "{\"id\":\"evt_" + UUID.randomUUID() + "\",\"type\":\"payment.succeeded\",\"data\":{\"order_id\":\"" + orderId + "\",\"amount\":199.00}}";
        byte[] raw = validBody.getBytes(StandardCharsets.UTF_8);

        // Forged signature -> 401
        ApiException forged = assertThrows(ApiException.class,
                () -> webhookService.handleWebhook("t=" + Instant.now().getEpochSecond() + ",v1=bad", raw));
        assertEquals(HttpStatus.UNAUTHORIZED, forged.getStatus());

        // Stale signature (> 300s) -> 401
        long stale = Instant.now().getEpochSecond() - 400;
        String staleSig = "t=" + stale + ",v1=" + WebhookSignatureVerifier.computeHmacSha256Hex(WEBHOOK_SECRET, stale, raw);
        ApiException expired = assertThrows(ApiException.class, () -> webhookService.handleWebhook(staleSig, raw));
        assertEquals(HttpStatus.UNAUTHORIZED, expired.getStatus());

        // Amount mismatch -> 400 and order stays PENDING
        String wrongAmtBody = "{\"id\":\"evt_mm_" + UUID.randomUUID() + "\",\"type\":\"payment.succeeded\",\"data\":{\"order_id\":\"" + orderId + "\",\"amount\":1.00}}";
        byte[] wrongRaw = wrongAmtBody.getBytes(StandardCharsets.UTF_8);
        long now = Instant.now().getEpochSecond();
        String wrongSig = "t=" + now + ",v1=" + WebhookSignatureVerifier.computeHmacSha256Hex(WEBHOOK_SECRET, now, wrongRaw);
        PaymentWebhookService.WebhookResult mmRes = webhookService.handleWebhook(wrongSig, wrongRaw);
        assertEquals(400, mmRes.httpStatus());
        assertEquals(PaymentStatus.PENDING, orderService.getOrder(new CurrentUser(actors.customerId(), Role.CUSTOMER), orderId).payment_status());

        // Valid payment -> 200, then replay -> 200 already_processed
        String validSig = "t=" + now + ",v1=" + WebhookSignatureVerifier.computeHmacSha256Hex(WEBHOOK_SECRET, now, raw);
        assertEquals(200, webhookService.handleWebhook(validSig, raw).httpStatus());
        PaymentWebhookService.WebhookResult replay = webhookService.handleWebhook(validSig, raw);
        assertEquals(200, replay.httpStatus());
        assertEquals("already_processed", ((java.util.Map<?, ?>) replay.body()).get("status"));
    }

    @Test
    void parallelDispatchProducesExactlyOneActiveOffer() throws Exception {
        Actors actors = seedActors(3, 2);
        UUID orderId = createOrder(actors.customerId(), actors.restaurantId(), "disp-" + UUID.randomUUID(), new BigDecimal("250.00"));
        payOrder(orderId, "evt_disp_" + UUID.randomUUID(), "250.00");
        orderService.updateStatus(new CurrentUser(actors.restaurantId(), Role.RESTAURANT), orderId,
                new OrderDtos.StatusUpdateRequest(OrderStatus.ACCEPTED, null));
        orderService.updateStatus(new CurrentUser(actors.restaurantId(), Role.RESTAURANT), orderId,
                new OrderDtos.StatusUpdateRequest(OrderStatus.READY, null));

        int threads = 8;
        CountDownLatch start = new CountDownLatch(1);
        ExecutorService pool = Executors.newFixedThreadPool(threads);
        try {
            List<Future<?>> futures = new ArrayList<>();
            for (int i = 0; i < threads; i++) {
                futures.add(pool.submit(() -> {
                    start.await();
                    dispatchWorkerService.pollAndDispatch();
                    return null;
                }));
            }
            start.countDown();
            for (Future<?> f : futures) {
                f.get();
            }
        } finally {
            pool.shutdownNow();
        }

        Integer activeOffers = jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM dispatch_offers WHERE order_id = ? AND status IN ('PENDING', 'ACCEPTED')",
                Integer.class, orderId
        );
        assertEquals(1, activeOffers);
    }

    @Test
    void capacityRaceAllowsAtMostCapacityAccepts() throws Exception {
        Actors actors = seedActors(1, 2);
        UUID riderId = actors.riderIds().get(0);

        List<UUID> offerIds = new ArrayList<>();
        for (int i = 0; i < 10; i++) {
            UUID orderId = createOrder(actors.customerId(), actors.restaurantId(), "cap-" + i + "-" + UUID.randomUUID(), new BigDecimal("100.00"));
            payOrder(orderId, "evt_cap_" + i + "_" + UUID.randomUUID(), "100.00");
            orderService.updateStatus(new CurrentUser(actors.restaurantId(), Role.RESTAURANT), orderId,
                    new OrderDtos.StatusUpdateRequest(OrderStatus.ACCEPTED, null));
            orderService.updateStatus(new CurrentUser(actors.restaurantId(), Role.RESTAURANT), orderId,
                    new OrderDtos.StatusUpdateRequest(OrderStatus.READY, null));
            UUID offerId = UUID.randomUUID();
            jdbcTemplate.update(
                    "INSERT INTO dispatch_offers (id, order_id, rider_id, status, attempt_no, expires_at, created_at) "
                            + "VALUES (?, ?, ?, 'PENDING', 1, clock_timestamp() + interval '30 seconds', clock_timestamp())",
                    offerId, orderId, riderId
            );
            offerIds.add(offerId);
        }

        AtomicInteger successes = new AtomicInteger();
        AtomicInteger conflicts = new AtomicInteger();
        CountDownLatch start = new CountDownLatch(1);
        ExecutorService pool = Executors.newFixedThreadPool(10);
        try {
            List<Future<?>> futures = new ArrayList<>();
            for (UUID offerId : offerIds) {
                futures.add(pool.submit(() -> {
                    start.await();
                    try {
                        offerService.acceptOffer(new CurrentUser(riderId, Role.RIDER), riderId, offerId);
                        successes.incrementAndGet();
                    } catch (ApiException e) {
                        if (e.getStatus() == HttpStatus.CONFLICT) {
                            conflicts.incrementAndGet();
                        } else {
                            throw e;
                        }
                    }
                    return null;
                }));
            }
            start.countDown();
            for (Future<?> f : futures) {
                f.get();
            }
        } finally {
            pool.shutdownNow();
        }

        assertEquals(2, successes.get());
        assertEquals(8, conflicts.get());
        Integer activeCount = jdbcTemplate.queryForObject("SELECT active_order_count FROM riders WHERE id = ?", Integer.class, riderId);
        assertEquals(2, activeCount);
    }

    @Test
    void expiredOfferReturns409AndSupportUsesFourTools() {
        Actors actors = seedActors(1, 2);
        UUID riderId = actors.riderIds().get(0);
        UUID orderId = createOrder(actors.customerId(), actors.restaurantId(), "exp-" + UUID.randomUUID(), new BigDecimal("150.00"));
        payOrder(orderId, "evt_exp_" + UUID.randomUUID(), "150.00");
        orderService.updateStatus(new CurrentUser(actors.restaurantId(), Role.RESTAURANT), orderId,
                new OrderDtos.StatusUpdateRequest(OrderStatus.ACCEPTED, null));
        orderService.updateStatus(new CurrentUser(actors.restaurantId(), Role.RESTAURANT), orderId,
                new OrderDtos.StatusUpdateRequest(OrderStatus.READY, null));

        UUID offerId = UUID.randomUUID();
        jdbcTemplate.update(
                "INSERT INTO dispatch_offers (id, order_id, rider_id, status, attempt_no, expires_at, created_at) "
                        + "VALUES (?, ?, ?, 'PENDING', 1, clock_timestamp() - interval '1 second', clock_timestamp() - interval '31 seconds')",
                offerId, orderId, riderId
        );

        ApiException ex = assertThrows(ApiException.class,
                () -> offerService.acceptOffer(new CurrentUser(riderId, Role.RIDER), riderId, offerId));
        assertEquals(HttpStatus.CONFLICT, ex.getStatus());
        assertEquals("OFFER_EXPIRED", ex.getCode());

        AiSupportService.AskResponse answer = aiSupportService.ask(
                new CurrentUser(actors.customerId(), Role.CUSTOMER),
                new AiSupportService.AskRequest(orderId, "Where is my order?")
        );
        assertTrue(answer.grounded());
        assertEquals("deterministic", answer.mode());
        assertEquals(List.of("getOrderSnapshot", "getOrderTimeline", "getLiveTracking", "classifyDelay"), answer.tools_called());
    }
}
