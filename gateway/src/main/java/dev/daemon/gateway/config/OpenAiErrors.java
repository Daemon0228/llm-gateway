package dev.daemon.gateway.config;

import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.http.MediaType;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.io.OutputStream;
import java.util.LinkedHashMap;
import java.util.Map;

@Component
public class OpenAiErrors {
    private final ObjectMapper json;

    public OpenAiErrors(ObjectMapper json) { this.json = json; }

    public Map<String, Object> body(GatewayException error) {
        Map<String, Object> detail = new LinkedHashMap<>();
        detail.put("message", error.getMessage());
        detail.put("type", error.status() >= 500 ? "server_error" : "invalid_request_error");
        detail.put("param", null);
        detail.put("code", error.code());
        return Map.of("error", detail);
    }

    public void write(HttpServletResponse response, OutputStream output, GatewayException error) throws IOException {
        response.setStatus(error.status());
        response.setContentType(MediaType.APPLICATION_JSON_VALUE);
        output.write(json.writeValueAsBytes(body(error)));
        output.flush();
    }

    public Map<String, Object> anthropicBody(GatewayException error) {
        String type = switch (error.status()) {
            case 401 -> "authentication_error";
            case 403 -> "permission_error";
            case 404 -> "not_found_error";
            case 429 -> "rate_limit_error";
            case 529, 503 -> "overloaded_error";
            default -> error.status() >= 500 ? "api_error" : "invalid_request_error";
        };
        Map<String, Object> detail = new LinkedHashMap<>();
        detail.put("type", type);
        detail.put("message", error.getMessage());
        return Map.of("type", "error", "error", detail);
    }

    public void writeAnthropic(HttpServletResponse response, OutputStream output, GatewayException error) throws IOException {
        response.setStatus(error.status());
        response.setContentType(MediaType.APPLICATION_JSON_VALUE);
        output.write(json.writeValueAsBytes(anthropicBody(error)));
        output.flush();
    }
}
