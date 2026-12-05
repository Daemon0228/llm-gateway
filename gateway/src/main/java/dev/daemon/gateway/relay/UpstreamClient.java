package dev.daemon.gateway.relay;

import com.fasterxml.jackson.databind.ObjectMapper;
import dev.daemon.gateway.config.GatewayException;
import dev.daemon.gateway.config.UpstreamConfiguration;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;

@Component
public class UpstreamClient {
    private final HttpClient http;
    private final ObjectMapper json;
    private final ChannelKeyCipher cipher;
    private final UpstreamConfiguration.Settings settings;

    public UpstreamClient(HttpClient http, ObjectMapper json, ChannelKeyCipher cipher, UpstreamConfiguration.Settings settings) {
        this.http = http;
        this.json = json;
        this.cipher = cipher;
        this.settings = settings;
    }

    public HttpResponse<InputStream> open(Channel channel, ChatRequest request, String requestId)
            throws IOException, InterruptedException {
        var upstream = HttpRequest.newBuilder(completionsUri(channel.baseUrl())).timeout(settings.requestTimeout())
                .header("Content-Type", "application/json")
                .header("Accept", request.stream() ? "text/event-stream" : "application/json")
                .header("Authorization", "Bearer " + cipher.decrypt(channel.apiKeyEnc()))
                .header("X-Request-Id", requestId)
                .POST(HttpRequest.BodyPublishers.ofByteArray(json.writeValueAsBytes(request.upstreamBody()))).build();
        return http.send(upstream, HttpResponse.BodyHandlers.ofInputStream());
    }

    private URI completionsUri(String baseUrl) {
        try {
            String base = baseUrl.replaceAll("/+$", "");
            URI uri = URI.create(base.endsWith("/chat/completions") ? base
                    : base + (base.endsWith("/v1") ? "/chat/completions" : "/v1/chat/completions"));
            if (!("http".equals(uri.getScheme()) || "https".equals(uri.getScheme())) || uri.getHost() == null
                    || uri.getUserInfo() != null || uri.getQuery() != null || uri.getFragment() != null) {
                throw new IllegalArgumentException();
            }
            return uri;
        } catch (IllegalArgumentException invalid) {
            throw new GatewayException(503, "channel_configuration", "Channel URL is invalid");
        }
    }
}
