package dev.daemon.gateway.relay;

import com.knuddels.jtokkit.Encodings;
import com.knuddels.jtokkit.api.EncodingRegistry;
import com.knuddels.jtokkit.api.EncodingType;
import org.springframework.stereotype.Component;

@Component
public class TokenEstimator {
    private final EncodingRegistry encodings = Encodings.newDefaultEncodingRegistry();

    public int count(String model, String text) {
        return encodings.getEncodingForModel(model).orElseGet(() -> encodings.getEncoding(EncodingType.CL100K_BASE))
                .countTokens(text);
    }
}
