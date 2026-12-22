package com.tomato.live.support;

import com.tomato.live.auth.CurrentUser;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;

import java.util.Map;

@RestController
public class SupportController {
    private final AiSupportService aiSupportService;

    public SupportController(AiSupportService aiSupportService) {
        this.aiSupportService = aiSupportService;
    }

    @PostMapping("/api/support/ask")
    public AiSupportService.AskResponse ask(
            Authentication authentication,
            @RequestBody AiSupportService.AskRequest req
    ) {
        return aiSupportService.ask(CurrentUser.from(authentication), req);
    }

    @GetMapping("/api/ops/delays")
    public Map<String, Object> opsDelays(Authentication authentication) {
        return aiSupportService.summarizeOpsDelays(CurrentUser.from(authentication));
    }
}
