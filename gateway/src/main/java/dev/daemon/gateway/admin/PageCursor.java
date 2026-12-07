package dev.daemon.gateway.admin;

import java.nio.charset.StandardCharsets;
import java.time.LocalDateTime;
import java.util.Base64;
import java.util.List;
import java.util.function.Function;

record PageCursor(LocalDateTime time, Long id) {
    static PageCursor read(String encoded) {
        if (encoded == null || encoded.isEmpty()) { return new PageCursor(null, null); }
        try {
            if (encoded.length() > 96) { throw new IllegalArgumentException(); }
            String decoded = new String(Base64.getUrlDecoder().decode(encoded), StandardCharsets.UTF_8);
            String[] parts = decoded.split("/", -1);
            if (parts.length != 2) { throw new IllegalArgumentException(); }
            long id = Long.parseLong(parts[1]);
            if (id <= 0) { throw new IllegalArgumentException(); }
            return new PageCursor(LocalDateTime.parse(parts[0]), id);
        } catch (RuntimeException invalid) {
            throw AdminInput.invalid("Invalid page cursor");
        }
    }

    static int limit(int value) {
        if (value < 1 || value > 100) { throw AdminInput.invalid("Page size must be from 1 to 100"); }
        return value;
    }

    static <T> Page<T> page(List<T> rows, int size, Function<T, PageCursor> key) {
        if (rows.size() <= size) { return new Page<>(rows, null); }
        var last = key.apply(rows.get(size - 1));
        String value = last.time + "/" + last.id;
        return new Page<>(rows.subList(0, size),
                Base64.getUrlEncoder().withoutPadding().encodeToString(value.getBytes(StandardCharsets.UTF_8)));
    }

    record Page<T>(List<T> items, String nextCursor) { }
}
