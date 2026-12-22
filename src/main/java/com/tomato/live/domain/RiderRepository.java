package com.tomato.live.domain;

import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.util.Optional;
import java.util.UUID;

public interface RiderRepository extends JpaRepository<Rider, UUID> {
    @Query(value = "SELECT * FROM riders WHERE id = :id FOR NO KEY UPDATE", nativeQuery = true)
    Optional<Rider> findByIdForNoKeyUpdate(@Param("id") UUID id);
}
