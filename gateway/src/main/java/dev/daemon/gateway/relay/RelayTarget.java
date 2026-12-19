package dev.daemon.gateway.relay;

import jakarta.servlet.http.HttpServletResponse;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;

record RelayTarget(HttpServletResponse response, OutputStream output, InboundProtocol protocol) {
    RelayTarget(HttpServletResponse response, OutputStream output) {
        this(response, output, InboundProtocol.OPENAI);
    }

    boolean batch() { return response == null; }
    boolean committed() { return !batch() && response.isCommitted(); }
    boolean anthropic() { return protocol == InboundProtocol.ANTHROPIC; }

    void json() {
        if (!batch()) {
            response.setCharacterEncoding(StandardCharsets.UTF_8.name());
            response.setContentType("application/json");
        }
    }
}
