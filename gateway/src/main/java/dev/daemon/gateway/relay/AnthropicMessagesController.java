package dev.daemon.gateway.relay;

import com.fasterxml.jackson.databind.JsonNode;
import dev.daemon.gateway.auth.SkKeyFilter;
import dev.daemon.gateway.auth.TokenPrincipal;
import io.micrometer.tracing.Span;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestAttribute;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.context.request.async.WebAsyncUtils;
import org.springframework.web.servlet.mvc.method.annotation.StreamingResponseBody;

@RestController
public class AnthropicMessagesController {
    private final RelayService relay;
    private final AnthropicProtocolAdapter adapter;

    public AnthropicMessagesController(RelayService relay, AnthropicProtocolAdapter adapter) {
        this.relay = relay;
        this.adapter = adapter;
    }

    @PostMapping("/v1/messages")
    StreamingResponseBody messages(@RequestBody JsonNode body,
            @RequestAttribute(SkKeyFilter.PRINCIPAL) TokenPrincipal principal,
            @RequestAttribute(SkKeyFilter.REQUEST_ID) String requestId,
            @RequestAttribute(SkKeyFilter.STARTED) long started,
            @RequestAttribute(value = SkKeyFilter.TRACE_SPAN, required = false) Span traceSpan,
            HttpServletRequest request, HttpServletResponse response) {
        ChatRequest chat = adapter.toChatRequest(body);
        var cancellation = new RelayCancellation();
        WebAsyncUtils.getAsyncManager(request).registerCallableInterceptor(requestId, cancellation);
        return output -> relay.forward(principal, chat, requestId, started, traceSpan,
                InboundProtocol.ANTHROPIC, cancellation, response, output);
    }
}
