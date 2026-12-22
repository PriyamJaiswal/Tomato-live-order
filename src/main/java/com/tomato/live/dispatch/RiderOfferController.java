package com.tomato.live.dispatch;

import com.tomato.live.auth.CurrentUser;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.UUID;

@RestController
@RequestMapping("/api/riders")
public class RiderOfferController {
    private final RiderOfferService offerService;

    public RiderOfferController(RiderOfferService offerService) {
        this.offerService = offerService;
    }

    @GetMapping("/{id}/offers")
    public RiderOfferService.OfferListResponse getOffers(Authentication authentication, @PathVariable UUID id) {
        return offerService.getPendingOffers(CurrentUser.from(authentication), id);
    }

    @PostMapping("/{id}/offers/{offerId}/accept")
    public RiderOfferService.AcceptOfferResponse acceptOffer(
            Authentication authentication,
            @PathVariable UUID id,
            @PathVariable UUID offerId
    ) {
        return offerService.acceptOffer(CurrentUser.from(authentication), id, offerId);
    }
}
