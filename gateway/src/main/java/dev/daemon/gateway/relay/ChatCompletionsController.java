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
public class ChatCompletionsController {
    private final RelayService relay;

    public ChatCompletionsController(RelayService relay) { this.relay = relay; }

    @PostMapping("/v1/chat/completions")
    StreamingResponseBody complete(@RequestBody JsonNode body,
            @RequestAttribute(SkKeyFilter.PRINCIPAL) TokenPrincipal principal,
            @RequestAttribute(SkKeyFilter.REQUEST_ID) String requestId,
            @RequestAttribute(SkKeyFilter.STARTED) long started,
            @RequestAttribute(value = SkKeyFilter.TRACE_SPAN, required = false) Span traceSpan,
            HttpServletRequest request, HttpServletResponse response) {
        ChatRequest chat = ChatRequest.parse(body);
        var cancellation = new RelayCancellation();
        WebAsyncUtils.getAsyncManager(request).registerCallableInterceptor(requestId, cancellation);
        // 连接在异步任务内创建，让尚未开始执行的响应无需持有上游资源。
        return output -> relay.forward(principal, chat, requestId, started, traceSpan, cancellation, response, output);
    }
}
