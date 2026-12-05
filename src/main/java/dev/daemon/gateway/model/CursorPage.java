package dev.daemon.gateway.model;

import java.util.List;

public record CursorPage<T>(
        List<T> items,
        boolean hasMore,
        String nextCursor
) {
}
