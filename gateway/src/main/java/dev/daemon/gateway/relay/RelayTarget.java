package dev.daemon.gateway.relay;

import jakarta.servlet.http.HttpServletResponse;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;

record RelayTarget(HttpServletResponse response, OutputStream output) {
    boolean batch() { return response == null; }
    boolean committed() { return !batch() && response.isCommitted(); }

    void json() {
        if (!batch()) {
            response.setCharacterEncoding(StandardCharsets.UTF_8.name());
            response.setContentType("application/json");
        }
    }
}
