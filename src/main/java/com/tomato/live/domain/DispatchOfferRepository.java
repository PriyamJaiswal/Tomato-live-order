package com.tomato.live.domain;

import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.util.List;
import java.util.Optional;
import java.util.UUID;

public interface DispatchOfferRepository extends JpaRepository<DispatchOffer, UUID> {
    @Query(value = "SELECT * FROM dispatch_offers WHERE id = :id FOR NO KEY UPDATE", nativeQuery = true)
    Optional<DispatchOffer> findByIdForNoKeyUpdate(@Param("id") UUID id);

    List<DispatchOffer> findByOrderIdAndStatusIn(UUID orderId, List<OfferStatus> statuses);

    List<DispatchOffer> findByRiderIdAndStatus(UUID riderId, OfferStatus status);
}
