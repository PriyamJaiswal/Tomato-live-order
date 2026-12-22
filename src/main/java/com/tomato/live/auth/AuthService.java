package com.tomato.live.auth;

import com.tomato.live.common.ApiException;
import com.tomato.live.domain.Restaurant;
import com.tomato.live.domain.RestaurantRepository;
import com.tomato.live.domain.Rider;
import com.tomato.live.domain.RiderRepository;
import com.tomato.live.domain.Role;
import com.tomato.live.domain.User;
import com.tomato.live.domain.UserRepository;
import jakarta.validation.constraints.Email;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;
import org.springframework.http.HttpStatus;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Instant;
import java.util.UUID;

@Service
public class AuthService {
    private final UserRepository userRepository;
    private final RestaurantRepository restaurantRepository;
    private final RiderRepository riderRepository;
    private final PasswordEncoder passwordEncoder;
    private final JwtService jwtService;

    public AuthService(
            UserRepository userRepository,
            RestaurantRepository restaurantRepository,
            RiderRepository riderRepository,
            PasswordEncoder passwordEncoder,
            JwtService jwtService
    ) {
        this.userRepository = userRepository;
        this.restaurantRepository = restaurantRepository;
        this.riderRepository = riderRepository;
        this.passwordEncoder = passwordEncoder;
        this.jwtService = jwtService;
    }

    public record RegisterRequest(
            @NotBlank String name,
            @NotBlank @Email String email,
            @NotBlank @Size(min = 6) String password,
            @NotNull Role role,
            Double lat,
            Double lng,
            Integer capacity
    ) {}

    public record LoginRequest(
            @NotBlank @Email String email,
            @NotBlank String password
    ) {}

    public record AuthResponse(UUID id, String name, String email, Role role, String token) {}

    @Transactional
    public AuthResponse register(RegisterRequest req) {
        if (req.role() == Role.ADMIN) {
            throw new ApiException(HttpStatus.FORBIDDEN, "ADMIN_REGISTRATION_FORBIDDEN", "Cannot self-register as ADMIN");
        }
        String normalizedEmail = req.email().trim().toLowerCase();
        if (userRepository.existsByEmailIgnoreCase(normalizedEmail)) {
            throw new ApiException(HttpStatus.CONFLICT, "EMAIL_ALREADY_EXISTS", "Email is already registered");
        }

        User user = new User();
        user.setId(UUID.randomUUID());
        user.setRole(req.role());
        user.setName(req.name().trim());
        user.setEmail(normalizedEmail);
        user.setPasswordHash(passwordEncoder.encode(req.password()));
        user.setCreatedAt(Instant.now());
        userRepository.save(user);

        if (req.role() == Role.RESTAURANT) {
            if (req.lat() == null || req.lng() == null) {
                throw new ApiException(HttpStatus.BAD_REQUEST, "MISSING_LOCATION", "lat and lng are required for RESTAURANT");
            }
            Restaurant restaurant = new Restaurant();
            restaurant.setId(user.getId());
            restaurant.setLat(req.lat());
            restaurant.setLng(req.lng());
            restaurant.setOpen(true);
            restaurantRepository.save(restaurant);
        } else if (req.role() == Role.RIDER) {
            int cap = req.capacity() == null ? 2 : req.capacity();
            if (cap < 1 || cap > 20) {
                throw new ApiException(HttpStatus.BAD_REQUEST, "INVALID_CAPACITY", "capacity must be between 1 and 20");
            }
            Rider rider = new Rider();
            rider.setId(user.getId());
            rider.setCapacity(cap);
            rider.setActiveOrderCount(0);
            rider.setOnline(false);
            rider.setLastLat(req.lat());
            rider.setLastLng(req.lng());
            riderRepository.save(rider);
        }

        String token = jwtService.issueToken(user.getId(), user.getRole(), user.getName());
        return new AuthResponse(user.getId(), user.getName(), user.getEmail(), user.getRole(), token);
    }

    @Transactional(readOnly = true)
    public AuthResponse login(LoginRequest req) {
        String normalizedEmail = req.email().trim().toLowerCase();
        User user = userRepository.findByEmailIgnoreCase(normalizedEmail)
                .orElseThrow(() -> new ApiException(HttpStatus.UNAUTHORIZED, "INVALID_CREDENTIALS", "Invalid email or password"));
        if (user.getPasswordHash() == null || !passwordEncoder.matches(req.password(), user.getPasswordHash())) {
            throw new ApiException(HttpStatus.UNAUTHORIZED, "INVALID_CREDENTIALS", "Invalid email or password");
        }
        String token = jwtService.issueToken(user.getId(), user.getRole(), user.getName());
        return new AuthResponse(user.getId(), user.getName(), user.getEmail(), user.getRole(), token);
    }
}
