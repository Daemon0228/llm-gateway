package dev.daemon.gateway.relay;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import dev.daemon.gateway.config.GatewayException;

public record ChatRequest(ObjectNode body, String model, boolean stream) {
    public static ChatRequest parse(JsonNode input) {
        if (!(input instanceof ObjectNode object) || !input.path("model").isTextual()
                || input.path("model").asText().isBlank() || input.path("model").asText().length() > 64
                || !input.path("messages").isArray() || input.path("messages").isEmpty()
                || (input.hasNonNull("stream") && !input.get("stream").isBoolean())
                || (input.hasNonNull("stream_options") && !input.get("stream_options").isObject())) {
            throw new GatewayException(400, "invalid_request", "Provide a model, messages array, and valid streaming options");
        }
        return new ChatRequest(object.deepCopy(), input.path("model").asText(), input.path("stream").asBoolean(false));
    }

    public ObjectNode upstreamBody() {
        ObjectNode copy = body.deepCopy();
        if (stream) {
            ObjectNode options = copy.hasNonNull("stream_options")
                    ? (ObjectNode) copy.get("stream_options") : copy.putObject("stream_options");
            options.put("include_usage", true);
        }
        return copy;
    }
}
