package dev.daemon.gateway.protocol;

import dev.daemon.gateway.model.TokenUsage;

public interface StreamChunkListener {

    void onDataChunk(String sseDataJson);

    void onUsage(TokenUsage usage);
}
