package com.tomato.live.dispatch;

import com.tomato.live.auth.CurrentUser;
import com.tomato.live.common.ApiException;
import org.springframework.http.HttpStatus;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;
import java.util.Map;

@RestController
public class SurgeController {
    private final SurgeService surgeService;

    public SurgeController(SurgeService surgeService) {
        this.surgeService = surgeService;
    }

    @GetMapping("/api/ops/surge")
    public Map<String, Object> getSurgeZones(Authentication authentication) {
        CurrentUser actor = CurrentUser.from(authentication);
        if (!actor.isAdmin()) {
            throw new ApiException(HttpStatus.FORBIDDEN, "FORBIDDEN", "Admin access required");
        }
        List<SurgeService.ZoneSurge> zones = surgeService.summarizeActiveZones();
        return Map.of("zones", zones);
    }
}
