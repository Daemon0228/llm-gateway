package dev.daemon.gateway.model;

import java.time.Instant;
import java.util.Arrays;
import java.util.Set;
import java.util.stream.Collectors;

public record Channel(
        long id,
        String name,
        String providerType,
        String baseUrl,
        String apiKey,
        String models,
        int priority,
        int weight,
        int status,
        Instant createdAt
) {
    public boolean supportsModel(String model) {
        if (models == null || models.isBlank() || model == null) {
            return false;
        }
        Set<String> supported = Arrays.stream(models.split(","))
                .map(String::trim)
                .filter(s -> !s.isEmpty())
                .collect(Collectors.toSet());
        return supported.contains("*") || supported.contains(model.trim());
    }
}
