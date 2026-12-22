package com.tomato.live.auth;

import com.fasterxml.jackson.annotation.JsonProperty;
import com.tomato.live.common.ApiException;
import com.tomato.live.config.TomatoProperties;
import com.tomato.live.domain.Restaurant;
import com.tomato.live.domain.RestaurantRepository;
import com.tomato.live.domain.Rider;
import com.tomato.live.domain.RiderRepository;
import com.tomato.live.domain.Role;
import com.tomato.live.domain.User;
import com.tomato.live.domain.UserRepository;
import org.springframework.http.HttpStatus;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

@RestController
@RequestMapping("/api/eval")
public class EvalController {
    private final TomatoProperties properties;
    private final UserRepository userRepository;
    private final RestaurantRepository restaurantRepository;
    private final RiderRepository riderRepository;
    private final JwtService jwtService;

    public EvalController(
            TomatoProperties properties,
            UserRepository userRepository,
            RestaurantRepository restaurantRepository,
            RiderRepository riderRepository,
            JwtService jwtService
    ) {
        this.properties = properties;
        this.userRepository = userRepository;
        this.restaurantRepository = restaurantRepository;
        this.riderRepository = riderRepository;
        this.jwtService = jwtService;
    }

    public record Near(double lat, double lng) {}

    public record EvalActorsRequest(
            int riders,
            int restaurants,
            int customers,
            Near near,
            @JsonProperty("rider_capacity") Integer riderCapacity
    ) {}

    public record RiderActor(UUID id, String token, int capacity) {}
    public record BasicActor(UUID id, String token) {}

    public record EvalActorsResponse(
            List<RiderActor> riders,
            List<BasicActor> restaurants,
            List<BasicActor> customers
    ) {}

    @PostMapping("/actors")
    @Transactional
    public EvalActorsResponse createActors(@RequestBody EvalActorsRequest req) {
        if (!properties.eval().hooksEnabled()) {
            throw new ApiException(HttpStatus.NOT_FOUND, "NOT_FOUND", "Eval hooks are disabled");
        }
        int riderCount = Math.max(0, Math.min(req.riders(), 500));
        int restaurantCount = Math.max(0, Math.min(req.restaurants(), 200));
        int customerCount = Math.max(0, Math.min(req.customers(), 500));
        int capacity = req.riderCapacity() == null ? 2 : Math.max(1, Math.min(req.riderCapacity(), 20));
        double baseLat = req.near() == null ? 12.9716 : req.near().lat();
        double baseLng = req.near() == null ? 77.5946 : req.near().lng();
        Instant now = Instant.now();

        List<RiderActor> riders = new ArrayList<>(riderCount);
        for (int i = 0; i < riderCount; i++) {
            User user = createEvalUser(Role.RIDER, "eval-rider-" + i, now);
            Rider rider = new Rider();
            rider.setId(user.getId());
            rider.setCapacity(capacity);
            rider.setActiveOrderCount(0);
            rider.setOnline(false);
            rider.setLastLat(baseLat);
            rider.setLastLng(baseLng);
            riderRepository.save(rider);
            String token = jwtService.issueToken(user.getId(), Role.RIDER, user.getName());
            riders.add(new RiderActor(user.getId(), token, capacity));
        }

        List<BasicActor> restaurants = new ArrayList<>(restaurantCount);
        for (int i = 0; i < restaurantCount; i++) {
            User user = createEvalUser(Role.RESTAURANT, "eval-restaurant-" + i, now);
            Restaurant restaurant = new Restaurant();
            restaurant.setId(user.getId());
            restaurant.setLat(baseLat);
            restaurant.setLng(baseLng);
            restaurant.setOpen(true);
            restaurantRepository.save(restaurant);
            String token = jwtService.issueToken(user.getId(), Role.RESTAURANT, user.getName());
            restaurants.add(new BasicActor(user.getId(), token));
        }

        List<BasicActor> customers = new ArrayList<>(customerCount);
        for (int i = 0; i < customerCount; i++) {
            User user = createEvalUser(Role.CUSTOMER, "eval-customer-" + i, now);
            String token = jwtService.issueToken(user.getId(), Role.CUSTOMER, user.getName());
            customers.add(new BasicActor(user.getId(), token));
        }

        return new EvalActorsResponse(riders, restaurants, customers);
    }

    private User createEvalUser(Role role, String name, Instant now) {
        User user = new User();
        user.setId(UUID.randomUUID());
        user.setRole(role);
        user.setName(name);
        user.setEmail(null);
        user.setPasswordHash(null);
        user.setCreatedAt(now);
        return userRepository.save(user);
    }
}
