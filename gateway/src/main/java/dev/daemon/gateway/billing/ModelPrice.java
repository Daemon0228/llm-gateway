package dev.daemon.gateway.billing;

import static java.lang.Math.addExact;
import static java.lang.Math.multiplyExact;

public record ModelPrice(long inputPrice, long outputPrice, Long cachedInputPrice) {
    private static final long MILLION = 1_000_000L;

    public ModelPrice {
        if (inputPrice < 0 || outputPrice < 0 || (cachedInputPrice != null && cachedInputPrice < 0)) {
            throw new IllegalArgumentException("Negative rate");
        }
    }

    public long cost(int prompt, int completion, int cached) {
        if (prompt < 0 || completion < 0 || cached < 0 || cached > prompt) {
            throw new IllegalArgumentException("Invalid usage");
        }
        long hit = cachedInputPrice == null ? inputPrice : cachedInputPrice;
        int uncached = prompt - cached;
        // 先拆开整微元和余数，避免 token 数乘百万单价时发生不必要的中间溢出。
        long whole = addExact(addExact(multiplyExact(inputPrice / MILLION, uncached),
                multiplyExact(hit / MILLION, cached)), multiplyExact(outputPrice / MILLION, completion));
        long fraction = (inputPrice % MILLION) * uncached + (hit % MILLION) * cached
                + (outputPrice % MILLION) * completion;
        return addExact(whole, Math.ceilDiv(fraction, MILLION));
    }
}
