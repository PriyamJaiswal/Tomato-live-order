package com.tomato.live;

import com.tomato.live.auth.CurrentUser;
import com.tomato.live.auth.JwtService;
import com.tomato.live.common.ApiException;
import com.tomato.live.dispatch.DispatchWorkerService;
import com.tomato.live.dispatch.SurgeController;
import com.tomato.live.dispatch.SurgeService;
import com.tomato.live.domain.OrderStatus;
import com.tomato.live.domain.Role;
import com.tomato.live.order.OrderDtos;
import com.tomato.live.order.OrderService;
import com.tomato.live.rider.RiderLocationService;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.context.annotation.Import;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.security.oauth2.jwt.JwtDecoder;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import tools.jackson.databind.ObjectMapper;

import java.math.BigDecimal;
import java.util.List;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@Import(TestcontainersConfiguration.class)
@SpringBootTest
@AutoConfigureMockMvc
@TestPropertySource(properties = {
        "tomato.flags.rate-limit-enabled=true",
        "tomato.flags.surge-dispatch-enabled=true",
        "tomato.flags.batching-enabled=true",
        "tomato.dispatch.poll-interval-ms=60000",
        "tomato.dispatch.sweeper-interval-ms=60000",
        "tomato.location.offline-sweep-interval-ms=60000"
})
class BonusExtensionsIntegrationTests {

    @Autowired private MockMvc mockMvc;
    @Autowired private JdbcTemplate jdbcTemplate;
    @Autowired private OrderService orderService;
    @Autowired private RiderLocationService locationService;
    @Autowired private DispatchWorkerService dispatchWorkerService;
    @Autowired private SurgeService surgeService;
    @Autowired private SurgeController surgeController;
    @Autowired private JwtService jwtService;
    @Autowired private JwtDecoder jwtDecoder;
    @Autowired private ObjectMapper objectMapper;

    @Test
    void rateLimiterEnforcesAuthTierAndExemptsHealth() throws Exception {
        for (int i = 0; i < 20; i++) {
            mockMvc.perform(post("/api/auth/login")
                            .contentType(MediaType.APPLICATION_JSON)
                            .content("{\"email\":\"nobody@example.com\",\"password\":\"wrong\"}"))
                    .andExpect(header().string("X-RateLimit-Limit", "20"));
        }

        // 21st request in AUTH tier -> 429 with Retry-After and uniform error envelope
        mockMvc.perform(post("/api/auth/login")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"email\":\"nobody@example.com\",\"password\":\"wrong\"}"))
                .andExpect(status().isTooManyRequests())
                .andExpect(header().exists("Retry-After"))
                .andExpect(jsonPath("$.error.code").value("RATE_LIMITED"));

        // Health endpoint remains exempt
        mockMvc.perform(get("/actuator/health")).andExpect(status().isOk());
    }

    @Test
    void surgeEndpointAndRouteBatchingWorkTogether() {
        UUID customerId = UUID.randomUUID();
        UUID restaurantId = UUID.randomUUID();
        UUID riderId = UUID.randomUUID();
        UUID adminId = UUID.randomUUID();

        jdbcTemplate.update("INSERT INTO users (id, role, name) VALUES (?, 'CUSTOMER', 'cust-b')", customerId);
        jdbcTemplate.update("INSERT INTO users (id, role, name) VALUES (?, 'RESTAURANT', 'rest-b')", restaurantId);
        jdbcTemplate.update("INSERT INTO restaurants (id, lat, lng, is_open) VALUES (?, 12.9716, 77.5946, TRUE)", restaurantId);
        jdbcTemplate.update("INSERT INTO users (id, role, name) VALUES (?, 'RIDER', 'rider-b')", riderId);
        jdbcTemplate.update(
                "INSERT INTO riders (id, capacity, active_order_count, is_online, last_lat, last_lng, last_ping_at) "
                        + "VALUES (?, 2, 1, TRUE, 12.9718, 77.5948, clock_timestamp())",
                riderId
        );
        locationService.updateLocation(new CurrentUser(riderId, Role.RIDER), riderId,
                new RiderLocationService.LocationUpdateRequest(12.9718, 77.5948));

        // Existing active Order A assigned to riderId
        OrderService.CreateOrderResult rA = orderService.createOrder(
                new CurrentUser(customerId, Role.CUSTOMER),
                "batch-a-" + UUID.randomUUID(),
                new OrderDtos.CreateOrderRequest(restaurantId, List.of(new OrderDtos.OrderItem("A", 1, new BigDecimal("100.00"))),
                        new OrderDtos.LocationPoint(12.9800, 77.6000), null, null)
        );
        UUID orderA = UUID.fromString(objectMapper.readTree(rA.rawJson()).path("id").asString());
        jdbcTemplate.update("UPDATE orders SET status = 'READY', payment_status = 'PAID', assigned_rider_id = ?, ready_at = clock_timestamp() WHERE id = ?", riderId, orderA);

        // Nearby Order B ready for dispatch (should batch onto riderId)
        OrderService.CreateOrderResult rB = orderService.createOrder(
                new CurrentUser(customerId, Role.CUSTOMER),
                "batch-b-" + UUID.randomUUID(),
                new OrderDtos.CreateOrderRequest(restaurantId, List.of(new OrderDtos.OrderItem("B", 1, new BigDecimal("120.00"))),
                        new OrderDtos.LocationPoint(12.9810, 77.6010), null, null)
        );
        UUID orderB = UUID.fromString(objectMapper.readTree(rB.rawJson()).path("id").asString());
        jdbcTemplate.update("UPDATE orders SET status = 'READY', payment_status = 'PAID', ready_at = clock_timestamp(), next_dispatch_at = clock_timestamp() WHERE id = ?", orderB);

        // Surge ops endpoint: forbidden for customer, allowed for admin
        Jwt custJwt = jwtDecoder.decode(jwtService.issueToken(customerId, Role.CUSTOMER, "cust-b"));
        var custAuth = new UsernamePasswordAuthenticationToken(custJwt, null, List.of());
        assertThrows(ApiException.class, () -> surgeController.getSurgeZones(custAuth));

        Jwt adminJwt = jwtDecoder.decode(jwtService.issueToken(adminId, Role.ADMIN, "admin"));
        var adminAuth = new UsernamePasswordAuthenticationToken(adminJwt, null, List.of());
        assertTrue(surgeController.getSurgeZones(adminAuth).containsKey("zones"));
        assertTrue(surgeService.getSurgeFactor(12.9716, 77.5946) >= 1.0);

        // Dispatch Order B -> should create batched OFFER_CREATED referencing Order A
        dispatchWorkerService.pollAndDispatch();
        String metadata = jdbcTemplate.queryForObject(
                "SELECT metadata::text FROM order_events WHERE order_id = ? AND event_type = 'OFFER_CREATED' LIMIT 1",
                String.class, orderB
        );
        assertTrue(metadata != null && metadata.contains(orderA.toString()), "Expected batched_with_order_id=" + orderA + " in " + metadata);
        Integer activeCount = jdbcTemplate.queryForObject("SELECT active_order_count FROM riders WHERE id = ?", Integer.class, riderId);
        assertEquals(1, activeCount); // Not incremented until accept
    }
}
