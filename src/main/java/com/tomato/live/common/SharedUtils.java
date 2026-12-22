package com.tomato.live.common;

import org.springframework.http.HttpStatus;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import java.util.regex.Pattern;

public final class SharedUtils {
    public static final Pattern SSE_TRACK_PATH = Pattern.compile("^/api/orders/[^/]+/track$");

    private SharedUtils() {}

    public static void validateCoords(double lat, double lng) {
        if (lat < -85.05112878 || lat > 85.05112878 || lng < -180.0 || lng > 180.0) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "INVALID_COORDINATES", "Coordinates out of valid bounds");
        }
    }

    public static void runAfterCommit(Runnable action) {
        if (TransactionSynchronizationManager.isSynchronizationActive()) {
            TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                @Override
                public void afterCommit() {
                    action.run();
                }
            });
        } else {
            action.run();
        }
    }
}
