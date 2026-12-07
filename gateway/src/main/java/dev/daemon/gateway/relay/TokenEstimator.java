package dev.daemon.gateway.relay;

import com.knuddels.jtokkit.Encodings;
import com.knuddels.jtokkit.api.Encoding;
import com.knuddels.jtokkit.api.EncodingRegistry;
import com.knuddels.jtokkit.api.EncodingType;
import org.springframework.stereotype.Component;

import java.util.concurrent.ConcurrentHashMap;

@Component
public class TokenEstimator {
    private final EncodingRegistry encodings = Encodings.newDefaultEncodingRegistry();
    private final Encoding fallback = encodings.getEncoding(EncodingType.CL100K_BASE);
    private final ConcurrentHashMap<String, Encoding> byModel = new ConcurrentHashMap<>();

    public int count(String model, String text) {
        Encoding encoding = model == null
                ? fallback
                : byModel.computeIfAbsent(model, m -> encodings.getEncodingForModel(m).orElse(fallback));
        return encoding.countTokens(text);
    }
}
