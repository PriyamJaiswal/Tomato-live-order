package com.tomato.live.order;

import com.tomato.live.common.ApiException;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.List;
import java.util.UUID;

@Service
public class IdempotencyService {
    private final JdbcTemplate jdbcTemplate;

    public IdempotencyService(JdbcTemplate jdbcTemplate) {
        this.jdbcTemplate = jdbcTemplate;
    }

    public record StoredResponse(String requestHash, int statusCode, String responseBody) {}

    public StoredResponse findExisting(UUID actorId, String endpoint, String key) {
        List<StoredResponse> rows = jdbcTemplate.query(
                """
                SELECT request_hash, status_code, response_body::text
                FROM idempotency_keys
                WHERE actor_id = ? AND endpoint = ? AND idempotency_key = ?
                """,
                (rs, rowNum) -> new StoredResponse(
                        rs.getString("request_hash"),
                        rs.getInt("status_code"),
                        rs.getString("response_body")
                ),
                actorId, endpoint, key
        );
        return rows.isEmpty() ? null : rows.get(0);
    }

    public boolean tryInsert(UUID actorId, String endpoint, String key, String requestHash, int statusCode, String responseJson) {
        int inserted = jdbcTemplate.update(
                """
                INSERT INTO idempotency_keys (idempotency_key, actor_id, endpoint, request_hash, status_code, response_body)
                VALUES (?, ?, ?, ?, ?, ?::jsonb)
                ON CONFLICT (actor_id, endpoint, idempotency_key) DO NOTHING
                """,
                key, actorId, endpoint, requestHash, statusCode, responseJson
        );
        return inserted == 1;
    }

    public void validateHashMatches(StoredResponse existing, String requestHash) {
        if (!existing.requestHash().equals(requestHash)) {
            throw new ApiException(
                    HttpStatus.UNPROCESSABLE_ENTITY,
                    "IDEMPOTENCY_KEY_REUSED",
                    "Idempotency-Key was already used with a different request payload"
            );
        }
    }

    public static String sha256Hex(String canonicalPayload) {
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            byte[] digest = md.digest(canonicalPayload.getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(digest);
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 not available", e);
        }
    }
}
