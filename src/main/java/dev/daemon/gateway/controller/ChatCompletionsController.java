package dev.daemon.gateway.controller;

import dev.daemon.gateway.model.ChatCompletionRequest;
import dev.daemon.gateway.service.GatewayOrchestratorService;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/v1")
public class ChatCompletionsController {

    private final GatewayOrchestratorService orchestrator;

    public ChatCompletionsController(GatewayOrchestratorService orchestrator) {
        this.orchestrator = orchestrator;
    }

    @PostMapping("/chat/completions")
    public Object chatCompletions(
            @RequestHeader(value = "Authorization", required = false) String authorization,
            @RequestBody ChatCompletionRequest request,
            HttpServletResponse servletResponse
    ) {
        if (request != null && request.isStream()) {
            servletResponse.setHeader("X-Accel-Buffering", "no");
            servletResponse.setHeader("Cache-Control", "no-cache");
            return orchestrator.executeStream(authorization, request);
        }
        return ResponseEntity.ok()
                .contentType(MediaType.APPLICATION_JSON)
                .body(orchestrator.executeSync(authorization, request));
    }
}
