package dev.daemon.gateway.protocol;

import dev.daemon.gateway.model.Channel;
import dev.daemon.gateway.model.ChatCompletionRequest;

public interface UpstreamAdapter {

    boolean supports(String providerType);

    UpstreamResult invokeSync(Channel channel, ChatCompletionRequest request) throws Exception;

    void invokeStream(Channel channel, ChatCompletionRequest request, StreamChunkListener listener) throws Exception;
}
