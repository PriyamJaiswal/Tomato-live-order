package com.tomato.live.auth;

import com.tomato.live.common.ApiException;
import com.tomato.live.domain.Role;
import org.springframework.http.HttpStatus;
import org.springframework.security.core.Authentication;
import org.springframework.security.oauth2.jwt.Jwt;

import java.util.UUID;

public record CurrentUser(UUID id, Role role) {
    public static CurrentUser from(Authentication authentication) {
        if (authentication == null || !(authentication.getPrincipal() instanceof Jwt jwt)) {
            throw new ApiException(HttpStatus.UNAUTHORIZED, "UNAUTHORIZED", "Authentication required");
        }
        String sub = jwt.getSubject();
        String roleClaim = jwt.getClaimAsString("role");
        if (sub == null || roleClaim == null) {
            throw new ApiException(HttpStatus.UNAUTHORIZED, "INVALID_TOKEN", "Token missing required claims");
        }
        try {
            return new CurrentUser(UUID.fromString(sub), Role.valueOf(roleClaim));
        } catch (IllegalArgumentException e) {
            throw new ApiException(HttpStatus.UNAUTHORIZED, "INVALID_TOKEN", "Invalid token claims");
        }
    }

    public boolean isAdmin() {
        return role == Role.ADMIN;
    }
}
