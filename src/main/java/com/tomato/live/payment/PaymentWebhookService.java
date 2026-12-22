package com.tomato.live.payment;

import com.tomato.live.common.ApiException;
import com.tomato.live.config.TomatoProperties;
import com.tomato.live.domain.Order;
import com.tomato.live.domain.OrderEvent;
import com.tomato.live.domain.OrderEventRepository;
import com.tomato.live.domain.OrderEventType;
import com.tomato.live.domain.OrderRepository;
import com.tomato.live.domain.OrderStatus;
import com.tomato.live.domain.PaymentEvent;
import com.tomato.live.domain.PaymentEventOutcome;
import com.tomato.live.domain.PaymentEventRepository;
import com.tomato.live.domain.PaymentStatus;
import org.springframework.http.HttpStatus;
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
    private final PaymentEventRepository paymentEventRepository;
    private final OrderRepository orderRepository;
    private final OrderEventRepository orderEventRepository;
    private final ObjectMapper objectMapper;

    public PaymentWebhookService(
            TomatoProperties properties,
            WebhookSignatureVerifier signatureVerifier,
            PaymentEventRepository paymentEventRepository,
            OrderRepository orderRepository,
            OrderEventRepository orderEventRepository,
            ObjectMapper objectMapper
    ) {
        this.properties = properties;
        this.signatureVerifier = signatureVerifier;
        this.paymentEventRepository = paymentEventRepository;
        this.orderRepository = orderRepository;
        this.orderEventRepository = orderEventRepository;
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

        // Idempotent replay check
        if (paymentEventRepository.existsById(eventId)) {
            return new WebhookResult(200, Map.of("status", "already_processed"));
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

        if (!"payment.succeeded".equals(eventType) || orderId == null) {
            savePaymentEvent(eventId, eventType, orderId, PaymentEventOutcome.IGNORED, payloadText, now);
            return new WebhookResult(200, Map.of("status", "ignored"));
        }

        Order order = orderRepository.findByIdForNoKeyUpdate(orderId)
                .orElseThrow(() -> new ApiException(HttpStatus.NOT_FOUND, "ORDER_NOT_FOUND", "Order not found"));

        if (!data.has("amount") || data.get("amount").isNull()) {
            savePaymentEvent(eventId, eventType, orderId, PaymentEventOutcome.REJECTED_AMOUNT_MISMATCH, payloadText, now);
            return new WebhookResult(400, Map.of(
                    "error", Map.of(
                            "code", "AMOUNT_MISMATCH",
                            "message", "Webhook amount is missing",
                            "details", Map.of("expected", order.getTotal().toPlainString())
                    )
            ));
        }

        BigDecimal webhookAmount = new BigDecimal(data.get("amount").asString());
        if (webhookAmount.compareTo(order.getTotal()) != 0) {
            savePaymentEvent(eventId, eventType, orderId, PaymentEventOutcome.REJECTED_AMOUNT_MISMATCH, payloadText, now);
            return new WebhookResult(400, Map.of(
                    "error", Map.of(
                            "code", "AMOUNT_MISMATCH",
                            "message", "Payment amount does not match order total",
                            "details", Map.of(
                                    "expected", order.getTotal().toPlainString(),
                                    "received", webhookAmount.toPlainString()
                            )
                    )
            ));
        }

        if (order.getStatus() == OrderStatus.CANCELLED) {
            savePaymentEvent(eventId, eventType, orderId, PaymentEventOutcome.PAYMENT_AFTER_CANCEL, payloadText, now);
            appendOrderEvent(order, OrderEventType.PAYMENT_AFTER_CANCEL, now);
            return new WebhookResult(200, Map.of("status", "payment_after_cancel"));
        }

        order.setPaymentStatus(PaymentStatus.PAID);
        order.setVersion(order.getVersion() + 1);
        order.setUpdatedAt(now);
        orderRepository.save(order);

        savePaymentEvent(eventId, eventType, orderId, PaymentEventOutcome.PROCESSED, payloadText, now);
        appendOrderEvent(order, OrderEventType.PAYMENT_SUCCEEDED, now);
        return new WebhookResult(200, Map.of("status", "processed"));
    }

    private void savePaymentEvent(
            String eventId,
            String eventType,
            UUID orderId,
            PaymentEventOutcome outcome,
            String payloadJson,
            Instant now
    ) {
        PaymentEvent event = new PaymentEvent();
        event.setEventId(eventId);
        event.setEventType(eventType);
        event.setOrderId(orderId);
        event.setOutcome(outcome);
        event.setPayload(payloadJson);
        event.setProcessedAt(now);
        paymentEventRepository.save(event);
    }

    private void appendOrderEvent(Order order, OrderEventType type, Instant now) {
        OrderEvent event = new OrderEvent();
        event.setOrderId(order.getId());
        event.setEventType(type);
        event.setFromStatus(order.getStatus().name());
        event.setToStatus(order.getStatus().name());
        event.setMetadata("{}");
        event.setCreatedAt(now);
        orderEventRepository.save(event);
    }
}
