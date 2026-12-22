package com.tomato.live.support;

import com.tomato.live.auth.CurrentUser;
import com.tomato.live.common.ApiException;
import com.tomato.live.config.TomatoProperties;
import com.tomato.live.domain.Order;
import com.tomato.live.domain.OrderRepository;
import com.tomato.live.domain.OrderStatus;
import com.tomato.live.domain.Rider;
import com.tomato.live.domain.RiderRepository;
import com.tomato.live.domain.Role;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.time.Instant;
import java.util.EnumMap;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

@Service
public class AiSupportService {
    private static final Logger log = LoggerFactory.getLogger(AiSupportService.class);
    private static final List<String> TOOLS_CALLED = List.of(
            "getOrderSnapshot", "getOrderTimeline", "getLiveTracking", "classifyDelay"
    );

    private final TomatoProperties properties;
    private final OrderRepository orderRepository;
    private final RiderRepository riderRepository;
    private final SupportToolsService toolsService;
    private final DelayClassifier delayClassifier;
    private final ObjectMapper objectMapper;
    private final HttpClient httpClient;

    public AiSupportService(
            TomatoProperties properties,
            OrderRepository orderRepository,
            RiderRepository riderRepository,
            SupportToolsService toolsService,
            DelayClassifier delayClassifier,
            ObjectMapper objectMapper
    ) {
        this.properties = properties;
        this.orderRepository = orderRepository;
        this.riderRepository = riderRepository;
        this.toolsService = toolsService;
        this.delayClassifier = delayClassifier;
        this.objectMapper = objectMapper;
        this.httpClient = HttpClient.newBuilder()
                .connectTimeout(Duration.ofMillis(Math.max(1000, properties.ai().timeoutMs())))
                .build();
    }

    public record AskRequest(UUID order_id, String question) {}

    public record AskResponse(
            UUID order_id,
            String status,
            String delay_classification,
            String answer,
            List<String> tools_called,
            boolean grounded,
            String mode
    ) {}

    /**
     * Intentionally NOT @Transactional so external LLM HTTP calls never hold a DB connection.
     */
    public AskResponse ask(CurrentUser actor, AskRequest req) {
        if (req.order_id() == null) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "MISSING_ORDER_ID", "order_id is required");
        }
        if (actor.role() != Role.CUSTOMER && !actor.isAdmin()) {
            throw new ApiException(HttpStatus.FORBIDDEN, "FORBIDDEN", "Only CUSTOMER or ADMIN can ask support");
        }

        Order order = orderRepository.findById(req.order_id())
                .orElseThrow(() -> new ApiException(HttpStatus.NOT_FOUND, "ORDER_NOT_FOUND", "Order not found"));
        if (!actor.isAdmin() && !order.getCustomerId().equals(actor.id())) {
            throw new ApiException(HttpStatus.FORBIDDEN, "FORBIDDEN", "Not authorized to query this order");
        }

        // Execute all 4 exact read-only tools first
        Map<String, Object> snapshot = toolsService.getOrderSnapshot(order);
        List<Map<String, Object>> timeline = toolsService.getOrderTimeline(order.getId());
        Map<String, Object> tracking = toolsService.getLiveTracking(order);
        DelayReason delayReason = toolsService.classifyDelay(order);

        String fallbackAnswer = buildDeterministicAnswer(order, delayReason, tracking);

        if (properties.ai().apiKey() == null || properties.ai().apiKey().isBlank()) {
            return new AskResponse(order.getId(), order.getStatus().name(), delayReason.name(), fallbackAnswer, TOOLS_CALLED, true, "deterministic");
        }

        try {
            String llmAnswer = callOpenAiCompatible(req.question(), snapshot, timeline, tracking, delayReason);
            if (llmAnswer != null && !llmAnswer.isBlank() && isGrounded(llmAnswer, order.getStatus())) {
                return new AskResponse(order.getId(), order.getStatus().name(), delayReason.name(), llmAnswer.trim(), TOOLS_CALLED, true, "llm");
            }
            log.warn("LLM answer failed grounding check for order {}; falling back to deterministic", order.getId());
        } catch (Exception e) {
            log.warn("LLM call failed for order {}; falling back to deterministic: {}", order.getId(), e.getMessage());
        }

        return new AskResponse(order.getId(), order.getStatus().name(), delayReason.name(), fallbackAnswer, TOOLS_CALLED, true, "deterministic");
    }

    public Map<String, Object> summarizeOpsDelays(CurrentUser actor) {
        if (!actor.isAdmin()) {
            throw new ApiException(HttpStatus.FORBIDDEN, "FORBIDDEN", "Admin access required");
        }
        Instant now = Instant.now();
        List<Order> activeOrders = orderRepository.findAll().stream()
                .filter(o -> o.getStatus() != OrderStatus.DELIVERED && o.getStatus() != OrderStatus.CANCELLED)
                .toList();

        Map<DelayReason, List<String>> grouped = new EnumMap<>(DelayReason.class);
        for (DelayReason r : DelayReason.values()) {
            grouped.put(r, new ArrayList<>());
        }
        for (Order o : activeOrders) {
            Rider rider = o.getAssignedRiderId() == null ? null : riderRepository.findById(o.getAssignedRiderId()).orElse(null);
            DelayReason reason = delayClassifier.classify(o, rider, false, now);
            grouped.get(reason).add(o.getId().toString());
        }

        Map<String, Object> summary = new LinkedHashMap<>();
        grouped.forEach((reason, ids) -> summary.put(reason.name(), Map.of(
                "count", ids.size(),
                "sample_order_ids", ids.stream().limit(10).toList()
        )));
        return summary;
    }

    static boolean isGrounded(String answer, OrderStatus actualStatus) {
        String upper = answer.toUpperCase();
        for (OrderStatus status : OrderStatus.values()) {
            if (status != actualStatus && upper.contains(status.name())) {
                return false;
            }
        }
        return true;
    }

    private String buildDeterministicAnswer(Order order, DelayReason reason, Map<String, Object> tracking) {
        Object etaObj = tracking.get("eta_seconds");
        String etaText = (etaObj instanceof Number n && n.longValue() > 0)
                ? " Estimated arrival is about " + Math.max(1, Math.round(n.longValue() / 60.0)) + " minute(s)."
                : "";
        return switch (reason) {
            case PAYMENT_PENDING -> "Your order is " + order.getStatus() + " and waiting for payment confirmation.";
            case RESTAURANT_PREP_DELAY -> "Your order is " + order.getStatus() + " and the restaurant is taking longer than usual to prepare it." + etaText;
            case NO_RIDER_AVAILABLE -> "Your order is " + order.getStatus() + " and waiting for a nearby rider to accept." + etaText;
            case RIDER_OFFLINE -> "Your order is " + order.getStatus() + ", but your assigned rider has not sent a recent location ping." + etaText;
            case PICKUP_DELAY -> "Your order is " + order.getStatus() + " and your rider is taking longer than expected to pick it up." + etaText;
            case TRANSIT_DELAY -> "Your order is " + order.getStatus() + " and delivery is taking longer than expected in transit." + etaText;
            case NONE -> "Your order is currently " + order.getStatus() + " with no active delay detected." + etaText;
        };
    }

    private String callOpenAiCompatible(
            String question,
            Map<String, Object> snapshot,
            List<Map<String, Object>> timeline,
            Map<String, Object> tracking,
            DelayReason delayReason
    ) throws Exception {
        String systemPrompt = "You are TomatoLive order support. Answer concisely in 1-2 sentences using ONLY the provided order JSON facts. "
                + "Never mention or invent any order status other than the exact current status: " + snapshot.get("status") + ".";
        String userPrompt = "Question: " + (question == null ? "Where is my order?" : question)
                + "\nSnapshot: " + objectMapper.writeValueAsString(snapshot)
                + "\nTimeline: " + objectMapper.writeValueAsString(timeline)
                + "\nTracking: " + objectMapper.writeValueAsString(tracking)
                + "\nDelayClassification: " + delayReason.name();

        Map<String, Object> body = Map.of(
                "model", properties.ai().model(),
                "temperature", 0.1,
                "messages", List.of(
                        Map.of("role", "system", "content", systemPrompt),
                        Map.of("role", "user", "content", userPrompt)
                )
        );

        String url = properties.ai().baseUrl().replaceAll("/+$", "") + "/chat/completions";
        HttpRequest request = HttpRequest.newBuilder()
                .uri(URI.create(url))
                .timeout(Duration.ofMillis(Math.max(1000, properties.ai().timeoutMs())))
                .header("Authorization", "Bearer " + properties.ai().apiKey())
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(objectMapper.writeValueAsString(body)))
                .build();

        HttpResponse<String> response = httpClient.send(request, HttpResponse.BodyHandlers.ofString());
        if (response.statusCode() < 200 || response.statusCode() >= 300) {
            throw new IllegalStateException("LLM returned HTTP " + response.statusCode());
        }
        JsonNode root = objectMapper.readTree(response.body());
        return root.path("choices").path(0).path("message").path("content").asString(null);
    }
}
