package com.tomato.live.payment;

import com.tomato.live.common.ApiException;
import com.tomato.live.common.ErrorResponse;
import com.tomato.live.config.TomatoProperties;
import com.tomato.live.domain.Order;
import com.tomato.live.domain.OrderEventType;
import com.tomato.live.domain.OrderEventWriter;
import com.tomato.live.domain.OrderRepository;
import com.tomato.live.domain.OrderStatus;
import com.tomato.live.domain.PaymentEventOutcome;
import com.tomato.live.domain.PaymentStatus;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.Map;
import java.util.UUID;

@Service
public class PaymentWebhookService {
    private final TomatoProperties properties;
    private final WebhookSignatureVerifier signatureVerifier;
    private final JdbcTemplate jdbcTemplate;
    private final OrderRepository orderRepository;
    private final OrderEventWriter eventWriter;
    private final ObjectMapper objectMapper;

    public PaymentWebhookService(
            TomatoProperties properties,
            WebhookSignatureVerifier signatureVerifier,
            JdbcTemplate jdbcTemplate,
            OrderRepository orderRepository,
            OrderEventWriter eventWriter,
            ObjectMapper objectMapper
    ) {
        this.properties = properties;
        this.signatureVerifier = signatureVerifier;
        this.jdbcTemplate = jdbcTemplate;
        this.orderRepository = orderRepository;
        this.eventWriter = eventWriter;
        this.objectMapper = objectMapper;
    }

    public record WebhookResult(int httpStatus, Object body) {}

    @Transactional
    public WebhookResult handleWebhook(String signatureHeader, byte[] rawBody) {
        Instant now = Instant.now();
        boolean valid = signatureVerifier.verify(
                properties.payments().webhookSecret(),
                properties.payments().signatureToleranceSeconds(),
                signatureHeader,
                rawBody,
                now
        );
        if (!valid) {
            throw new ApiException(HttpStatus.UNAUTHORIZED, "INVALID_SIGNATURE", "Missing, invalid, or expired webhook signature");
        }

        String payloadText = new String(rawBody, StandardCharsets.UTF_8);
        JsonNode root;
        try {
            root = objectMapper.readTree(payloadText);
        } catch (Exception e) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "MALFORMED_JSON", "Invalid webhook JSON payload");
        }

        String eventId = root.path("id").asString(null);
        String eventType = root.path("type").asString(null);
        if (eventId == null || eventId.isBlank() || eventType == null || eventType.isBlank()) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "INVALID_WEBHOOK", "Webhook requires id and type");
        }

        JsonNode data = root.path("data");
        String orderIdText = data.path("order_id").asString(null);
        UUID orderId = null;
        if (orderIdText != null && !orderIdText.isBlank()) {
            try {
                orderId = UUID.fromString(orderIdText);
            } catch (IllegalArgumentException e) {
                throw new ApiException(HttpStatus.BAD_REQUEST, "INVALID_ORDER_ID", "Invalid order_id UUID");
            }
        }

        // Atomic insert-first dedup to prevent PK race under concurrent duplicate webhook deliveries
        if (!tryClaimEvent(eventId, eventType, orderId, PaymentEventOutcome.IGNORED, payloadText)) {
            return new WebhookResult(200, Map.of("status", "already_processed"));
        }

        if (!"payment.succeeded".equals(eventType) || orderId == null) {
            return new WebhookResult(200, Map.of("status", "ignored"));
        }

        Order order = orderRepository.findByIdForNoKeyUpdate(orderId)
                .orElseThrow(() -> new ApiException(HttpStatus.NOT_FOUND, "ORDER_NOT_FOUND", "Order not found"));

        if (!data.has("amount") || data.get("amount").isNull()) {
            updateEventOutcome(eventId, PaymentEventOutcome.REJECTED_AMOUNT_MISMATCH);
            return new WebhookResult(400, ErrorResponse.of(
                    "AMOUNT_MISMATCH",
                    "Webhook amount is missing",
                    Map.of("expected", order.getTotal().toPlainString())
            ));
        }

        BigDecimal webhookAmount;
        try {
            webhookAmount = new BigDecimal(data.get("amount").asString());
        } catch (NumberFormatException e) {
            updateEventOutcome(eventId, PaymentEventOutcome.REJECTED_AMOUNT_MISMATCH);
            return new WebhookResult(400, ErrorResponse.of(
                    "AMOUNT_MISMATCH",
                    "Webhook amount is not a valid decimal",
                    Map.of("expected", order.getTotal().toPlainString())
            ));
        }

        if (webhookAmount.compareTo(order.getTotal()) != 0) {
            updateEventOutcome(eventId, PaymentEventOutcome.REJECTED_AMOUNT_MISMATCH);
            return new WebhookResult(400, ErrorResponse.of(
                    "AMOUNT_MISMATCH",
                    "Payment amount does not match order total",
                    Map.of(
                            "expected", order.getTotal().toPlainString(),
                            "received", webhookAmount.toPlainString()
                    )
            ));
        }

        if (order.getStatus() == OrderStatus.CANCELLED) {
            updateEventOutcome(eventId, PaymentEventOutcome.PAYMENT_AFTER_CANCEL);
            eventWriter.record(order.getId(), OrderEventType.PAYMENT_AFTER_CANCEL,
                    order.getStatus().name(), order.getStatus().name(), null, Map.of("event_id", eventId), now);
            return new WebhookResult(200, Map.of("status", "payment_after_cancel"));
        }

        order.setPaymentStatus(PaymentStatus.PAID);
        order.setVersion(order.getVersion() + 1);
        order.setUpdatedAt(now);
        orderRepository.save(order);

        updateEventOutcome(eventId, PaymentEventOutcome.PROCESSED);
        eventWriter.record(order.getId(), OrderEventType.PAYMENT_SUCCEEDED,
                order.getStatus().name(), order.getStatus().name(), null, Map.of("event_id", eventId), now);
        return new WebhookResult(200, Map.of("status", "processed"));
    }

    private boolean tryClaimEvent(String eventId, String eventType, UUID orderId, PaymentEventOutcome initialOutcome, String payloadJson) {
        int inserted = jdbcTemplate.update(
                """
                INSERT INTO payment_events (event_id, event_type, order_id, outcome, payload, processed_at)
                VALUES (?, ?, ?, ?, ?::jsonb, clock_timestamp())
                ON CONFLICT (event_id) DO NOTHING
                """,
                eventId, eventType, orderId, initialOutcome.name(), payloadJson
        );
        return inserted == 1;
    }

    private void updateEventOutcome(String eventId, PaymentEventOutcome outcome) {
        jdbcTemplate.update(
                "UPDATE payment_events SET outcome = ? WHERE event_id = ?",
                outcome.name(), eventId
        );
    }
}
