package com.tomato.live.domain;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.Setter;

import java.time.Instant;
import java.util.UUID;

@Entity
@Table(name = "riders")
@Getter
@Setter
@NoArgsConstructor
public class Rider {
    @Id
    private UUID id;

    @Column(nullable = false)
    private int capacity = 2;

    @Column(name = "active_order_count", nullable = false)
    private int activeOrderCount = 0;

    @Column(name = "is_online", nullable = false)
    private boolean isOnline = false;

    @Column(name = "last_lat")
    private Double lastLat;

    @Column(name = "last_lng")
    private Double lastLng;

    @Column(name = "last_ping_at")
    private Instant lastPingAt;
}
