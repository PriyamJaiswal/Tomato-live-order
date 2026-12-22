package com.tomato.live.rider;

import com.tomato.live.auth.CurrentUser;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.UUID;

@RestController
@RequestMapping("/api/riders")
public class RiderLocationController {
    private final RiderLocationService locationService;

    public RiderLocationController(RiderLocationService locationService) {
        this.locationService = locationService;
    }

    @PostMapping("/{id}/location")
    public RiderLocationService.LocationUpdateResponse updateLocation(
            Authentication authentication,
            @PathVariable UUID id,
            @RequestBody RiderLocationService.LocationUpdateRequest req
    ) {
        return locationService.updateLocation(CurrentUser.from(authentication), id, req);
    }
}
