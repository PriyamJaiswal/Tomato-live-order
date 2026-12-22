package com.tomato.live.config;

import com.tomato.live.common.ErrorResponse;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.http.MediaType;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.web.filter.OncePerRequestFilter;
import tools.jackson.databind.ObjectMapper;

import java.io.IOException;
import java.util.List;
import java.util.UUID;
import java.util.regex.Pattern;

/**
 * Flag-gated (RATE_LIMIT_ENABLED) tiered Redis Lua sliding-window rate limiter.
 * Registered AFTER BearerTokenAuthenticationFilter so authenticated requests key on verified JWT sub.
 */
public class RateLimitFilter extends OncePerRequestFilter {
    private static final Logger log = LoggerFactory.getLogger(RateLimitFilter.class);
    private static final long WINDOW_MS = 60_000L;
    private static final Pattern LOCATION_PATH = Pattern.compile("^/api/riders/[^/]+/location$");
    private static final Pattern SSE_TRACK_PATH = Pattern.compile("^/api/orders/[^/]+/track$");

    // Returns {allowed (1|0), remaining, retry_after_ms}
    @SuppressWarnings("rawtypes")
    private static final DefaultRedisScript<List> SLIDING_WINDOW_SCRIPT = new DefaultRedisScript<>(
            """
            local key = KEYS[1]
            local now = tonumber(ARGV[1])
            local window = tonumber(ARGV[2])
            local limit = tonumber(ARGV[3])
            local member = ARGV[4]

            redis.call('ZREMRANGEBYSCORE', key, '-inf', now - window)
            local count = redis.call('ZCARD', key)
            if count >= limit then
                local oldest = redis.call('ZRANGE', key, 0, 0, 'WITHSCORES')
                local retry_ms = window
                if #oldest >= 2 then
                    retry_ms = math.max(1, math.floor(tonumber(oldest[2]) + window - now))
                end
                return {0, 0, retry_ms}
            end
            redis.call('ZADD', key, now, member)
            redis.call('PEXPIRE', key, window)
            local remaining = math.max(0, limit - count - 1)
            return {1, remaining, 0}
            """,
            List.class
    );

    enum Tier {
        AUTH(20, true),
        SUPPORT(20, false),
        LOCATION(120, false),
        DEFAULT(120, false);

        final long limitPerMinute;
        final boolean forceIpKey;

        Tier(long limitPerMinute, boolean forceIpKey) {
            this.limitPerMinute = limitPerMinute;
            this.forceIpKey = forceIpKey;
        }
    }

    private final TomatoProperties properties;
    private final StringRedisTemplate redisTemplate;
    private final ObjectMapper objectMapper;

    public RateLimitFilter(
            TomatoProperties properties,
            StringRedisTemplate redisTemplate,
            ObjectMapper objectMapper
    ) {
        this.properties = properties;
        this.redisTemplate = redisTemplate;
        this.objectMapper = objectMapper;
    }

    @Override
    protected boolean shouldNotFilter(HttpServletRequest request) {
        if (!properties.flags().rateLimitEnabled()) {
            return true;
        }
        String path = request.getRequestURI();
        if (path.startsWith("/actuator/")
                || path.startsWith("/docs")
                || path.startsWith("/swagger-ui/")
                || path.startsWith("/v3/api-docs")
                || path.equals("/api/payments/webhook")
                || ("GET".equalsIgnoreCase(request.getMethod()) && SSE_TRACK_PATH.matcher(path).matches())) {
            return true;
        }
        return properties.eval().hooksEnabled() && path.equals("/api/eval/actors");
    }

    @Override
    protected void doFilterInternal(
            HttpServletRequest request,
            HttpServletResponse response,
            FilterChain filterChain
    ) throws ServletException, IOException {
        Tier tier = classifyTier(request.getMethod(), request.getRequestURI());
        String key = "rl:" + tier.name().toLowerCase() + ":" + resolveClientKey(request, tier);
        long nowMs = System.currentTimeMillis();

        try {
            List<?> res = redisTemplate.execute(
                    SLIDING_WINDOW_SCRIPT,
                    List.of(key),
                    String.valueOf(nowMs),
                    String.valueOf(WINDOW_MS),
                    String.valueOf(tier.limitPerMinute),
                    UUID.randomUUID().toString()
            );
            if (res != null && res.size() >= 3) {
                long allowed = toLong(res.get(0));
                long remaining = toLong(res.get(1));
                long retryAfterMs = toLong(res.get(2));

                response.setHeader("X-RateLimit-Limit", String.valueOf(tier.limitPerMinute));
                response.setHeader("X-RateLimit-Remaining", String.valueOf(remaining));

                if (allowed == 0L) {
                    long retryAfterSec = Math.max(1L, (retryAfterMs + 999L) / 1000L);
                    response.setStatus(429);
                    response.setHeader("Retry-After", String.valueOf(retryAfterSec));
                    response.setContentType(MediaType.APPLICATION_JSON_VALUE);
                    response.getWriter().write(objectMapper.writeValueAsString(
                            ErrorResponse.of("RATE_LIMITED", "Too many requests; retry later")
                    ));
                    return;
                }
            }
        } catch (Exception e) {
            // Fail open if Redis is momentarily unavailable
            log.warn("Rate limiter unavailable, allowing request: {}", e.getMessage());
        }
        filterChain.doFilter(request, response);
    }

    static Tier classifyTier(String method, String path) {
        if ("POST".equalsIgnoreCase(method) && (path.equals("/api/auth/login") || path.equals("/api/auth/register"))) {
            return Tier.AUTH;
        }
        if ("POST".equalsIgnoreCase(method) && path.equals("/api/support/ask")) {
            return Tier.SUPPORT;
        }
        if ("POST".equalsIgnoreCase(method) && LOCATION_PATH.matcher(path).matches()) {
            return Tier.LOCATION;
        }
        return Tier.DEFAULT;
    }

    private String resolveClientKey(HttpServletRequest request, Tier tier) {
        if (!tier.forceIpKey) {
            Authentication auth = SecurityContextHolder.getContext().getAuthentication();
            if (auth != null && auth.isAuthenticated() && auth.getPrincipal() instanceof Jwt jwt && jwt.getSubject() != null) {
                return "actor:" + jwt.getSubject();
            }
        }
        return "ip:" + request.getRemoteAddr();
    }

    private static long toLong(Object val) {
        if (val instanceof Number n) {
            return n.longValue();
        }
        return Long.parseLong(String.valueOf(val));
    }
}
